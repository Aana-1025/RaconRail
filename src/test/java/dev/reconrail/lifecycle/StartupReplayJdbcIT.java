package dev.reconrail.lifecycle;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named="RR_REPLAY_TESTS",matches="1")
class StartupReplayJdbcIT {
    @TempDir Path staging;
    private static final Instant PREPARED=Instant.parse("2026-12-01T05:00:00.123456Z");
    private static final String KEY_ID="local-replay-fixture";
    private final SecretKeySpec key=new SecretKeySpec(new byte[32],"HmacSHA256");

    @Test void startupReplaysExactRecordsAndResumesOnlyAnAuthenticatedDatabasePrefix() throws Exception {
        var database=new PGSimpleDataSource();
        database.setURL(System.getenv("RR_TEST_JDBC_URL"));
        database.setUser(System.getenv("RR_TEST_MAINTENANCE_USER"));
        database.setPassword(System.getenv("RR_TEST_MAINTENANCE_PASSWORD"));
        var jdbc=new JdbcTemplate(database);
        var manager=new DataSourceTransactionManager(database);
        var setup=fixtureOwner();
        var previous=UUID.randomUUID();var candidate=UUID.randomUUID();
        var account=UUID.randomUUID();var workspace=UUID.randomUUID();
        var target=UUID.randomUUID();var sibling=UUID.randomUUID();
        var other=UUID.randomUUID();
        setup.update("INSERT INTO rr.runtime_incarnation(runtime_id,state) VALUES(?,'EXITED'),(?,'STARTING')",previous,candidate);
        setup.update("INSERT INTO rr.account(account_id,state,generation) VALUES(?,'ACTIVE',1),(?,'ACTIVE',4)",account,other);
        setup.update("INSERT INTO rr.workspace(workspace_id,account_id) VALUES(?,?)",workspace,account);
        for(UUID id:new UUID[]{target,sibling})setup.update("""
            INSERT INTO rr.case_record(workspace_id,case_id,state,generation,provider_namespace,app_namespace)
            VALUES(?,?,'ACTIVE',3,'{}','{}')
            """,workspace,id);
        var caseIntent=new JournalIntent(UUID.randomUUID(),AuthorityScope.caseScope(account,1,workspace,target,3),
            PREPARED,PREPARED.minusSeconds(1),new byte[32],"replay_case_key_0001","FingerprintV1",null);
        byte[] digest=new byte[32];digest[3]=42;
        var closure=new JournalIntent(UUID.randomUUID(),AuthorityScope.account(other,4),
            PREPARED,PREPARED.minusSeconds(1),new byte[32],"replay_account_key_01","FingerprintV1",digest);
        IntentJournal.LocalBarrier head;
        try(var journal=journal()){
            journal.putIntent(caseIntent);
            journal.putIntent(closure);
            head=journal.readLocalBarrier();
        }
        var independent=new RecoveryAdmission.IndependentBarrier(head.journalId(),head.sequence(),head.recordDigest());
        var exact=new FixturePlan(previous,independent,independent);
        var stale=new RecoveryAdmission.IndependentBarrier(head.journalId(),head.sequence()-1,head.recordDigest());
        var stalePlan=new FixturePlan(previous,stale,stale);
        assertThrows(IllegalStateException.class,()->new StartupRecovery(jdbc,manager,Clock.systemUTC(),stalePlan,false)
            .beforeReady(candidate,previous));
        assertEquals("ACTIVE",caseState(setup,target));
        assertEquals(0,setup.queryForObject("SELECT count(*) FROM rr.recovery_cursor",Integer.class));

        // The proof changed after replay. Durable denial remains and readiness fails.
        var moved=new FixturePlan(previous,independent,stale);
        assertThrows(IllegalStateException.class,()->new StartupRecovery(jdbc,manager,Clock.systemUTC(),moved,false)
            .beforeReady(candidate,previous));
        assertEquals("DENY_PENDING",caseState(setup,target));
        assertEquals("ACTIVE",caseState(setup,sibling));
        assertEquals("DENY_PENDING",setup.queryForObject("SELECT state FROM rr.account WHERE account_id=?",String.class,other));
        assertEquals("JOURNALED",setup.queryForObject("SELECT phase FROM rr.deletion_operation WHERE operation_id=?",String.class,closure.commandId()));
        assertFalse(setup.queryForObject("SELECT fenced_commit_known FROM rr.deletion_operation WHERE operation_id=?",Boolean.class,closure.commandId()));
        assertArrayEquals(digest,setup.queryForObject("SELECT receipt_sha256 FROM rr.deletion_operation WHERE operation_id=?",byte[].class,closure.commandId()));
        assertEquals(2L,setup.queryForObject("SELECT applied_sequence FROM rr.recovery_cursor WHERE singleton=1",Long.class));
        assertThrows(IllegalStateException.class,()->new StartupRecovery(jdbc,manager,Clock.systemUTC(),null,true).requirePlan());

        var retry=new StartupRecovery(jdbc,manager,Clock.systemUTC(),exact,false);
        var exit = retry.beforeReady(candidate,previous);
        assertTrue(exit.matches(previous));
        assertFalse(exit.matches(candidate));
        assertFalse(exit.matches(UUID.randomUUID()));
        assertEquals(2,exact.reads.get());
        assertEquals(1,exact.reconciliations.get());
        assertEquals(2,setup.queryForObject("SELECT count(*) FROM rr.suppression WHERE operation_id IN (?,?)",
            Integer.class,caseIntent.commandId(),closure.commandId()));
        reconcileActiveStaging(setup,jdbc,manager,previous,candidate,workspace,sibling,independent);
        var conflicting=new JournalIntent(UUID.randomUUID(),AuthorityScope.caseScope(account,1,workspace,sibling,3),
            PREPARED,PREPARED.minusSeconds(1),new byte[32],caseIntent.commandKey(),"FingerprintV1",null);
        try(var journal=journal()) {
            journal.putIntent(conflicting);
            head=journal.readLocalBarrier();
        }
        var next=new RecoveryAdmission.IndependentBarrier(head.journalId(),head.sequence(),head.recordDigest());
        assertThrows(IllegalStateException.class,()->new StartupRecovery(jdbc,manager,Clock.systemUTC(),
            new FixturePlan(previous,next,next),false).beforeReady(candidate,previous));
        assertEquals("ACTIVE",caseState(setup,sibling));
        assertEquals(2L,setup.queryForObject("SELECT applied_sequence FROM rr.recovery_cursor WHERE singleton=1",Long.class));
        assertEquals(0,setup.queryForObject("SELECT count(*) FROM rr.deletion_operation WHERE operation_id=?",
            Integer.class,conflicting.commandId()));

        reconcilePredecessorStaging(setup, jdbc, manager, previous, account, workspace, sibling, exit, exact);
    }

