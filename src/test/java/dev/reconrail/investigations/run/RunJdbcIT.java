package dev.reconrail.investigations.run;

import static org.junit.jupiter.api.Assertions.*;
import com.github.kagkarlsson.scheduler.*;import com.github.kagkarlsson.scheduler.serializer.Serializer;import com.github.kagkarlsson.scheduler.task.Task;import com.github.kagkarlsson.scheduler.task.helper.Tasks;import dev.reconrail.access.AppPrincipal;import dev.reconrail.evidence.codec.*;import java.nio.ByteBuffer;import java.nio.charset.StandardCharsets;import java.security.*;import java.sql.Timestamp;import java.time.*;import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.AtomicReference;import javax.sql.DataSource;import org.junit.jupiter.api.*;import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;import org.postgresql.ds.PGSimpleDataSource;import org.springframework.jdbc.core.JdbcTemplate;import org.springframework.jdbc.datasource.*;import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named="RR_RUN_TESTS",matches="1")
class RunJdbcIT {
    private DataSource ownerSource,controlSource,workerSource,maintenanceSource;private JdbcTemplate owner,control,worker,maintenance;private RunRuntime runtime;
    private static final java.time.Clock CLOCK=java.time.Clock.systemUTC();
    private dev.reconrail.lifecycle.IoGate lifecycle;
    @BeforeEach void setup(){lifecycle=new dev.reconrail.lifecycle.IoGate();String url=required("RR_TEST_JDBC_URL"),password=required("RR_TEST_JDBC_PASSWORD");ownerSource=source(url,required("RR_TEST_OWNER_USER"),required("RR_TEST_OWNER_PASSWORD"));controlSource=source(url,required("RR_TEST_JDBC_USER"),password);workerSource=source(url,required("RR_TEST_WORKER_USER"),required("RR_TEST_WORKER_PASSWORD"));maintenanceSource=source(url,required("RR_TEST_MAINTENANCE_USER"),required("RR_TEST_MAINTENANCE_PASSWORD"));owner=new JdbcTemplate(ownerSource);control=new JdbcTemplate(controlSource);worker=new JdbcTemplate(workerSource);maintenance=new JdbcTemplate(maintenanceSource);var runtimeTransactions=new DataSourceTransactionManager(maintenanceSource);runtime=new RunRuntime(maintenance,runtimeTransactions,CLOCK,new dev.reconrail.lifecycle.StartupRecovery(maintenance,runtimeTransactions,CLOCK,null,true),lifecycle);runtime.afterPropertiesSet();assertEquals(lifecycle.workIncarnation(),runtime.id());}
    @AfterEach void stop(){if(runtime!=null)runtime.destroy();}

    @Test void startupFailureDoesNotReplaceTheExecutionPredecessor(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) {
        UUID predecessor = runtime.id();
        runtime.destroy();
        var manager = new DataSourceTransactionManager(maintenanceSource);
        var probes = new ArrayList<UUID>();
        var plan = new dev.reconrail.lifecycle.StartupRecovery.Plan() {
            @Override public void requireVerifiedExit(UUID id) throws java.io.IOException {
                probes.add(id);
                throw new java.io.IOException("FIXTURE_EXIT_UNAVAILABLE");
            }
            @Override public dev.reconrail.lifecycle.LocalIntentJournal openLocalJournal() throws java.io.IOException {
                return new dev.reconrail.lifecycle.LocalIntentJournal(directory.resolve("startup.rrj"),
                    Map.of("fixture",new javax.crypto.spec.SecretKeySpec(new byte[32],"HmacSHA256")),"fixture");
            }
            @Override public dev.reconrail.lifecycle.RecoveryAdmission.IndependentBarrier readIndependentBarrier(UUID id) {
                throw new AssertionError("Missing exit proof must stop before the barrier");
            }
            @Override public void reconcile(UUID id,dev.reconrail.lifecycle.IntentJournal.LocalBarrier head) {
                throw new AssertionError("Missing exit proof must stop before reconciliation");
            }
        };
        var recovery = new dev.reconrail.lifecycle.StartupRecovery(maintenance,manager,CLOCK,plan,false);
        for (int attempt = 0; attempt < 2; attempt++) {
            var gate = new dev.reconrail.lifecycle.IoGate();
            var candidate = new RunRuntime(maintenance,manager,CLOCK,recovery,gate);
            assertThrows(IllegalStateException.class,candidate::afterPropertiesSet);
            assertEquals("START_FAILED",owner.queryForObject("SELECT state FROM rr.runtime_incarnation WHERE runtime_id=?",
                String.class,gate.workIncarnation()));
            assertThrows(IllegalStateException.class,candidate::id);
        }
        assertEquals(List.of(predecessor,predecessor),probes);
    }

