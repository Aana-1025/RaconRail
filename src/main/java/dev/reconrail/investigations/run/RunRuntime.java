package dev.reconrail.investigations.run;

import java.sql.Timestamp;import java.time.*;import java.util.UUID;import org.springframework.beans.factory.DisposableBean;import org.springframework.beans.factory.InitializingBean;import org.springframework.beans.factory.annotation.Qualifier;import org.springframework.context.annotation.Profile;import org.springframework.jdbc.core.JdbcTemplate;import org.springframework.stereotype.Component;import org.springframework.transaction.PlatformTransactionManager;import org.springframework.transaction.support.TransactionTemplate;

@Component @Profile("auth") final class RunRuntime implements InitializingBean,DisposableBean {
    private final UUID id=UUID.randomUUID();private final JdbcTemplate jdbc;private final TransactionTemplate tx;private final Clock clock;private volatile boolean ready;
    RunRuntime(@Qualifier("maintenanceJdbc")JdbcTemplate jdbc,@Qualifier("maintenanceTransactions")PlatformTransactionManager manager,Clock clock){this.jdbc=jdbc;this.clock=clock;this.tx=new TransactionTemplate(manager);this.tx.setTimeout(5);}
    UUID id(){if(!ready)throw new IllegalStateException("RUNTIME_NOT_READY");return id;}
    @Override public void afterPropertiesSet(){tx.executeWithoutResult(s->{limits();if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM rr.runtime_incarnation WHERE state IN ('STARTING','READY','DRAINING','LOCKED_RECOVERY'))",Boolean.class)))throw new IllegalStateException("PREDECESSOR_EXIT_NOT_PROVEN");Instant now=clock.instant();jdbc.update("INSERT INTO rr.runtime_incarnation(runtime_id,state,created_at,updated_at,row_version) VALUES(?,'STARTING',?,?,1)",id,Timestamp.from(now),Timestamp.from(now));jdbc.update("UPDATE rr.runtime_incarnation SET state='READY',updated_at=?,row_version=row_version+1 WHERE runtime_id=? AND state='STARTING'",Timestamp.from(now),id);});ready=true;}
    @Override public void destroy(){if(!ready)return;try{tx.executeWithoutResult(s->{limits();jdbc.update("UPDATE rr.runtime_incarnation SET state='EXITED',updated_at=?,row_version=row_version+1 WHERE runtime_id=? AND state IN ('READY','DRAINING')",Timestamp.from(clock.instant()),id);});}finally{ready=false;}}
    private void limits(){jdbc.execute("SET LOCAL lock_timeout='250ms'");jdbc.execute("SET LOCAL statement_timeout='2s'");jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");}
}
