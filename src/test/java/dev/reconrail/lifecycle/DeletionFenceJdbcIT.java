package dev.reconrail.lifecycle;

import static org.junit.jupiter.api.Assertions.*;

import com.github.kagkarlsson.scheduler.Scheduler;
import dev.reconrail.access.AccountBinder;
import dev.reconrail.access.AppPrincipal;
import dev.reconrail.access.ClosureConfirmation;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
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
import org.springframework.transaction.support.TransactionTemplate;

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

    @Test void caseCleanupBatchesChildrenAndKeepsQuotaUntilPayloadIsGone() throws Exception {
        var fixture = seed();
        var intent = fixture.caseIntent();
        var intake = UUID.randomUUID();
        var input = UUID.randomUUID();
        var workspace = fixture.workspace();
        var target = fixture.target();
        var first = Timestamp.from(REQUESTED);
        new TransactionTemplate(new DataSourceTransactionManager(owner.getDataSource())).executeWithoutResult(status -> {
            owner.update("""
                INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,
                    temporary_handle,received_bytes,slot_held)
                VALUES(?,?,?,'ACCEPTED',?,?,?,2,false)
                """, workspace, target, intake, first, first, UUID.randomUUID());
            owner.update("""
                INSERT INTO rr.input_version(workspace_id,case_id,input_version_id,ordinal,intake_id,
                    normalizer_version,provider_account,provider_sandbox,app_system,app_environment,
                    context,context_digest,validation_system_ms)
                VALUES(?,?,?,1,?,'test','acct','box','orders','sandbox','{}',?,0)
                """, workspace, target, input, intake, new byte[32]);
            owner.update("""
                INSERT INTO rr.artifact(workspace_id,case_id,input_version_id,role,raw_bytes,sha256,logical_records)
                VALUES(?,?,?,'provider',?,?,65),(?,?,?,'application',?,?,0)
                """, workspace, target, input, new byte[]{1}, new byte[32],
                workspace, target, input, new byte[]{2}, new byte[32]);
            owner.update("""
                INSERT INTO rr.provider_payment(workspace_id,case_id,input_version_id,payment_id,source_ordinal,presence)
                SELECT ?,?,?,'pi_'||id,id,'{}' FROM generate_series(1,65) id
                """, workspace, target, input);
            owner.update("""
                INSERT INTO rr.quota_allocation(workspace_id,case_id,allocation_id,resource_kind,resource_id,
                    codec_version,state,reserved_bytes,charged_bytes)
                VALUES(?,?,?,'INPUT_VERSION',?,'AccountingCodecV1','CHARGED',0,110),
                    (?,?,?,'CASE',?,'AccountingCodecV1','CHARGED',0,90)
                """, workspace, target, UUID.randomUUID(), input, workspace, target, UUID.randomUUID(), target);
            owner.update("UPDATE rr.workspace SET used_bytes=300 WHERE workspace_id=?", workspace);
            owner.update("""
                INSERT INTO rr.command_effect(account_id,account_generation,action,client_key,fingerprint_version,
                    fingerprint,effect_id,effect_kind,outcome_code)
                VALUES(?,7,'UPLOAD_INTAKE','case_upload_command','FingerprintV1',?,?,'INTAKE','ACCEPTED')
                """, fixture.account(), new byte[32], intake);
        });
        try (var journal = journal()) {
            var work = new CleanupSchedule.Work(1, intent.commandId(), 3);
            var cleanup = cleanup();
            assertEquals(DeletionCleanup.Progress.WAITING, cleanup.step(work));
            assertEquals(DenialCoordinator.Status.FENCED, new DeletionFence(maintenance, CLOCK, gate, journal)
                .deleteCase(intent, 1).status());
            assertEquals(DeletionCleanup.Progress.WAITING, cleanup.step(new CleanupSchedule.Work(1, intent.commandId(), 4)));
            owner.update("UPDATE rr.intake SET slot_held=true WHERE intake_id=?", intake);
            assertEquals(DeletionCleanup.Progress.WAITING, cleanup.step(work));
            assertEquals(65, owner.queryForObject("SELECT count(*) FROM rr.provider_payment WHERE input_version_id=?", Integer.class, input));
            // Simulate the already verified release of the staged bytes in this fixture.
            owner.update("UPDATE rr.intake SET slot_held=false WHERE intake_id=?", intake);
            assertEquals(DeletionCleanup.Progress.ADVANCED, cleanup.step(work));
            assertEquals(1, owner.queryForObject("SELECT count(*) FROM rr.provider_payment WHERE input_version_id=?", Integer.class, input));
            assertEquals(300L, usedBytes(fixture));
            assertEquals(2, owner.queryForObject("SELECT count(*) FROM rr.artifact WHERE input_version_id=?", Integer.class, input));
            for (int batch = 0; batch < 9 && !"ACTIVE_DATA_REMOVED".equals(phase(intent)); batch++) cleanup.step(work);
            assertEquals("ACTIVE_DATA_REMOVED", phase(intent));
            assertEquals(DeletionCleanup.Progress.COMPLETE, cleanup.step(work));
            assertEquals(100L, usedBytes(fixture));
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr.case_record WHERE case_id=?", Integer.class, target));
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr.command_effect WHERE effect_id=?", Integer.class, intake));
            assertEquals(1, owner.queryForObject("SELECT count(*) FROM rr.case_record WHERE case_id=?", Integer.class, fixture.sibling()));
        }
    }

    @Test void configuredSchedulerConsumesTheDurableCleanupTask() throws Exception {
        var fixture = seed();
        var intent = fixture.caseIntent();
        try (var journal = journal()) {
            var fence = new DeletionFence(maintenance, Clock.systemUTC(), gate, journal);
            assertEquals(DenialCoordinator.Status.FENCED, fence.deleteCase(intent, 1).status());
            var task = CleanupTaskConfiguration.task(cleanup());
            var scheduler = Scheduler.create(maintenance.getDataSource(), task).threads(1)
                .tableName("rr_internal.scheduled_tasks").serializer(new CleanupSchedule.Codec())
                .pollingInterval(Duration.ofMillis(100)).build();
            scheduler.start();
            try {
                long limit = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                while (cleanupCount(intent) != 0 && System.nanoTime() < limit) Thread.sleep(50);
                assertEquals(0, cleanupCount(intent));
                assertEquals("ACTIVE_DATA_REMOVED", phase(intent));
            } finally {
                scheduler.stop();
            }
        }
    }

    @Test void accountCleanupRotatesPastHeldCaseAndRetiresIdentityLast() throws Exception {
        var fixture = seed();
        var other = seed();
        var intent = fixture.accountIntent();
        var child = fixture.caseIntent();
        var childWork = new CleanupSchedule.Work(1, child.commandId(), 3);
        var blockedCase = owner.queryForObject("SELECT case_id FROM rr.case_record WHERE workspace_id=? ORDER BY case_id LIMIT 1",
            UUID.class, fixture.workspace());
        var idleCase = blockedCase.equals(fixture.target()) ? fixture.sibling() : fixture.target();
        var heldIntake = UUID.randomUUID();
        var stagedHandle = UUID.randomUUID();
        var stagedFile = Files.writeString(directory.resolve(stagedHandle.toString()), "synthetic account evidence");
        long initialStagedBytes = owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1", Long.class);
        var issuer = "https://issuer.example.test";
        var subject = UUID.randomUUID().toString();
        owner.update("INSERT INTO rr.identity_binding(issuer,subject,account_id) VALUES(?,?,?)", issuer, subject, fixture.account());
        owner.update("""
            INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,
                temporary_handle,received_bytes,slot_held,receipt_account_generation,receipt_case_generation,
                staging_incarnation,staged_charge_bytes)
            VALUES(?,?,?,'LOST',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?,1,true,7,?,?,4096)
            """, fixture.workspace(), blockedCase, heldIntake, stagedHandle,
            blockedCase.equals(fixture.target()) ? 3L : 1L, UUID.randomUUID());
        owner.update("UPDATE rr.service_admission SET staged_pairs=staged_pairs+1,staged_bytes=staged_bytes+4096 WHERE singleton=1");
        owner.update("""
            INSERT INTO rr.command_effect(account_id,account_generation,action,client_key,fingerprint_version,
                fingerprint,effect_id,effect_kind,outcome_code)
            VALUES(?,7,'CREATE_CASE','account_orphan_effect','FingerprintV1',?,?,'CASE','CREATED')
            """, fixture.account(), new byte[32], UUID.randomUUID());
        var control = new PGSimpleDataSource();
        control.setURL(System.getenv("RR_TEST_JDBC_URL"));
        control.setUser(System.getenv("RR_TEST_JDBC_USER"));
        control.setPassword(System.getenv("RR_TEST_JDBC_PASSWORD"));
        var binder = new AccountBinder(new JdbcTemplate(control), new DataSourceTransactionManager(control));
        AppPrincipal previous = binder.resolve(issuer, subject, REQUESTED, REQUESTED, null);
        assertEquals(fixture.account(), previous.accountId());
        try (var journal = journal()) {
            var ownSession = seedSession(fixture.account() + ":7");
            var otherSession = seedSession(other.account() + ":7");
            var fence = new DeletionFence(maintenance, CLOCK, gate, journal);
            assertEquals(DenialCoordinator.Status.FENCED, fence.deleteCase(child, 1).status());
            assertEquals(DenialCoordinator.Status.FENCED, fence.closeAccount(intent).status());
            var work = new CleanupSchedule.Work(1, intent.commandId(), 7);
            var cleanup = new DeletionCleanup(new JdbcTemplate(maintenance.getDataSource()), maintenance, gate, () -> null, handle -> {
                assertEquals(stagedHandle, handle);
                try {
                    Files.deleteIfExists(stagedFile);
                    return Files.notExists(stagedFile);
                } catch (IOException failure) {
                    throw new AssertionError(failure);
                }
            });
            assertEquals(DeletionCleanup.Progress.ADVANCED, cleanup.step(work));
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr_internal.spring_session WHERE primary_id=?", Integer.class, ownSession));
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr_internal.spring_session_attributes WHERE session_primary_id=?", Integer.class, ownSession));
            assertEquals(1, owner.queryForObject("SELECT count(*) FROM rr_internal.spring_session WHERE primary_id=?", Integer.class, otherSession));
            assertEquals(DeletionCleanup.Progress.WAITING, cleanup.step(work));
            assertEquals(DeletionCleanup.Progress.WAITING, cleanup.step(childWork));
            assertEquals("CLEANING", phase(intent));
            assertThrows(RuntimeException.class, () -> binder.resolve(issuer, subject, REQUESTED, REQUESTED, null));
            assertEquals(DeletionCleanup.Progress.ADVANCED, cleanup.step(work));
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr.case_record WHERE case_id=?", Integer.class, idleCase));
            assertEquals(1, owner.queryForObject("SELECT count(*) FROM rr.case_record WHERE case_id=?", Integer.class, blockedCase));
            assertEquals(1, owner.queryForObject("SELECT count(*) FROM rr.identity_binding WHERE account_id=?", Integer.class, fixture.account()));
            assertTrue(Files.exists(stagedFile));
            // Supply the same-incarnation evidence to the isolated fixture before retry.
            owner.update("UPDATE rr.intake SET staging_incarnation=? WHERE intake_id=?", gate.workIncarnation(), heldIntake);
            drain(cleanup, work);
            assertTrue(Files.notExists(stagedFile));
            assertEquals(initialStagedBytes, owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1", Long.class));
            assertEquals("CLOSED", accountState(fixture));
            assertEquals("ACTIVE_DATA_REMOVED", phase(intent));
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr.workspace WHERE account_id=?", Integer.class, fixture.account()));
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr.command_effect WHERE account_id=?", Integer.class, fixture.account()));
            assertEquals("ACTIVE", accountState(other));
            assertEquals(DeletionCleanup.Progress.COMPLETE, cleanup.step(childWork));
            assertEquals("ACTIVE_DATA_REMOVED", phase(child));
            assertEquals(DeletionCleanup.Progress.COMPLETE, cleanup.step(work));

            assertThrows(IllegalArgumentException.class, () -> binder.resolve(issuer, subject, REQUESTED, REQUESTED, previous));
            AppPrincipal registered = binder.resolve(issuer, subject, REQUESTED, REQUESTED, null);
            assertNotEquals(previous.accountId(), registered.accountId());
            assertNotEquals(previous.workspaceId(), registered.workspaceId());
            assertEquals(0, owner.queryForObject("SELECT count(*) FROM rr.case_record WHERE workspace_id=?", Integer.class, registered.workspaceId()));
        }
    }

    @Test void caseDeleteTransportReconcilesAnExactCommandAfterPayloadRemoval() throws Exception {
        var target = seed();
        var neighbor = seed();
        var principal = new AppPrincipal(target.account(), target.workspace(), 7, REQUESTED, REQUESTED, REQUESTED);
        var foreign = new AppPrincipal(neighbor.account(), neighbor.workspace(), 7, REQUESTED, REQUESTED, REQUESTED);
        var actor = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
            principal, null, java.util.List.of());
        var neighborActor = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
            foreign, null, java.util.List.of());
        String path = "/api/v1/cases/" + target.target() + "/deletions";
        String tag = "\"case-" + target.target() + "-1\"";
        String key = "case_delete_transport_001";
        String body = "{\"expectedGeneration\":\"3\",\"confirm\":true}";
        try (var journal = journal()) {
            var commands = new CaseDeletionCommands(maintenance, CLOCK, gate, journal);
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new CaseDeletionEndpoints(commands)).build();
            var wrongOwner = mvc.perform(postDelete(path, key, tag, body).principal(neighborActor)).andReturn().getResponse();
            assertEquals(404, wrongOwner.getStatus());
            assertEquals(428, mvc.perform(postDelete(path, key, null, body).principal(actor)).andReturn().getResponse().getStatus());
            assertEquals(412, mvc.perform(postDelete(path, key, "\"case-" + target.target() + "-2\"", body).principal(actor))
                .andReturn().getResponse().getStatus());
            assertEquals(0, journal.readLocalBarrier().sequence());
            var accepted = mvc.perform(postDelete(path, key, tag, body).principal(actor)).andReturn().getResponse();
            assertEquals(202, accepted.getStatus());
            var operationUrl = accepted.getHeader("Location");
            assertNotNull(operationUrl);
            var operationId = UUID.fromString(operationUrl.substring(operationUrl.lastIndexOf('/') + 1));
            assertEquals("FENCED", commands.operation(principal, operationId).phase());
            assertEquals(404, mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get(operationUrl).principal(neighborActor)).andReturn().getResponse().getStatus());
            drain(cleanup(), new CleanupSchedule.Work(1, operationId, 3));
            assertEquals("ACTIVE_DATA_REMOVED", commands.operation(principal, operationId).phase());
            assertEquals(operationId, commands.command(principal, key).effectId());
            assertEquals(200, mvc.perform(postDelete(path, key, tag, body).principal(actor)).andReturn().getResponse().getStatus());
            assertEquals(409, mvc.perform(postDelete(path, key, tag, "{\"expectedGeneration\":\"4\",\"confirm\":true}")
                .principal(actor)).andReturn().getResponse().getStatus());
            assertEquals(1, journal.readLocalBarrier().sequence());
        }
    }

    @Test void closureConsumesConfirmationOnceAndPersistsOnlyReceiptDigest() throws Exception {
        var fixture = seed();
        var neighbor = seed();
        var principal = new AppPrincipal(fixture.account(), fixture.workspace(), 7, REQUESTED, REQUESTED, REQUESTED);
        var foreign = new AppPrincipal(neighbor.account(), neighbor.workspace(), 7, REQUESTED, REQUESTED, REQUESTED);
        var proof = new ClosureConfirmation(UUID.randomUUID(), fixture.account(), 7, REQUESTED,
            ClosureConfirmation.randomSecret());
        var expired = new ClosureConfirmation(UUID.randomUUID(), fixture.account(), 7, REQUESTED.minusSeconds(300),
            ClosureConfirmation.randomSecret());
        String key = "account_closure_probe_001";
        try (var journal = journal()) {
            var commands = new AccountClosureCommands(maintenance, CLOCK, gate, journal);
            assertEquals(403, assertThrows(CaseDeletionCommands.Problem.class,
                () -> commands.close(principal, expired, expired.secret(), 7, key)).status);
            assertEquals(403, assertThrows(CaseDeletionCommands.Problem.class,
                () -> commands.close(foreign, proof, proof.secret(), 7, key)).status);
            assertEquals(0, journal.readLocalBarrier().sequence());

            var actor = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
                principal, null, java.util.List.of());
            var session = new org.springframework.mock.web.MockHttpSession();
            session.setAttribute("rr.closure.confirmation", proof);
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders
                .standaloneSetup(new AccountClosureEndpoints(commands)).build();
            var accepted = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/api/v1/account/closures").contentType("application/json").header("Command-Key", key)
                .session(session).principal(actor).content("""
                    {"closureConfirmation":"%s","expectedGeneration":"7","confirm":true}
                    """.formatted(proof.secret()))).andReturn().getResponse();
            assertEquals(202, accepted.getStatus());
            assertTrue(session.isInvalid());
            assertEquals("no-store", accepted.getHeader("Cache-Control"));
            var body = new tools.jackson.databind.json.JsonMapper().readTree(accepted.getContentAsString());
            assertEquals(proof.id().toString(), body.path("operation").path("id").asString());
            var receipt = body.path("statusReceipt").asString();
            assertNotNull(receipt);
            var digest = AccountClosureCommands.digest(receipt);
            assertNotNull(digest);
            assertArrayEquals(digest, owner.queryForObject("SELECT receipt_sha256 FROM rr.deletion_operation WHERE operation_id=?",
                byte[].class, proof.id()));
            assertEquals("FENCED", commands.status(digest).phase());
            var receiptStatus = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/api/v1/closure-status").contentType("application/json")
                .content("{\"receipt\":\"" + receipt + "\"}")).andReturn().getResponse();
            assertEquals(200, receiptStatus.getStatus());
            assertEquals("no-store", receiptStatus.getHeader("Cache-Control"));
            var publicStatus = new tools.jackson.databind.json.JsonMapper().readTree(receiptStatus.getContentAsString());
            assertEquals("FENCED", publicStatus.path("phase").asString());
            assertEquals(java.util.Set.of("id", "phase", "deadlineBase", "retentionBreach"), publicStatus.propertyNames());
            assertEquals(404, assertThrows(CaseDeletionCommands.Problem.class,
                () -> commands.status(AccountClosureCommands.digest(ClosureConfirmation.randomSecret()))).status);
            var replay = commands.close(principal, proof, proof.secret(), 7, key);
            assertTrue(replay.replay());
            assertNull(replay.accepted().statusReceipt());
            assertEquals(403, assertThrows(CaseDeletionCommands.Problem.class,
                () -> commands.close(principal, proof, proof.secret(), 7, "account_closure_probe_002")).status);
            assertEquals(1, journal.readLocalBarrier().sequence());
            assertEquals(404, assertThrows(CaseDeletionCommands.Problem.class, () -> commands.command(principal, key)).status);
            assertEquals("ACTIVE", owner.queryForObject("SELECT state FROM rr.account WHERE account_id=?",
                String.class, neighbor.account()));
        }
    }

    @Test void closureReceiptSurvivesTheNormalWindowUntilRetirementIsVerified() throws Exception {
        var fixture = seed();
        var principal = new AppPrincipal(fixture.account(), fixture.workspace(), 7, REQUESTED, REQUESTED, REQUESTED);
        var proof = new ClosureConfirmation(UUID.randomUUID(), fixture.account(), 7, REQUESTED,
            ClosureConfirmation.randomSecret());
        try (var journal = journal()) {
            var active = new AccountClosureCommands(maintenance, CLOCK, gate, journal);
            var accepted = active.close(principal, proof, proof.secret(), 7, "account_retention_probe_01");
            var digest = AccountClosureCommands.digest(accepted.accepted().statusReceipt());

            var beforeDeadline = new AccountClosureCommands(maintenance,
                Clock.offset(CLOCK, Duration.ofDays(31).minusNanos(1_000)), gate, journal);
            assertFalse(beforeDeadline.status(digest).retentionBreach());
            var onDeadline = new AccountClosureCommands(maintenance, Clock.offset(CLOCK, Duration.ofDays(31)), gate, journal);
            assertTrue(onDeadline.status(digest).retentionBreach());

            var pastWindow = new AccountClosureCommands(maintenance, Clock.offset(CLOCK, Duration.ofDays(35)), gate, journal);
            var unresolved = pastWindow.status(digest);
            assertEquals("FENCED", unresolved.phase());
            assertTrue(unresolved.retentionBreach());
            assertNull(unresolved.retiredAt());
            assertFalse(owner.queryForObject("SELECT payload_retirement_verified FROM rr.suppression WHERE operation_id=?",
                Boolean.class, proof.id()));

            // Synthetic input to the status boundary. Physical verification belongs to the recovery adapter.
            owner.update("UPDATE rr.suppression SET payload_retirement_verified=true WHERE operation_id=?", proof.id());
            assertFalse(onDeadline.status(digest).retentionBreach());
            assertEquals(404, assertThrows(CaseDeletionCommands.Problem.class, () -> pastWindow.status(digest)).status);
        }
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder postDelete(
            String path, String key, String tag, String body) {
        var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(path)
            .contentType("application/json").header("Command-Key", key).content(body);
        if (tag != null) request.header("If-Match", tag);
        return request;
    }

    @Test void parentKeepsAChildWithUnknownJournalOutcomeUntilItsOwnFenceConfirms() throws Exception {
        var fixture = seed();
        var child = fixture.caseIntent();
        var account = fixture.accountIntent();
        try (var journal = journal()) {
            var failOnce = new AtomicBoolean(true);
            var flaky = new IntentJournal() {
                @Override public AppendReceipt putIntent(JournalIntent intent) throws IOException {
                    if (intent.commandId().equals(child.commandId()) && failOnce.getAndSet(false)) {
                        throw new IOException("TEST_CHILD_JOURNAL_UNKNOWN");
                    }
                    return journal.putIntent(intent);
                }
                @Override public Optional<JournalIntent> getIntent(UUID id) { return journal.getIntent(id); }
                @Override public LocalBarrier readLocalBarrier() { return journal.readLocalBarrier(); }
            };
            var fence = new DeletionFence(maintenance, CLOCK, gate, flaky);
            assertEquals(DenialCoordinator.Status.JOURNAL_UNKNOWN, fence.deleteCase(child, 1).status());
            assertEquals(DenialCoordinator.Status.FENCED, fence.closeAccount(account).status());
            var work = new CleanupSchedule.Work(1, account.commandId(), 7);
            var cleanup = cleanup();
            assertEquals(DeletionCleanup.Progress.ADVANCED, cleanup.step(work));
            assertEquals(DeletionCleanup.Progress.WAITING, cleanup.step(work));
            assertEquals("DENY_PENDING", caseState(fixture));
            assertEquals("PREPARING", phase(child));
            assertEquals("CLOSING", accountState(fixture));

            assertEquals(DenialCoordinator.Status.FENCED, fence.deleteCase(child, 1).status());
            drain(cleanup, work);
            assertEquals("ACTIVE_DATA_REMOVED", phase(account));
            assertEquals(DeletionCleanup.Progress.COMPLETE, cleanup.step(new CleanupSchedule.Work(1, child.commandId(), 3)));
            assertEquals("ACTIVE_DATA_REMOVED", phase(child));
        }
    }

    private static void drain(DeletionCleanup cleanup, CleanupSchedule.Work work) {
        for (int batch = 0; batch < 12; batch++) {
            if (cleanup.step(work) == DeletionCleanup.Progress.COMPLETE) return;
        }
        fail("fenced account did not finish after its bounded synthetic batches");
    }

    @Test void runningSlotNeedsLiveIncarnationAndActualHolderExit() throws Exception {
        var fixture = seed();
        var intent = fixture.caseIntent();
        var runtime = UUID.randomUUID();
        var workspace = fixture.workspace();
        var target = fixture.target();
        var run = UUID.randomUUID();
        var token = UUID.randomUUID();
        var input = UUID.randomUUID();
        var intake = UUID.randomUUID();
        var allocation = UUID.randomUUID();
        new TransactionTemplate(new DataSourceTransactionManager(owner.getDataSource())).executeWithoutResult(status -> {
            owner.update("INSERT INTO rr.runtime_incarnation(runtime_id,state) VALUES(?,'EXITED')", runtime);
            owner.update("""
                INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,
                    temporary_handle,received_bytes,slot_held)
                VALUES(?,?,?,'ACCEPTED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?,2,false)
                """, workspace, target, intake, UUID.randomUUID());
            owner.update("""
                INSERT INTO rr.input_version(workspace_id,case_id,input_version_id,ordinal,intake_id,normalizer_version,
                    provider_account,provider_sandbox,app_system,app_environment,context,context_digest,validation_system_ms)
                VALUES(?,?,?,1,?,'test','acct','box','orders','sandbox','{}',?,0)
                """, workspace, target, input, intake, new byte[32]);
            for (String role : new String[]{"provider", "application"}) {
                owner.update("""
                    INSERT INTO rr.artifact(workspace_id,case_id,input_version_id,role,raw_bytes,sha256,logical_records)
                    VALUES(?,?,?,?,?,?,0)
                    """, workspace, target, input, role, new byte[]{1}, new byte[32]);
            }
            owner.update("""
                INSERT INTO rr.quota_allocation(workspace_id,case_id,allocation_id,resource_kind,resource_id,
                    codec_version,state,reserved_bytes,charged_bytes)
                VALUES(?,?,?,'ANALYSIS_RESULT',?,'AccountingCodecV1','RESERVED',64,0)
                """, workspace, target, allocation, run);
            owner.update("""
                INSERT INTO rr.analysis_run(workspace_id,case_id,run_id,input_id,rule_version,currency_version,
                    normalizer_version,config,config_digest,reference_at,requested_at,deadline_at,operational_phase,
                    result_reservation_id,validation_system_ms)
                VALUES(?,?,?,?,'test','test','test','{}',?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'RUNNING',?,0)
                """, workspace, target, run, input, new byte[32], allocation);
            owner.update("""
                INSERT INTO rr.run_attempt(workspace_id,case_id,run_id,attempt_no,attempt_token,runtime_id,state,started_at,output_bytes)
                VALUES(?,?,?,1,?,?,'RUNNING',CURRENT_TIMESTAMP,0)
                """, workspace, target, run, token, runtime);
            owner.update("""
                INSERT INTO rr.case_execution_slot(workspace_id,case_id,owner_run_id,owner_attempt_no,runtime_id,token,held_since)
                VALUES(?,?,?,1,?,?,CURRENT_TIMESTAMP)
                """, workspace, target, run, runtime, token);
            owner.update("UPDATE rr.workspace SET nonterminal_runs=1,reserved_bytes=64 WHERE workspace_id=?", workspace);
            owner.update("UPDATE rr.service_admission SET nonterminal_runs=nonterminal_runs+1 WHERE singleton=1");
        });
        var jdbc = new JdbcTemplate(maintenance.getDataSource());
        var work = new CleanupSchedule.Work(1, intent.commandId(), 3);
        var cleanup = new DeletionCleanup(jdbc, maintenance, gate, () -> runtime, ignored -> false);
        try (var journal = journal(); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var worker = executor.submit(() -> {
                try (var hold = gate.holdWork(intent.scope(), new JdbcAuthorityProbe(jdbc, maintenance))) {
                    entered.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS));
                }
                return null;
            });
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                assertEquals(DenialCoordinator.Status.FENCED, new DeletionFence(maintenance, CLOCK, gate, journal)
                    .deleteCase(intent, 1).status());
                assertEquals(DeletionCleanup.Progress.WAITING, cleanup.step(work));
                assertEquals(run, owner.queryForObject("SELECT owner_run_id FROM rr.case_execution_slot WHERE case_id=?", UUID.class, target));
            } finally {
                release.countDown();
            }
            worker.get(4, TimeUnit.SECONDS);
            assertEquals(DeletionCleanup.Progress.WAITING, cleanup().step(work));
            assertEquals(DeletionCleanup.Progress.ADVANCED, cleanup.step(work));
            assertEquals("SUPPRESSED", owner.queryForObject("SELECT operational_phase FROM rr.analysis_run WHERE run_id=?", String.class, run));
            assertNull(owner.queryForObject("SELECT owner_run_id FROM rr.case_execution_slot WHERE case_id=?", UUID.class, target));
            assertEquals(0L, owner.queryForObject("SELECT nonterminal_runs FROM rr.workspace WHERE workspace_id=?", Long.class, workspace));
            assertEquals(64L, owner.queryForObject("SELECT reserved_bytes FROM rr.workspace WHERE workspace_id=?", Long.class, workspace));
            for (int step = 0; step < 10 && !"ACTIVE_DATA_REMOVED".equals(phase(intent)); step++) cleanup.step(work);
            assertEquals("ACTIVE_DATA_REMOVED", phase(intent));
            assertEquals(0L, owner.queryForObject("SELECT reserved_bytes FROM rr.workspace WHERE workspace_id=?", Long.class, workspace));
        }
    }

    @Test void stagedCleanupReleasesThePersistedChargeOnlyAfterConfirmedRemoval() throws Exception {
        var fixture = seed();
        var intent = fixture.caseIntent();
        var intake = UUID.randomUUID();
        var handle = UUID.randomUUID();
        var file = Files.writeString(directory.resolve(handle.toString()), "synthetic");
        var before = owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1", Long.class);
        owner.update("""
            INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,temporary_handle,
                received_bytes,slot_held,receipt_account_generation,receipt_case_generation,staging_incarnation,staged_charge_bytes)
            VALUES(?,?,?,'LOST',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,?,1,true,7,3,?,4096)
            """, fixture.workspace(), fixture.target(), intake, handle, UUID.randomUUID());
        owner.update("UPDATE rr.service_admission SET staged_pairs=staged_pairs+1,staged_bytes=staged_bytes+4096 WHERE singleton=1");
        var firstRemoval = new AtomicBoolean(true);
        var cleanup = new DeletionCleanup(new JdbcTemplate(maintenance.getDataSource()), maintenance, gate, () -> null, id -> {
            assertEquals(handle, id);
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            try {
                Files.deleteIfExists(file);
                return !firstRemoval.getAndSet(false);
            } catch (IOException failure) {
                throw new AssertionError(failure);
            }
        });
        try (var journal = journal()) {
            assertEquals(DenialCoordinator.Status.FENCED, new DeletionFence(maintenance, CLOCK, gate, journal)
                .deleteCase(intent, 1).status());
            var work = new CleanupSchedule.Work(1, intent.commandId(), 3);
            assertEquals(DeletionCleanup.Progress.WAITING, cleanup.step(work));
            assertTrue(Files.exists(file));
            owner.update("UPDATE rr.intake SET staging_incarnation=? WHERE intake_id=?", gate.workIncarnation(), intake);
            assertEquals(DeletionCleanup.Progress.WAITING, cleanup.step(work));
            assertTrue(Files.notExists(file));
            assertEquals(before + 4096, owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1", Long.class));
            assertEquals(DeletionCleanup.Progress.ADVANCED, cleanup.step(work));
            assertFalse(owner.queryForObject("SELECT slot_held FROM rr.intake WHERE intake_id=?", Boolean.class, intake));
            assertEquals(before, owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1", Long.class));
            for (int step = 0; step < 5 && !"ACTIVE_DATA_REMOVED".equals(phase(intent)); step++) cleanup.step(work);
            assertEquals("ACTIVE_DATA_REMOVED", phase(intent));
            assertEquals(before, owner.queryForObject("SELECT staged_bytes FROM rr.service_admission WHERE singleton=1", Long.class));
        }
    }

    private String seedSession(String principal) {
        String id = UUID.randomUUID().toString();
        owner.update("""
            INSERT INTO rr_internal.spring_session(primary_id,session_id,creation_time,last_access_time,max_inactive_interval,expiry_time,principal_name)
            VALUES(?,?,0,0,1800,1800000,?)
            """, id, UUID.randomUUID().toString(), principal);
        owner.update("INSERT INTO rr_internal.spring_session_attributes VALUES(?,'synthetic',?)", id, new byte[]{1});
        return id;
    }

    private DeletionCleanup cleanup() {
        return new DeletionCleanup(new JdbcTemplate(maintenance.getDataSource()), maintenance, gate, () -> null, ignored -> false);
    }

    private long usedBytes(Fixture fixture) {
        return owner.queryForObject("SELECT used_bytes FROM rr.workspace WHERE workspace_id=?", Long.class, fixture.workspace());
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
