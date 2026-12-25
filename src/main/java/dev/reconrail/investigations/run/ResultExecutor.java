package dev.reconrail.investigations.run;

import static dev.reconrail.investigations.domain.ComparisonModel.*;

import dev.reconrail.evidence.codec.*;
import dev.reconrail.investigations.EvidenceComparison;
import dev.reconrail.investigations.domain.QualifiedEvaluator;
import dev.reconrail.lifecycle.IoGate;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.*;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component @Profile("auth")
final class ResultExecutor implements RunAttemptExecutor {
    private static final int BATCH_SIZE=100;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final FailureProbe failures;
    private final IoGate lifecycle;
    private final QualifiedEvaluator evaluator=new QualifiedEvaluator();

    @Autowired ResultExecutor(@Qualifier("workerJdbc")JdbcTemplate jdbc,@Qualifier("workerTransactions")PlatformTransactionManager manager,Clock clock,IoGate lifecycle){this(jdbc,manager,clock,lifecycle,ignored->{});}
    ResultExecutor(JdbcTemplate jdbc,PlatformTransactionManager manager,Clock clock,IoGate lifecycle,FailureProbe failures){this.jdbc=jdbc;this.clock=clock;this.lifecycle=lifecycle;this.failures=failures;this.tx=new TransactionTemplate(manager);this.tx.setTimeout(5);}

    @Override public void execute(RunWorker.Claim claim){
        FrozenInput frozen=load(claim);Result result=evaluator.evaluate(frozen);Instant created=clock.instant().truncatedTo(ChronoUnit.MICROS);
        List<OutputRow> rows=new ArrayList<>();for(Finding finding:result.findings())rows.add(row(claim,finding,created));
        commit(claim,()->initialize(claim,created));failures.reached("manifest");
        for(int from=0;from<rows.size();from+=BATCH_SIZE){
            var batch=rows.subList(from,Math.min(rows.size(),from+BATCH_SIZE));
            writeBatch(claim, batch);
            failures.reached("batch");
        }
        var totals = new PublicationTotals(rows.size(), rows.stream().mapToLong(OutputRow::bytes).sum(),
                Math.addExact(Math.addExact(result.paymentIntents(), result.charges()), result.orders()),
                assessed(result), HexFormat.of().parseHex(EvidenceComparison.semanticDigest(result)));
        commit(claim,()->publish(claim,totals,created));failures.reached("published");
    }

    private void commit(RunWorker.Claim claim,Runnable action){
        lifecycle.transaction(claim.authority(),()->{action.run();return null;});
    }

    private void writeBatch(RunWorker.Claim claim, List<OutputRow> batch) {
        try {
            commit(claim, () -> write(claim, batch));
        } catch (DataAccessException failure) {
            if (!(failure.getMostSpecificCause() instanceof SQLException sql)
                    || !"55P03".equals(sql.getSQLState())
                    || !clock.instant().isBefore(claim.deadlineAt())) {
                throw failure;
            }
            // The failed transaction rolled back. Retry the same batch under fresh authority checks.
            commit(claim, () -> write(claim, batch));
        }
    }

    @Override public boolean cleanup(RunWorker.Claim claim){
        return Boolean.TRUE.equals(tx.execute(s->{limits();scope(claim.work().workspaceId());if(!require(claim,false,false))return false;
            jdbc.update("DELETE FROM rr.finding WHERE workspace_id=? AND case_id=? AND run_id=? AND attempt_no=?",claim.work().workspaceId(),claim.work().caseId(),claim.work().runId(),claim.attemptNo());
            jdbc.update("DELETE FROM rr.output_manifest WHERE workspace_id=? AND case_id=? AND run_id=? AND attempt_no=? AND sealed=false",claim.work().workspaceId(),claim.work().caseId(),claim.work().runId(),claim.attemptNo());return true;}));
    }

