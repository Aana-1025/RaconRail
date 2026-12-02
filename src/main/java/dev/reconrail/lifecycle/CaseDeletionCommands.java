package dev.reconrail.lifecycle;

import dev.reconrail.access.AppPrincipal;
import dev.reconrail.evidence.codec.CanonicalCodec;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("auth")
final class CaseDeletionCommands {
    static final String ACTION = "DELETE_CASE";
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Operation(UUID id, String phase, Instant activeRemovedAt, Instant retiredAt,
                     Instant deadlineBase, boolean retentionBreach) { }
    record Result(Operation operation, boolean replay) { }
    record CommandEffect(String state, String effectKind, UUID effectId) { }
    private record Saved(JournalIntent intent, boolean fenced, Operation operation) { }
    private record CaseVersion(long generation, long revision) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final DeletionFence fence;

    @org.springframework.beans.factory.annotation.Autowired
    CaseDeletionCommands(@Qualifier("maintenanceTransactions") DataSourceTransactionManager manager,
                         Clock clock, IoGate gate, ObjectProvider<IndependentDeletionJournal> journal) {
        this(manager, clock, gate, journal.getIfAvailable());
    }

    CaseDeletionCommands(DataSourceTransactionManager manager, Clock clock, IoGate gate, IntentJournal journal) {
        this.jdbc = new JdbcTemplate(manager.getDataSource());
        this.tx = new TransactionTemplate(manager);
        this.tx.setTimeout(5);
        this.clock = clock;
        this.fence = journal == null ? null : new DeletionFence(manager, clock, gate, journal);
    }

    Result delete(AppPrincipal owner, UUID caseId, String key, long expected, List<String> revisions) {
        requireKey(key);
        try {
            var saved = lookup(owner, key);
            var current = saved == null || !caseId.equals(saved.intent().scope().resourceId()) ? currentCase(owner, caseId) : null;
            String tag = revisionTag(revisions, caseId);
            byte[] fingerprint = fingerprint(owner, caseId, expected, tag);
            if (saved != null) {
                checkExact(saved, fingerprint);
                if (saved.fenced()) return new Result(saved.operation(), true);
            }
            if (saved == null && (current.generation() != expected
                || !tag.equals("\"case-" + caseId + "-" + current.revision() + "\""))) throw problem(412, "stale_resource");
            if (fence == null) throw problem(503, "dependency_unavailable");
            var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            var intent = saved == null
                ? new JournalIntent(UUID.randomUUID(), AuthorityScope.caseScope(owner.accountId(), owner.generation(),
                    owner.workspaceId(), caseId, expected), now, now, fingerprint, key, "FingerprintV1", null)
                : saved.intent();
            var revision = Long.parseLong(tag.substring(("\"case-" + caseId + "-").length(), tag.length() - 1));
            try {
                var outcome = fence.deleteCase(intent, revision);
                if (outcome.status() != DenialCoordinator.Status.FENCED) throw pending();
                return new Result(operation(owner, intent.commandId()), saved != null);
            } catch (IllegalStateException conflict) {
                if ("DELETION_SCOPE_STALE".equals(conflict.getMessage())) throw problem(412, "stale_resource");
                if (!"DELETION_OPERATION_CONFLICT".equals(conflict.getMessage())) throw conflict;
                var raced = lookup(owner, key);
                if (raced == null) throw pending();
                checkExact(raced, fingerprint);
                if (!raced.fenced()) throw pending();
                return new Result(raced.operation(), true);
            }
        } catch (DataAccessException | TransactionException unavailable) {
            throw pending();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw pending();
        }
    }

    Operation operation(AppPrincipal owner, UUID id) {
        return read(() -> {
            var rows = jdbc.query(PROJECTION + """
                WHERE d.scope_kind='CASE' AND a.account_id=? AND a.generation=? AND w.workspace_id=? AND d.operation_id=?
                """, (row, n) -> readOperation(row), owner.accountId(), owner.generation(), owner.workspaceId(), id);
            if (rows.isEmpty()) throw problem(404, "not_found");
            return rows.getFirst();
        });
    }

    CommandEffect command(AppPrincipal owner, String key) {
        requireKey(key);
        var saved = lookup(owner, key);
        if (saved == null) throw problem(404, "not_found");
        if (!saved.fenced()) throw pending();
        return new CommandEffect("COMMITTED", "OPERATION", saved.intent().commandId());
    }

