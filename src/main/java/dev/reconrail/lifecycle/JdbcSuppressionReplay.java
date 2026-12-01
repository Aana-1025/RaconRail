package dev.reconrail.lifecycle;

import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Durable historical denial. A replayed intent does not acknowledge t0 or cleanup. */
final class JdbcSuppressionReplay {
    record Cursor(UUID journal, long sequence, byte[] digest) { }
    private record Resource(long generation, String state) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Clock clock;

    JdbcSuppressionReplay(JdbcTemplate jdbc, PlatformTransactionManager manager, Clock clock) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
        this.clock = clock;
    }

    Cursor position() {
        return transaction.execute(status -> { limits(); return readPosition(""); });
    }

    void initializeEmpty(UUID runtime, IntentJournal.LocalBarrier head) {
        if (head.sequence()!=0) throw new IllegalArgumentException("REPLAY_EXPECTED_EMPTY_HEAD");
        transaction.executeWithoutResult(status -> {
            limits();
            requireStarting(runtime);
            jdbc.update("""
                INSERT INTO rr.recovery_cursor(singleton,journal_identity,applied_sequence,checkpoint_digest,service_clock_high_water,runtime_id)
                VALUES(1,?,0,?,CURRENT_TIMESTAMP,?) ON CONFLICT(singleton) DO NOTHING
                """,head.journalId(),head.recordDigest(),runtime);
        });
    }

    void apply(UUID runtime, LocalIntentJournal.ReplayRecord record, byte[] previousDigest) {
        var intent = record.intent();
        var receipt = record.receipt();
        if (!intent.replayable()) throw new IllegalStateException("REPLAY_INTENT_INCOMPLETE");
        transaction.executeWithoutResult(status -> {
            limits();
            requireStarting(runtime);
            Cursor prior = readPosition(" FOR UPDATE");
            if (prior != null) {
                require(prior.journal().equals(receipt.journalId()), "REPLAY_JOURNAL_MISMATCH");
                if (prior.sequence() == receipt.sequence()) {
                    require(MessageDigest.isEqual(prior.digest(),receipt.recordDigest()),"REPLAY_DIGEST_MISMATCH");
                    return;
                }
                require(prior.sequence()==receipt.sequence()-1 && MessageDigest.isEqual(prior.digest(),previousDigest),
                    "REPLAY_PREFIX_MISMATCH");
            } else require(receipt.sequence()==1,"REPLAY_PREFIX_MISMATCH");

            boolean fenced = rememberOperation(intent,receipt);
            denyCurrent(intent.scope(),fenced);
            rememberSuppression(intent);
            Timestamp now = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS));
            jdbc.update("""
                INSERT INTO rr.recovery_cursor(singleton,journal_identity,applied_sequence,checkpoint_digest,service_clock_high_water,runtime_id)
                VALUES(1,?,?,?,?,?) ON CONFLICT(singleton) DO UPDATE
                SET applied_sequence=EXCLUDED.applied_sequence,checkpoint_digest=EXCLUDED.checkpoint_digest,
                    service_clock_high_water=greatest(rr.recovery_cursor.service_clock_high_water,EXCLUDED.service_clock_high_water),
                    runtime_id=EXCLUDED.runtime_id,updated_at=EXCLUDED.service_clock_high_water,
                    row_version=rr.recovery_cursor.row_version+1
                """,receipt.journalId(),receipt.sequence(),receipt.recordDigest(),now,runtime);
        });
    }

    private void requireStarting(UUID runtime) {
        require(jdbc.queryForList("""
            SELECT runtime_id FROM rr.runtime_incarnation WHERE runtime_id=? AND state='STARTING' FOR UPDATE
            """,UUID.class,runtime).size()==1,"REPLAY_RUNTIME_NOT_STARTING");
    }

    private Cursor readPosition(String lock) {
        var rows=jdbc.query("SELECT journal_identity,applied_sequence,checkpoint_digest FROM rr.recovery_cursor WHERE singleton=1"+lock,
            (row,index)->new Cursor(row.getObject(1,UUID.class),row.getLong(2),row.getBytes(3)));
        return rows.isEmpty()?null:rows.getFirst();
    }

    private boolean rememberOperation(JournalIntent intent, IntentJournal.AppendReceipt receipt) {
        var scope=intent.scope();
        UUID caseId=scope.kind()==AuthorityScope.Kind.CASE?scope.resourceId():null;
        Timestamp prepared=Timestamp.from(intent.requestedAt()), deadline=Timestamp.from(intent.deadlineBase());
        jdbc.update("""
            INSERT INTO rr.deletion_operation(operation_id,account_id,account_generation,workspace_id,case_id,scope_kind,
                resource_id,resource_generation,command_key,fingerprint_version,fingerprint,receipt_sha256,phase,
                journal_sequence,deadline_base,fenced_commit_known,created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'JOURNALED',?,?,false,?,?) ON CONFLICT DO NOTHING
            """,intent.commandId(),scope.accountId(),scope.accountGeneration(),scope.workspaceId(),caseId,scope.kind().name(),
            scope.resourceId(),scope.resourceGeneration(),intent.commandKey(),intent.fingerprintVersion(),intent.fingerprint(),
            intent.receiptSha256(),receipt.sequence(),deadline,prepared,prepared);
        var matching=jdbc.queryForList("""
            SELECT fenced_commit_known FROM rr.deletion_operation
            WHERE operation_id=? AND account_id=? AND account_generation=?
                AND workspace_id IS NOT DISTINCT FROM ?::uuid AND case_id IS NOT DISTINCT FROM ?::uuid
                AND scope_kind=? AND resource_id=? AND resource_generation=? AND command_key=?
                AND fingerprint_version=? AND fingerprint=? AND receipt_sha256 IS NOT DISTINCT FROM ?::bytea
                AND deadline_base=? AND created_at=? AND (
                    (journal_sequence=? AND (fenced_commit_known OR phase='JOURNALED'))
                    OR (phase='PREPARING' AND NOT fenced_commit_known AND journal_sequence IS NULL)
                )
            FOR UPDATE
            """,Boolean.class,intent.commandId(),scope.accountId(),scope.accountGeneration(),scope.workspaceId(),caseId,
            scope.kind().name(),scope.resourceId(),scope.resourceGeneration(),intent.commandKey(),intent.fingerprintVersion(),
            intent.fingerprint(),intent.receiptSha256(),deadline,prepared,receipt.sequence());
        require(matching.size()==1,"REPLAY_OPERATION_CONFLICT");
        jdbc.update("""
            UPDATE rr.deletion_operation SET phase='JOURNALED',journal_sequence=?,updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE operation_id=? AND phase='PREPARING' AND NOT fenced_commit_known
            """,receipt.sequence(),intent.commandId());
        return matching.getFirst();
    }

    private void rememberSuppression(JournalIntent intent) {
        var scope=intent.scope();
        jdbc.update("""
            INSERT INTO rr.suppression(scope_kind,account_id,account_generation,resource_id,resource_generation,
                operation_id,deny_from,retain_until,payload_retirement_verified,retention_breach)
            VALUES (?,?,?,?,?,?,?,?,false,false) ON CONFLICT DO NOTHING
            """,scope.kind().name(),scope.accountId(),scope.accountGeneration(),scope.resourceId(),scope.resourceGeneration(),
            intent.commandId(),Timestamp.from(intent.deadlineBase()),Timestamp.from(intent.deadlineBase().plus(35,ChronoUnit.DAYS)));
        require(Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM rr.suppression WHERE scope_kind=? AND account_id=? AND account_generation=?
                AND resource_id=? AND resource_generation=? AND operation_id=?)
            """,Boolean.class,scope.kind().name(),scope.accountId(),scope.accountGeneration(),scope.resourceId(),
            scope.resourceGeneration(),intent.commandId())),"REPLAY_SUPPRESSION_CONFLICT");
    }

    private void denyCurrent(AuthorityScope scope, boolean fenced) {
        Resource account=resource("SELECT generation,state FROM rr.account WHERE account_id=? FOR UPDATE",scope.accountId());
        if (scope.kind()==AuthorityScope.Kind.ACCOUNT) {
            deny(account,scope.accountGeneration(),fenced,"CLOSING","CLOSED",("""
                UPDATE rr.account SET state='DENY_PENDING',updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
                WHERE account_id=? AND generation=? AND state='ACTIVE'
                """),scope.accountId(),scope.accountGeneration());
            return;
        }
        var owners=jdbc.queryForList("SELECT account_id FROM rr.workspace WHERE workspace_id=? FOR UPDATE",UUID.class,scope.workspaceId());
        if(owners.isEmpty())return;
        require(account!=null && owners.getFirst().equals(scope.accountId()),"REPLAY_WORKSPACE_CONFLICT");
        require(account.generation()==scope.accountGeneration() || (account.generation()-1==scope.accountGeneration()
            && ("CLOSING".equals(account.state()) || "CLOSED".equals(account.state()))),"REPLAY_PARENT_GENERATION_CONFLICT");
        Resource current=resource("SELECT generation,state FROM rr.case_record WHERE workspace_id=? AND case_id=? FOR UPDATE",
            scope.workspaceId(),scope.resourceId());
        deny(current,scope.resourceGeneration(),fenced,"DELETING","REMOVED",("""
            UPDATE rr.case_record SET state='DENY_PENDING',updated_at=CURRENT_TIMESTAMP,row_version=row_version+1
            WHERE workspace_id=? AND case_id=? AND generation=? AND state IN ('ACTIVE','ARCHIVED')
            """),scope.workspaceId(),scope.resourceId(),scope.resourceGeneration());
    }

    private Resource resource(String query,Object... args) {
        var rows=jdbc.query(query,(row,index)->new Resource(row.getLong(1),row.getString(2)),args);
        return rows.isEmpty()?null:rows.getFirst();
    }

    private void deny(Resource resource,long expected,boolean fenced,String activeFence,String finalState,
            String update,Object... args) {
        if (resource==null)return; // The payload backup may predate the resource's creation.
        if(fenced) {
            require(resource.generation()-1==expected
                && (activeFence.equals(resource.state()) || finalState.equals(resource.state())),"REPLAY_FENCED_RESOURCE_VISIBLE");
        } else {
            require(resource.generation()==expected,"REPLAY_GENERATION_CONFLICT");
            if(!"DENY_PENDING".equals(resource.state()))require(jdbc.update(update,args)==1,"REPLAY_DENIAL_CONFLICT");
        }
    }

    private void limits() {
        jdbc.execute("SET LOCAL lock_timeout='250ms'");
        jdbc.execute("SET LOCAL statement_timeout='2s'");
        jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");
        jdbc.execute("SET LOCAL synchronous_commit='on'");
    }

    private static void require(boolean condition,String code) {
        if(!condition)throw new IllegalStateException(code);
    }
}
