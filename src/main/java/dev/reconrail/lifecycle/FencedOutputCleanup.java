package dev.reconrail.lifecycle;

import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** One child-first output cleanup batch for a previously fenced operation. */
public final class FencedOutputCleanup {
    private static final int FINDING_BATCH = 64;
    private final JdbcTemplate maintenance;
    private final TransactionTemplate transaction;

    public FencedOutputCleanup(JdbcTemplate maintenance, PlatformTransactionManager manager) {
        this.maintenance = maintenance;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
    }

    /** A zero result means this run has no remaining output. Run and quota rows remain for later cleanup. */
    public int step(UUID operation, UUID account, UUID workspace, UUID caseId, UUID run) {
        Objects.requireNonNull(operation, "operation");
        return transaction.execute(status -> {
            maintenance.execute("SET LOCAL lock_timeout='250ms'");
            maintenance.execute("SET LOCAL statement_timeout='2s'");
            maintenance.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");
            requireRow("SELECT account_id FROM rr.account WHERE account_id=? FOR UPDATE", account);
            requireRow("""
                SELECT workspace_id FROM rr.workspace WHERE workspace_id=? AND account_id=? FOR UPDATE
                """, workspace, account);
            requireRow("""
                SELECT case_id FROM rr.case_record WHERE workspace_id=? AND case_id=? FOR UPDATE
                """, workspace, caseId);
            var authorized = maintenance.queryForObject("""
                SELECT rr.sealed_cleanup_allowed(?,?,?)
                """, Boolean.class, workspace, caseId, operation);
            if (!Boolean.TRUE.equals(authorized)) throw unavailable();
            requireRow("""
                SELECT run_id FROM rr.analysis_run WHERE workspace_id=? AND case_id=? AND run_id=?
                """, workspace, caseId, run);

            int removed = maintenance.update("""
                DELETE FROM rr.publication WHERE workspace_id=? AND case_id=? AND run_id=?
                """, workspace, caseId, run);
            if (removed != 0) return removed;
            removed = maintenance.update("""
                WITH batch AS (
                    SELECT attempt_no,finding_id FROM rr.finding
                    WHERE workspace_id=? AND case_id=? AND run_id=?
                    ORDER BY attempt_no,finding_id LIMIT ?
                )
                DELETE FROM rr.finding f USING batch b
                WHERE f.workspace_id=? AND f.case_id=? AND f.run_id=?
                    AND f.attempt_no=b.attempt_no AND f.finding_id=b.finding_id
                """, workspace, caseId, run, FINDING_BATCH, workspace, caseId, run);
            if (removed != 0) return removed;
            return maintenance.update("""
                DELETE FROM rr.output_manifest WHERE workspace_id=? AND case_id=? AND run_id=?
                """, workspace, caseId, run);
        });
    }

    private void requireRow(String query, Object... arguments) {
        if (maintenance.queryForList(query, UUID.class, arguments).size() != 1) throw unavailable();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("FENCED_OUTPUT_SCOPE_UNAVAILABLE");
    }
}
