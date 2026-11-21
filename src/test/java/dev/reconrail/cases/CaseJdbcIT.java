package dev.reconrail.cases;

import static org.junit.jupiter.api.Assertions.*;
import dev.reconrail.access.AppPrincipal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.sql.DataSource;
import com.zaxxer.hikari.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class CaseJdbcIT {
    HikariDataSource pool;JdbcTemplate jdbc;CaseService cases;Clock clock=Clock.fixed(Instant.parse("2026-11-21T05:00:00.123456Z"),ZoneOffset.UTC);
    UUID account,workspace,otherAccount,otherWorkspace;AppPrincipal principal,other;

    @BeforeEach void setup(){Assumptions.assumeTrue("1".equals(System.getenv("RR_CASE_TESTS")));var c=new HikariConfig();c.setJdbcUrl(System.getenv("RR_TEST_JDBC_URL"));c.setUsername(System.getenv("RR_TEST_JDBC_USER"));c.setPassword(System.getenv("RR_TEST_JDBC_PASSWORD"));c.setMaximumPoolSize(6);c.setMinimumIdle(0);c.setConnectionTimeout(1000);pool=new HikariDataSource(c);jdbc=new JdbcTemplate(pool);cases=new CaseService(jdbc,new DataSourceTransactionManager(pool),clock);account=UUID.randomUUID();workspace=UUID.randomUUID();otherAccount=UUID.randomUUID();otherWorkspace=UUID.randomUUID();insertAccount(account,workspace);insertAccount(otherAccount,otherWorkspace);principal=new AppPrincipal(account,workspace,1,clock.instant(),clock.instant(),clock.instant());other=new AppPrincipal(otherAccount,otherWorkspace,1,clock.instant(),clock.instant(),clock.instant());}
    @AfterEach void close(){if(pool!=null)pool.close();}
    private void insertAccount(UUID a,UUID w){jdbc.update("INSERT INTO rr.account(account_id,state,generation) VALUES(?,'ACTIVE',1)",a);new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(pool)).execute(s->{jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,w.toString());jdbc.update("INSERT INTO rr.workspace(workspace_id,account_id) VALUES(?,?)",w,a);return null;});}
    private CaseJson.Create input(String title){return CaseJson.create(("{\"title\":\""+title+"\",\"purposeContext\":{\"purpose\":\"saved evidence\"},\"providerNamespace\":{\"provider\":\"stripe\",\"accountId\":\"acct_demo\",\"sandboxId\":\"sandbox_demo\",\"livemode\":false},\"appNamespace\":{\"systemId\":\"orders\",\"environmentId\":\"sandbox\"}}").getBytes());}

    @Test void createReplayListDetailQuotaAndIsolation(){
        var first=cases.create(principal,"case_command_0001",input("First"));assertFalse(first.replay());
        var replay=cases.create(principal,"case_command_0001",input("First"));assertTrue(replay.replay());assertEquals(first.view().id(),replay.view().id());
        assertEquals(first.view(),cases.detail(principal,UUID.fromString(first.view().id())));assertEquals(1,cases.list(principal,"ACTIVE",50,null).items().size());
        assertThrows(CaseProblem.class,()->cases.detail(other,UUID.fromString(first.view().id())));assertTrue(cases.list(other,"ACTIVE",50,null).items().isEmpty());
        assertEquals("COMMITTED",cases.command(principal,"CREATE_CASE","case_command_0001").state());
        assertEquals(2,scoped("SELECT count(*) FROM rr.quota_allocation WHERE workspace_id=?",Integer.class,workspace));
        Long used=scoped("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,workspace);Long charged=scoped("SELECT sum(charged_bytes) FROM rr.quota_allocation WHERE workspace_id=?",Long.class,workspace);assertEquals(charged,used);
        assertEquals(1,scoped("SELECT count(*) FROM rr.case_record WHERE workspace_id=?",Integer.class,workspace));
    }

    @Test void changedIntentCursorTamperNamespaceMutationAndClosedAccountFailSafely(){
        cases.create(principal,"case_command_0002",input("One"));assertEquals("idempotency_conflict",assertThrows(CaseProblem.class,()->cases.create(principal,"case_command_0002",input("Changed"))).code());
        for(int i=0;i<3;i++)cases.create(principal,"case_page_key_00"+i,input("P"+i));var page=cases.list(principal,"ACTIVE",2,null);assertEquals(2,page.items().size());assertNotNull(page.nextCursor());assertFalse(cases.list(principal,"ACTIVE",2,page.nextCursor()).items().isEmpty());
        assertThrows(CaseProblem.class,()->cases.list(principal,"ACTIVE",3,page.nextCursor()));
        assertThrows(Exception.class,()->jdbc.update("UPDATE rr.case_record SET provider_namespace='{}'::jsonb WHERE workspace_id=?",workspace));
        jdbc.update("UPDATE rr.account SET state='CLOSED',closed_at=?,generation=generation+1 WHERE account_id=?",java.sql.Timestamp.from(clock.instant()),account);
        assertThrows(CaseProblem.class,()->cases.list(principal,"ACTIVE",50,null));assertThrows(CaseProblem.class,()->cases.detail(principal,UUID.fromString(page.items().getFirst().id())));
    }

    @Test void concurrentSameCommandCreatesOneEffectAndOneCase()throws Exception{
        var start=new CountDownLatch(1);try(var executor=Executors.newThreadPerTaskExecutor(Thread.ofVirtual().factory())){List<Future<CaseService.Created>> futures=new ArrayList<>();for(int i=0;i<2;i++)futures.add(executor.submit(()->{start.await();return cases.create(principal,"concurrent_key_01",input("Concurrent"));}));start.countDown();Set<String> ids=new HashSet<>();for(var future:futures)ids.add(future.get(10,TimeUnit.SECONDS).view().id());assertEquals(1,ids.size());}
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM rr.command_effect WHERE account_id=? AND action='CREATE_CASE' AND client_key='concurrent_key_01'",Integer.class,account));assertEquals(1,scoped("SELECT count(*) FROM rr.case_record WHERE workspace_id=?",Integer.class,workspace));
    }

    private <T>T scoped(String sql,Class<T> type,Object...args){return new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(pool)).execute(s->{jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());return jdbc.queryForObject(sql,type,args);});}
}
