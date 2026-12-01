package dev.reconrail.lifecycle;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Short PostgreSQL authority reads that end before socket or filesystem I/O. */
public final class JdbcAuthorityProbe implements AuthorityProbe {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JdbcAuthorityProbe(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.transactions = new TransactionTemplate(Objects.requireNonNull(manager, "manager"));
        this.transactions.setReadOnly(true);
        this.transactions.setTimeout(2);
    }

    @Override public void requireCurrent(AuthorityScope scope) throws IOException {
        String code;
        try {
            code = transactions.execute(status -> {
                Integer account = jdbc.queryForObject(
                        "SELECT count(*) FROM rr.account WHERE account_id=? AND generation=? AND state='ACTIVE'",
                        Integer.class, scope.accountId(), scope.accountGeneration());
                if (account == null || account != 1) return "ACCOUNT_AUTHORITY_STALE";
                if (scope.kind() == AuthorityScope.Kind.CASE) {
                    jdbc.queryForObject("SELECT set_config('rr.workspace_id', ?, true)", String.class,
                            scope.workspaceId().toString());
                    Integer resource = jdbc.queryForObject("""
                            SELECT count(*) FROM rr.case_record c JOIN rr.workspace w USING(workspace_id)
                            WHERE w.account_id=? AND c.workspace_id=? AND c.case_id=? AND c.generation=?
                              AND c.state IN ('ACTIVE','ARCHIVED')
                            """, Integer.class, scope.accountId(), scope.workspaceId(), scope.resourceId(),
                            scope.resourceGeneration());
                    if (resource == null || resource != 1) return "RESOURCE_AUTHORITY_STALE";
                }
                return null;
            });
        } catch (RuntimeException failure) {
            throw new IOException("AUTHORITY_PROBE_FAILED", failure);
        }
        if (code != null) throw new NotCurrent(code);
    }

    public AuthorityScope ownedCase(UUID account, long accountGeneration, UUID workspace, UUID caseId) throws IOException {
        return caseAuthority(account, accountGeneration, workspace, caseId, null);
    }

    public AuthorityScope scheduledCase(UUID workspace, UUID caseId, long accountGeneration, long caseGeneration)
            throws IOException {
        return caseAuthority(null, accountGeneration, workspace, caseId, caseGeneration);
    }

    private AuthorityScope caseAuthority(UUID account, long accountGeneration, UUID workspace, UUID caseId,
            Long caseGeneration) throws IOException {
        final AuthorityScope resolved;
        try {
            resolved = transactions.execute(status -> {
                jdbc.execute("SET LOCAL statement_timeout='2s'");
                jdbc.queryForObject("SELECT set_config('rr.workspace_id', ?, true)", String.class, workspace.toString());
                var rows = jdbc.query("""
                    SELECT a.account_id, c.generation
                    FROM rr.case_record c JOIN rr.workspace w USING(workspace_id) JOIN rr.account a USING(account_id)
                    WHERE c.workspace_id=? AND c.case_id=? AND a.generation=? AND a.state='ACTIVE'
                        AND c.state IN ('ACTIVE','ARCHIVED')
                        AND (?::uuid IS NULL OR a.account_id=?)
                        AND (?::bigint IS NULL OR c.generation=?)
                    """, (rs, row) -> AuthorityScope.caseScope(rs.getObject(1, UUID.class), accountGeneration,
                        workspace, caseId, rs.getLong(2)), workspace, caseId, accountGeneration, account, account,
                        caseGeneration, caseGeneration);
                return rows.size() == 1 ? rows.getFirst() : null;
            });
        } catch (RuntimeException failure) {
            throw new IOException("AUTHORITY_PROBE_FAILED", failure);
        }
        if (resolved == null) throw new NotCurrent("RESOURCE_AUTHORITY_STALE");
        return resolved;
    }

    public static final class NotCurrent extends IOException {
        private NotCurrent(String code) { super(code); }
    }
}