    private FrozenInput load(RunWorker.Claim claim){
        var r = tx.execute(s->{limits();scope(claim.work().workspaceId());if(!authority(claim))throw new StaleAttempt();
        var rows=jdbc.queryForList("SELECT r.input_id,r.rule_version,r.currency_version,r.normalizer_version,r.config::text,r.reference_at,v.provider_account,v.provider_sandbox,v.app_system,v.app_environment,pa.raw_bytes provider_raw,aa.raw_bytes application_raw FROM rr.analysis_run r JOIN rr.input_version v ON v.workspace_id=r.workspace_id AND v.case_id=r.case_id AND v.input_version_id=r.input_id JOIN rr.artifact pa ON pa.workspace_id=v.workspace_id AND pa.case_id=v.case_id AND pa.input_version_id=v.input_version_id AND pa.role='provider' JOIN rr.artifact aa ON aa.workspace_id=v.workspace_id AND aa.case_id=v.case_id AND aa.input_version_id=v.input_version_id AND aa.role='application' WHERE r.workspace_id=? AND r.case_id=? AND r.run_id=?",claim.work().workspaceId(),claim.work().caseId(),claim.work().runId());
            if(rows.size()!=1)throw new StaleAttempt();
            return rows.getFirst();
        });
        // Parsing is CPU work on immutable bytes. The next write revalidates the attempt and scope.
        Map<String,Object> provider=new LinkedHashMap<>();provider.put("provider","stripe");provider.put("accountId",r.get("provider_account"));provider.put("sandboxId",r.get("provider_sandbox"));provider.put("livemode",false);Map<String,Object> app=Map.of("systemId",r.get("app_system"),"environmentId",r.get("app_environment"));
        Map<String,Object> config=StrictJson.object(StrictJson.parse(((String)r.get("config")).getBytes(java.nio.charset.StandardCharsets.UTF_8)));return EvidenceComparison.freeze(((UUID)r.get("input_id")).toString(),(byte[])r.get("provider_raw"),(byte[])r.get("application_raw"),provider,app,config,new Versions((String)r.get("rule_version"),(String)r.get("currency_version"),(String)r.get("normalizer_version")),((Timestamp)r.get("reference_at")).toInstant().toString());
    }

    private void initialize(RunWorker.Claim claim,Instant created){tx.executeWithoutResult(s->{limits();scope(claim.work().workspaceId());if(!require(claim,false,true))throw new StaleAttempt();
        jdbc.update("INSERT INTO rr.output_manifest(workspace_id,case_id,run_id,attempt_no,sealed,input_count,assessed_count,unassessed_count,finding_count,encoded_bytes,digest,created_at,updated_at,row_version) VALUES(?,?,?,?,false,0,0,0,0,0,NULL,?,?,1) ON CONFLICT(workspace_id,case_id,run_id,attempt_no) DO NOTHING",claim.work().workspaceId(),claim.work().caseId(),claim.work().runId(),claim.attemptNo(),Timestamp.from(created),Timestamp.from(created));});}

    private void write(RunWorker.Claim claim,List<OutputRow> rows){tx.executeWithoutResult(s->{limits();scope(claim.work().workspaceId());if(!require(claim,false,true))throw new StaleAttempt();for(OutputRow row:rows){String refs=AccountingCodec.json(row.sourceRefs()),safe=AccountingCodec.json(row.safeValues());int inserted=jdbc.update("INSERT INTO rr.finding(workspace_id,case_id,run_id,attempt_no,finding_id,rule_id,classification,subject_kind,subject_id,source_refs,explanation_code,safe_values,encoded_bytes,created_at) VALUES(?,?,?,?,?,?,?,?,?,?::jsonb,?,?::jsonb,?,?) ON CONFLICT(workspace_id,case_id,run_id,attempt_no,finding_id) DO NOTHING",claim.work().workspaceId(),claim.work().caseId(),claim.work().runId(),claim.attemptNo(),row.id(),row.finding().ruleId(),row.finding().classification().name(),row.finding().subjectKind(),row.finding().subjectId(),refs,row.finding().explanationCode(),safe,row.bytes(),Timestamp.from(row.createdAt()));if(inserted==0){Integer exact=jdbc.queryForObject("SELECT count(*) FROM rr.finding WHERE workspace_id=? AND case_id=? AND run_id=? AND attempt_no=? AND finding_id=? AND rule_id=? AND classification=? AND subject_kind=? AND subject_id=? AND source_refs=?::jsonb AND explanation_code=? AND safe_values=?::jsonb AND encoded_bytes=? AND created_at=?",Integer.class,claim.work().workspaceId(),claim.work().caseId(),claim.work().runId(),claim.attemptNo(),row.id(),row.finding().ruleId(),row.finding().classification().name(),row.finding().subjectKind(),row.finding().subjectId(),refs,row.finding().explanationCode(),safe,row.bytes(),Timestamp.from(row.createdAt()));if(exact==null||exact!=1)throw new IllegalStateException("OUTPUT_CONFLICT");}}});}

