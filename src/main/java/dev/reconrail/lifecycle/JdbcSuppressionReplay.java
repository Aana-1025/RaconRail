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
    private final DeletionRecords records;

    JdbcSuppressionReplay(JdbcTemplate jdbc, PlatformTransactionManager manager, Clock clock) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setTimeout(5);
        this.clock = clock;
        this.records = new DeletionRecords(jdbc);
    }

    Cursor position() {
        return transaction.execute(status -> { DeletionRecords.limits(jdbc); return readPosition(""); });
    }

    void initializeEmpty(UUID runtime, IntentJournal.LocalBarrier head) {
        if (head.sequence()!=0) throw new IllegalArgumentException("REPLAY_EXPECTED_EMPTY_HEAD");
        transaction.executeWithoutResult(status -> {
            DeletionRecords.limits(jdbc);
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
            DeletionRecords.limits(jdbc);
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

            boolean fenced = records.rememberJournaled(intent,receipt);
            denyCurrent(intent.scope(),fenced);
            records.rememberSuppression(intent);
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

    private static void require(boolean condition,String code) {
        if(!condition)throw new IllegalStateException(code);
    }
}
