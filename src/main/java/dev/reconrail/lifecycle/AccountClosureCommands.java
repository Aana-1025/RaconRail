package dev.reconrail.lifecycle;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.reconrail.access.AppPrincipal;
import dev.reconrail.access.ClosureConfirmation;
import dev.reconrail.evidence.codec.CanonicalCodec;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

import static dev.reconrail.lifecycle.CaseDeletionCommands.problem;

@Service
@Profile("auth")
final class AccountClosureCommands {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Accepted(CaseDeletionCommands.Operation operation, String statusReceipt) {
        @Override public String toString() { return "ClosureAccepted"; }
    }
    record Result(Accepted accepted, boolean replay) { }
    private record Saved(JournalIntent intent, boolean fenced, CaseDeletionCommands.Operation operation) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate reads;
    private final Clock clock;
    private final DeletionFence fence;

    @Autowired
    AccountClosureCommands(@Qualifier("maintenanceTransactions") DataSourceTransactionManager manager,
            Clock clock, IoGate gate, ObjectProvider<IndependentDeletionJournal> journal) {
        this(manager, clock, gate, journal.getIfAvailable());
    }

    AccountClosureCommands(DataSourceTransactionManager manager, Clock clock, IoGate gate, IntentJournal journal) {
        jdbc = new JdbcTemplate(manager.getDataSource());
        reads = new TransactionTemplate(manager);
        reads.setTimeout(5);
        this.clock = clock;
        fence = journal == null ? null : new DeletionFence(manager, clock, gate, journal);
    }

    Result close(AppPrincipal owner, ClosureConfirmation proof, String confirmation, long expected, String key) {
        CaseDeletionCommands.requireKey(key);
        if (proof == null || !proof.belongsTo(owner) || !proof.matches(confirmation) || expected != owner.generation()) {
            throw freshProof();
        }
        byte[] fingerprint = sha(CanonicalCodec.encode("rr.command.v1", "Command:CLOSE_ACCOUNT", Map.of(
            "accountId", owner.accountId().toString(), "accountGeneration", Long.toString(owner.generation()),
            "apiVersion", "v1", "action", "CLOSE_ACCOUNT", "closureConfirmationIntentId", proof.id().toString(),
            "expectedGeneration", Long.toString(expected), "confirm", true)));
        Saved existing = lookup(owner, key);
        if (existing != null && existing.fenced()) return replay(existing, fingerprint);
        if (existing != null) requireExact(existing, fingerprint);
        else if (!proof.current(owner, clock.instant())) throw freshProof();
        if (fence == null) throw problem(503, "dependency_unavailable");

        // The confirmation ID is the operation PK. A new key cannot consume it twice.
        String receipt = existing == null ? ClosureConfirmation.randomSecret() : null;
        var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        var intent = existing != null ? existing.intent() : new JournalIntent(proof.id(),
            AuthorityScope.account(owner.accountId(), owner.generation()), now, now, fingerprint, key,
            "FingerprintV1", digest(receipt));
        try {
            var outcome = fence.closeAccount(intent, () -> {
                if (!proof.current(owner, clock.instant())) throw freshProof();
            });
            if (outcome.status() != DenialCoordinator.Status.FENCED) throw pending();
            Saved committed;
            try { committed = lookup(owner, key); }
            catch (CaseDeletionCommands.Problem unavailable) { throw pending(); }
            if (committed == null || !committed.fenced()) throw pending();
            requireExact(committed, fingerprint);
            return new Result(new Accepted(committed.operation(), receipt), existing != null);
        } catch (IllegalStateException conflict) {
            if ("DELETION_SCOPE_STALE".equals(conflict.getMessage())) throw freshProof();
            if (!"DELETION_OPERATION_CONFLICT".equals(conflict.getMessage())) throw conflict;
            Saved raced = lookup(owner, key);
            if (raced == null) throw freshProof();
            requireExact(raced, fingerprint);
            if (!raced.fenced()) throw pending();
            return replay(raced, fingerprint);
        } catch (DataAccessException | TransactionException unknown) {
            throw pending();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw pending();
        }
    }