    private void reconcileActiveStaging(JdbcTemplate owner, JdbcTemplate jdbc, DataSourceTransactionManager manager,
            UUID prior, UUID candidate, UUID workspace, UUID target, RecoveryAdmission.IndependentBarrier head) throws Exception {
        UUID pending = UUID.randomUUID(), validated = UUID.randomUUID(), input = UUID.randomUUID();
        Path original = Files.createDirectory(staging.resolve("protected"));
        Path waitingFile = Files.writeString(original.resolve(pending.toString()), "unfinished pair");
        Path validatedFile = Files.writeString(original.resolve(validated.toString()), "validated pair");
        byte[] providerDigest = new byte[32], applicationDigest = new byte[32];
        applicationDigest[0] = 1;
        new TransactionTemplate(new DataSourceTransactionManager(owner.getDataSource())).executeWithoutResult(status -> {
            for (UUID receipt : new UUID[]{pending,validated}) owner.update("""
                INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,temporary_handle,
                    received_bytes,slot_held,receipt_account_generation,receipt_case_generation,staging_incarnation,
                    staged_charge_bytes,provider_sha256,application_sha256)
                VALUES(?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?,2,true,1,3,?,1024,?,?)
                """, workspace,target,receipt,receipt.equals(pending)?"VALIDATING":"VALIDATED",receipt,
                prior,providerDigest,applicationDigest);
            owner.update("""
                INSERT INTO rr.input_version(workspace_id,case_id,input_version_id,ordinal,intake_id,normalizer_version,
                    provider_account,provider_sandbox,app_system,app_environment,context,context_digest,validation_system_ms)
                VALUES(?,?,?,1,?,'test','acct','box','orders','sandbox','{}',?,0)
                """,workspace,target,input,validated,new byte[32]);
            owner.update("""
                INSERT INTO rr.artifact(workspace_id,case_id,input_version_id,role,raw_bytes,sha256,logical_records)
                VALUES(?,?,?,'provider',?,?,0),(?,?,?,'application',?,?,0)
                """,workspace,target,input,new byte[]{1},providerDigest,workspace,target,input,new byte[]{2},applicationDigest);
            owner.update("""
                INSERT INTO rr.quota_allocation(workspace_id,case_id,allocation_id,resource_kind,resource_id,codec_version,
                    state,reserved_bytes,charged_bytes)
                VALUES(?,?,?,'INPUT_VERSION',?,'AccountingCodecV1','CHARGED',0,4096)
                """,workspace,target,UUID.randomUUID(),input);
            owner.update("UPDATE rr.workspace SET used_bytes=4096 WHERE workspace_id=?",workspace);
            owner.update("UPDATE rr.service_admission SET staged_pairs=2,staged_bytes=2048 WHERE singleton=1");
        });
        var plan = new FixturePlan(prior,head,head);
        var recovery = new StartupRecovery(jdbc,manager,Clock.systemUTC(),plan,false);
        assertEquals("RECOVERY_STAGING_REMOVAL_UNPROVEN",
            assertThrows(IllegalStateException.class,()->recovery.beforeReady(candidate,prior)).getCause().getMessage());
        assertEquals("STARTING",owner.queryForObject("SELECT state FROM rr.runtime_incarnation WHERE runtime_id=?",String.class,candidate));
        assertTrue(Files.exists(waitingFile));
        assertTrue(Files.exists(validatedFile));

        plan.originalStorage = original;
        plan.afterRemoval = () -> owner.update("UPDATE rr.intake SET row_version=row_version+1 WHERE intake_id=?",pending);
        assertEquals("RECOVERY_STAGING_CONFLICT",
            assertThrows(IllegalStateException.class,()->recovery.beforeReady(candidate,prior)).getMessage());
        assertEquals(2048L,owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1",Long.class));
        assertEquals("VALIDATED",owner.queryForObject("SELECT state FROM rr.intake WHERE intake_id=?",String.class,validated));
        assertFalse(Files.exists(waitingFile));
        assertFalse(Files.exists(validatedFile));

        assertTrue(recovery.beforeReady(candidate,prior).matches(prior));
        assertEquals("LOST",owner.queryForObject("SELECT state FROM rr.intake WHERE intake_id=?",String.class,pending));
        assertEquals("ACCEPTED",owner.queryForObject("SELECT state FROM rr.intake WHERE intake_id=?",String.class,validated));
        assertEquals(0L,owner.queryForObject("SELECT staged_pairs FROM rr.service_admission WHERE singleton=1",Long.class));
        assertEquals(0L,owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1",Long.class));
        assertEquals(4096L,owner.queryForObject("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?",Long.class,workspace));
        assertEquals(2,owner.queryForObject("SELECT count(*) FROM rr.artifact WHERE input_version_id=?",Integer.class,input));
        assertTrue(recovery.beforeReady(candidate,prior).matches(prior));
        assertEquals(0L,owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1",Long.class));
    }

    private void reconcilePredecessorStaging(JdbcTemplate owner, JdbcTemplate jdbc, DataSourceTransactionManager manager,
            UUID predecessor, UUID account, UUID workspace, UUID target, StartupRecovery.VerifiedExit exit,
            FixturePlan plan) throws Exception {
        var successor = new IoGate();
        var scope = AuthorityScope.caseScope(account, 1, workspace, target, 3);
        var intent = new JournalIntent(UUID.randomUUID(), scope, PREPARED, PREPARED, new byte[32],
            "recovery_staging_001", "FingerprintV1", null);
        UUID intake = UUID.randomUUID();
        UUID handle = UUID.randomUUID();
        Path original = Files.createDirectory(staging.resolve("original"));
        Path unrelated = Files.createDirectory(staging.resolve("successor"));
        Path originalFile = Files.writeString(original.resolve(handle.toString()), "original synthetic data");
        Path unrelatedFile = Files.writeString(unrelated.resolve(handle.toString()), "unrelated synthetic data");
        long initial = owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1",Long.class);
        owner.update("""
            INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,temporary_handle,
                received_bytes,slot_held,receipt_account_generation,receipt_case_generation,staging_incarnation,staged_charge_bytes)
            VALUES(?,?,?,'LOST',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?,1,true,1,3,?,1024)
            """,workspace,target,intake,handle,predecessor);
        owner.update("UPDATE rr.service_admission SET staged_pairs=staged_pairs+1,staged_bytes=staged_bytes+1024 WHERE singleton=1");
        var cleanup = new DeletionCleanup(jdbc,manager,successor,successor::workIncarnation,()->exit,
            ignored->{fail("Successor storage cannot reconcile predecessor bytes");return false;});
        try(var local = new LocalIntentJournal(staging.resolve("cleanup.rrj"),Map.of(KEY_ID,key),KEY_ID)) {
            assertEquals(DenialCoordinator.Status.FENCED,
                new DeletionFence(manager,Clock.systemUTC(),successor,local).deleteCase(intent,1).status());
            var work = new CleanupSchedule.Work(1,intent.commandId(),3);
            assertEquals(DeletionCleanup.Progress.WAITING,cleanup.step(work));
            assertTrue(Files.exists(originalFile));
            assertEquals(initial + 1024,owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1",Long.class));
            plan.originalStorage = original;
            assertEquals(DeletionCleanup.Progress.ADVANCED,cleanup.step(work));
            assertFalse(Files.exists(originalFile));
            assertTrue(Files.exists(unrelatedFile));
            assertFalse(owner.queryForObject("SELECT slot_held FROM rr.intake WHERE intake_id=?",Boolean.class,intake));
            assertEquals(initial,owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1",Long.class));
            cleanup.step(work);
            assertEquals(initial,owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1",Long.class));
        }
    }

    private JdbcTemplate fixtureOwner() {
        var database=new PGSimpleDataSource();
        database.setURL(System.getenv("RR_TEST_JDBC_URL"));
        database.setUser(System.getenv("RR_TEST_OWNER_USER"));
        database.setPassword(System.getenv("RR_TEST_OWNER_PASSWORD"));
        return new JdbcTemplate(database);
    }

    private static String caseState(JdbcTemplate jdbc,UUID id) {
        return jdbc.queryForObject("SELECT state FROM rr.case_record WHERE case_id=?",String.class,id);
    }

    private LocalIntentJournal journal() throws IOException {
        return new LocalIntentJournal(staging.resolve("startup.rrj"),Map.of(KEY_ID,key),KEY_ID);
    }

    private final class FixturePlan implements StartupRecovery.Plan {
        private final UUID predecessor;
        private final RecoveryAdmission.IndependentBarrier initial;
        private final RecoveryAdmission.IndependentBarrier latest;
        final AtomicInteger reads=new AtomicInteger();
        final AtomicInteger reconciliations=new AtomicInteger();
        private Path originalStorage;
        private Runnable afterRemoval = () -> {};
        FixturePlan(UUID predecessor,RecoveryAdmission.IndependentBarrier initial,RecoveryAdmission.IndependentBarrier latest){
            this.predecessor=predecessor;this.initial=initial;this.latest=latest;
        }
        @Override public void requireVerifiedExit(UUID id) {assertEquals(predecessor,id);}
        @Override public RecoveryAdmission.IndependentBarrier readIndependentBarrier(UUID id) {
            return reads.getAndIncrement()==0?initial:latest;
        }
        @Override public LocalIntentJournal openLocalJournal() throws IOException {return journal();}
        @Override public void reconcile(UUID runtime,IntentJournal.LocalBarrier head) {reconciliations.incrementAndGet();}
        @Override public boolean reconcileStagedHandle(UUID id,UUID handle) throws IOException {
            assertEquals(predecessor,id);
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            if (originalStorage == null) return false;
            Path originalHandle = originalStorage.resolve(handle.toString());
            Files.deleteIfExists(originalHandle);
            afterRemoval.run();
            afterRemoval = () -> {};
            return Files.notExists(originalHandle);
        }
    }
}
