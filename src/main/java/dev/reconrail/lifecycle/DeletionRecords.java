package dev.reconrail.lifecycle;

import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Exact lifecycle records shared by live fencing and startup replay. Call inside the maintenance transaction. */
final class DeletionRecords {
    private final JdbcTemplate jdbc;

    DeletionRecords(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    boolean prepare(JournalIntent intent) {
        boolean inserted = insert(intent, "PREPARING", null) == 1;
        lock(intent, null);
        return inserted;
    }

    private int insert(JournalIntent intent, String phase, Long sequence) {
        var scope=intent.scope();
        UUID caseId=scope.kind()==AuthorityScope.Kind.CASE?scope.resourceId():null;
        Timestamp prepared=Timestamp.from(intent.requestedAt()), deadline=Timestamp.from(intent.deadlineBase());
        return jdbc.update("""
            INSERT INTO rr.deletion_operation(operation_id,account_id,account_generation,workspace_id,case_id,scope_kind,
                resource_id,resource_generation,command_key,fingerprint_version,fingerprint,receipt_sha256,phase,
                journal_sequence,deadline_base,fenced_commit_known,created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,false,?,?) ON CONFLICT DO NOTHING
            """,intent.commandId(),scope.accountId(),scope.accountGeneration(),scope.workspaceId(),caseId,scope.kind().name(),
            scope.resourceId(),scope.resourceGeneration(),intent.commandKey(),intent.fingerprintVersion(),intent.fingerprint(),
            intent.receiptSha256(),phase,sequence,deadline,prepared,prepared);
    }

    private boolean lock(JournalIntent intent, Long sequence) {
        var scope=intent.scope();
        UUID caseId=scope.kind()==AuthorityScope.Kind.CASE?scope.resourceId():null;
        Timestamp prepared=Timestamp.from(intent.requestedAt()), deadline=Timestamp.from(intent.deadlineBase());
        var matching=jdbc.queryForList("""
            SELECT fenced_commit_known FROM rr.deletion_operation
            WHERE operation_id=? AND account_id=? AND account_generation=?
                AND workspace_id IS NOT DISTINCT FROM ?::uuid AND case_id IS NOT DISTINCT FROM ?::uuid
                AND scope_kind=? AND resource_id=? AND resource_generation=? AND command_key=?
                AND fingerprint_version=? AND fingerprint=? AND receipt_sha256 IS NOT DISTINCT FROM ?::bytea
                AND deadline_base=? AND created_at=? AND (
                    (journal_sequence IS NOT NULL AND (?::bigint IS NULL OR journal_sequence=?)
                        AND (fenced_commit_known OR phase='JOURNALED'))
                    OR (phase='PREPARING' AND NOT fenced_commit_known AND journal_sequence IS NULL)
                )
            FOR UPDATE
            """,Boolean.class,intent.commandId(),scope.accountId(),scope.accountGeneration(),scope.workspaceId(),caseId,
            scope.kind().name(),scope.resourceId(),scope.resourceGeneration(),intent.commandKey(),intent.fingerprintVersion(),
            intent.fingerprint(),intent.receiptSha256(),deadline,prepared,sequence,sequence);
        require(matching.size()==1,"DELETION_OPERATION_CONFLICT");
        return matching.getFirst();
    }

    boolean rememberJournaled(JournalIntent intent, IntentJournal.AppendReceipt receipt) {
        insert(intent, "JOURNALED", receipt.sequence());
        boolean fenced = lock(intent, receipt.sequence());
        jdbc.update("""
            UPDATE rr.deletion_operation SET phase='JOURNALED',journal_sequence=?,updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE operation_id=? AND phase='PREPARING' AND NOT fenced_commit_known
            """,receipt.sequence(),intent.commandId());
        return fenced;
    }

    void rememberSuppression(JournalIntent intent) {
        var scope=intent.scope();
        jdbc.update("""
            INSERT INTO rr.suppression(scope_kind,account_id,account_generation,resource_id,resource_generation,
                operation_id,deny_from,retain_until,payload_retirement_verified,retention_breach)
            VALUES (?,?,?,?,?,?,?,?,false,false) ON CONFLICT DO NOTHING
            """,scope.kind().name(),scope.accountId(),scope.accountGeneration(),scope.resourceId(),scope.resourceGeneration(),
            intent.commandId(),Timestamp.from(intent.deadlineBase()),Timestamp.from(intent.deadlineBase().plus(35,ChronoUnit.DAYS)));
        require(Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM rr.suppression WHERE scope_kind=? AND account_id=? AND account_generation=?
                AND resource_id=? AND resource_generation=? AND operation_id=? AND deny_from=?)
            """,Boolean.class,scope.kind().name(),scope.accountId(),scope.accountGeneration(),scope.resourceId(),
                scope.resourceGeneration(),intent.commandId(),Timestamp.from(intent.deadlineBase()))),"DELETION_SUPPRESSION_CONFLICT");
    }

    static void limits(JdbcTemplate jdbc) {
        jdbc.execute("SET LOCAL lock_timeout='250ms'");
        jdbc.execute("SET LOCAL statement_timeout='2s'");
        jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");
        jdbc.execute("SET LOCAL synchronous_commit='on'");
    }

    private static void require(boolean condition,String code) {
        if(!condition)throw new IllegalStateException(code);
    }
}