    @Test void atomicAdmissionLostWakeAndPhysicalClaimsRemainBounded()throws Exception{
        Fixture a=seed(1),b=seed(2),c=seed(3);Task<RunWork> task=Tasks.oneTime("rr-analysis-run-v1",RunWork.class).execute((instance,context)->{});Serializer serializer=new WorkSerializer();SchedulerClient client=SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(controlSource),task).tableName("rr_internal.scheduled_tasks").serializer(serializer).build();RunService service=new RunService(control,new DataSourceTransactionManager(controlSource),CLOCK,new RunSchedulerProducer(client,task),lifecycle);
        var first=service.start(a.principal(),a.caseId(),"run_command_key_0001",request(a));var replay=service.start(a.principal(),a.caseId(),"run_command_key_0001",request(a));assertFalse(first.replay());assertTrue(replay.replay());assertEquals(first.view().id(),replay.view().id());
        assertEquals(1,owner.queryForObject("SELECT count(*) FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'",Integer.class));
        RunWorker polledWorker=new RunWorker(worker,new DataSourceTransactionManager(workerSource),CLOCK,runtime,claim->{throw new IllegalStateException("fixture failure");},lifecycle);Task<RunWork> pollingTask=Tasks.oneTime("rr-analysis-run-v1",RunWork.class).onFailureRetryLater().execute((instance,context)->polledWorker.execute(instance.getData()));Scheduler scheduler=Scheduler.create(maintenanceSource,pollingTask).threads(2).pollingInterval(Duration.ofMillis(100)).tableName("rr_internal.scheduled_tasks").serializer(serializer).build();scheduler.start();try{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(System.nanoTime()<end&&!"FAILED".equals(owner.queryForObject("SELECT operational_phase FROM rr.analysis_run WHERE run_id=?",String.class,UUID.fromString(first.view().id()))))Thread.sleep(50);assertEquals("FAILED",owner.queryForObject("SELECT operational_phase FROM rr.analysis_run WHERE run_id=?",String.class,UUID.fromString(first.view().id())));assertEquals(1,owner.queryForObject("SELECT count(*) FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'",Integer.class));}finally{scheduler.stop();}owner.update("DELETE FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'");
        var second=service.start(b.principal(),b.caseId(),"run_command_key_0002",request(b));var third=service.start(c.principal(),c.caseId(),"run_command_key_0003",request(c));
        assertEquals(3,owner.queryForObject("SELECT count(*) FROM rr.analysis_run WHERE run_id IN (?,?,?)",Integer.class,UUID.fromString(first.view().id()),UUID.fromString(second.view().id()),UUID.fromString(third.view().id())));assertEquals(2,owner.queryForObject("SELECT count(*) FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'",Integer.class));assertEquals(2,owner.queryForObject("SELECT queued_runs FROM rr.service_admission WHERE singleton=1",Integer.class));assertEquals(2,owner.queryForObject("SELECT nonterminal_runs FROM rr.service_admission WHERE singleton=1",Integer.class));
        CountDownLatch entered=new CountDownLatch(2),release=new CountDownLatch(1);RunAttemptExecutor executor=claim->{entered.countDown();try{if(!release.await(10,TimeUnit.SECONDS))throw new IllegalStateException("test timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}throw new IllegalStateException("fixture failure");};RunWorker runWorker=new RunWorker(worker,new DataSourceTransactionManager(workerSource),CLOCK,runtime,executor,lifecycle);
        RunWork wb=new RunWork(1,b.workspaceId(),b.caseId(),UUID.fromString(second.view().id()),1,1),wc=new RunWork(1,c.workspaceId(),c.caseId(),UUID.fromString(third.view().id()),1,1);var pool=Executors.newFixedThreadPool(2);Future<?> fb=pool.submit(()->runWorker.execute(wb)),fc=pool.submit(()->runWorker.execute(wc));assertTrue(entered.await(10,TimeUnit.SECONDS));assertEquals(2,runWorker.activePhysical());assertThrows(RunWorker.RunBusy.class,()->runWorker.execute(wb));assertEquals(3,owner.queryForObject("SELECT count(*) FROM rr.run_attempt WHERE run_id IN (?,?,?)",Integer.class,UUID.fromString(first.view().id()),UUID.fromString(second.view().id()),UUID.fromString(third.view().id())));release.countDown();assertThrows(ExecutionException.class,()->fb.get(10,TimeUnit.SECONDS));assertThrows(ExecutionException.class,()->fc.get(10,TimeUnit.SECONDS));pool.shutdownNow();assertEquals(0,runWorker.activePhysical());assertEquals(0,owner.queryForObject("SELECT count(*) FROM rr.case_execution_slot WHERE owner_run_id IS NOT NULL",Integer.class));assertEquals(0,owner.queryForObject("SELECT nonterminal_runs FROM rr.service_admission WHERE singleton=1",Integer.class));assertEquals(0L,owner.queryForObject("SELECT sum(reserved_bytes) FROM rr.workspace",Long.class));assertEquals(3,owner.queryForObject("SELECT count(*) FROM rr.analysis_run WHERE run_id IN (?,?,?) AND operational_phase='FAILED' AND terminal_at IS NOT NULL",Integer.class,UUID.fromString(first.view().id()),UUID.fromString(second.view().id()),UUID.fromString(third.view().id())));owner.update("DELETE FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'");
    }

    @Test void privateOutputCanProgressWhileServiceAdmissionIsLocked() throws Exception {
        Fixture fixture = seed(20);
        Task<RunWork> task = Tasks.oneTime("rr-analysis-run-v1", RunWork.class).execute((instance, context) -> {});
        SchedulerClient client = SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(controlSource), task)
            .tableName("rr_internal.scheduled_tasks").serializer(new WorkSerializer()).build();
        var manager = new DataSourceTransactionManager(workerSource);
        var service = new RunService(control, new DataSourceTransactionManager(controlSource), CLOCK,
            new RunSchedulerProducer(client, task), lifecycle);
        UUID run = UUID.fromString(service.start(fixture.principal(), fixture.caseId(),
            "rr18_scoped_output_0001", request(fixture)).view().id());
        var claimed = new CountDownLatch(1);
        var permitWrites = new CountDownLatch(1);
        var batchSaved = new CountDownLatch(1);
        var permitPublish = new CountDownLatch(1);
        var result = new ResultExecutor(worker, manager, CLOCK, lifecycle, phase -> {
            if ("batch".equals(phase)) {
                batchSaved.countDown();
                awaitLatch(permitPublish);
            }
        });
        var runWorker = new RunWorker(worker, manager, CLOCK, runtime, claim -> {
            claimed.countDown();
            awaitLatch(permitWrites);
            result.execute(claim);
        }, lifecycle);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var finished = executor.submit(() -> runWorker.execute(new RunWork(1, fixture.workspaceId(), fixture.caseId(), run, 1, 1)));
            try {
                awaitLatch(claimed);
                new TransactionTemplate(new DataSourceTransactionManager(ownerSource)).executeWithoutResult(status -> {
                    owner.queryForObject("SELECT singleton FROM rr.service_admission WHERE singleton=1 FOR UPDATE", Integer.class);
                    permitWrites.countDown();
                    awaitLatch(batchSaved);
                    assertEquals(Boolean.FALSE, owner.queryForObject("SELECT sealed FROM rr.output_manifest WHERE run_id=?", Boolean.class, run));
                    assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr.publication WHERE run_id=?", Integer.class, run));
                });
            } finally {
                permitWrites.countDown();
                permitPublish.countDown();
            }
            finished.get(10, TimeUnit.SECONDS);
            assertEquals("PUBLISHED", owner.queryForObject("SELECT operational_phase FROM rr.analysis_run WHERE run_id=?", String.class, run));
        } finally {
            owner.update("DELETE FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'");
        }
    }

