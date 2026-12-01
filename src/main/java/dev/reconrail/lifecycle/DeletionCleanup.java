package dev.reconrail.lifecycle;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** A single bounded cleanup transaction. Operation state is the durable progress marker. */
final class DeletionCleanup {
    enum Progress { ADVANCED, WAITING, COMPLETE }
    private static final int BATCH = 64;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final FencedOutputCleanup output;
    private final IoGate gate;
    private final FencedWork fencedWork;
    private final StagingDeletion staging;

    private record Reconciliation(boolean advanced, FencedWork.Staged staged) { }

    private record Operation(AuthorityScope scope, String phase) {
        boolean complete() {
            return switch (phase) {
                case "ACTIVE_DATA_REMOVED", "RETIREMENT_PENDING", "RETIRED" -> true;
                default -> false;
            };
        }
    }

    DeletionCleanup(JdbcTemplate jdbc, DataSourceTransactionManager manager, IoGate gate,
            Supplier<UUID> runtime, StagingDeletion staging) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
        this.output = new FencedOutputCleanup(jdbc, manager);
        this.gate = gate;
        this.fencedWork = new FencedWork(jdbc, runtime, gate);
        this.staging = staging;
    }

    Progress step(CleanupSchedule.Work work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("CLEANUP_REQUIRES_TOP_LEVEL_TRANSACTIONS");
        }
        var initial = transaction.execute(status -> {
            DeletionRecords.limits(jdbc);
            return operation(work, false);
        });
        if (initial == null) return Progress.WAITING;
        try {
            return gate.cleanup(initial.scope(), () -> {
                var progress = transaction.execute(status -> {
                    DeletionRecords.limits(jdbc);
                    var current = operation(work, true);
                    if (current == null || !current.scope().equals(initial.scope())) return Progress.WAITING;
                    if (current.complete()) return Progress.COMPLETE;
                    return current.scope().kind() == AuthorityScope.Kind.CASE
                        ? caseStep(work.operationId(), current.scope())
                        : sessionStep(work.operationId(), current.scope());
                });
                if (progress == Progress.WAITING && initial.scope().kind() == AuthorityScope.Kind.CASE) {
                    return reconcile(work, initial.scope());
                }
                return progress;
            });
        } catch (IoGate.AdmissionTimeoutException busy) {
            return Progress.WAITING;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Progress.WAITING;
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception impossible) {
            throw new IllegalStateException("CLEANUP_ACTION_FAILED", impossible);
        }
    }

    private Progress reconcile(CleanupSchedule.Work work, AuthorityScope scope) {
        var result = transaction.execute(status -> {
            if (!lockReconciliation(work, scope)) return new Reconciliation(false, null);
            if (fencedWork.suppressRun(scope)) return new Reconciliation(true, null);
            return new Reconciliation(false, fencedWork.staged(scope));
        });
        if (result.advanced()) return Progress.ADVANCED;
        var staged = result.staged();
        if (staged == null || !staging.remove(staged.handle())) return Progress.WAITING;

        // Filesystem removal completed with no database locks held. Revalidate the exact row
        // before releasing bytes so an interrupted or replayed cleanup can safely try again.
        return transaction.execute(status -> lockReconciliation(work, scope) && fencedWork.releaseStaged(scope, staged)
            ? Progress.ADVANCED : Progress.WAITING);
    }

    private boolean lockReconciliation(CleanupSchedule.Work work, AuthorityScope scope) {
        DeletionRecords.limits(jdbc);
        var current = operation(work, true);
        return current != null && !current.complete() && current.scope().equals(scope)
            && exists("SELECT singleton FROM rr.service_admission WHERE singleton=1 FOR UPDATE")
            && lockCase(scope) && !gate.hasWork(scope);
    }

    private Operation operation(CleanupSchedule.Work work, boolean lock) {
        var matching = jdbc.query("""
            SELECT d.account_id,d.account_generation,d.scope_kind,d.workspace_id,d.resource_id,d.resource_generation,d.phase
            FROM rr.deletion_operation d JOIN rr.suppression s ON s.operation_id=d.operation_id
            WHERE d.operation_id=? AND d.resource_generation=? AND d.fenced_commit_known
              AND d.journal_sequence>0 AND d.phase IN ('FENCED','CLEANING','ACTIVE_DATA_REMOVED','RETIREMENT_PENDING','RETIRED')
              AND s.deny_from=d.deadline_base
            """ + (lock ? " FOR UPDATE OF d" : ""), (row, index) -> new Operation(
                new AuthorityScope(row.getObject(1, UUID.class), row.getLong(2), AuthorityScope.Kind.valueOf(row.getString(3)),
                    row.getObject(4, UUID.class), row.getObject(5, UUID.class), row.getLong(6)), row.getString(7)),
            work.operationId(), work.expectedGeneration());
        return matching.isEmpty() ? null : matching.getFirst();
    }

    private Progress sessionStep(UUID operation, AuthorityScope scope) {
        // Match session admission's lock order before touching account or session rows.
        if (!exists("SELECT singleton FROM rr.service_admission WHERE singleton=1 FOR UPDATE")) return Progress.WAITING;
        if (!exists("SELECT account_id FROM rr.account WHERE account_id=? AND generation-1=? AND state='CLOSING' FOR UPDATE",
            scope.accountId(), scope.accountGeneration())) return Progress.WAITING;
        int removed = jdbc.update("""
            WITH batch AS (
                SELECT primary_id FROM rr_internal.spring_session
                WHERE principal_name LIKE ? ORDER BY primary_id LIMIT ?
            )
            DELETE FROM rr_internal.spring_session s USING batch b WHERE s.primary_id=b.primary_id
            """, scope.accountId() + ":%", BATCH);
        if (removed == 0) return Progress.WAITING;
        markCleaning(operation);
        // Account payload and identity binding are governed by the later account cleanup path.
        return Progress.ADVANCED;
    }

    private Progress caseStep(UUID operation, AuthorityScope scope) {
        var workspace = scope.workspaceId();
        var caseId = scope.resourceId();
        if (!lockCase(scope) || gate.hasWork(scope)) return Progress.WAITING;
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT rr.sealed_cleanup_allowed(?,?,?)",
            Boolean.class, workspace, caseId, operation))) return Progress.WAITING;
        markCleaning(operation);

        var run = first("SELECT run_id FROM rr.analysis_run WHERE workspace_id=? AND case_id=? ORDER BY run_id LIMIT 1",
            workspace, caseId);
        if (run != null) return runStep(operation, scope, run);
        jdbc.update("DELETE FROM rr.case_execution_slot WHERE workspace_id=? AND case_id=? AND owner_run_id IS NULL", workspace, caseId);

        var input = first("""
            SELECT input_version_id FROM rr.input_version WHERE workspace_id=? AND case_id=?
            ORDER BY input_version_id LIMIT 1
            """, workspace, caseId);
        if (input != null) {
            if (removeInputFacts(workspace, caseId, input)) return Progress.ADVANCED;
            jdbc.update("DELETE FROM rr.artifact WHERE workspace_id=? AND case_id=? AND input_version_id=?", workspace, caseId, input);
            require(jdbc.update("DELETE FROM rr.input_version WHERE workspace_id=? AND case_id=? AND input_version_id=?",
                workspace, caseId, input) == 1);
            return Progress.ADVANCED;
        }

        var intake = first("SELECT intake_id FROM rr.intake WHERE workspace_id=? AND case_id=? ORDER BY intake_id LIMIT 1",
            workspace, caseId);
        if (intake != null) {
            // The durable slot is released only after staging removal has been confirmed.
            if (taskPresent("rr-validate-intake-v1", intake)) return Progress.WAITING;
            require(!exists("SELECT intake_id FROM rr.intake WHERE workspace_id=? AND case_id<>? AND intake_id=? LIMIT 1",
                workspace, caseId, intake));
            if (removeCommands(scope, "INTAKE", intake) != 0) return Progress.ADVANCED;
            require(jdbc.update("DELETE FROM rr.intake WHERE workspace_id=? AND case_id=? AND intake_id=? AND NOT slot_held",
                workspace, caseId, intake) == 1);
            return Progress.ADVANCED;
        }

        if (removeCommands(scope, "CASE", caseId) != 0) return Progress.ADVANCED;
        if (releaseQuota(scope, false)) return Progress.ADVANCED;

        // Final case allocation and case payload disappear together, then the operation can acknowledge active removal.
        releaseQuota(scope, true);
        require(jdbc.update("DELETE FROM rr.case_record WHERE workspace_id=? AND case_id=?", workspace, caseId) == 1);
        require(jdbc.update("""
            UPDATE rr.deletion_operation SET phase='ACTIVE_DATA_REMOVED',active_removed_at=CURRENT_TIMESTAMP,
                updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE operation_id=? AND phase='CLEANING'
            """, operation) == 1);
        return Progress.COMPLETE;
    }

    private boolean lockCase(AuthorityScope scope) {
        // A parent closure supersedes case cleanup authority.
        if (!exists("SELECT account_id FROM rr.account WHERE account_id=? AND state='ACTIVE' AND generation=? FOR UPDATE",
            scope.accountId(), scope.accountGeneration())) return false;
        require(exists("SELECT workspace_id FROM rr.workspace WHERE workspace_id=? AND account_id=? FOR UPDATE",
            scope.workspaceId(), scope.accountId()));
        require(exists("""
            SELECT case_id FROM rr.case_record WHERE workspace_id=? AND case_id=?
                AND state='DELETING' AND generation-1=? FOR UPDATE
            """, scope.workspaceId(), scope.resourceId(), scope.resourceGeneration()));
        return true;
    }

    private Progress runStep(UUID operation, AuthorityScope scope, UUID run) {
        var workspace = scope.workspaceId();
        var caseId = scope.resourceId();
        if (taskPresent("rr-analysis-run-v1", run)) return Progress.WAITING;
        if (output.step(operation, scope.accountId(), workspace, caseId, run) != 0) return Progress.ADVANCED;
        jdbc.update("DELETE FROM rr.case_execution_slot WHERE workspace_id=? AND case_id=? AND owner_run_id IS NULL", workspace, caseId);
        jdbc.update("DELETE FROM rr.run_attempt WHERE workspace_id=? AND case_id=? AND run_id=?", workspace, caseId, run);
        require(!exists("SELECT run_id FROM rr.analysis_run WHERE workspace_id=? AND case_id<>? AND run_id=? LIMIT 1",
            workspace, caseId, run));
        if (removeCommands(scope, "RUN", run) != 0) return Progress.ADVANCED;
        require(jdbc.update("DELETE FROM rr.analysis_run WHERE workspace_id=? AND case_id=? AND run_id=?", workspace, caseId, run) == 1);
        return Progress.ADVANCED;
    }

    private enum FactTable {
        PAYMENT("provider_payment", "payment_id"), CHARGE("provider_charge", "charge_id"), ORDER("application_order", "order_id");
        final String table;
        final String key;
        FactTable(String table, String key) { this.table = table; this.key = key; }
    }

    private boolean removeInputFacts(UUID workspace, UUID caseId, UUID input) {
        for (var fact : FactTable.values()) {
            String scope = "workspace_id=? AND case_id=? AND input_version_id=?";
            int removed = jdbc.update("""
                WITH batch AS (SELECT %2$s FROM rr.%1$s WHERE %3$s ORDER BY %2$s LIMIT ?)
                DELETE FROM rr.%1$s WHERE %3$s AND %2$s IN (SELECT %2$s FROM batch)
                """.formatted(fact.table, fact.key, scope), workspace, caseId, input, BATCH, workspace, caseId, input);
            if (removed != 0) return true;
        }
        return false;
    }

    private int removeCommands(AuthorityScope scope, String kind, UUID resource) {
        return jdbc.update("""
            WITH batch AS (
                SELECT action,client_key FROM rr.command_effect
                WHERE account_id=? AND account_generation=? AND effect_kind=? AND effect_id=?
                ORDER BY action,client_key LIMIT ?
            )
            DELETE FROM rr.command_effect c USING batch b WHERE c.account_id=? AND c.account_generation=?
                AND c.action=b.action AND c.client_key=b.client_key
            """, scope.accountId(), scope.accountGeneration(), kind, resource, BATCH, scope.accountId(), scope.accountGeneration());
    }

    private record Charge(int rows, long used, long reserved) { }

    private boolean releaseQuota(AuthorityScope scope, boolean caseCharge) {
        var workspace = scope.workspaceId();
        var caseId = scope.resourceId();
        var charge = jdbc.queryForObject("""
            WITH batch AS (
                SELECT allocation_id FROM rr.quota_allocation
                WHERE workspace_id=? AND case_id=? AND (resource_kind='CASE')=?
                ORDER BY allocation_id LIMIT ?
            ), removed AS (
                DELETE FROM rr.quota_allocation a USING batch b WHERE a.workspace_id=? AND a.case_id=?
                    AND a.allocation_id=b.allocation_id RETURNING a.charged_bytes,a.reserved_bytes
            )
            SELECT count(*)::int,coalesce(sum(charged_bytes),0)::bigint,coalesce(sum(reserved_bytes),0)::bigint FROM removed
            """, (rs, row) -> new Charge(rs.getInt(1), rs.getLong(2), rs.getLong(3)),
            workspace, caseId, caseCharge, BATCH, workspace, caseId);
        if (charge.rows() == 0) return false;
        require(jdbc.update("""
            UPDATE rr.workspace SET used_bytes=used_bytes-?,reserved_bytes=reserved_bytes-?,
                updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE workspace_id=? AND account_id=? AND used_bytes>=? AND reserved_bytes>=?
            """, charge.used(), charge.reserved(), workspace, scope.accountId(), charge.used(), charge.reserved()) == 1);
        return true;
    }

    private boolean taskPresent(String taskName, UUID id) {
        return exists("SELECT task_instance FROM rr_internal.scheduled_tasks WHERE task_name=? AND task_instance=?",
            taskName, id.toString());
    }

    private UUID first(String sql, Object... arguments) {
        List<UUID> ids = jdbc.queryForList(sql, UUID.class, arguments);
        return ids.isEmpty() ? null : ids.getFirst();
    }

    private boolean exists(String sql, Object... arguments) {
        return !jdbc.queryForList(sql, arguments).isEmpty();
    }

    private void markCleaning(UUID operation) {
        jdbc.update("""
            UPDATE rr.deletion_operation SET phase='CLEANING',updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE operation_id=? AND phase='FENCED'
            """, operation);
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalStateException("CLEANUP_LINEAGE_OR_ACCOUNTING_CONFLICT");
    }
}
