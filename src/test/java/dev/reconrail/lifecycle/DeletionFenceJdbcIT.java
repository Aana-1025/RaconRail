package dev.reconrail.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;

@EnabledIfEnvironmentVariable(named = "RR_REPLAY_TESTS", matches = "1")
class DeletionFenceJdbcIT {
    private static final Instant REQUESTED = Instant.parse("2026-12-01T05:00:00.123456Z");
    private static final Instant DEADLINE = REQUESTED.minusSeconds(1);
    private static final Clock CLOCK = Clock.fixed(REQUESTED, ZoneOffset.UTC);
    private final JdbcTemplate owner = new JdbcTemplate(source("OWNER"));
    private final DataSourceTransactionManager maintenance = new DataSourceTransactionManager(source("MAINTENANCE"));
    private final IoGate gate = new IoGate();
    @TempDir Path directory;

    @Test void caseWaitsForActualWriterAndOnlyFencesTheExactGeneration() throws Exception {
        var fixture = seed();
        var intent = fixture.caseIntent();
        try (var journal = journal(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var fence = new DeletionFence(maintenance, CLOCK, gate, journal);
            assertThrows(IllegalStateException.class, () -> fence.deleteCase(intent, 2));
            assertEquals("ARCHIVED", caseState(fixture));
            assertEquals(0, journal.readLocalBarrier().sequence());
            assertEquals(0, operationCount(intent));

            var held = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var writer = executor.submit(() -> {
                gate.withShared(intent.scope(), () -> {
                    held.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                });
                return null;
            });
            try {
                assertTrue(held.await(4, TimeUnit.SECONDS));
                assertEquals(DenialCoordinator.Status.DRAIN_PENDING, fence.deleteCase(intent, 1).status());
                assertEquals("DENY_PENDING", caseState(fixture));
                assertEquals(3, caseGeneration(fixture));
                assertEquals(0, journal.readLocalBarrier().sequence());
                assertEquals(0, cleanupCount(intent));
                assertThrows(IoGate.AuthorityDeniedException.class, () -> gate.withShared(intent.scope(), () -> fail()));
            } finally {
                release.countDown();
            }
            writer.get(4, TimeUnit.SECONDS);

            var conflict = new JournalIntent(UUID.randomUUID(), intent.scope(), REQUESTED, DEADLINE,
                intent.fingerprint(), "another_delete_command", "FingerprintV1", null);
            assertThrows(IllegalStateException.class, () -> fence.deleteCase(conflict, 2));
            assertEquals(0, operationCount(conflict));
            assertEquals(0, journal.readLocalBarrier().sequence());

            assertEquals(DenialCoordinator.Status.FENCED, fence.deleteCase(intent, 1).status());
            assertEquals("DELETING", caseState(fixture));
            assertEquals(4, caseGeneration(fixture));
            assertFenced(intent, 1);
            assertEquals("ACTIVE", owner.queryForObject("SELECT state FROM rr.case_record WHERE case_id=?",
                String.class, fixture.sibling()));
            assertEquals("ACTIVE", accountState(fixture));
            var probe = new JdbcAuthorityProbe(new JdbcTemplate(maintenance.getDataSource()), maintenance);
            assertThrows(JdbcAuthorityProbe.NotCurrent.class, () -> probe.requireCurrent(intent.scope()));
            assertThrows(JdbcAuthorityProbe.NotCurrent.class, () -> probe.requireCurrent(
                AuthorityScope.caseScope(fixture.account(), 7, fixture.workspace(), fixture.target(), 4)));
            assertEquals(DenialCoordinator.Status.FENCED, fence.deleteCase(intent, 1).status());
            assertEquals(1, journal.readLocalBarrier().sequence());
            assertEquals(4, caseGeneration(fixture));
            assertFenced(intent, 1);
        }
    }

    @Test void failedFenceCommitRollsBackTheAlreadyInsertedTaskAndRetriesSameIntent() throws Exception {
        var fixture = seed();
        var intent = fixture.caseIntent();
        var rejectCommit = new AtomicBoolean(true);
        var failing = new DataSourceTransactionManager(source("MAINTENANCE")) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                var active = new JdbcTemplate(getDataSource());
                boolean taskInserted = active.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM rr_internal.scheduled_tasks WHERE task_name=? AND task_instance=?)
                    """, Boolean.class, CleanupSchedule.TASK.getTaskName(), intent.commandId().toString());
                if (taskInserted && rejectCommit.getAndSet(false)) {
                    super.doRollback(status);
                    throw new TransactionSystemException("TEST_FENCE_COMMIT_ROLLED_BACK");
                }
                super.doCommit(status);
            }
        };
        try (var journal = journal()) {
            var fence = new DeletionFence(failing, CLOCK, gate, journal);
            var outcome = fence.deleteCase(intent, 1);
            assertEquals(DenialCoordinator.Status.FENCE_FAILED, outcome.status());
            assertEquals(1, outcome.receipt().sequence());
            assertEquals("DENY_PENDING", caseState(fixture));
            assertEquals(3, caseGeneration(fixture));
            assertEquals("PREPARING", phase(intent));
            assertEquals(0, cleanupCount(intent));
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr.suppression WHERE operation_id=?", Integer.class,
                intent.commandId()));
            assertThrows(IoGate.AuthorityDeniedException.class, () -> gate.withShared(intent.scope(), () -> fail()));
            assertEquals(DenialCoordinator.Status.FENCED, fence.deleteCase(intent, 1).status());
            assertEquals(1, journal.readLocalBarrier().sequence());
            assertFenced(intent, 1);
        }
    }

    @Test void unknownJournalResultKeepsPendingAndAccountFenceRevokesEveryCase() throws Exception {
        var fixture = seed();
        var intent = fixture.accountIntent();
        try (var journal = journal()) {
            var loseAcknowledgement = new AtomicBoolean(true);
            var flaky = new IntentJournal() {
                @Override public AppendReceipt putIntent(JournalIntent record) throws IOException {
                    var receipt = journal.putIntent(record);
                    if (loseAcknowledgement.getAndSet(false)) throw new IOException("TEST_LOST_JOURNAL_ACK");
                    return receipt;
                }
                @Override public Optional<JournalIntent> getIntent(UUID id) { return journal.getIntent(id); }
                @Override public LocalBarrier readLocalBarrier() { return journal.readLocalBarrier(); }
            };
            var fence = new DeletionFence(maintenance, CLOCK, gate, flaky);
            assertEquals(DenialCoordinator.Status.JOURNAL_UNKNOWN, fence.closeAccount(intent).status());
            assertEquals("DENY_PENDING", accountState(fixture));
            assertEquals("PREPARING", phase(intent));
            assertEquals(1, journal.readLocalBarrier().sequence());
            assertEquals(0, cleanupCount(intent));
            assertEquals(DenialCoordinator.Status.FENCED, fence.closeAccount(intent).status());
            assertEquals("CLOSING", accountState(fixture));
            assertEquals(8, owner.queryForObject("SELECT generation FROM rr.account WHERE account_id=?",
                Long.class, fixture.account()));
            assertArrayEquals(intent.receiptSha256(), owner.queryForObject(
                "SELECT receipt_sha256 FROM rr.deletion_operation WHERE operation_id=?", byte[].class, intent.commandId()));
            assertThrows(IoGate.AuthorityDeniedException.class, () -> gate.withShared(fixture.caseIntent().scope(), () -> fail()));
            assertThrows(IllegalStateException.class, () -> fence.deleteCase(fixture.caseIntent(), 1));
            assertEquals(1, journal.readLocalBarrier().sequence());
            assertFenced(intent, 1);
        }
    }

    private void assertFenced(JournalIntent intent, long sequence) {
        assertEquals("FENCED", phase(intent));
        assertEquals(sequence, owner.queryForObject("""
            SELECT journal_sequence FROM rr.deletion_operation WHERE operation_id=? AND fenced_commit_known
            """, Long.class, intent.commandId()));
        assertEquals(DEADLINE, owner.queryForObject("SELECT deny_from FROM rr.suppression WHERE operation_id=?",
            Timestamp.class, intent.commandId()).toInstant());
        assertEquals(1, cleanupCount(intent));
        byte[] data = owner.queryForObject("""
            SELECT task_data FROM rr_internal.scheduled_tasks WHERE task_name=? AND task_instance=?
            """, byte[].class, CleanupSchedule.TASK.getTaskName(), intent.commandId().toString());
        assertEquals(new CleanupSchedule.Work(1, intent.commandId(), intent.scope().resourceGeneration()),
            new CleanupSchedule.Codec().deserialize(CleanupSchedule.Work.class, data));
    }

    private Fixture seed() {
        var fixture = new Fixture(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        owner.update("INSERT INTO rr.account(account_id,state,generation) VALUES(?,'ACTIVE',7)", fixture.account());
        owner.update("INSERT INTO rr.workspace(workspace_id,account_id) VALUES(?,?)", fixture.workspace(), fixture.account());
        owner.update("""
            INSERT INTO rr.case_record(workspace_id,case_id,state,generation,provider_namespace,app_namespace)
            VALUES (?,?,'ARCHIVED',3,'{}','{}'),(?,?,'ACTIVE',1,'{}','{}')
            """, fixture.workspace(), fixture.target(), fixture.workspace(), fixture.sibling());
        return fixture;
    }

    private record Fixture(UUID account, UUID workspace, UUID target, UUID sibling) {
        JournalIntent caseIntent() {
            return new JournalIntent(UUID.randomUUID(), AuthorityScope.caseScope(account, 7, workspace, target, 3),
                REQUESTED, DEADLINE, new byte[32], "case_delete_test_command", "FingerprintV1", null);
        }
        JournalIntent accountIntent() {
            return new JournalIntent(UUID.randomUUID(), AuthorityScope.account(account, 7),
                REQUESTED, DEADLINE, new byte[32], "account_close_test_command", "FingerprintV1", new byte[32]);
        }
    }

    private LocalIntentJournal journal() throws IOException {
        var name = "fence-fixture-key";
        return new LocalIntentJournal(directory.resolve("fence.rrj"),
            Map.of(name, new SecretKeySpec(new byte[32], "HmacSHA256")), name);
    }

    private String caseState(Fixture fixture) {
        return owner.queryForObject("SELECT state FROM rr.case_record WHERE case_id=?", String.class, fixture.target());
    }

    private long caseGeneration(Fixture fixture) {
        return owner.queryForObject("SELECT generation FROM rr.case_record WHERE case_id=?", Long.class, fixture.target());
    }

    private String accountState(Fixture fixture) {
        return owner.queryForObject("SELECT state FROM rr.account WHERE account_id=?", String.class, fixture.account());
    }

    private String phase(JournalIntent intent) {
        return owner.queryForObject("SELECT phase FROM rr.deletion_operation WHERE operation_id=?", String.class, intent.commandId());
    }

    private int operationCount(JournalIntent intent) {
        return owner.queryForObject("SELECT count(*) FROM rr.deletion_operation WHERE operation_id=?", Integer.class, intent.commandId());
    }

    private int cleanupCount(JournalIntent intent) {
        return owner.queryForObject("SELECT count(*) FROM rr_internal.scheduled_tasks WHERE task_name=? AND task_instance=?",
            Integer.class, CleanupSchedule.TASK.getTaskName(), intent.commandId().toString());
    }

    private static PGSimpleDataSource source(String role) {
        var source = new PGSimpleDataSource();
        source.setURL(System.getenv("RR_TEST_JDBC_URL"));
        source.setUser(System.getenv("RR_TEST_" + role + "_USER"));
        source.setPassword(System.getenv("RR_TEST_" + role + "_PASSWORD"));
        return source;
    }
}
