package dev.reconrail.investigations.run;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.reconrail.access.AppPrincipal;
import dev.reconrail.evidence.codec.*;
import dev.reconrail.lifecycle.IoGate;
import dev.reconrail.lifecycle.JdbcAuthorityProbe;
import java.io.IOException;
import java.security.*;import java.sql.Timestamp;import java.time.*;import java.time.temporal.ChronoUnit;import java.util.*;
import org.springframework.beans.factory.annotation.Qualifier;import org.springframework.context.annotation.Profile;import org.springframework.jdbc.core.JdbcTemplate;import org.springframework.stereotype.Service;import org.springframework.transaction.PlatformTransactionManager;import org.springframework.transaction.support.TransactionTemplate;

@Service @Profile("auth")
final class RunService {
    static final long RESULT_RESERVATION=67_108_864L,WORKSPACE_LIMIT=524_288_000L;
    record InputCounts(String paymentIntents,String charges,String orders){}
    record CheckCounts(String eligible,String consistent,String discrepancy,String moreEvidenceNeeded,String unsupported,String ambiguous){}
    record Summary(InputCounts inputCounts,Map<String,CheckCounts> checks,String findingCount,List<String> qualifiers){}
    record Versions(String rulesVersion, String currencyVersion, String normalizerVersion) {}
    record View(String id,String inputVersionId,String rulesVersion,String currencyVersion,String normalizerVersion,
                String configDigest,Instant referenceAt,String state,int attemptCount,Instant requestedAt,Instant deadlineAt,
                @JsonInclude(JsonInclude.Include.NON_NULL) Summary summary,
                @JsonInclude(JsonInclude.Include.NON_NULL) Map<String,Object> frozenConfig) {
        @JsonProperty("versions")
        public Versions versions() {
            return new Versions(rulesVersion, currencyVersion, normalizerVersion);
        }
        View withSummary(Summary next) {
            return new View(id,inputVersionId,rulesVersion,currencyVersion,normalizerVersion,configDigest,
                    referenceAt,state,attemptCount,requestedAt,deadlineAt,next,frozenConfig);
        }
    }
    record Page(List<View> items,@JsonInclude(JsonInclude.Include.NON_NULL)String nextCursor){}
    record Created(View view,boolean replay){}
    private record InputRow(UUID id,long caseGeneration,String normalizer,String providerDigest,String applicationDigest,Map<String,Object> context,long validationMs,Map<String,Object> namespaces){}
    private final JdbcTemplate jdbc;private final TransactionTemplate transaction;private final Clock clock;private final RunCursor cursors;private final RunSchedulerProducer scheduler;
    private final IoGate gate;
    private final JdbcAuthorityProbe authority;
    RunService(@Qualifier("accessJdbc")JdbcTemplate jdbc,@Qualifier("accessTransactions")PlatformTransactionManager manager,Clock clock,RunSchedulerProducer scheduler,IoGate gate){this.jdbc=jdbc;this.clock=clock;this.scheduler=scheduler;this.gate=gate;this.authority=new JdbcAuthorityProbe(jdbc,manager);this.cursors=new RunCursor(clock);this.transaction=new TransactionTemplate(manager);this.transaction.setTimeout(5);}