    CaseDeletionCommands.Operation status(byte[] digest) {
        if (digest == null) throw problem(404, "not_found");
        var observedAt = java.sql.Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS));
        return read(() -> {
            var rows = jdbc.query("""
                SELECT d.operation_id,d.phase,d.active_removed_at,d.retired_at,d.deadline_base,
                    d.receipt_sha256,(s.retention_breach OR (NOT s.payload_retirement_verified
                        AND d.deadline_base + INTERVAL '744 hours' <= ?)) AS retention_breach
                FROM rr.deletion_operation d JOIN rr.suppression s ON s.operation_id=d.operation_id
                WHERE d.scope_kind='ACCOUNT' AND d.receipt_sha256=? AND d.fenced_commit_known
                    AND d.journal_sequence>0 AND (s.retain_until>? OR NOT s.payload_retirement_verified)
                LIMIT 2
                """, (row, n) -> MessageDigest.isEqual(digest, row.getBytes("receipt_sha256"))
                    ? CaseDeletionCommands.readOperation(row) : null, observedAt, digest, observedAt);
            if (rows.size() != 1 || rows.getFirst() == null) throw problem(404, "not_found");
            return rows.getFirst();
        });
    }

    CaseDeletionCommands.CommandEffect command(AppPrincipal owner, String key) {
        CaseDeletionCommands.requireKey(key);
        return read(() -> {
            var rows = jdbc.query("""
                SELECT d.operation_id,d.fenced_commit_known FROM rr.deletion_operation d
                JOIN rr.account a ON a.account_id=d.account_id AND a.generation=d.account_generation AND a.state='ACTIVE'
                JOIN rr.workspace w ON w.account_id=a.account_id
                WHERE d.scope_kind='ACCOUNT' AND a.account_id=? AND a.generation=? AND w.workspace_id=? AND d.command_key=?
                """, (row, n) -> {
                    if (!row.getBoolean("fenced_commit_known")) throw pending();
                    return new CaseDeletionCommands.CommandEffect("COMMITTED", "OPERATION", row.getObject("operation_id", UUID.class));
                }, owner.accountId(), owner.generation(), owner.workspaceId(), key);
            if (rows.isEmpty()) throw problem(404, "not_found");
            return rows.getFirst();
        });
    }

    private Saved lookup(AppPrincipal owner, String key) {
        return read(() -> {
            var rows = jdbc.query("""
                SELECT d.operation_id,d.phase,d.active_removed_at,d.retired_at,d.deadline_base,
                    d.receipt_sha256,d.created_at,d.fingerprint,d.fingerprint_version,d.fenced_commit_known,
                    coalesce(s.retention_breach,false) AS retention_breach
                FROM rr.deletion_operation d LEFT JOIN rr.suppression s ON s.operation_id=d.operation_id
                WHERE d.account_id=? AND d.account_generation=? AND d.scope_kind='ACCOUNT' AND d.command_key=?
                """, (row, n) -> new Saved(new JournalIntent(row.getObject("operation_id", UUID.class),
                    AuthorityScope.account(owner.accountId(), owner.generation()), CaseDeletionCommands.instant(row, "created_at"),
                    CaseDeletionCommands.instant(row, "deadline_base"), row.getBytes("fingerprint"), key,
                    row.getString("fingerprint_version"), row.getBytes("receipt_sha256")),
                    row.getBoolean("fenced_commit_known"), CaseDeletionCommands.readOperation(row)),
                owner.accountId(), owner.generation(), key);
            return rows.isEmpty() ? null : rows.getFirst();
        });
    }

    private <T> T read(java.util.function.Supplier<T> query) {
        try {
            return reads.execute(status -> {
                DeletionRecords.limits(jdbc);
                return query.get();
            });
        } catch (DataAccessException | TransactionException unavailable) {
            throw problem(503, "dependency_unavailable");
        }
    }

    private static Result replay(Saved saved, byte[] fingerprint) {
        requireExact(saved, fingerprint);
        return new Result(new Accepted(saved.operation(), null), true);
    }
    private static void requireExact(Saved saved, byte[] fingerprint) {
        if (!MessageDigest.isEqual(saved.intent().fingerprint(), fingerprint)) throw problem(409, "idempotency_conflict");
    }
    static byte[] digest(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{43}")) return null;
        byte[] bytes = Base64.getUrlDecoder().decode(value);
        if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(value)) return null;
        return sha(bytes);
    }
    private static byte[] sha(byte[] value) {
        try { return MessageDigest.getInstance("SHA-256").digest(value); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static CaseDeletionCommands.Problem freshProof() { return problem(403, "reauthentication_required"); }
    private static CaseDeletionCommands.Problem pending() { return problem(409, "command_pending"); }
}
