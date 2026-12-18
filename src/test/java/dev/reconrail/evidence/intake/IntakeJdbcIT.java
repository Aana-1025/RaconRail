package dev.reconrail.evidence.intake;

import static org.junit.jupiter.api.Assertions.*;
import com.github.kagkarlsson.scheduler.*;
import com.github.kagkarlsson.scheduler.task.Task;
import com.github.kagkarlsson.scheduler.task.helper.Tasks;
import com.zaxxer.hikari.*;
import dev.reconrail.access.AppPrincipal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

class IntakeJdbcIT {
    @TempDir Path stagingRoot;HikariDataSource control,worker,maintenance;JdbcTemplate jdbc;DataSourceTransactionManager controlTx,workerTx;StagingStore staging;Task<IntakeWork> task;Scheduler scheduler;IntakeService intakes;ValidationWorker validation;AppPrincipal principal;UUID account,workspace,caseId;java.time.Clock clock=java.time.Clock.systemUTC();
    private dev.reconrail.lifecycle.IoGate gate;
    @BeforeEach void setup(){Assumptions.assumeTrue("1".equals(System.getenv("RR_INTAKE_TESTS")));control=pool("RR_TEST_JDBC_USER","RR_TEST_JDBC_PASSWORD",6);worker=pool("RR_TEST_WORKER_USER","RR_TEST_WORKER_PASSWORD",4);maintenance=pool("RR_TEST_MAINTENANCE_USER","RR_TEST_MAINTENANCE_PASSWORD",2);jdbc=new JdbcTemplate(control);controlTx=new DataSourceTransactionManager(control);workerTx=new DataSourceTransactionManager(worker);gate=new dev.reconrail.lifecycle.IoGate();var authority=new dev.reconrail.lifecycle.JdbcAuthorityProbe(jdbc,controlTx);staging=new StagingStore(stagingRoot,0,gate,authority);validation=new ValidationWorker(new JdbcTemplate(worker),workerTx,clock,staging,gate);task=Tasks.oneTime("rr-validate-intake-v1",IntakeWork.class).onFailureRetryLater().onDeadExecutionRevive().execute((instance,context)->validation.execute(instance.getData()));var serializer=new ValidationTaskSerializer();scheduler=Scheduler.create(maintenance,task).threads(1).pollingInterval(Duration.ofMillis(100)).heartbeatInterval(Duration.ofSeconds(2)).tableName("rr_internal.scheduled_tasks").serializer(serializer).shutdownMaxWait(Duration.ofSeconds(5)).build();SchedulerClient client=SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(control),task).tableName("rr_internal.scheduled_tasks").serializer(serializer).build();intakes=new IntakeService(jdbc,controlTx,clock,staging,new IntakeSchedulerProducer(client,task),gate,authority);account=UUID.randomUUID();workspace=UUID.randomUUID();fixture();principal=new AppPrincipal(account,workspace,1,clock.instant(),clock.instant(),clock.instant());caseId=UUID.randomUUID();new org.springframework.transaction.support.TransactionTemplate(controlTx).executeWithoutResult(s->{scope();jdbc.update("INSERT INTO rr.case_record(workspace_id,case_id,state,generation,title,purpose_context,provider_namespace,app_namespace) VALUES(?,?,'ACTIVE',1,'Intake test','{}'::jsonb,?::jsonb,?::jsonb)",workspace,caseId,providerNamespace(),applicationNamespace());});}
    @AfterEach void close() {
        if (scheduler != null) scheduler.stop();
        if (maintenance != null) new JdbcTemplate(maintenance).update("DELETE FROM rr_internal.scheduled_tasks");
        if (jdbc != null && workspace != null) new org.springframework.transaction.support.TransactionTemplate(controlTx)
            .executeWithoutResult(status -> {
                scope();
                jdbc.queryForObject("SELECT singleton FROM rr.service_admission WHERE singleton=1 FOR UPDATE", Integer.class);
                var held = jdbc.queryForList("SELECT staged_charge_bytes FROM rr.intake WHERE workspace_id=? AND slot_held",Long.class,workspace);
                if (held.isEmpty()) return;
                jdbc.update("UPDATE rr.intake SET state='LOST',slot_held=false,staged_charge_bytes=0 WHERE workspace_id=? AND slot_held",workspace);
                jdbc.update("UPDATE rr.service_admission SET staged_pairs=staged_pairs-?,staged_bytes=staged_bytes-? WHERE singleton=1",
                    held.size(),held.stream().mapToLong(Long::longValue).sum());
            });
        for (var pool : List.of(control,worker,maintenance)) if (pool != null) pool.close();
    }

    @Test void durableTaskValidatesAcceptsNormalizesAndCleansStaging()throws Exception{
        byte[] provider=provider(),application=application();scheduler.start();var receipt=submit("rr09_valid_command_0001",provider,application);assertEquals("VALIDATION_PENDING",receipt.view().state());IntakeService.View accepted=await(receipt.view().id());assertEquals("ACCEPTED",accepted.state());assertNotNull(accepted.inputVersionId());assertEquals(new IntakeService.Counts(1,1,1),accepted.counts());awaitCleanup();
        assertEquals(2,scoped("SELECT count(*) FROM rr.artifact WHERE workspace_id=?",Integer.class,workspace));assertEquals(1,scoped("SELECT count(*) FROM rr.provider_payment WHERE workspace_id=?",Integer.class,workspace));assertEquals(1,scoped("SELECT count(*) FROM rr.provider_charge WHERE workspace_id=?",Integer.class,workspace));assertEquals(1,scoped("SELECT count(*) FROM rr.application_order WHERE workspace_id=?",Integer.class,workspace));assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM rr_internal.scheduled_tasks",Integer.class));assertEquals(0,jdbc.queryForObject("SELECT staged_pairs FROM rr.service_admission WHERE singleton=1",Long.class));
        var replay=submit("rr09_valid_command_0001",provider,application);assertTrue(replay.replay());assertEquals(accepted.id(),replay.view().id());
    }
    @Test void laterBatchFailureRollsBackWholePairAndAllowsExactRetry() {
        int orderCount = ValidationWorker.INSERT_BATCH_SIZE + 1;
        String records = java.util.stream.IntStream.range(0, orderCount)
            .mapToObj(index -> "{\"kind\":\"order\",\"id\":\"order_" + index + "\",\"observation\":{}}")
            .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        byte[] app = root("application", "rr-app-export-v1", records).getBytes(StandardCharsets.UTF_8);
        UUID intake = UUID.fromString(submit("rr18_batch_rollback_01", provider(), app).view().id());
        var work = new IntakeWork(1, workspace, caseId, intake, 1, 1);
        var faultingJdbc = new JdbcTemplate(worker) {
            private int orderBatches;
            @Override public int update(String sql, Object... params) {
                int affected = super.update(sql, params);
                if (sql.startsWith("INSERT INTO rr.application_order") && ++orderBatches == 2) {
                    throw new IllegalStateException("fixture failure after second batch insert");
                }
                return affected;
            }
        };
        var faultingWorker = new ValidationWorker(faultingJdbc, workerTx, clock, staging, gate);
        assertEquals("fixture failure after second batch insert",
            assertThrows(IllegalStateException.class, () -> faultingWorker.execute(work)).getMessage());
        assertEquals("VALIDATING", intakes.detail(principal, caseId, intake).state());
        for (String table : List.of("input_version", "artifact", "provider_payment", "provider_charge",
                                    "application_order", "quota_allocation")) {
            assertEquals(0, scoped("SELECT count(*) FROM rr." + table + " WHERE workspace_id=?", Integer.class, workspace));
        }
        assertEquals(0L, scoped("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?", Long.class, workspace));
        assertEquals(1L, jdbc.queryForObject("SELECT staged_pairs FROM rr.service_admission WHERE singleton=1", Long.class));

        validation.execute(work);
        var accepted = intakes.detail(principal, caseId, intake);
        assertEquals("ACCEPTED", accepted.state());
        assertEquals(new IntakeService.Counts(1, 1, orderCount), accepted.counts());
        assertEquals(orderCount, scoped("SELECT count(DISTINCT source_ordinal) FROM rr.application_order WHERE workspace_id=?", Integer.class, workspace));
        assertEquals(scoped("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?", Long.class, workspace),
            scoped("SELECT charged_bytes FROM rr.quota_allocation WHERE workspace_id=?", Long.class, workspace));
        assertEquals(0L, jdbc.queryForObject("SELECT staged_pairs FROM rr.service_admission WHERE singleton=1", Long.class));
    }

    @Test void invalidWholePairRejectsWithoutAcceptedBytesAndPreservesCapacity()throws Exception{
        byte[] provider=provider(),invalid=application().clone();invalid[invalid.length-2]='x';scheduler.start();var receipt=submit("rr09_invalid_cmd_0001",provider,invalid);var rejected=await(receipt.view().id());assertEquals("REJECTED",rejected.state());assertNull(rejected.inputVersionId());awaitCleanup();assertEquals(0,scoped("SELECT count(*) FROM rr.artifact WHERE workspace_id=?",Integer.class,workspace));
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void acceptanceTimeoutReplaysOnceAfterRollback(boolean persistent) throws Exception {
        UUID intake = UUID.fromString(submit("rr18_accept_timeout_01",provider(),application()).view().id());
        var work = new IntakeWork(1,workspace,caseId,intake,1,1);
        var faultingJdbc = new JdbcTemplate(worker) {
            private int orderWrites;
            @Override public int update(String sql,Object... args) {
                int updated = super.update(sql,args);
                if (sql.startsWith("INSERT INTO rr.application_order") && (++orderWrites==1 || persistent)) {
                    queryForObject("SELECT count(*) FROM pg_sleep(3)",Long.class);
                    fail("The acceptance statement timeout did not fire");
                }
                return updated;
            }
        };
        var retryingWorker = new ValidationWorker(faultingJdbc,workerTx,clock,staging,gate);
        if (persistent) {
            assertThrows(QueryTimeoutException.class, () -> retryingWorker.execute(work));
            assertEquals("VALIDATING",intakes.detail(principal,caseId,intake).state());
            assertEquals(0,scoped("SELECT count(*) FROM rr.input_version WHERE workspace_id=?",Integer.class,workspace));
            assertEquals(0L,scoped("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,workspace));
            assertEquals(1L,jdbc.queryForObject("SELECT staged_pairs FROM rr.service_admission WHERE singleton=1",Long.class));
        } else {
            retryingWorker.execute(work);
            var accepted = intakes.detail(principal,caseId,intake);
            assertEquals("ACCEPTED",accepted.state());
            assertEquals(new IntakeService.Counts(1,1,1),accepted.counts());
            assertEquals(1,scoped("SELECT count(*) FROM rr.input_version WHERE workspace_id=?",Integer.class,workspace));
            assertEquals(2,scoped("SELECT count(*) FROM rr.artifact WHERE workspace_id=?",Integer.class,workspace));
            assertEquals(scoped("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,workspace),
                scoped("SELECT charged_bytes FROM rr.quota_allocation WHERE workspace_id=?",Long.class,workspace));
            awaitCleanup();
        }
        assertEquals(2,faultingJdbc.orderWrites);
    }
    @Test void twoHeldPairsRejectAThirdBeforeReadingItsBody(){
        byte[] p=provider(),a=application();submit("rr09_capacity_cmd_01",p,a);submit("rr09_capacity_cmd_02",p,a);var untouched=new InputStream(){@Override public int read(){fail("capacity rejection must precede body read");return -1;}};String digest=dev.reconrail.evidence.codec.EvidencePair.hash(p);assertEquals("intake_capacity_reached",assertThrows(IntakeProblem.class,()->intakes.receive(principal,caseId,"rr09_capacity_cmd_03",digest,dev.reconrail.evidence.codec.EvidencePair.hash(a),"multipart/form-data; boundary=x",null,null,untouched)).code());assertEquals(2,jdbc.queryForObject("SELECT staged_pairs FROM rr.service_admission WHERE singleton=1",Long.class));}

    @Test void receiptAndAdmissionUseOnlyTheLocksTheyNeed() {
        var tx = new TransactionTemplate(controlTx);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var receipt = tx.execute(status -> {
                jdbc.queryForObject("SELECT account_id FROM rr.account WHERE account_id=? FOR KEY SHARE", UUID.class, account);
                var submit = executor.submit(() -> submit("rr18_key_share_upload_01", provider(), application()));
                return assertDoesNotThrow(() -> submit.get(5, TimeUnit.SECONDS)).view();
            });
            tx.executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT account_id FROM rr.account WHERE account_id=? FOR UPDATE", UUID.class, account);
                var read = executor.submit(() -> intakes.detail(principal, caseId, UUID.fromString(receipt.id())));
                assertEquals("VALIDATION_PENDING", assertDoesNotThrow(() -> read.get(5, TimeUnit.SECONDS)).state());
            });
        }
    }

    @Test void acceptedInputReviewDoesNotWaitOnTheValidationAccountLock() throws Exception {
        scheduler.start();
        var intake = await(submit("rr18_review_lock_0001", provider(), application()).view().id());
        UUID input = UUID.fromString(intake.inputVersionId());
        var review = new InputReviewService(jdbc, controlTx, clock);
        try (var executor = Executors.newSingleThreadExecutor()) {
            new TransactionTemplate(controlTx).executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT account_id FROM rr.account WHERE account_id=? FOR UPDATE", UUID.class, account);
                var read = executor.submit(() -> {
                    assertEquals(intake.counts().orders(), Long.parseLong(review.detail(principal, caseId, input).counts().orders()));
                    assertEquals(intake.inputVersionId(), review.list(principal, caseId, 1, null).items().getFirst().id());
                    assertEquals(3, review.records(principal, caseId, input, 3, null).items().size());
                });
                assertDoesNotThrow(() -> read.get(5, TimeUnit.SECONDS));
            });
        }
        jdbc.update("UPDATE rr.account SET generation=2 WHERE account_id=?", account);
        assertEquals("not_found", assertThrows(IntakeProblem.class, () -> review.detail(principal, caseId, input)).code());
    }

    @Test void immutableReviewPagesPreserveExactPresenceMoneyAndSourcePositions()throws Exception{
        scheduler.start();var accepted=await(submit("rr10_exact_review_0001",providerExact(),applicationAmbiguous()).view().id());var review=new InputReviewService(jdbc,controlTx,clock);
        var inputs=review.list(principal,caseId,1,null);assertEquals(1,inputs.items().size());assertNull(inputs.nextCursor());var input=inputs.items().getFirst();assertEquals(accepted.inputVersionId(),input.id());assertEquals("stripe-card-order-normalizer-v1",input.versions().normalizerVersion());assertEquals(new InputReviewService.Counts("1","0","2"),input.counts());assertEquals(64,input.digests().provider().length());assertEquals(64,input.digests().application().length());assertEquals(input,review.detail(principal,caseId,UUID.fromString(input.id())));
        var first=review.records(principal,caseId,UUID.fromString(input.id()),1,null);assertEquals(1,first.items().size());assertNotNull(first.nextCursor());var payment=first.items().getFirst();assertEquals("99999999999999999999999999999999999999",payment.record().get("amount"));assertTrue(payment.record().containsKey("captureMethod"));assertNull(payment.record().get("captureMethod"));assertFalse(payment.record().containsKey("status"));assertEquals(0L,payment.source().get("recordIndex"));assertEquals("/records/0",payment.source().get("fieldPointer"));
        var second=review.records(principal,caseId,UUID.fromString(input.id()),1,first.nextCursor());assertEquals("order_alpha",second.items().getFirst().record().get("id"));assertNotNull(second.nextCursor());var third=review.records(principal,caseId,UUID.fromString(input.id()),1,second.nextCursor());assertEquals("order_beta",third.items().getFirst().record().get("id"));assertNull(third.nextCursor());assertEquals("invalid_cursor",assertThrows(IntakeProblem.class,()->review.records(principal,caseId,UUID.fromString(input.id()),2,first.nextCursor())).code());
    }
    @Test void concurrentDuplicateWorkerExecutionCannotDoubleCharge()throws Exception{
        var pending=submit("rr10_concurrent_worker_01",provider(),application()).view();var work=new IntakeWork(1,workspace,caseId,UUID.fromString(pending.id()),1,1);var ready=new java.util.concurrent.CountDownLatch(2);var start=new java.util.concurrent.CountDownLatch(1);List<Throwable> failures=Collections.synchronizedList(new ArrayList<>());
        try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)){for(int i=0;i<2;i++)executor.submit(()->{ready.countDown();try{start.await();validation.execute(work);}catch(Throwable failure){failures.add(failure);}});assertTrue(ready.await(2,java.util.concurrent.TimeUnit.SECONDS));start.countDown();executor.shutdown();assertTrue(executor.awaitTermination(10,java.util.concurrent.TimeUnit.SECONDS));}
        assertTrue(failures.size()<=1);if(!failures.isEmpty())assertEquals("INTAKE_AUTHORITY_CHANGED",failures.getFirst().getMessage());var accepted=intakes.detail(principal,caseId,UUID.fromString(pending.id()));assertEquals("ACCEPTED",accepted.state());assertEquals(1,scoped("SELECT count(*) FROM rr.input_version WHERE workspace_id=? AND case_id=?",Integer.class,workspace,caseId));assertEquals(1,scoped("SELECT count(*) FROM rr.quota_allocation WHERE workspace_id=? AND resource_kind='INPUT_VERSION'",Integer.class,workspace));assertEquals(scoped("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,workspace),scoped("SELECT sum(charged_bytes) FROM rr.quota_allocation WHERE workspace_id=? AND resource_kind='INPUT_VERSION'",Long.class,workspace));
    }

    @Test void successorWorkerKeepsTheOriginalStagingChargePending() throws Exception {
        UUID intake = UUID.fromString(submit("prior_staging_worker_01", provider(), application()).view().id());
        long charge = jdbc.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1", Long.class);
        Path wrongRoot = Files.createDirectory(stagingRoot.resolve("successor"));
        UUID handle = scoped("SELECT temporary_handle FROM rr.intake WHERE intake_id=?", UUID.class, intake);
        var successor = new dev.reconrail.lifecycle.IoGate();
        var authority = new dev.reconrail.lifecycle.JdbcAuthorityProbe(jdbc, controlTx);
        var storage = new StagingStore(wrongRoot, 0, successor, authority);
        var restarted = new ValidationWorker(new JdbcTemplate(worker), workerTx, clock, storage, successor);
        assertEquals("STAGING_CONTINUITY_REQUIRED", assertThrows(IllegalStateException.class,
            () -> restarted.execute(new IntakeWork(1, workspace, caseId, intake, 1, 1))).getMessage());
        assertTrue(Files.exists(stagingRoot.resolve(handle.toString()).resolve("provider.json")));
        assertEquals("VALIDATION_PENDING", intakes.detail(principal, caseId, intake).state());
        assertEquals(charge, jdbc.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1", Long.class));
        assertEquals(1L, jdbc.queryForObject("SELECT staged_pairs FROM rr.service_admission WHERE singleton=1", Long.class));
    }

    private IntakeService.Receipt submit(String key,byte[] provider,byte[] application){String boundary="rr-it-"+UUID.randomUUID();byte[] body=multipart(boundary,provider,application);return intakes.receive(principal,caseId,key,dev.reconrail.evidence.codec.EvidencePair.hash(provider),dev.reconrail.evidence.codec.EvidencePair.hash(application),"multipart/form-data; boundary="+boundary,null,(long)body.length,new ByteArrayInputStream(body));}
    private IntakeService.View await(String id)throws Exception{IntakeService.View last=null;for(int i=0;i<100;i++){last=intakes.detail(principal,caseId,UUID.fromString(id));if(Set.of("ACCEPTED","REJECTED","LOST","EXPIRED").contains(last.state()))return last;Thread.sleep(100);}fail("intake did not become terminal: state="+last.state()+", tasks="+new JdbcTemplate(maintenance).queryForList("SELECT task_name,task_instance,execution_time,picked,picked_by,last_failure,consecutive_failures FROM rr_internal.scheduled_tasks"));return null;}
    private void awaitCleanup()throws Exception{for(int i=0;i<50;i++){long slots=jdbc.queryForObject("SELECT staged_pairs FROM rr.service_admission WHERE singleton=1",Long.class);long files=Files.list(stagingRoot).count();if(slots==0&&files==0)return;Thread.sleep(20);}fail("terminal intake did not release its staged slot and files");}
    private void fixture(){jdbc.update("INSERT INTO rr.account(account_id,state,generation) VALUES(?,'ACTIVE',1)",account);new org.springframework.transaction.support.TransactionTemplate(controlTx).executeWithoutResult(s->{scope();jdbc.update("INSERT INTO rr.workspace(workspace_id,account_id) VALUES(?,?)",workspace,account);});jdbc.update("INSERT INTO rr.service_admission(singleton,queued_runs,nonterminal_runs,staged_pairs,staged_bytes) VALUES(1,0,0,0,0) ON CONFLICT(singleton) DO NOTHING");}
    private HikariDataSource pool(String user,String password,int max){var c=new HikariConfig();c.setJdbcUrl(System.getenv("RR_TEST_JDBC_URL"));c.setUsername(System.getenv(user));c.setPassword(System.getenv(password));c.setMaximumPoolSize(max);c.setMinimumIdle(0);c.setConnectionTimeout(1000);return new HikariDataSource(c);}
    private void scope(){jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());}
    private <T>T scoped(String sql,Class<T> type,Object...args){return new org.springframework.transaction.support.TransactionTemplate(controlTx).execute(s->{scope();return jdbc.queryForObject(sql,type,args);});}
    private static String providerNamespace(){return "{\"provider\":\"stripe\",\"accountId\":\"acct_demo\",\"sandboxId\":\"sandbox_demo\",\"livemode\":false}";}
    private static String applicationNamespace(){return "{\"systemId\":\"orders\",\"environmentId\":\"sandbox\"}";}
    private static String root(String role,String version,String records){return "{\"schemaVersion\":\"rr-evidence-v1\",\"role\":\""+role+"\",\"captureId\":\"00000000-0000-4000-8000-000000000999\",\"providerNamespace\":"+providerNamespace()+",\"appNamespace\":"+applicationNamespace()+",\"sourceVersion\":\""+version+"\",\"exporterVersion\":\"fixture-1\",\"capturedAt\":\"2026-11-21T05:00:00Z\",\"coverage\":\"complete\",\"records\":"+records+"}";}
    private static byte[] provider(){return root("provider","2025-09-30.clover","[{\"kind\":\"payment_intent\",\"id\":\"pi_demo\",\"observation\":{},\"status\":\"succeeded\",\"amount\":\"1000\",\"currency\":\"usd\",\"latestChargeId\":\"ch_demo\"},{\"kind\":\"charge\",\"id\":\"ch_demo\",\"observation\":{},\"paymentIntentId\":\"pi_demo\",\"paid\":true,\"amount\":\"1000\",\"currency\":\"usd\"}]").getBytes(StandardCharsets.UTF_8);}
    private static byte[] application(){return root("application","rr-app-export-v1","[{\"kind\":\"order\",\"id\":\"order_demo\",\"observation\":{},\"paymentReference\":\"pi_demo\",\"paymentState\":\"paid\",\"expectedAmount\":\"1000\",\"expectedCurrency\":\"usd\"}]").getBytes(StandardCharsets.UTF_8);}
    private static byte[] providerExact(){return root("provider","2025-09-30.clover","[{\"kind\":\"payment_intent\",\"id\":\"pi_exact\",\"observation\":{},\"captureMethod\":null,\"amount\":\"99999999999999999999999999999999999999\",\"currency\":\"usd\",\"latestChargeId\":\"ch_missing\"}]").getBytes(StandardCharsets.UTF_8);}
    private static byte[] applicationAmbiguous(){return root("application","rr-app-export-v1","[{\"kind\":\"order\",\"id\":\"order_alpha\",\"observation\":{},\"paymentReference\":\"pi_exact\",\"paymentState\":\"paid\",\"expectedAmount\":\"99999999999999999999999999999999999999\",\"expectedCurrency\":\"usd\"},{\"kind\":\"order\",\"id\":\"order_beta\",\"observation\":{},\"paymentReference\":\"pi_exact\",\"paymentState\":\"paid\",\"expectedAmount\":\"99999999999999999999999999999999999999\",\"expectedCurrency\":\"usd\"}]").getBytes(StandardCharsets.UTF_8);}
    private static byte[] multipart(String boundary,byte[] provider,byte[] application){try{var out=new ByteArrayOutputStream();part(out,boundary,"provider",provider);out.write("\r\n".getBytes(StandardCharsets.US_ASCII));part(out,boundary,"application",application);out.write(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.US_ASCII));return out.toByteArray();}catch(IOException impossible){throw new UncheckedIOException(impossible);}}
    private static void part(ByteArrayOutputStream out,String boundary,String name,byte[] bytes)throws IOException{out.write(("--"+boundary+"\r\nContent-Disposition: form-data; name=\""+name+"\"; filename=\""+name+".json\"\r\nContent-Type: application/json\r\n\r\n").getBytes(StandardCharsets.US_ASCII));out.write(bytes);}
}
