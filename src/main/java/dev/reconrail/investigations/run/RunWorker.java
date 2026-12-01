package dev.reconrail.investigations.run;

import dev.reconrail.lifecycle.AuthorityScope;
import dev.reconrail.lifecycle.IoGate;
import dev.reconrail.lifecycle.JdbcAuthorityProbe;
import java.io.IOException;
import java.sql.Timestamp;import java.time.*;import java.util.*;import org.springframework.beans.factory.annotation.Qualifier;import org.springframework.context.annotation.Profile;import org.springframework.jdbc.core.JdbcTemplate;import org.springframework.stereotype.Component;import org.springframework.transaction.PlatformTransactionManager;import org.springframework.transaction.support.TransactionTemplate;

@Component @Profile("auth") public final class RunWorker {
    public record Claim(RunWork work,int attemptNo,UUID attemptToken,UUID runtimeId,Instant deadlineAt,AuthorityScope authority){}
    private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final Clock clock;private final RunRuntime runtime;private final RunAttemptExecutor executor;private final PhysicalRunGate gate=new PhysicalRunGate();
    private final IoGate lifecycle;
    private final JdbcAuthorityProbe authority;
    RunWorker(@Qualifier("workerJdbc")JdbcTemplate jdbc,@Qualifier("workerTransactions")PlatformTransactionManager manager,Clock clock,RunRuntime runtime,RunAttemptExecutor executor,IoGate lifecycle){this.jdbc=jdbc;this.clock=clock;this.runtime=runtime;this.executor=executor;this.lifecycle=lifecycle;this.authority=new JdbcAuthorityProbe(jdbc,manager);this.tx=new TransactionTemplate(manager);this.tx.setTimeout(5);}
    public void execute(RunWork work) {
        final AuthorityScope scope;
        try {
            scope = authority.scheduledCase(work.workspaceId(), work.caseId(), work.accountGeneration(), work.caseGeneration());
        } catch (JdbcAuthorityProbe.NotCurrent stale) {
            return;
        } catch (IOException failure) {
            throw new IllegalStateException("RUN_AUTHORITY_UNAVAILABLE", failure);
        }
        try (var hold = lifecycle.holdWork(scope, authority);
             var lease = gate.tryEnter(work.caseId()).orElseThrow(RunBusy::new)) {
            Claim claim = lifecycle.transaction(scope, () -> tx.execute(status -> claim(work, scope)));
            if (claim == null) return;
            try {
                executor.execute(claim);
            } catch (RunAttemptExecutor.StaleAttempt | IoGate.AuthorityDeniedException stale) {
                throw stale;
            } catch (RuntimeException failure) {
                lifecycle.transaction(scope, () -> {
                    if (executor.cleanup(claim)) finish(claim, "FAILED", "ANALYSIS_EXECUTION_FAILED");
                    return null;
                });
                throw failure;
            }
        } catch (JdbcAuthorityProbe.NotCurrent stale) {
            return;
        } catch (IOException failure) {
            throw new IllegalStateException("RUN_AUTHORITY_UNAVAILABLE", failure);
        }
    }
    int activePhysical(){return gate.active();}
    private Claim claim(RunWork work,AuthorityScope authorityScope){limits();scope(work.workspaceId());Instant now=clock.instant();one("SELECT queued_runs,nonterminal_runs FROM rr.service_admission WHERE singleton=1 FOR UPDATE");if(jdbc.queryForList("SELECT a.account_id FROM rr.account a JOIN rr.workspace w ON w.account_id=a.account_id WHERE w.workspace_id=? AND a.generation=? AND a.state='ACTIVE' FOR UPDATE OF a",work.workspaceId(),work.accountGeneration()).size()!=1)return null;if(jdbc.queryForList("SELECT case_id FROM rr.case_record WHERE workspace_id=? AND case_id=? AND generation=? AND state='ACTIVE' FOR UPDATE",work.workspaceId(),work.caseId(),work.caseGeneration()).size()!=1)return null;
        var rows=jdbc.queryForList("SELECT operational_phase,deadline_at FROM rr.analysis_run WHERE workspace_id=? AND case_id=? AND run_id=? FOR UPDATE",work.workspaceId(),work.caseId(),work.runId());if(rows.size()!=1)return null;String phase=(String)rows.getFirst().get("operational_phase");Instant deadline=((Timestamp)rows.getFirst().get("deadline_at")).toInstant();if(now.isAfter(deadline)){expire(work,now);return null;}if(!Set.of("QUEUED","RETRY_WAIT").contains(phase))return null;
        int attempt=jdbc.queryForObject("SELECT count(*)+1 FROM rr.run_attempt WHERE workspace_id=? AND case_id=? AND run_id=?",Integer.class,work.workspaceId(),work.caseId(),work.runId());if(attempt>2){expire(work,now);return null;}jdbc.update("DELETE FROM rr.finding f USING rr.output_manifest m WHERE f.workspace_id=m.workspace_id AND f.case_id=m.case_id AND f.run_id=m.run_id AND f.attempt_no=m.attempt_no AND m.workspace_id=? AND m.case_id=? AND m.run_id=? AND m.sealed=false",work.workspaceId(),work.caseId(),work.runId());jdbc.update("DELETE FROM rr.output_manifest WHERE workspace_id=? AND case_id=? AND run_id=? AND sealed=false",work.workspaceId(),work.caseId(),work.runId());UUID token=UUID.randomUUID(),runtimeId=runtime.id();
        jdbc.update("INSERT INTO rr.run_attempt(workspace_id,case_id,run_id,attempt_no,attempt_token,runtime_id,state,started_at,output_bytes,created_at,updated_at,row_version) VALUES(?,?,?,?,?,?,'RUNNING',?,0,?,?,1)",work.workspaceId(),work.caseId(),work.runId(),attempt,token,runtimeId,Timestamp.from(now),Timestamp.from(now),Timestamp.from(now));
        jdbc.update("INSERT INTO rr.case_execution_slot(workspace_id,case_id,created_at,updated_at,row_version) VALUES(?,?,?, ?,1) ON CONFLICT(workspace_id,case_id) DO NOTHING",work.workspaceId(),work.caseId(),Timestamp.from(now),Timestamp.from(now));
        if(jdbc.update("UPDATE rr.case_execution_slot SET owner_run_id=?,owner_attempt_no=?,runtime_id=?,token=?,held_since=?,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND owner_run_id IS NULL",work.runId(),attempt,runtimeId,token,Timestamp.from(now),Timestamp.from(now),work.workspaceId(),work.caseId())!=1)throw new RunBusy();
        if(jdbc.update("UPDATE rr.analysis_run SET operational_phase='RUNNING',updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND run_id=? AND operational_phase=?",Timestamp.from(now),work.workspaceId(),work.caseId(),work.runId(),phase)!=1)throw new IllegalStateException("RUN_CLAIM_CHANGED");
        if("QUEUED".equals(phase)&&jdbc.update("UPDATE rr.service_admission SET queued_runs=queued_runs-1,updated_at=?,row_version=row_version+1 WHERE singleton=1 AND queued_runs>0",Timestamp.from(now))!=1)throw new IllegalStateException("ADMISSION_COUNTER_INVALID");return new Claim(work,attempt,token,runtimeId,deadline,authorityScope);
    }
    private void finish(Claim claim,String runState,String failure){tx.executeWithoutResult(s->{RunWork w=claim.work();limits();scope(w.workspaceId());Instant now=clock.instant();one("SELECT queued_runs,nonterminal_runs FROM rr.service_admission WHERE singleton=1 FOR UPDATE");one("SELECT nonterminal_runs,reserved_bytes FROM rr.workspace WHERE workspace_id=? FOR UPDATE",w.workspaceId());if(jdbc.queryForList("SELECT case_id FROM rr.case_record WHERE workspace_id=? AND case_id=? FOR UPDATE",w.workspaceId(),w.caseId()).size()!=1)return;var runs=jdbc.queryForList("SELECT operational_phase,result_reservation_id FROM rr.analysis_run WHERE workspace_id=? AND case_id=? AND run_id=? FOR UPDATE",w.workspaceId(),w.caseId(),w.runId());if(runs.size()!=1||!"RUNNING".equals(runs.getFirst().get("operational_phase")))return;
        if(jdbc.update("UPDATE rr.run_attempt SET state='FAILED',stopped_at=?,failure_code=?,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND run_id=? AND attempt_no=? AND attempt_token=? AND runtime_id=? AND state='RUNNING'",Timestamp.from(now),failure,Timestamp.from(now),w.workspaceId(),w.caseId(),w.runId(),claim.attemptNo(),claim.attemptToken(),claim.runtimeId())!=1)return;
        jdbc.update("UPDATE rr.case_execution_slot SET owner_run_id=NULL,owner_attempt_no=NULL,runtime_id=NULL,token=NULL,held_since=NULL,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND owner_run_id=? AND owner_attempt_no=? AND token=?",Timestamp.from(now),w.workspaceId(),w.caseId(),w.runId(),claim.attemptNo(),claim.attemptToken());terminal(w,(UUID)runs.getFirst().get("result_reservation_id"),runState,now,false);});}
    private void expire(RunWork w,Instant now){UUID allocation=jdbc.queryForObject("SELECT result_reservation_id FROM rr.analysis_run WHERE workspace_id=? AND case_id=? AND run_id=?",UUID.class,w.workspaceId(),w.caseId(),w.runId());terminal(w,allocation,"EXPIRED",now,true);}
    private void terminal(RunWork w,UUID allocation,String state,Instant now,boolean queued){if(jdbc.update("UPDATE rr.analysis_run SET operational_phase=?,terminal_at=?,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND run_id=? AND terminal_at IS NULL",state,Timestamp.from(now),Timestamp.from(now),w.workspaceId(),w.caseId(),w.runId())!=1)return;jdbc.update("UPDATE rr.quota_allocation SET state='RELEASING',reserved_bytes=0,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND allocation_id=? AND state='RESERVED'",Timestamp.from(now),w.workspaceId(),allocation);jdbc.update("UPDATE rr.workspace SET reserved_bytes=reserved_bytes-?,nonterminal_runs=nonterminal_runs-1,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND reserved_bytes>=? AND nonterminal_runs>0",RunService.RESULT_RESERVATION,Timestamp.from(now),w.workspaceId(),RunService.RESULT_RESERVATION);jdbc.update("UPDATE rr.service_admission SET queued_runs=queued_runs-?,nonterminal_runs=nonterminal_runs-1,updated_at=?,row_version=row_version+1 WHERE singleton=1 AND queued_runs>=? AND nonterminal_runs>0",queued?1:0,Timestamp.from(now),queued?1:0);}
    private Map<String,Object> one(String sql,Object...args){var rows=jdbc.queryForList(sql,args);if(rows.size()!=1)throw new IllegalStateException("RUN_AUTHORITY_MISSING");return rows.getFirst();}
    private void scope(UUID workspace){jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());}private void limits(){jdbc.execute("SET LOCAL lock_timeout='250ms'");jdbc.execute("SET LOCAL statement_timeout='2s'");jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");}
    static final class RunBusy extends RuntimeException{RunBusy(){super("RUN_BUSY",null,false,false);}}
}
