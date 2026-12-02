package dev.reconrail.investigations.run;

import dev.reconrail.lifecycle.IoGate;
import dev.reconrail.lifecycle.StartupRecovery;
import java.sql.Timestamp;import java.time.*;import java.util.UUID;import org.springframework.beans.factory.DisposableBean;import org.springframework.beans.factory.InitializingBean;import org.springframework.beans.factory.annotation.Qualifier;import org.springframework.context.annotation.Profile;import org.springframework.jdbc.core.JdbcTemplate;import org.springframework.stereotype.Component;import org.springframework.transaction.PlatformTransactionManager;import org.springframework.transaction.support.TransactionTemplate;

@Component @Profile("auth") public final class RunRuntime implements InitializingBean,DisposableBean {
    private final UUID id;private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final Clock clock;private final StartupRecovery recovery;private volatile boolean ready;
    private StartupRecovery.VerifiedExit verifiedExit;
    RunRuntime(@Qualifier("maintenanceJdbc")JdbcTemplate jdbc,@Qualifier("maintenanceTransactions")PlatformTransactionManager manager,Clock clock,StartupRecovery recovery,IoGate gate){this.id=gate.workIncarnation();this.jdbc=jdbc;this.clock=clock;this.recovery=recovery;this.tx=new TransactionTemplate(manager);this.tx.setTimeout(5);}
    public UUID id(){if(!ready)throw new IllegalStateException("RUNTIME_NOT_READY");return id;}
    public StartupRecovery.VerifiedExit verifiedExit() { id(); return verifiedExit; }
    @Override public void afterPropertiesSet(){
        recovery.requirePlan();
        UUID predecessor=tx.execute(status->{
            limits();
            jdbc.queryForObject("SELECT singleton FROM rr.service_admission WHERE singleton=1 FOR UPDATE",Integer.class);
            if(Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM rr.runtime_incarnation WHERE state IN ('STARTING','READY','DRAINING','LOCKED_RECOVERY'))
                """,Boolean.class)))throw new IllegalStateException("PREDECESSOR_EXIT_NOT_PROVEN");
            var predecessors=jdbc.queryForList("""
                SELECT runtime_id FROM rr.runtime_incarnation WHERE state='EXITED' ORDER BY created_at DESC,runtime_id DESC LIMIT 1
                """,UUID.class);
            UUID previous=predecessors.isEmpty()?null:predecessors.getFirst();
            Timestamp now=Timestamp.from(clock.instant());
            jdbc.update("""
                INSERT INTO rr.runtime_incarnation(runtime_id,state,predecessor_id,created_at,updated_at,row_version)
                VALUES(?,'STARTING',?,?,?,1)
                """,id,previous,now,now);
            return previous;
        });
        try {
            verifiedExit=recovery.beforeReady(id,predecessor);
            tx.executeWithoutResult(status->{
                limits();
                if(jdbc.update("""
                    UPDATE rr.runtime_incarnation SET state='READY',updated_at=?,row_version=row_version+1
                    WHERE runtime_id=? AND state='STARTING'
                    """,Timestamp.from(clock.instant()),id)!=1)throw new IllegalStateException("RUNTIME_START_CONFLICT");
            });
            ready=true;
        } catch(RuntimeException failure) {
            try {
                // This candidate has never admitted a worker or a private request.
                tx.executeWithoutResult(status->{
                    limits();
                    jdbc.update("""
                        UPDATE rr.runtime_incarnation SET state='START_FAILED',updated_at=?,row_version=row_version+1
                        WHERE runtime_id=? AND state='STARTING'
                        """,Timestamp.from(clock.instant()),id);
                });
            } catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}
            throw failure;
        }
    }
    @Override public void destroy(){if(!ready)return;try{tx.executeWithoutResult(s->{limits();jdbc.update("UPDATE rr.runtime_incarnation SET state='EXITED',updated_at=?,row_version=row_version+1 WHERE runtime_id=? AND state IN ('READY','DRAINING')",Timestamp.from(clock.instant()),id);});}finally{ready=false;}}
    private void limits(){jdbc.execute("SET LOCAL lock_timeout='250ms'");jdbc.execute("SET LOCAL statement_timeout='2s'");jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");}
}
