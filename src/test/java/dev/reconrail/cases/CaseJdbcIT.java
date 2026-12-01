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

    @BeforeEach void setup(){Assumptions.assumeTrue("1".equals(System.getenv("RR_CASE_TESTS")));var c=new HikariConfig();c.setJdbcUrl(System.getenv("RR_TEST_JDBC_URL"));c.setUsername(System.getenv("RR_TEST_JDBC_USER"));c.setPassword(System.getenv("RR_TEST_JDBC_PASSWORD"));c.setMaximumPoolSize(6);c.setMinimumIdle(0);c.setConnectionTimeout(1000);pool=new HikariDataSource(c);jdbc=new JdbcTemplate(pool);cases=new CaseService(jdbc,new DataSourceTransactionManager(pool),clock,new dev.reconrail.lifecycle.IoGate());account=UUID.randomUUID();workspace=UUID.randomUUID();otherAccount=UUID.randomUUID();otherWorkspace=UUID.randomUUID();insertAccount(account,workspace);insertAccount(otherAccount,otherWorkspace);principal=new AppPrincipal(account,workspace,1,clock.instant(),clock.instant(),clock.instant());other=new AppPrincipal(otherAccount,otherWorkspace,1,clock.instant(),clock.instant(),clock.instant());}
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

    @Test void usageSnapshotIsOwnedAndSeesOnlyCommittedReservations() {
        cases.create(principal,"usage_case_key_01",input("Usage"));
        var before = cases.usage(principal);
        long used = Long.parseLong(before.usedBytes());
        long quota = 524_288_000L;
        assertEquals("524288000", before.quotaBytes());
        assertEquals("0", before.reservedBytes());
        assertEquals(Long.toString(quota-used), before.availableBytes());
        assertEquals("AccountingCodecV1", before.accountingVersion());
        assertEquals("0", cases.usage(other).usedBytes());
        var foreignWorkspace = new AppPrincipal(account,otherWorkspace,1,clock.instant(),clock.instant(),clock.instant());
        assertEquals(404, assertThrows(CaseProblem.class, () -> cases.usage(foreignWorkspace)).status());

        var tx = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(pool));
        try (var reader = Executors.newVirtualThreadPerTaskExecutor()) {
            tx.executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());
                jdbc.update("UPDATE rr.workspace SET reserved_bytes=? WHERE workspace_id=?", quota-used, workspace);
                try {
                    var concurrent = reader.submit(() -> cases.usage(principal)).get(2,TimeUnit.SECONDS);
                    assertEquals(before.usedBytes(),concurrent.usedBytes());
                    assertEquals(before.reservedBytes(),concurrent.reservedBytes());
                    assertEquals(before.availableBytes(),concurrent.availableBytes());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                } catch (ExecutionException | TimeoutException failure) {
                    throw new AssertionError(failure);
                }
            });
        }
        var reserved = cases.usage(principal);
        assertEquals(before.usedBytes(), reserved.usedBytes());
        assertEquals(Long.toString(quota-used), reserved.reservedBytes());
        assertEquals("0", reserved.availableBytes());
        assertFalse(reserved.observedAt().isBefore(before.observedAt()));
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());
            jdbc.update("UPDATE rr.workspace SET used_bytes=used_bytes+17,reserved_bytes=0 WHERE workspace_id=?", workspace);
        });
        var released = cases.usage(principal);
        assertEquals(Long.toString(used+17), released.usedBytes());
        assertEquals("0", released.reservedBytes());
        assertEquals(Long.toString(quota-used-17), released.availableBytes());

        jdbc.update("UPDATE rr.account SET generation=generation+1 WHERE account_id=?",account);
        assertEquals(404, assertThrows(CaseProblem.class, () -> cases.usage(principal)).status());
    }

    @Test void archiveRejectsHeldIntakeAndQuotaFailureWithoutRetainingAnEffect() {
        var original = cases.create(principal,"busy_case_key_001",input("Busy")).view();
        UUID id = UUID.fromString(original.id()), intake = UUID.randomUUID();
        var tx = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(pool));
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());
            jdbc.update("""
                INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,temporary_handle,
                  received_bytes,slot_held,receipt_account_generation,receipt_case_generation,provider_sha256,application_sha256)
                VALUES(?,?,?,'RECEIVING',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+interval '1 hour',?,0,true,1,1,?,?)
                """,workspace,id,intake,UUID.randomUUID(),new byte[32],new byte[32]);
        });
        String key = "busy_archive_key_01";
        assertEquals("busy", assertThrows(CaseProblem.class, () -> archive(original,key)).code());
        assertEquals(original, cases.detail(principal,id));
        assertEquals(404, assertThrows(CaseProblem.class, () -> cases.command(principal,"PATCH_CASE",key)).status());
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());
            jdbc.update("UPDATE rr.intake SET slot_held=false,state='EXPIRED' WHERE workspace_id=? AND intake_id=?",workspace,intake);
            jdbc.update("UPDATE rr.workspace SET reserved_bytes=524288000-used_bytes WHERE workspace_id=?",workspace);
        });
        assertEquals("quota_exceeded", assertThrows(CaseProblem.class, () -> archive(original,key)).code());
        assertEquals(original,cases.detail(principal,id));
        assertEquals(404, assertThrows(CaseProblem.class, () -> cases.command(principal,"PATCH_CASE",key)).status());
        tx.executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());
            jdbc.update("UPDATE rr.workspace SET reserved_bytes=0 WHERE workspace_id=?",workspace);
        });
        var archived = archive(original,key);
        assertFalse(archived.replay());
        assertEquals("ARCHIVED",archived.view().state());
        assertTrue(archive(original,key).replay());
        Long used = scoped("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,workspace);
        assertEquals(used,scoped("SELECT sum(charged_bytes) FROM rr.quota_allocation WHERE workspace_id=?",Long.class,workspace));
        assertEquals(3,scoped("SELECT count(*) FROM rr.quota_allocation WHERE workspace_id=?",Integer.class,workspace));
    }

    @Test void twoWritersWithOneRevisionCommitAtMostOneCaseChange() throws Exception {
        var original = cases.create(principal,"race_case_key_001",input("Race")).view();
        var start = new CountDownLatch(1);
        try (var writers = Executors.newVirtualThreadPerTaskExecutor()) {
            var archive = writers.submit(() -> {
                start.await();
                try { archive(original,"race_archive_key_01"); return 200; }
                catch (CaseProblem failure) { return failure.status(); }
            });
            var edit = writers.submit(() -> {
                start.await();
                try {
                    cases.patch(principal,UUID.fromString(original.id()),"race_edit_key_0001",List.of(original.etag()),
                        "{\"title\":\"New title\"}".getBytes());
                    return 200;
                } catch (CaseProblem failure) { return failure.status(); }
            });
            start.countDown();
            assertEquals(Set.of(200,412), Set.of(archive.get(5,TimeUnit.SECONDS), edit.get(5,TimeUnit.SECONDS)));
        }
        assertEquals(original.revision()+1, cases.detail(principal,UUID.fromString(original.id())).revision());
    }

    private CaseService.Patched archive(CaseService.View original, String key) {
        return cases.patch(principal,UUID.fromString(original.id()),key,List.of(original.etag()),
            "{\"state\":\"ARCHIVED\"}".getBytes());
    }

    private <T>T scoped(String sql,Class<T> type,Object...args){return new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(pool)).execute(s->{jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());return jdbc.queryForObject(sql,type,args);});}
}