    private Saved lookup(AppPrincipal owner, String key) {
        return read(() -> {
            var rows = jdbc.query(PROJECTION + """
                WHERE d.scope_kind='CASE' AND a.account_id=? AND a.generation=? AND w.workspace_id=? AND d.command_key=?
                """, (row, n) -> new Saved(new JournalIntent(row.getObject("operation_id", UUID.class),
                    AuthorityScope.caseScope(owner.accountId(), owner.generation(), owner.workspaceId(),
                        row.getObject("resource_id", UUID.class), row.getLong("resource_generation")),
                    instant(row, "created_at"), instant(row, "deadline_base"), row.getBytes("fingerprint"), key,
                    row.getString("fingerprint_version"), null), row.getBoolean("fenced_commit_known"), readOperation(row)),
                owner.accountId(), owner.generation(), owner.workspaceId(), key);
            return rows.isEmpty() ? null : rows.getFirst();
        });
    }

    private static final String PROJECTION = """
        SELECT d.operation_id,d.phase,d.active_removed_at,d.retired_at,d.deadline_base,d.resource_id,
            d.resource_generation,d.created_at,d.fingerprint,d.fingerprint_version,d.fenced_commit_known,
            coalesce(s.retention_breach,false) AS retention_breach FROM rr.deletion_operation d
        JOIN rr.account a ON a.account_id=d.account_id AND a.generation=d.account_generation AND a.state='ACTIVE'
        JOIN rr.workspace w ON w.account_id=a.account_id AND w.workspace_id=d.workspace_id
        LEFT JOIN rr.suppression s ON s.operation_id=d.operation_id
        """;

    private CaseVersion currentCase(AppPrincipal owner, UUID caseId) {
        return read(() -> {
            var rows = jdbc.query("""
                SELECT c.generation,c.row_version FROM rr.case_record c
                JOIN rr.workspace w USING(workspace_id) JOIN rr.account a USING(account_id)
                WHERE a.account_id=? AND a.generation=? AND a.state='ACTIVE' AND w.workspace_id=?
                    AND c.case_id=? AND c.state IN ('ACTIVE','ARCHIVED')
                """, (row, n) -> new CaseVersion(row.getLong(1), row.getLong(2)),
                owner.accountId(), owner.generation(), owner.workspaceId(), caseId);
            if (rows.isEmpty()) throw problem(404, "not_found");
            return rows.getFirst();
        });
    }

    private <T> T read(java.util.function.Supplier<T> callback) {
        try {
            return tx.execute(status -> {
                DeletionRecords.limits(jdbc);
                return callback.get();
            });
        } catch (DataAccessException | TransactionException unavailable) {
            throw problem(503, "dependency_unavailable");
        }
    }

    private static Operation readOperation(ResultSet row) throws SQLException {
        return new Operation(row.getObject("operation_id", UUID.class), row.getString("phase"),
            instant(row, "active_removed_at"), instant(row, "retired_at"), instant(row, "deadline_base"),
            row.getBoolean("retention_breach"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        var value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private static void checkExact(Saved saved, byte[] fingerprint) {
        if (!MessageDigest.isEqual(saved.intent().fingerprint(), fingerprint)) {
            throw problem(409, "idempotency_conflict");
        }
    }

    private static String revisionTag(List<String> revisions, UUID id) {
        if (revisions.isEmpty()) throw problem(428, "precondition_required");
        if (revisions.size() != 1 || !revisions.getFirst().matches("\"case-" + id + "-[1-9][0-9]{0,18}\"")) {
            throw problem(412, "stale_resource");
        }
        return revisions.getFirst();
    }

    private static byte[] fingerprint(AppPrincipal owner, UUID id, long expected, String revision) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(CanonicalCodec.encode("rr.command.v1",
                "Command:DELETE_CASE", Map.of("accountId", owner.accountId().toString(),
                    "accountGeneration", Long.toString(owner.generation()), "apiVersion", "v1", "action", ACTION,
                    "caseId", id.toString(), "caseGeneration", Long.toString(expected), "expectedRevision", revision,
                    "expectedGeneration", Long.toString(expected), "confirm", true)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Problem pending() { return problem(409, "command_pending"); }
    static Problem problem(int status, String code) { return new Problem(status, code); }
    static final class Problem extends RuntimeException {
        final int status;
        final String code;
        Problem(int status, String code) {
            super(code, null, false, false);
            this.status = status;
            this.code = code;
        }
    }

    private static void requireKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_-]{16,128}")) throw problem(400, "invalid_request");
    }
}
