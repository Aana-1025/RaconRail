package dev.reconrail.lifecycle;

import java.time.Clock;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lifecycle transaction for a server-validated, confirmed intent. The caller owns identity,
 * confirmation, and exact command recovery. This service does not handle credentials or receipt plaintext.
 */
final class DeletionFence {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;
    private final DeletionRecords records;
    private final CleanupSchedule cleanup;
    private final DenialCoordinator coordinator;

    DeletionFence(DataSourceTransactionManager manager, Clock clock, IoGate gate, IntentJournal journal) {
        var source = Objects.requireNonNull(manager.getDataSource(), "maintenanceDataSource");
        this.jdbc = new JdbcTemplate(source);
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
        this.clock = clock;
        this.records = new DeletionRecords(jdbc);
        this.cleanup = new CleanupSchedule(source);
        this.coordinator = new DenialCoordinator(gate, journal);
    }

    DenialCoordinator.Outcome deleteCase(JournalIntent intent, long expectedRowVersion) throws InterruptedException {
        if (intent.scope().kind() != AuthorityScope.Kind.CASE || expectedRowVersion < 1) {
            throw new IllegalArgumentException("CASE_PRECONDITION_REQUIRED");
        }
        return delete(intent, expectedRowVersion, () -> {});
    }

    DenialCoordinator.Outcome closeAccount(JournalIntent intent) throws InterruptedException {
        return closeAccount(intent, () -> {});
    }

    DenialCoordinator.Outcome closeAccount(JournalIntent intent, Runnable verifyNewConfirmation) throws InterruptedException {
        if (intent.scope().kind() != AuthorityScope.Kind.ACCOUNT || intent.receiptSha256() == null) {
            throw new IllegalArgumentException("CLOSURE_RECEIPT_DIGEST_REQUIRED");
        }
        return delete(intent, 0, verifyNewConfirmation);
    }

    private DenialCoordinator.Outcome delete(JournalIntent intent, long rowVersion, Runnable verifyNewConfirmation) throws InterruptedException {
        if (!intent.replayable()) throw new IllegalArgumentException("EXACT_DELETION_INTENT_REQUIRED");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("DELETION_REQUIRES_TOP_LEVEL_TRANSACTIONS");
        }
        // Reserve the exact command and validate the precondition under the same row locks used by writers.
        // Durable pending denial survives an interruption before the journal append.
        transaction.executeWithoutResult(status -> {
            DeletionRecords.limits(jdbc);
            if (records.prepare(intent)) {
                verifyNewConfirmation.run();
                prepareScope(intent.scope(), rowVersion);
            }
        });
        return coordinator.deny(intent, receipt -> transaction.executeWithoutResult(status -> {
            DeletionRecords.limits(jdbc);
            boolean alreadyFenced = records.rememberJournaled(intent, receipt);
            records.rememberSuppression(intent);
            if (alreadyFenced) return;
            fenceScope(intent.scope());
            cleanup.enqueue(intent, clock.instant());
            require(jdbc.update("""
                UPDATE rr.deletion_operation SET phase='FENCED',fenced_commit_known=true,
                    updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
                WHERE operation_id=? AND phase='JOURNALED' AND NOT fenced_commit_known
                  AND journal_sequence=?
                """, intent.commandId(), receipt.sequence()) == 1, "DELETION_FENCE_CONFLICT");
        }));
    }

    private void prepareScope(AuthorityScope scope, long expectedRowVersion) {
        if (scope.kind() == AuthorityScope.Kind.ACCOUNT) {
            require(jdbc.update("""
                UPDATE rr.account SET state='DENY_PENDING',updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
                WHERE account_id=? AND generation=? AND state='ACTIVE'
                """, scope.accountId(), scope.accountGeneration()) == 1, "DELETION_SCOPE_STALE");
            return;
        }
        lockCaseParent(scope, false);
        require(jdbc.update("""
            UPDATE rr.case_record SET state='DENY_PENDING',updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE workspace_id=? AND case_id=? AND generation=? AND row_version=? AND state IN ('ACTIVE','ARCHIVED')
            """, scope.workspaceId(), scope.resourceId(), scope.resourceGeneration(), expectedRowVersion) == 1,
            "DELETION_SCOPE_STALE");
    }

    private void fenceScope(AuthorityScope scope) {
        // Existing work must pass the account/case state and generation checks before every further write.
        // These transitions leave physical worker ownership and byte reservations in place for reconciliation.
        if (scope.kind() == AuthorityScope.Kind.ACCOUNT) {
            require(jdbc.update("""
                UPDATE rr.account SET state='CLOSING',generation=generation+1,
                    updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
                WHERE account_id=? AND generation=? AND state='DENY_PENDING'
                """, scope.accountId(), scope.accountGeneration()) == 1, "DELETION_SCOPE_STALE");
            return;
        }
        lockCaseParent(scope, true);
        require(jdbc.update("""
            UPDATE rr.case_record SET state='DELETING',generation=generation+1,
                updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE workspace_id=? AND case_id=? AND generation=? AND state='DENY_PENDING'
            """, scope.workspaceId(), scope.resourceId(), scope.resourceGeneration()) == 1,
            "DELETION_SCOPE_STALE");
    }

    private void lockCaseParent(AuthorityScope scope, boolean continuation) {
        require(jdbc.queryForList("""
            SELECT account_id FROM rr.account WHERE account_id=? AND (
                (generation=? AND state='ACTIVE') OR
                (? AND ((generation=? AND state='DENY_PENDING') OR (generation-1=? AND state='CLOSING')))
            ) FOR UPDATE
            """, scope.accountId(), scope.accountGeneration(), continuation,
            scope.accountGeneration(), scope.accountGeneration()).size() == 1, "DELETION_SCOPE_STALE");
        require(jdbc.queryForList("""
            SELECT workspace_id FROM rr.workspace WHERE workspace_id=? AND account_id=? FOR UPDATE
            """, scope.workspaceId(), scope.accountId()).size() == 1, "DELETION_SCOPE_STALE");
    }

    private static void require(boolean condition, String code) {
        if (!condition) throw new IllegalStateException(code);
    }
}