    private void publish(RunWorker.Claim claim,PublicationTotals expected,Instant created){tx.executeWithoutResult(s->{limits();scope(claim.work().workspaceId());RunWork w=claim.work();
        // Only final publication changes the service-wide counters. Acquire this before scoped locks.
        one("SELECT singleton FROM rr.service_admission WHERE singleton=1 FOR UPDATE");
        if(!require(claim,true,true))throw new StaleAttempt();Instant now=clock.instant().truncatedTo(ChronoUnit.MICROS);Map<String,Object> run=one("SELECT result_reservation_id FROM rr.analysis_run WHERE workspace_id=? AND case_id=? AND run_id=?",w.workspaceId(),w.caseId(),w.runId());
        var persisted = one("""
            SELECT count(*) AS rows, coalesce(sum(encoded_bytes),0) AS bytes FROM rr.finding
            WHERE workspace_id=? AND case_id=? AND run_id=? AND attempt_no=?
            """, w.workspaceId(),w.caseId(),w.runId(),claim.attemptNo());
        long rowCount = ((Number)persisted.get("rows")).longValue();
        long findingBytes = ((Number)persisted.get("bytes")).longValue();
        if(rowCount!=expected.findingCount()||findingBytes!=expected.findingBytes())throw new IllegalStateException("OUTPUT_INCOMPLETE");
        long inputCount=expected.inputCount();long assessed=expected.assessed();long unassessed=Math.subtractExact(inputCount,assessed);byte[] digest=expected.digest();
        Map<String,Object> manifest=new LinkedHashMap<>();manifest.put("workspace_id",w.workspaceId().toString());manifest.put("case_id",w.caseId().toString());manifest.put("run_id",w.runId().toString());manifest.put("attempt_no",Integer.toString(claim.attemptNo()));manifest.put("sealed",true);manifest.put("input_count",Long.toString(inputCount));manifest.put("assessed_count",Long.toString(assessed));manifest.put("unassessed_count",Long.toString(unassessed));manifest.put("finding_count",Long.toString(rowCount));manifest.put("encoded_bytes","0");manifest.put("digest",digest);manifest.put("created_at",instant(created));long manifestBytes=AccountingCodec.encode("rr.output_manifest",manifest).totalBytes();
        Map<String,Object> publication=new LinkedHashMap<>();publication.put("workspace_id",w.workspaceId().toString());publication.put("case_id",w.caseId().toString());publication.put("run_id",w.runId().toString());publication.put("attempt_no",Integer.toString(claim.attemptNo()));publication.put("required_sealed",true);publication.put("published_at",instant(now));publication.put("semantic_digest",digest);publication.put("created_at",instant(now));long publicationBytes=AccountingCodec.encode("rr.publication",publication).totalBytes();long total=Math.addExact(findingBytes,Math.addExact(manifestBytes,publicationBytes));if(total>RunService.RESULT_RESERVATION)throw new IllegalStateException("OUTPUT_LIMIT");
        if(jdbc.update("UPDATE rr.output_manifest SET sealed=true,input_count=?,assessed_count=?,unassessed_count=?,finding_count=?,encoded_bytes=?,digest=?,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND run_id=? AND attempt_no=? AND sealed=false",inputCount,assessed,unassessed,rowCount,total,digest,Timestamp.from(now),w.workspaceId(),w.caseId(),w.runId(),claim.attemptNo())!=1)throw new StaleAttempt();
        jdbc.update("INSERT INTO rr.publication(workspace_id,case_id,run_id,attempt_no,published_at,semantic_digest,created_at) VALUES(?,?,?,?,?,?,?)",w.workspaceId(),w.caseId(),w.runId(),claim.attemptNo(),Timestamp.from(now),digest,Timestamp.from(now));
        if(jdbc.update("UPDATE rr.run_attempt SET state='COMPLETED',stopped_at=?,output_bytes=?,failure_code=NULL,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND run_id=? AND attempt_no=? AND attempt_token=? AND runtime_id=? AND state='RUNNING'",Timestamp.from(now),total,Timestamp.from(now),w.workspaceId(),w.caseId(),w.runId(),claim.attemptNo(),claim.attemptToken(),claim.runtimeId())!=1)throw new StaleAttempt();
        UUID allocation=(UUID)run.get("result_reservation_id");if(jdbc.update("UPDATE rr.quota_allocation SET state='CHARGED',reserved_bytes=0,charged_bytes=?,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND allocation_id=? AND state='RESERVED' AND reserved_bytes=?",total,Timestamp.from(now),w.workspaceId(),allocation,RunService.RESULT_RESERVATION)!=1)throw new IllegalStateException("RESERVATION_CHANGED");
        if(jdbc.update("UPDATE rr.workspace SET reserved_bytes=reserved_bytes-?,used_bytes=used_bytes+?,nonterminal_runs=nonterminal_runs-1,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND reserved_bytes>=? AND nonterminal_runs>0 AND used_bytes<=?-?",RunService.RESULT_RESERVATION,total,Timestamp.from(now),w.workspaceId(),RunService.RESULT_RESERVATION,RunService.WORKSPACE_LIMIT,total)!=1)throw new IllegalStateException("WORKSPACE_ACCOUNTING_CHANGED");
        if(jdbc.update("UPDATE rr.service_admission SET nonterminal_runs=nonterminal_runs-1,updated_at=?,row_version=row_version+1 WHERE singleton=1 AND nonterminal_runs>0",Timestamp.from(now))!=1)throw new IllegalStateException("ADMISSION_COUNTER_INVALID");
        if(jdbc.update("UPDATE rr.analysis_run SET operational_phase='PUBLISHED',terminal_at=?,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND run_id=? AND operational_phase='RUNNING' AND terminal_at IS NULL",Timestamp.from(now),Timestamp.from(now),w.workspaceId(),w.caseId(),w.runId())!=1)throw new StaleAttempt();
        if(jdbc.update("UPDATE rr.case_execution_slot SET owner_run_id=NULL,owner_attempt_no=NULL,runtime_id=NULL,token=NULL,held_since=NULL,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND owner_run_id=? AND owner_attempt_no=? AND runtime_id=? AND token=?",Timestamp.from(now),w.workspaceId(),w.caseId(),w.runId(),claim.attemptNo(),claim.runtimeId(),claim.attemptToken())!=1)throw new StaleAttempt();});}

