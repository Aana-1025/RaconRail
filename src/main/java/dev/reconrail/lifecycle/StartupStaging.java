package dev.reconrail.lifecycle;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Reconciles the bounded staging inventory while the successor is still in STARTING. */
final class StartupStaging {
    private record Hold(AuthorityScope scope, UUID intake, UUID handle, UUID incarnation,
                        String state, String error, long charge, long version, boolean current,
                        boolean uniqueHandle, UUID input, boolean committedPair) { }
    private record Inventory(long pairs, long bytes, List<Hold> holds) { }
    private record Outcome(String state, String error) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    StartupStaging(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(manager);
        transaction.setTimeout(5);
    }

    void reconcile(UUID runtime, StartupRecovery.VerifiedExit exit) throws IOException {
        var inventory = transaction.execute(status -> snapshot(runtime));
        if (inventory.pairs() != inventory.holds().size()
                || inventory.bytes() != inventory.holds().stream().mapToLong(Hold::charge).sum()) {
            throw new IOException("RECOVERY_STAGING_ACCOUNTING_MISMATCH");
        }
        for (var hold : inventory.holds()) {
            if (!hold.uniqueHandle() || !exit.matches(hold.incarnation())) {
                throw new IOException("RECOVERY_STAGING_OWNERSHIP_UNPROVEN");
            }
            outcome(hold); // Validate the durable state before touching storage.
        }
        for (var hold : inventory.holds()) {
            if (!exit.removeStaged(hold.incarnation(), hold.handle())) {
                throw new IOException("RECOVERY_STAGING_REMOVAL_UNPROVEN");
            }
        }
        if (inventory.holds().isEmpty()) return;
        transaction.executeWithoutResult(status -> {
            if (!inventory.equals(snapshot(runtime))) throw conflict();
            for (var hold : inventory.holds()) release(hold);
            if (jdbc.update("""
                    UPDATE rr.service_admission SET staged_pairs=0,staged_bytes=0,
                        updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
                    WHERE singleton=1 AND staged_pairs=? AND staged_bytes=?
                    """, inventory.pairs(), inventory.bytes()) != 1) throw conflict();
        });
    }

    private Inventory snapshot(UUID runtime) {
        DeletionRecords.limits(jdbc);
        var capacity = jdbc.queryForMap("""
            SELECT staged_pairs,staged_bytes FROM rr.service_admission WHERE singleton=1 FOR UPDATE
            """);
        if (jdbc.queryForList("""
                SELECT runtime_id FROM rr.runtime_incarnation WHERE runtime_id=? AND state='STARTING' FOR UPDATE
                """, UUID.class, runtime).size() != 1) throw conflict();
        var holds = jdbc.query("""
            SELECT a.account_id,a.generation AS account_generation,a.state AS account_state,
                c.generation AS case_generation,c.state AS case_state,
                i.workspace_id,i.case_id,i.intake_id,i.temporary_handle,i.staging_incarnation,
                i.receipt_account_generation,i.receipt_case_generation,i.state,i.last_error_code,
                i.staged_charge_bytes,i.row_version,v.input_version_id,
                NOT EXISTS (SELECT 1 FROM rr.intake other WHERE other.temporary_handle=i.temporary_handle
                    AND (other.workspace_id,other.case_id,other.intake_id)<>(i.workspace_id,i.case_id,i.intake_id)) AS unique_handle,
                EXISTS (SELECT 1 FROM rr.artifact p JOIN rr.artifact e USING(workspace_id,case_id,input_version_id)
                    JOIN rr.quota_allocation q ON q.workspace_id=p.workspace_id AND q.case_id=p.case_id
                        AND q.resource_id=p.input_version_id AND q.resource_kind='INPUT_VERSION' AND q.state='CHARGED'
                    WHERE p.workspace_id=v.workspace_id AND p.case_id=v.case_id AND p.input_version_id=v.input_version_id
                        AND p.role='provider' AND p.sha256=i.provider_sha256
                        AND e.role='application' AND e.sha256=i.application_sha256) AS committed_pair
            FROM rr.intake i JOIN rr.case_record c USING(workspace_id,case_id)
            JOIN rr.workspace w USING(workspace_id) JOIN rr.account a USING(account_id)
            LEFT JOIN rr.input_version v ON (v.workspace_id,v.case_id,v.intake_id)=(i.workspace_id,i.case_id,i.intake_id)
            WHERE i.slot_held ORDER BY i.workspace_id,i.case_id,i.intake_id LIMIT 3 FOR UPDATE OF a,w,c,i
            """, (row, index) -> {
                long accountGeneration = row.getLong("receipt_account_generation");
                long caseGeneration = row.getLong("receipt_case_generation");
                if (accountGeneration < 1 || caseGeneration < 1 || row.getObject("staged_charge_bytes") == null) throw conflict();
                boolean current = accountGeneration == row.getLong("account_generation")
                    && caseGeneration == row.getLong("case_generation") && "ACTIVE".equals(row.getString("account_state"))
                    && List.of("ACTIVE", "ARCHIVED").contains(row.getString("case_state"));
                return new Hold(AuthorityScope.caseScope(row.getObject("account_id", UUID.class), accountGeneration,
                    row.getObject("workspace_id", UUID.class), row.getObject("case_id", UUID.class), caseGeneration),
                    row.getObject("intake_id", UUID.class),row.getObject("temporary_handle", UUID.class),
                    row.getObject("staging_incarnation", UUID.class),row.getString("state"),row.getString("last_error_code"),
                    row.getLong("staged_charge_bytes"),row.getLong("row_version"),current,row.getBoolean("unique_handle"),
                    row.getObject("input_version_id", UUID.class),row.getBoolean("committed_pair"));
            });
        return new Inventory(((Number)capacity.get("staged_pairs")).longValue(),
            ((Number)capacity.get("staged_bytes")).longValue(),holds);
    }

    private static Outcome outcome(Hold hold) {
        if (!hold.current()) return new Outcome(hold.state(), hold.error());
        if ("VALIDATED".equals(hold.state())) {
            if (!hold.committedPair()) throw conflict();
            return new Outcome("ACCEPTED", null);
        }
        if (hold.input() != null) throw conflict();
        return switch (hold.state()) {
            case "RECEIVING", "VALIDATION_PENDING", "VALIDATING" -> new Outcome("LOST", "STAGING_LOST_ON_RESTART");
            case "REJECTED", "LOST", "EXPIRED" -> new Outcome(hold.state(), hold.error());
            default -> throw conflict();
        };
    }

    private void release(Hold hold) {
        var scope = hold.scope();
        var result = outcome(hold);
        if (jdbc.update("""
                UPDATE rr.intake SET state=?,last_error_code=?,slot_held=false,staged_charge_bytes=0,
                    updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
                WHERE workspace_id=? AND case_id=? AND intake_id=? AND temporary_handle=? AND staging_incarnation=?
                    AND receipt_account_generation=? AND receipt_case_generation=?
                    AND slot_held AND staged_charge_bytes=? AND row_version=?
                """, result.state(), result.error(), scope.workspaceId(), scope.resourceId(), hold.intake(), hold.handle(),
                hold.incarnation(), scope.accountGeneration(), scope.resourceGeneration(), hold.charge(), hold.version()) != 1) {
            throw conflict();
        }
    }

    private static IllegalStateException conflict() { return new IllegalStateException("RECOVERY_STAGING_CONFLICT"); }
}