    @Test void findingBatchRetriesOnePostgresLockTimeout() throws Exception {
        verifyFindingLockTimeout(21, 1);
    }

    @Test void findingBatchFailsAndCleansUpAfterSecondLockTimeout() throws Exception {
        verifyFindingLockTimeout(22, 2);
    }

    private void verifyFindingLockTimeout(int fixtureId, int releaseAfterTimeouts) throws Exception {
        Fixture fixture = seed(fixtureId);
        var task = Tasks.oneTime("rr-analysis-run-v1", RunWork.class).execute((instance, context) -> {});
        var client = SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(controlSource), task)
            .tableName("rr_internal.scheduled_tasks").serializer(new WorkSerializer()).build();
        var service = new RunService(control, new DataSourceTransactionManager(controlSource), CLOCK,
            new RunSchedulerProducer(client, task), lifecycle);
        UUID run = UUID.fromString(service.start(fixture.principal(), fixture.caseId(),
            "finding_lock_timeout_01", request(fixture)).view().id());
        var manager = new DataSourceTransactionManager(workerSource);
        var work = new RunWork(1, fixture.workspaceId(), fixture.caseId(), run, 1, 1);
        var timeouts = new java.util.concurrent.atomic.AtomicInteger();

        try (var blocker = ownerSource.getConnection()) {
            blocker.setAutoCommit(false);
            var findingWriter = new JdbcTemplate(workerSource) {
                @Override public int update(String sql, Object... args) {
                    try {
                        return super.update(sql, args);
                    } catch (org.springframework.dao.DataAccessException failure) {
                        if (sql.startsWith("INSERT INTO rr.finding")) {
                            var cause = assertInstanceOf(java.sql.SQLException.class, failure.getMostSpecificCause());
                            assertEquals("55P03", cause.getSQLState());
                            if (timeouts.incrementAndGet() == releaseAfterTimeouts) {
                                try {
                                    blocker.rollback();
                                } catch (java.sql.SQLException rollback) {
                                    throw new AssertionError(rollback);
                                }
                            }
                        }
                        throw failure;
                    }
                }
            };
            var result = new ResultExecutor(findingWriter, manager, CLOCK, lifecycle, boundary -> {
                if (!"manifest".equals(boundary)) return;
                // The finding insert's seal trigger must acquire this manifest row lock.
                try (var lock = blocker.prepareStatement("SELECT sealed FROM rr.output_manifest WHERE run_id=? FOR UPDATE")) {
                    lock.setObject(1, run);
                    try (var rows = lock.executeQuery()) {
                        assertTrue(rows.next());
                        assertFalse(rows.getBoolean(1));
                    }
                } catch (java.sql.SQLException failure) {
                    throw new AssertionError(failure);
                }
            });
            var runWorker = new RunWorker(worker, manager, CLOCK, runtime, result, lifecycle);
            boolean recovered = releaseAfterTimeouts == 1;
            if (recovered) {
                runWorker.execute(work);
            } else {
                assertThrows(org.springframework.dao.DataAccessException.class, () -> runWorker.execute(work));
            }
            assertEquals(releaseAfterTimeouts, timeouts.get());
            assertEquals(recovered ? "PUBLISHED" : "FAILED", owner.queryForObject(
                "SELECT operational_phase FROM rr.analysis_run WHERE run_id=?", String.class, run));
            assertEquals(1, owner.queryForObject("SELECT count(*) FROM rr.run_attempt WHERE run_id=?", Integer.class, run));
            assertEquals(recovered ? 1 : 0, owner.queryForObject("SELECT count(*) FROM rr.publication WHERE run_id=?", Integer.class, run));
            assertEquals(recovered ? 3 : 0, owner.queryForObject("SELECT count(*) FROM rr.finding WHERE run_id=?", Integer.class, run));
            assertEquals(recovered ? 1 : 0, owner.queryForObject("SELECT count(*) FROM rr.output_manifest WHERE run_id=?", Integer.class, run));
            assertEquals(0L, owner.queryForObject("SELECT reserved_bytes FROM rr.workspace WHERE workspace_id=?", Long.class, fixture.workspaceId()));
        } finally {
            owner.update("DELETE FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1' AND task_instance=?", run.toString());
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "The other transaction did not reach the expected boundary");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test void publishesOnlyACompleteCurrentSealedAttemptAndChargesExactBytes(){
        Fixture f=seed(10);Task<RunWork> task=Tasks.oneTime("rr-analysis-run-v1",RunWork.class).execute((instance,context)->{});SchedulerClient client=SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(controlSource),task).tableName("rr_internal.scheduled_tasks").serializer(new WorkSerializer()).build();RunService service=new RunService(control,new DataSourceTransactionManager(controlSource),CLOCK,new RunSchedulerProducer(client,task),lifecycle);var created=service.start(f.principal(),f.caseId(),"run_command_key_result_01",request(f));UUID runId=UUID.fromString(created.view().id());ResultExecutor results=new ResultExecutor(worker,new DataSourceTransactionManager(workerSource),CLOCK,lifecycle);RunWorker runWorker=new RunWorker(worker,new DataSourceTransactionManager(workerSource),CLOCK,runtime,results,lifecycle);runWorker.execute(new RunWork(1,f.workspaceId(),f.caseId(),runId,1,1));
        assertEquals("PUBLISHED",owner.queryForObject("SELECT operational_phase FROM rr.analysis_run WHERE run_id=?",String.class,runId));assertEquals(1,owner.queryForObject("SELECT count(*) FROM rr.publication WHERE run_id=?",Integer.class,runId));assertTrue(owner.queryForObject("SELECT sealed FROM rr.output_manifest WHERE run_id=?",Boolean.class,runId));long manifestBytes=owner.queryForObject("SELECT encoded_bytes FROM rr.output_manifest WHERE run_id=?",Long.class,runId);assertEquals(manifestBytes,owner.queryForObject("SELECT charged_bytes FROM rr.quota_allocation WHERE resource_id=?",Long.class,runId));assertEquals(0L,owner.queryForObject("SELECT reserved_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,f.workspaceId()));assertEquals(manifestBytes,owner.queryForObject("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,f.workspaceId()));assertEquals(0,owner.queryForObject("SELECT nonterminal_runs FROM rr.service_admission WHERE singleton=1",Integer.class));assertThrows(Exception.class,()->owner.update("DELETE FROM rr.finding WHERE run_id=?",runId));owner.update("DELETE FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'");
    }

    @Test void crashBoundariesKeepPrivateOutputUnpublishedThenRetryCleansAndPublishes(){
        for(String boundary:List.of("manifest","batch")){Fixture f=seed(boundary.hashCode());Task<RunWork> task=Tasks.oneTime("rr-analysis-run-v1",RunWork.class).execute((instance,context)->{});SchedulerClient client=SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(controlSource),task).tableName("rr_internal.scheduled_tasks").serializer(new WorkSerializer()).build();RunService service=new RunService(control,new DataSourceTransactionManager(controlSource),CLOCK,new RunSchedulerProducer(client,task),lifecycle);var created=service.start(f.principal(),f.caseId(),"crash_"+boundary+"_command_01",request(f));UUID runId=UUID.fromString(created.view().id());RunWork work=new RunWork(1,f.workspaceId(),f.caseId(),runId,1,1);AtomicReference<RunWorker.Claim> captured=new AtomicReference<>();new RunWorker(worker,new DataSourceTransactionManager(workerSource),CLOCK,runtime,captured::set,lifecycle).execute(work);RunWorker.Claim claim=captured.get();assertNotNull(claim);ResultExecutor crashing=new ResultExecutor(worker,new DataSourceTransactionManager(workerSource),CLOCK,lifecycle,point->{if(boundary.equals(point))throw new SimulatedCrash();});assertThrows(SimulatedCrash.class,()->crashing.execute(claim));assertEquals(0,owner.queryForObject("SELECT count(*) FROM rr.publication WHERE run_id=?",Integer.class,runId));assertEquals(1,owner.queryForObject("SELECT count(*) FROM rr.output_manifest WHERE run_id=? AND sealed=false",Integer.class,runId));assertEquals("batch".equals(boundary)?3:0,owner.queryForObject("SELECT count(*) FROM rr.finding WHERE run_id=?",Integer.class,runId));Instant now=CLOCK.instant();owner.update("UPDATE rr.run_attempt SET state='FAILED',stopped_at=?,failure_code='SIMULATED_CRASH' WHERE run_id=? AND attempt_no=1",Timestamp.from(now),runId);owner.update("UPDATE rr.analysis_run SET operational_phase='RETRY_WAIT' WHERE run_id=?",runId);owner.update("UPDATE rr.case_execution_slot SET owner_run_id=NULL,owner_attempt_no=NULL,runtime_id=NULL,token=NULL,held_since=NULL WHERE workspace_id=? AND case_id=?",f.workspaceId(),f.caseId());ResultExecutor results=new ResultExecutor(worker,new DataSourceTransactionManager(workerSource),CLOCK,lifecycle);new RunWorker(worker,new DataSourceTransactionManager(workerSource),CLOCK,runtime,results,lifecycle).execute(work);assertEquals("PUBLISHED",owner.queryForObject("SELECT operational_phase FROM rr.analysis_run WHERE run_id=?",String.class,runId));assertEquals(0,owner.queryForObject("SELECT count(*) FROM rr.output_manifest WHERE run_id=? AND attempt_no=1",Integer.class,runId));assertEquals(1,owner.queryForObject("SELECT count(*) FROM rr.publication WHERE run_id=? AND attempt_no=2",Integer.class,runId));owner.update("DELETE FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'");}
        Fixture f=seed(99);Task<RunWork> task=Tasks.oneTime("rr-analysis-run-v1",RunWork.class).execute((instance,context)->{});SchedulerClient client=SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(controlSource),task).tableName("rr_internal.scheduled_tasks").serializer(new WorkSerializer()).build();RunService service=new RunService(control,new DataSourceTransactionManager(controlSource),CLOCK,new RunSchedulerProducer(client,task),lifecycle);var created=service.start(f.principal(),f.caseId(),"crash_published_command_01",request(f));UUID runId=UUID.fromString(created.view().id());ResultExecutor afterPublish=new ResultExecutor(worker,new DataSourceTransactionManager(workerSource),CLOCK,lifecycle,point->{if("published".equals(point))throw new SimulatedCrash();});RunWorker runWorker=new RunWorker(worker,new DataSourceTransactionManager(workerSource),CLOCK,runtime,afterPublish,lifecycle);assertThrows(SimulatedCrash.class,()->runWorker.execute(new RunWork(1,f.workspaceId(),f.caseId(),runId,1,1)));assertEquals("PUBLISHED",owner.queryForObject("SELECT operational_phase FROM rr.analysis_run WHERE run_id=?",String.class,runId));assertEquals(1,owner.queryForObject("SELECT count(*) FROM rr.publication WHERE run_id=?",Integer.class,runId));owner.update("DELETE FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'");
    }

    private Fixture seed(int n){UUID account=UUID.randomUUID(),workspace=UUID.randomUUID(),caseId=UUID.randomUUID(),intake=UUID.randomUUID(),input=UUID.randomUUID();String capture=UUID.randomUUID().toString();byte[] providerBytes=root("provider",capture,"2025-09-30.clover","[{\"kind\":\"payment_intent\",\"id\":\"pi_demo\",\"observation\":{},\"status\":\"succeeded\",\"amount\":\"1000\",\"currency\":\"usd\",\"latestChargeId\":\"ch_demo\"},{\"kind\":\"charge\",\"id\":\"ch_demo\",\"observation\":{},\"paymentIntentId\":\"pi_demo\",\"paid\":true,\"amount\":\"1000\",\"currency\":\"usd\"}]");byte[] applicationBytes=root("application",capture,"rr-app-export-v1","[{\"kind\":\"order\",\"id\":\"order_demo\",\"observation\":{},\"paymentReference\":\"pi_demo\",\"paymentState\":\"paid\",\"expectedAmount\":\"1000\",\"expectedCurrency\":\"usd\"}]");String provider=HexFormat.of().formatHex(sha(providerBytes)),application=HexFormat.of().formatHex(sha(applicationBytes));String context="{\"captureId\":\""+capture+"\",\"providerCapturedAt\":\"2026-11-23T00:00:00Z\",\"applicationCapturedAt\":\"2026-11-23T00:00:00Z\",\"providerCoverage\":\"complete\",\"applicationCoverage\":\"complete\",\"providerSourceVersion\":\"2025-09-30.clover\",\"applicationSourceVersion\":\"rr-app-export-v1\",\"providerExporterVersion\":\"fixture-1\",\"applicationExporterVersion\":\"fixture-1\"}";new TransactionTemplate(new DataSourceTransactionManager(ownerSource)).executeWithoutResult(s->{owner.update("INSERT INTO rr.account(account_id,state,generation) VALUES(?,'ACTIVE',1)",account);owner.update("INSERT INTO rr.workspace(workspace_id,account_id) VALUES(?,?)",workspace,account);owner.update("INSERT INTO rr.case_record(workspace_id,case_id,state,generation,provider_namespace,app_namespace) VALUES(?,?,'ACTIVE',1,'{\"provider\":\"stripe\",\"accountId\":\"acct\",\"sandboxId\":\"box\",\"livemode\":false}'::jsonb,'{\"systemId\":\"orders\",\"environmentId\":\"sandbox\"}'::jsonb)",workspace,caseId);owner.update("INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,temporary_handle,received_bytes,slot_held) VALUES(?,?,?,'ACCEPTED',now(),now()+interval '1 hour',?,0,false)",workspace,caseId,intake,UUID.randomUUID());owner.execute("SET CONSTRAINTS ALL DEFERRED");owner.update("INSERT INTO rr.input_version(workspace_id,case_id,input_version_id,ordinal,intake_id,normalizer_version,provider_account,provider_sandbox,app_system,app_environment,context,context_digest,validation_system_ms) VALUES(?,?,?,1,?,'stripe-card-order-normalizer-v1','acct','box','orders','sandbox',?::jsonb,?,7)",workspace,caseId,input,intake,context,new byte[32]);owner.update("INSERT INTO rr.artifact(workspace_id,case_id,input_version_id,role,raw_bytes,sha256,logical_records) VALUES(?,?,?,'provider',?,?,2),(?,?,?,'application',?,?,1)",workspace,caseId,input,providerBytes,sha(providerBytes),workspace,caseId,input,applicationBytes,sha(applicationBytes));});return new Fixture(account,workspace,caseId,input,provider,application,StrictJson.object(StrictJson.parse(context.getBytes(StandardCharsets.UTF_8))),new AppPrincipal(account,workspace,1,Instant.EPOCH,Instant.EPOCH,Instant.EPOCH));}
    private static byte[] root(String role,String capture,String version,String records){return ("{\"schemaVersion\":\"rr-evidence-v1\",\"role\":\""+role+"\",\"captureId\":\""+capture+"\",\"providerNamespace\":{\"provider\":\"stripe\",\"accountId\":\"acct\",\"sandboxId\":\"box\",\"livemode\":false},\"appNamespace\":{\"systemId\":\"orders\",\"environmentId\":\"sandbox\"},\"sourceVersion\":\""+version+"\",\"exporterVersion\":\"fixture-1\",\"capturedAt\":\"2026-11-23T00:00:00Z\",\"coverage\":\"complete\",\"records\":"+records+"}").getBytes(StandardCharsets.UTF_8);}
    private RunJson.Start request(Fixture f){Map<String,Object> digests=new LinkedHashMap<>();digests.put("provider",f.provider());digests.put("application",f.application());Map<String,Object> flows=new LinkedHashMap<>();for(String key:List.of("oneTime","fullOriginal","automaticCapture","noAdjustments","noSubscription","noConnect","noSplit"))flows.put(key,null);Map<String,Object> config=Map.of("flowDeclarations",flows);Map<String,Object> provider=new LinkedHashMap<>();provider.put("provider","stripe");provider.put("accountId","acct");provider.put("sandboxId","box");provider.put("livemode",false);Map<String,Object> namespaces=Map.of("provider",provider,"application",Map.of("systemId","orders","environmentId","sandbox"));Map<String,Object> review=new LinkedHashMap<>();review.put("inputVersionId",f.inputId().toString());review.put("inputDigests",digests);review.put("normalizerVersion","stripe-card-order-normalizer-v1");review.put("namespaces",namespaces);review.put("captureContext",f.context());review.put("rulesVersion","stripe-card-order-v1");review.put("currencyVersion","rr-currency-v1");review.put("config",config);return new RunJson.Start(f.inputId(),digests,HexFormat.of().formatHex(sha(CanonicalCodec.encode("rr.review.v1","Review",review))),"stripe-card-order-v1","rr-currency-v1","stripe-card-order-normalizer-v1",config,null,false);}
    private record Fixture(UUID accountId,UUID workspaceId,UUID caseId,UUID inputId,String provider,String application,Map<String,Object> context,AppPrincipal principal){}
    private static DataSource source(String url,String user,String password){PGSimpleDataSource source=new PGSimpleDataSource();source.setURL(url);source.setUser(user);source.setPassword(password);return source;}
    private static String required(String name){String v=System.getenv(name);if(v==null||v.isBlank())throw new IllegalStateException(name);return v;}
    private static String hex(int seed){return String.format("%064x",seed);}
    private static byte[] sha(byte[] value){try{return MessageDigest.getInstance("SHA-256").digest(value);}catch(GeneralSecurityException e){throw new IllegalStateException(e);}}

    @Test void outputCleanupRequiresExactFenceAndClearedWriterAuthority() {
        for (boolean accountClosure : new boolean[]{false, true}) {
            var fixture = seed(accountClosure ? 16 : 17);
            var workspace = fixture.workspaceId();
            var caseId = fixture.caseId();
            var account = fixture.accountId();
            var task = Tasks.oneTime("rr-analysis-run-v1",RunWork.class).execute((instance,context)->{});
            var client = SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(controlSource),task)
                .tableName("rr_internal.scheduled_tasks").serializer(new WorkSerializer()).build();
            var runs = new RunService(control,new DataSourceTransactionManager(controlSource),CLOCK,new RunSchedulerProducer(client,task),lifecycle);
            var started = runs.start(fixture.principal(), caseId, "cleanup_case_run_001", request(fixture));
            UUID run = UUID.fromString(started.view().id());
            var workerTransactions = new DataSourceTransactionManager(workerSource);
            new RunWorker(worker,workerTransactions,CLOCK,runtime,new ResultExecutor(worker,workerTransactions,CLOCK,lifecycle),lifecycle)
                .execute(new RunWork(1,workspace,caseId,run,1,1));
            assertEquals(1, owner.queryForObject("SELECT count(*) FROM rr.publication WHERE run_id=?",Integer.class,run));
            var cleanup = new dev.reconrail.lifecycle.FencedOutputCleanup(maintenance,new DataSourceTransactionManager(maintenanceSource));
            UUID operation = UUID.randomUUID();
            assertThrows(IllegalStateException.class, () -> cleanup.step(operation,account,workspace,caseId,run));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> maintenance.update("DELETE FROM rr.publication WHERE run_id=?", run));

            String kind = accountClosure ? "ACCOUNT" : "CASE";
            UUID resource = accountClosure ? account : caseId;
            new TransactionTemplate(new DataSourceTransactionManager(ownerSource)).executeWithoutResult(status -> {
                owner.update("""
                    INSERT INTO rr.deletion_operation(operation_id,account_id,account_generation,workspace_id,
                        case_id,scope_kind,resource_id,resource_generation,command_key,fingerprint_version,fingerprint,
                        phase,journal_sequence,deadline_base,fenced_commit_known)
                    VALUES(?,?,1,?,?,?,?,1,'local_cleanup_fixture','FingerprintV1',?,'FENCED',1,now(),true)
                    """,operation,account,accountClosure?null:workspace,accountClosure?null:caseId,kind,resource,new byte[32]);
                owner.update("""
                    INSERT INTO rr.suppression(scope_kind,account_id,account_generation,resource_id,resource_generation,
                        operation_id,deny_from,retain_until,payload_retirement_verified,retention_breach)
                    VALUES(?,?,1,?,1,?,now(),now()+interval '35 days',false,false)
                    """,kind,account,resource,operation);
                if (accountClosure) owner.update("UPDATE rr.account SET state='CLOSING',generation=2 WHERE account_id=?",account);
                else owner.update("UPDATE rr.case_record SET state='DELETING',generation=2 WHERE workspace_id=? AND case_id=?",workspace,caseId);
                owner.update("""
                    UPDATE rr.case_execution_slot SET owner_run_id=?,owner_attempt_no=1,runtime_id=?,token=?,held_since=now()
                    WHERE workspace_id=? AND case_id=?
                    """,run,runtime.id(),UUID.randomUUID(),workspace,caseId);
            });
            assertThrows(IllegalStateException.class, () -> cleanup.step(operation,account,workspace,caseId,run));
            owner.update("""
                UPDATE rr.case_execution_slot SET owner_run_id=NULL,owner_attempt_no=NULL,runtime_id=NULL,token=NULL,held_since=NULL
                WHERE workspace_id=? AND case_id=?
                """,workspace,caseId);
            assertThrows(IllegalStateException.class, () -> cleanup.step(UUID.randomUUID(),account,workspace,caseId,run));
            assertThrows(IllegalStateException.class, () -> cleanup.step(operation,UUID.randomUUID(),workspace,caseId,run));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> maintenance.update("DELETE FROM rr.finding WHERE run_id=?",run));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () ->
                new TransactionTemplate(workerTransactions).executeWithoutResult(status -> {
                    worker.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());
                    worker.update("DELETE FROM rr.finding WHERE run_id=?",run);
                }));
            long charged = owner.queryForObject("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,workspace);
            assertEquals(1, cleanup.step(operation,account,workspace,caseId,run));
            assertEquals(3, cleanup.step(operation,account,workspace,caseId,run));
            assertEquals(1, cleanup.step(operation,account,workspace,caseId,run));
            assertEquals(0, cleanup.step(operation,account,workspace,caseId,run));
            assertEquals(charged, owner.queryForObject("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,workspace));
            owner.update("DELETE FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1'");
        }
    }
    @Test void findingsRejectOwnedPrivateBatchesAndStalePrincipals() {
        Fixture fixture = seed(13);
        var task = Tasks.oneTime("rr-analysis-run-v1", RunWork.class).execute((instance, context) -> {});
        var client = SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(controlSource), task)
                .tableName("rr_internal.scheduled_tasks").serializer(new WorkSerializer()).build();
        var transactions = new DataSourceTransactionManager(controlSource);
        var service = new RunService(control, transactions, CLOCK, new RunSchedulerProducer(client, task), lifecycle);
        var findings = new FindingService(control, transactions, CLOCK, null);
        UUID runId = UUID.fromString(service.start(fixture.principal(), fixture.caseId(),
                "rr13_private_output_01", request(fixture)).view().id());
        var query = new org.springframework.util.LinkedMultiValueMap<String, String>();
        assertEquals("result_not_published", assertThrows(RunProblem.class,
                () -> findings.list(fixture.principal(), fixture.caseId(), runId, query)).code());

        var workerTransactions = new DataSourceTransactionManager(workerSource);
        var results = new ResultExecutor(worker, workerTransactions, CLOCK, lifecycle, boundary -> {
            if (!"batch".equals(boundary)) return;
            var privateIds = owner.queryForList("SELECT finding_id FROM rr.finding WHERE run_id=?",
                    UUID.class, runId);
            assertEquals(3, privateIds.size());
            assertEquals("result_not_published", assertThrows(RunProblem.class,
                    () -> findings.detail(fixture.principal(), fixture.caseId(), runId, privateIds.getFirst())).code());
            int visible = new TransactionTemplate(transactions).execute(status -> {
                control.queryForObject("SELECT set_config('rr.workspace_id',?,true)", String.class,
                        fixture.workspaceId().toString());
                return control.queryForObject("SELECT count(*) FROM rr.finding WHERE run_id=?", Integer.class, runId);
            });
            assertEquals(0, visible);
        });
        new RunWorker(worker, workerTransactions, CLOCK, runtime, results, lifecycle)
                .execute(new RunWork(1, fixture.workspaceId(), fixture.caseId(), runId, 1, 1));
        assertEquals(3, findings.list(fixture.principal(), fixture.caseId(), runId, query).items().size());
        var stale = new AppPrincipal(fixture.accountId(), fixture.workspaceId(), 2,
                Instant.EPOCH, Instant.EPOCH, Instant.EPOCH);
        assertEquals("not_found", assertThrows(RunProblem.class,
                () -> findings.list(stale, fixture.caseId(), runId, query)).code());
        owner.update("DELETE FROM rr_internal.scheduled_tasks WHERE task_name='rr-analysis-run-v1' AND task_instance=?", runId.toString());
    }

    private static final class SimulatedCrash extends RuntimeException{SimulatedCrash(){super("simulated crash",null,false,false);}}
    private static final class WorkSerializer implements Serializer{public byte[] serialize(Object value){RunWork w=(RunWork)value;ByteBuffer b=ByteBuffer.allocate(65);b.put((byte)1).putLong(w.workspaceId().getMostSignificantBits()).putLong(w.workspaceId().getLeastSignificantBits()).putLong(w.caseId().getMostSignificantBits()).putLong(w.caseId().getLeastSignificantBits()).putLong(w.runId().getMostSignificantBits()).putLong(w.runId().getLeastSignificantBits()).putLong(w.accountGeneration()).putLong(w.caseGeneration());return b.array();}public <T>T deserialize(Class<T> type,byte[] bytes){if(type!=RunWork.class||bytes.length!=65)throw new IllegalArgumentException();ByteBuffer b=ByteBuffer.wrap(bytes);int version=Byte.toUnsignedInt(b.get());RunWork work=new RunWork(version,new UUID(b.getLong(),b.getLong()),new UUID(b.getLong(),b.getLong()),new UUID(b.getLong(),b.getLong()),b.getLong(),b.getLong());return type.cast(work);}}
}