    private boolean authority(RunWorker.Claim claim){RunWork w=claim.work();String sql="SELECT 1 FROM rr.account a JOIN rr.workspace x ON x.account_id=a.account_id JOIN rr.case_record c ON c.workspace_id=x.workspace_id JOIN rr.analysis_run r ON r.workspace_id=c.workspace_id AND r.case_id=c.case_id JOIN rr.run_attempt t ON t.workspace_id=r.workspace_id AND t.case_id=r.case_id AND t.run_id=r.run_id JOIN rr.case_execution_slot s ON s.workspace_id=r.workspace_id AND s.case_id=r.case_id WHERE x.workspace_id=? AND a.generation=? AND a.state='ACTIVE' AND c.case_id=? AND c.generation=? AND c.state='ACTIVE' AND r.run_id=? AND r.operational_phase='RUNNING' AND r.terminal_at IS NULL AND t.attempt_no=? AND t.attempt_token=? AND t.runtime_id=? AND t.state='RUNNING' AND s.owner_run_id=r.run_id AND s.owner_attempt_no=t.attempt_no AND s.runtime_id=t.runtime_id AND s.token=t.attempt_token";return jdbc.queryForList(sql,w.workspaceId(),w.accountGeneration(),w.caseId(),w.caseGeneration(),w.runId(),claim.attemptNo(),claim.attemptToken(),claim.runtimeId()).size()==1;}
    private boolean require(RunWorker.Claim claim,boolean lockWorkspace,boolean enforceDeadline) {
        RunWork w = claim.work();
        // A shared row lock still excludes state and generation updates from deletion.
        if(jdbc.queryForList("SELECT a.account_id FROM rr.account a JOIN rr.workspace x ON x.account_id=a.account_id WHERE x.workspace_id=? AND a.generation=? AND a.state='ACTIVE' FOR SHARE OF a",w.workspaceId(),w.accountGeneration()).size()!=1)return false;
        if(lockWorkspace)one("SELECT workspace_id FROM rr.workspace WHERE workspace_id=? FOR UPDATE",w.workspaceId());
        if(jdbc.queryForList("SELECT case_id FROM rr.case_record WHERE workspace_id=? AND case_id=? AND generation=? AND state='ACTIVE' FOR UPDATE",w.workspaceId(),w.caseId(),w.caseGeneration()).size()!=1)return false;
        if(jdbc.queryForList("SELECT run_id FROM rr.analysis_run WHERE workspace_id=? AND case_id=? AND run_id=? AND operational_phase='RUNNING' AND terminal_at IS NULL FOR UPDATE",w.workspaceId(),w.caseId(),w.runId()).size()!=1)return false;
        if(jdbc.queryForList("SELECT attempt_no FROM rr.run_attempt WHERE workspace_id=? AND case_id=? AND run_id=? AND attempt_no=? AND attempt_token=? AND runtime_id=? AND state='RUNNING' FOR UPDATE",w.workspaceId(),w.caseId(),w.runId(),claim.attemptNo(),claim.attemptToken(),claim.runtimeId()).size()!=1)return false;
        if(jdbc.queryForList("SELECT case_id FROM rr.case_execution_slot WHERE workspace_id=? AND case_id=? AND owner_run_id=? AND owner_attempt_no=? AND runtime_id=? AND token=? FOR UPDATE",w.workspaceId(),w.caseId(),w.runId(),claim.attemptNo(),claim.runtimeId(),claim.attemptToken()).size()!=1)return false;
        return !enforceDeadline||!clock.instant().isAfter(claim.deadlineAt());
    }
    private OutputRow row(RunWorker.Claim claim,Finding f,Instant created){List<Map<String,Object>> refs=new ArrayList<>();for(SourceRef ref:f.sourceRefs())refs.add(Map.of("artifactRole",ref.artifactRole(),"recordIndex",BigInteger.valueOf(ref.recordIndex()),"fieldPointer",ref.fieldPointer()));Map<String,Object> safe=new LinkedHashMap<>();safe.put("qualifiers",f.qualifiers());safe.put("observedValues",f.observedValues());UUID id=id(f);Map<String,Object> accounting=new LinkedHashMap<>();accounting.put("workspace_id",claim.work().workspaceId().toString());accounting.put("case_id",claim.work().caseId().toString());accounting.put("run_id",claim.work().runId().toString());accounting.put("attempt_no",Integer.toString(claim.attemptNo()));accounting.put("finding_id",id.toString());accounting.put("rule_id",f.ruleId());accounting.put("classification",f.classification().name());accounting.put("subject_kind",f.subjectKind());accounting.put("subject_id",f.subjectId());accounting.put("source_refs",refs);accounting.put("explanation_code",f.explanationCode());accounting.put("safe_values",safe);accounting.put("encoded_bytes","0");accounting.put("created_at",instant(created));return new OutputRow(id,f,List.copyOf(refs),Map.copyOf(safe),AccountingCodec.encode("rr.finding",accounting).totalBytes(),created);}
    private static long assessed(Result result){Set<String> refs=new HashSet<>();for(Finding finding:result.findings())if(Set.of(Classification.CONSISTENT,Classification.DISCREPANCY).contains(finding.classification()))for(SourceRef ref:finding.sourceRefs())refs.add(ref.artifactRole()+"\u0000"+ref.recordIndex());return refs.size();}
    private static UUID id(Finding f){try{MessageDigest d=MessageDigest.getInstance("SHA-256");d.update(f.ruleId().getBytes(java.nio.charset.StandardCharsets.UTF_8));d.update((byte)0);d.update(f.classification().name().getBytes(java.nio.charset.StandardCharsets.UTF_8));d.update((byte)0);d.update(f.subjectKind().getBytes(java.nio.charset.StandardCharsets.UTF_8));d.update((byte)0);d.update(f.subjectId().getBytes(java.nio.charset.StandardCharsets.UTF_8));byte[] h=d.digest();ByteBuffer b=ByteBuffer.wrap(h);long hi=b.getLong(),lo=b.getLong();hi=(hi&0xffffffffffff0fffL)|0x0000000000005000L;lo=(lo&0x3fffffffffffffffL)|0x8000000000000000L;return new UUID(hi,lo);}catch(GeneralSecurityException e){throw new IllegalStateException(e);}}
    private Map<String,Object> one(String sql,Object...args){var rows=jdbc.queryForList(sql,args);if(rows.size()!=1)throw new StaleAttempt();return rows.getFirst();}
    private static String instant(Instant value){return value.truncatedTo(ChronoUnit.MICROS).toString();}
    private void scope(UUID workspace){jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());}private void limits(){jdbc.execute("SET LOCAL lock_timeout='250ms'");jdbc.execute("SET LOCAL statement_timeout='2s'");jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");}
    private record OutputRow(UUID id,Finding finding,List<Map<String,Object>> sourceRefs,Map<String,Object> safeValues,long bytes,Instant createdAt){}
    private record PublicationTotals(long findingCount,long findingBytes,long inputCount,long assessed,byte[] digest){}
    interface FailureProbe{void reached(String boundary);}
}
