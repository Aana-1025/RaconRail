package dev.reconrail.lifecycle;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;

/** Reconciles exact work ownership under the fenced case and admission row locks. */
final class FencedWork {
    record Staged(UUID intake, UUID handle, UUID incarnation, long charge, long version) { }
    private record Run(UUID id, String phase, UUID slotRun, Long attempt, UUID runtime, UUID token) { }

    private final JdbcTemplate jdbc;
    private final Supplier<UUID> runtime;
    private final Supplier<StartupRecovery.VerifiedExit> verifiedExit;
    private final IoGate gate;

    FencedWork(JdbcTemplate jdbc, Supplier<UUID> runtime, Supplier<StartupRecovery.VerifiedExit> verifiedExit, IoGate gate) {
        this.jdbc = jdbc;
        this.runtime = runtime;
        this.verifiedExit = verifiedExit;
        this.gate = gate;
    }

    boolean suppressRun(AuthorityScope scope) {
        var workspace = scope.workspaceId();
        var caseId = scope.resourceId();
        var runs = jdbc.query("""
            SELECT r.run_id,r.operational_phase,s.owner_run_id,s.owner_attempt_no,s.runtime_id,s.token
            FROM rr.analysis_run r
            LEFT JOIN rr.case_execution_slot s USING(workspace_id,case_id)
            WHERE r.workspace_id=? AND r.case_id=? AND r.terminal_at IS NULL
            FOR UPDATE OF r
            """, (rs, idx) -> new Run(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                rs.getObject(4, Long.class), rs.getObject(5, UUID.class), rs.getObject(6, UUID.class)),
            workspace, caseId);
        if (runs.isEmpty()) return false;
        var run = runs.getFirst();
        if ("RUNNING".equals(run.phase())) {
            if (!run.id().equals(run.slotRun()) || !ownsRun(run.runtime())) return false;
            require(jdbc.update("""
                UPDATE rr.run_attempt SET state='FAILED',failure_code='LIFECYCLE_SUPPRESSED',
                    stopped_at=greatest(started_at,CURRENT_TIMESTAMP),updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
                WHERE workspace_id=? AND case_id=? AND run_id=? AND attempt_no=? AND runtime_id=?
                    AND attempt_token=? AND state='RUNNING' AND stopped_at IS NULL
                """, workspace, caseId, run.id(), run.attempt(), run.runtime(), run.token()) == 1);
            require(jdbc.update("""
                UPDATE rr.case_execution_slot SET owner_run_id=NULL,owner_attempt_no=NULL,runtime_id=NULL,token=NULL,held_since=NULL,
                    updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
                WHERE workspace_id=? AND case_id=? AND owner_run_id=? AND owner_attempt_no=? AND runtime_id=? AND token=?
                """, workspace, caseId, run.id(), run.attempt(), run.runtime(), run.token()) == 1);
        } else if (run.slotRun() != null) {
            return false;
        }
        require(jdbc.update("""
            UPDATE rr.analysis_run SET operational_phase='SUPPRESSED',terminal_at=CURRENT_TIMESTAMP,
                updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE workspace_id=? AND case_id=? AND run_id=? AND operational_phase=? AND terminal_at IS NULL
            """, workspace, caseId, run.id(), run.phase()) == 1);
        require(jdbc.update("""
            UPDATE rr.workspace SET nonterminal_runs=nonterminal_runs-1,updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE workspace_id=? AND account_id=? AND nonterminal_runs>0
            """, workspace, scope.accountId()) == 1);
        int queued = "QUEUED".equals(run.phase()) ? 1 : 0;
        require(jdbc.update("""
            UPDATE rr.service_admission SET nonterminal_runs=nonterminal_runs-1,queued_runs=queued_runs-?,
                updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE singleton=1 AND nonterminal_runs>0 AND queued_runs>=?
            """, queued, queued) == 1);
        // The reservation remains charged to the case until its counted payload is removed.
        return true;
    }

    private boolean ownsRun(UUID owner) {
        if (Objects.equals(runtime.get(), owner)) return true;
        var proof = verifiedExit.get();
        return proof != null && proof.matches(owner);
    }

    Staged staged(AuthorityScope scope, StartupRecovery.VerifiedExit proof) {
        UUID current = gate.workIncarnation();
        UUID predecessor = proof == null ? current : proof.predecessor();
        var candidates = jdbc.query("""
            SELECT i.intake_id,i.temporary_handle,i.staging_incarnation,i.staged_charge_bytes,i.row_version
            FROM rr.intake i
            WHERE i.workspace_id=? AND i.case_id=? AND i.receipt_account_generation=? AND i.receipt_case_generation=?
                AND i.slot_held AND i.staging_incarnation IN (?,?)
                AND NOT EXISTS (
                    SELECT 1 FROM rr.intake other WHERE other.temporary_handle=i.temporary_handle
                      AND (other.workspace_id,other.case_id,other.intake_id)<>(i.workspace_id,i.case_id,i.intake_id)
                )
            ORDER BY (i.staging_incarnation=?) DESC,i.intake_id LIMIT 1 FOR UPDATE OF i
            """, (rs, idx) -> new Staged(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getLong(4), rs.getLong(5)),
            scope.workspaceId(), scope.resourceId(), scope.accountGeneration(), scope.resourceGeneration(), current, predecessor, current);
        return candidates.isEmpty() ? null : candidates.getFirst();
    }

    boolean releaseStaged(AuthorityScope scope, Staged staged) {
        int changed = jdbc.update("""
            UPDATE rr.intake SET state='LOST',last_error_code='LIFECYCLE_SUPPRESSED',slot_held=false,staged_charge_bytes=0,
                updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE workspace_id=? AND case_id=? AND intake_id=? AND temporary_handle=?
                AND receipt_account_generation=? AND receipt_case_generation=? AND staging_incarnation=?
                AND slot_held AND staged_charge_bytes=? AND row_version=?
            """, scope.workspaceId(), scope.resourceId(), staged.intake(), staged.handle(), scope.accountGeneration(),
            scope.resourceGeneration(), staged.incarnation(), staged.charge(), staged.version());
        if (changed == 0) return false;
        require(jdbc.update("""
            UPDATE rr.service_admission SET staged_pairs=staged_pairs-1,staged_bytes=staged_bytes-?,
                updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE singleton=1 AND staged_pairs>0 AND staged_bytes>=?
            """, staged.charge(), staged.charge()) == 1);
        return true;
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalStateException("FENCED_WORK_RECONCILIATION_CONFLICT");
    }
}