    Created start(AppPrincipal p,UUID caseId,String key,RunJson.Start request){
        key(key);
        try {
            var scope=authority.ownedCase(p.accountId(),p.generation(),p.workspaceId(),caseId);
            return gate.transaction(scope,()->transaction.execute(s->startTx(p,caseId,key,request)));
        } catch (JdbcAuthorityProbe.NotCurrent stale) {
            throw RunProblem.notFound();
        } catch (IOException | IoGate.AuthorityDeniedException | IoGate.AdmissionTimeoutException denied) {
            throw RunProblem.unavailable();
        }
    }
    private Created startTx(AppPrincipal p,UUID caseId,String key,RunJson.Start request){
        limits();scope(p.workspaceId());Instant now=clock.instant().truncatedTo(ChronoUnit.MICROS);UUID run=UUID.randomUUID();
        byte[] fingerprint=fingerprint(p,caseId,request);int inserted=jdbc.update("INSERT INTO rr.command_effect(account_id,account_generation,action,client_key,fingerprint_version,fingerprint,effect_id,effect_kind,outcome_code,created_at) VALUES(?,?,'START_RUN',?, 'FingerprintV1',?,?,'RUN','QUEUED',?) ON CONFLICT(account_id,account_generation,action,client_key) DO NOTHING",p.accountId(),p.generation(),key,fingerprint,run,Timestamp.from(now));
        if(inserted==0)return replay(p,caseId,key,fingerprint);
        Map<String,Object> admission=one("SELECT queued_runs,nonterminal_runs FROM rr.service_admission WHERE singleton=1 FOR UPDATE");
        if(number(admission,"queued_runs")>=4||number(admission,"nonterminal_runs")>=6)throw RunProblem.capacity();
        // A concurrent command insert holds foreign-key KEY SHARE on the same account.
        if(jdbc.queryForList("SELECT account_id FROM rr.account WHERE account_id=? AND generation=? AND state='ACTIVE' FOR NO KEY UPDATE",p.accountId(),p.generation()).size()!=1)throw RunProblem.notFound();
        Map<String,Object> workspace=one("SELECT used_bytes,reserved_bytes,nonterminal_runs FROM rr.workspace WHERE workspace_id=? AND account_id=? FOR UPDATE",p.workspaceId(),p.accountId());
        if(number(workspace,"nonterminal_runs")>=2)throw RunProblem.capacity();if(RESULT_RESERVATION>WORKSPACE_LIMIT-number(workspace,"used_bytes")-number(workspace,"reserved_bytes"))throw RunProblem.quota();
        var cases=jdbc.queryForList("SELECT generation FROM rr.case_record WHERE workspace_id=? AND case_id=? AND state='ACTIVE' FOR UPDATE",p.workspaceId(),caseId);if(cases.size()!=1)throw RunProblem.notFound();long caseGeneration=number(cases.getFirst(),"generation");
        if(Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM rr.analysis_run WHERE workspace_id=? AND case_id=? AND terminal_at IS NULL)",Boolean.class,p.workspaceId(),caseId)))throw RunProblem.active();
        InputRow input=input(p.workspaceId(),caseId,request.inputVersionId());verifyFrozen(request,input);
        long remainingMs=120_000L-input.validationMs();if(remainingMs<=0)throw new RunProblem(409,"analysis_deadline_exhausted");Instant deadline=now.plusMillis(remainingMs);Instant reference=request.referenceSupplied()?request.referenceAt():now;
        byte[] configDigest=sha(CanonicalCodec.encode("rr.config.v1","RunConfig",request.config()));UUID allocation=UUID.randomUUID();
        jdbc.update("INSERT INTO rr.quota_allocation(workspace_id,case_id,allocation_id,resource_kind,resource_id,codec_version,state,reserved_bytes,charged_bytes,created_at,updated_at,row_version) VALUES(?,?,?,'ANALYSIS_RESULT',?,'AccountingCodecV1','RESERVED',?,0,?,?,1)",p.workspaceId(),caseId,allocation,run,RESULT_RESERVATION,Timestamp.from(now),Timestamp.from(now));
        jdbc.update("INSERT INTO rr.analysis_run(workspace_id,case_id,run_id,input_id,rule_version,currency_version,normalizer_version,config,config_digest,reference_at,requested_at,deadline_at,operational_phase,result_reservation_id,validation_system_ms,created_at,updated_at,row_version) VALUES(?,?,?,?,?,?,?,?::jsonb,?,?,?,?, 'QUEUED',?,?, ?,?,1)",p.workspaceId(),caseId,run,input.id(),request.rulesVersion(),request.currencyVersion(),request.normalizerVersion(),RunJson.json(request.config()),configDigest,Timestamp.from(reference),Timestamp.from(now),Timestamp.from(deadline),allocation,input.validationMs(),Timestamp.from(now),Timestamp.from(now));
        if(jdbc.update("UPDATE rr.service_admission SET queued_runs=queued_runs+1,nonterminal_runs=nonterminal_runs+1,updated_at=?,row_version=row_version+1 WHERE singleton=1 AND queued_runs<4 AND nonterminal_runs<6",Timestamp.from(now))!=1)throw RunProblem.capacity();
        if(jdbc.update("UPDATE rr.workspace SET reserved_bytes=reserved_bytes+?,nonterminal_runs=nonterminal_runs+1,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND nonterminal_runs<2 AND used_bytes<=?-reserved_bytes-?",RESULT_RESERVATION,Timestamp.from(now),p.workspaceId(),WORKSPACE_LIMIT,RESULT_RESERVATION)!=1)throw RunProblem.capacity();
        scheduler.schedule(new RunWork(1,p.workspaceId(),caseId,run,p.generation(),caseGeneration),now);
        return new Created(read(p,caseId,run),false);
    }
    private Created replay(AppPrincipal p,UUID caseId,String key,byte[] fingerprint){var rows=jdbc.queryForList("SELECT fingerprint_version,fingerprint,effect_id,effect_kind FROM rr.command_effect WHERE account_id=? AND account_generation=? AND action='START_RUN' AND client_key=?",p.accountId(),p.generation(),key);if(rows.size()!=1)throw RunProblem.unavailable();var row=rows.getFirst();if(!"FingerprintV1".equals(row.get("fingerprint_version"))||!"RUN".equals(row.get("effect_kind"))||!MessageDigest.isEqual(fingerprint,(byte[])row.get("fingerprint")))throw RunProblem.conflict();return new Created(read(p,caseId,(UUID)row.get("effect_id")),true);}
    Page list(AppPrincipal p,UUID caseId,int size,String cursor){if(size<1||size>50)throw RunProblem.malformed();RunCursor.Position pos=cursor==null?null:cursors.decode(cursor,p,caseId,size);return transaction.execute(s->{limits();scope(p.workspaceId());guard(p,caseId,false);List<Object> args=new ArrayList<>(List.of(p.workspaceId(),caseId));String after="";if(pos!=null){after=" AND (r.requested_at,r.run_id)<(?,?)";args.add(Timestamp.from(pos.requestedAt()));args.add(pos.runId());}args.add(size+1);List<View> values=jdbc.query(viewSql(after+" ORDER BY r.requested_at DESC,r.run_id DESC LIMIT ?"),(rs,n)->view(rs),args.toArray());boolean more=values.size()>size;if(more)values=new ArrayList<>(values.subList(0,size));values=values.stream().map(v->enrich(p.workspaceId(),caseId,v)).toList();String next=more?cursors.encode(p,caseId,size,new RunCursor.Position(values.getLast().requestedAt(),UUID.fromString(values.getLast().id()))):null;return new Page(List.copyOf(values),next);});}
    View detail(AppPrincipal p,UUID caseId,UUID runId){return transaction.execute(s->{limits();scope(p.workspaceId());guard(p,caseId,false);return read(p,caseId,runId);});}
    private void verifyFrozen(RunJson.Start request,InputRow input){if(!input.normalizer().equals(request.normalizerVersion())||!input.providerDigest().equals(request.inputDigests().get("provider"))||!input.applicationDigest().equals(request.inputDigests().get("application")))throw RunProblem.conflict();Map<String,Object> review=new LinkedHashMap<>();review.put("inputVersionId",input.id().toString());review.put("inputDigests",request.inputDigests());review.put("normalizerVersion",input.normalizer());review.put("namespaces",input.namespaces());review.put("captureContext",input.context());review.put("rulesVersion",request.rulesVersion());review.put("currencyVersion",request.currencyVersion());review.put("config",request.config());if(request.referenceSupplied())review.put("referenceAt",request.referenceAt().toString());String actual=HexFormat.of().formatHex(sha(CanonicalCodec.encode("rr.review.v1","Review",review)));if(!actual.equals(request.reviewDigest()))throw RunProblem.conflict();}
    private InputRow input(UUID workspace,UUID caseId,UUID input){var rows=jdbc.query("SELECT v.input_version_id,v.normalizer_version,v.context::text,v.validation_system_ms,v.provider_account,v.provider_sandbox,v.app_system,v.app_environment,encode(pa.sha256,'hex'),encode(aa.sha256,'hex') FROM rr.input_version v JOIN rr.artifact pa ON pa.workspace_id=v.workspace_id AND pa.case_id=v.case_id AND pa.input_version_id=v.input_version_id AND pa.role='provider' JOIN rr.artifact aa ON aa.workspace_id=v.workspace_id AND aa.case_id=v.case_id AND aa.input_version_id=v.input_version_id AND aa.role='application' WHERE v.workspace_id=? AND v.case_id=? AND v.input_version_id=?",(rs,n)->new InputRow(rs.getObject(1,UUID.class),0,rs.getString(2),rs.getString(9),rs.getString(10),StrictJson.object(StrictJson.parse(rs.getString(3).getBytes(java.nio.charset.StandardCharsets.UTF_8))),rs.getLong(4),namespaces(rs.getString(5),rs.getString(6),rs.getString(7),rs.getString(8))),workspace,caseId,input);if(rows.size()!=1)throw RunProblem.notFound();return rows.getFirst();}
    private static Map<String,Object> namespaces(String account,String sandbox,String system,String environment){Map<String,Object> provider=new LinkedHashMap<>();provider.put("provider","stripe");provider.put("accountId",account);provider.put("sandboxId",sandbox);provider.put("livemode",false);Map<String,Object> app=new LinkedHashMap<>();app.put("systemId",system);app.put("environmentId",environment);Map<String,Object> out=new LinkedHashMap<>();out.put("provider",provider);out.put("application",app);return out;}
    private byte[] fingerprint(AppPrincipal p,UUID caseId,RunJson.Start r){Map<String,Object> command=new LinkedHashMap<>();command.put("accountId",p.accountId().toString());command.put("accountGeneration",Long.toString(p.generation()));command.put("apiVersion","v1");command.put("action","START_RUN");command.put("caseId",caseId.toString());command.put("inputVersionId",r.inputVersionId().toString());command.put("inputDigests",r.inputDigests());command.put("reviewDigest",r.reviewDigest());command.put("rulesVersion",r.rulesVersion());command.put("currencyVersion",r.currencyVersion());command.put("normalizerVersion",r.normalizerVersion());command.put("config",r.config());if(r.referenceSupplied())command.put("referenceAt",r.referenceAt().toString());return sha(CanonicalCodec.encode("rr.command.v1","Command:START_RUN",command));}
    private void guard(AppPrincipal p,UUID caseId,boolean active){String state=active?"c.state='ACTIVE'":"c.state IN ('ACTIVE','ARCHIVED')";if(jdbc.queryForObject("SELECT count(*) FROM rr.case_record c JOIN rr.workspace w ON w.workspace_id=c.workspace_id JOIN rr.account a ON a.account_id=w.account_id WHERE c.workspace_id=? AND c.case_id=? AND "+state+" AND a.account_id=? AND a.generation=? AND a.state='ACTIVE'",Integer.class,p.workspaceId(),caseId,p.accountId(),p.generation())!=1)throw RunProblem.notFound();}
    private View read(AppPrincipal p, UUID caseId, UUID runId) {
        var values = jdbc.query(viewSql(" AND r.run_id=?", "r.config::text"), (rs, n) -> view(rs),
                p.workspaceId(), caseId, runId);
        if (values.size()!=1) throw RunProblem.notFound();
        return enrich(p.workspaceId(),caseId,values.getFirst());
    }
    private static String viewSql(String suffix){return viewSql(suffix,"NULL::text");}
    private static String viewSql(String suffix, String configColumn){return "SELECT r.run_id,r.input_id,r.rule_version,r.currency_version,r.normalizer_version,encode(r.config_digest,'hex'),r.reference_at,r.operational_phase,r.requested_at,r.deadline_at,(SELECT count(*) FROM rr.run_attempt a WHERE a.workspace_id=r.workspace_id AND a.case_id=r.case_id AND a.run_id=r.run_id) attempt_count,"+configColumn+" FROM rr.analysis_run r WHERE r.workspace_id=? AND r.case_id=?"+suffix;}
    private static View view(java.sql.ResultSet rs)throws java.sql.SQLException{
        String config = rs.getString(12);
        Map<String,Object> frozen = config == null ? null :
                StrictJson.object(StrictJson.parse(config.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return new View(rs.getObject(1,UUID.class).toString(),rs.getObject(2,UUID.class).toString(),rs.getString(3),
                rs.getString(4),rs.getString(5),rs.getString(6),rs.getTimestamp(7).toInstant(),rs.getString(8),
                rs.getInt(11),rs.getTimestamp(9).toInstant(),rs.getTimestamp(10).toInstant(),null,frozen);
    }
    private View enrich(UUID workspace,UUID caseId,View view){if(!"PUBLISHED".equals(view.state()))return view;UUID run=UUID.fromString(view.id());var artifacts=jdbc.queryForList("SELECT a.role,a.raw_bytes,v.context::text FROM rr.analysis_run r JOIN rr.input_version v ON v.workspace_id=r.workspace_id AND v.case_id=r.case_id AND v.input_version_id=r.input_id JOIN rr.artifact a ON a.workspace_id=v.workspace_id AND a.case_id=v.case_id AND a.input_version_id=v.input_version_id WHERE r.workspace_id=? AND r.case_id=? AND r.run_id=? ORDER BY a.role",workspace,caseId,run);long paymentIntents=0,charges=0,orders=0;Set<String> qualifiers=new TreeSet<>(List.of("DECLARED_NONATOMIC_CAPTURE","EXPORTER_AUTHENTICITY_UNVERIFIED"));for(Map<String,Object> row:artifacts){Map<String,Object> envelope=StrictJson.object(StrictJson.parse((byte[])row.get("raw_bytes")));for(Object item:list(envelope.get("records"))){String kind=(String)StrictJson.object(item).get("kind");if("payment_intent".equals(kind))paymentIntents++;else if("charge".equals(kind))charges++;else if("order".equals(kind))orders++;}Map<String,Object> context=StrictJson.object(StrictJson.parse(((String)row.get("context")).getBytes(java.nio.charset.StandardCharsets.UTF_8)));if(!"complete".equals(context.get("providerCoverage"))||!"complete".equals(context.get("applicationCoverage")))qualifiers.add("LIMITED_EXPORT_COVERAGE");}
        Map<String,long[]> raw=new HashMap<>();for(Map<String,Object> row:jdbc.queryForList("SELECT f.rule_id,f.classification,count(*) n FROM rr.finding f JOIN rr.publication p ON p.workspace_id=f.workspace_id AND p.case_id=f.case_id AND p.run_id=f.run_id AND p.attempt_no=f.attempt_no WHERE f.workspace_id=? AND f.case_id=? AND f.run_id=? GROUP BY f.rule_id,f.classification",workspace,caseId,run)){long[] counts=raw.computeIfAbsent((String)row.get("rule_id"),ignored->new long[6]);String classification=(String)row.get("classification");long n=number(row,"n");int index=switch(classification){case "CONSISTENT"->1;case "DISCREPANCY"->2;case "MORE_EVIDENCE_NEEDED"->3;case "UNSUPPORTED"->4;case "AMBIGUOUS"->5;default->throw new IllegalStateException("UNKNOWN_CLASSIFICATION");};counts[index]+=n;if(index==1||index==2)counts[0]+=n;}
        for(String json:jdbc.queryForList("SELECT f.safe_values::text FROM rr.finding f JOIN rr.publication p ON p.workspace_id=f.workspace_id AND p.case_id=f.case_id AND p.run_id=f.run_id AND p.attempt_no=f.attempt_no WHERE f.workspace_id=? AND f.case_id=? AND f.run_id=?",String.class,workspace,caseId,run))for(Object q:list(StrictJson.object(StrictJson.parse(json.getBytes(java.nio.charset.StandardCharsets.UTF_8))).get("qualifiers")))qualifiers.add((String)q);
        Map<String,CheckCounts> checks=new LinkedHashMap<>();List<String> ids=List.of("DOM-F-001","DOM-F-002","DOM-F-003");List<String> names=List.of("state","currency","amount");for(int i=0;i<ids.size();i++){long[] c=raw.getOrDefault(ids.get(i),new long[6]);checks.put(names.get(i),new CheckCounts(Long.toString(c[0]),Long.toString(c[1]),Long.toString(c[2]),Long.toString(c[3]),Long.toString(c[4]),Long.toString(c[5])));}String findingCount=Long.toString(jdbc.queryForObject("SELECT m.finding_count FROM rr.output_manifest m JOIN rr.publication p ON p.workspace_id=m.workspace_id AND p.case_id=m.case_id AND p.run_id=m.run_id AND p.attempt_no=m.attempt_no WHERE m.workspace_id=? AND m.case_id=? AND m.run_id=? AND m.sealed",Long.class,workspace,caseId,run));Summary summary=new Summary(new InputCounts(Long.toString(paymentIntents),Long.toString(charges),Long.toString(orders)),Map.copyOf(checks),findingCount,List.copyOf(qualifiers));return view.withSummary(summary);}
    private Map<String,Object> one(String sql,Object...args){var rows=jdbc.queryForList(sql,args);if(rows.size()!=1)throw RunProblem.unavailable();return rows.getFirst();}
    private static long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
    private static List<?> list(Object value){if(value instanceof List<?> list)return list;throw new IllegalStateException("INVALID_PUBLISHED_JSON");}
    private static byte[] sha(byte[] bytes){try{return MessageDigest.getInstance("SHA-256").digest(bytes);}catch(GeneralSecurityException e){throw new IllegalStateException(e);}}
    private void scope(UUID workspace){jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());}
    private void limits(){jdbc.execute("SET LOCAL lock_timeout='250ms'");jdbc.execute("SET LOCAL statement_timeout='2s'");jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");}
    private static void key(String key){if(key==null||!key.matches("[A-Za-z0-9_-]{16,128}"))throw RunProblem.malformed();}
}
