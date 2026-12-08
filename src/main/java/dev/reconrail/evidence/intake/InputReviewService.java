package dev.reconrail.evidence.intake;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.reconrail.access.AppPrincipal;
import dev.reconrail.evidence.codec.StrictJson;
import java.math.BigInteger;
import java.util.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service @Profile("auth")
public final class InputReviewService {
    record Digests(String provider,String application) {}
    record Versions(String normalizerVersion) {}
    record Namespaces(Map<String,Object> provider,Map<String,Object> application) {}
    record Counts(String paymentIntents,String charges,String orders) {}
    record InputView(String id,String ordinal,Digests digests,Versions versions,Namespaces namespaces,Map<String,Object> captureContext,Counts counts,String validationSystemMs) {}
    record Page<T>(List<T> items,@JsonInclude(JsonInclude.Include.NON_NULL)String nextCursor) {}
    public record RecordView(Map<String,Object> record,Map<String,Object> source) {}
    private final JdbcTemplate jdbc;private final TransactionTemplate transaction;private final InputCursor cursors;
    InputReviewService(@Qualifier("accessJdbc") JdbcTemplate jdbc,
                       @Qualifier("accessTransactions") PlatformTransactionManager manager, java.time.Clock clock) {
        this.jdbc = jdbc;
        transaction = new TransactionTemplate(manager);
        // Standalone review reads share a snapshot with their authority check. Finding detail joins
        // its caller's already locked transaction. The response gate still checks fresh authority.
        transaction.setReadOnly(true);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        transaction.setTimeout(5);
        cursors = new InputCursor(clock);
    }
    Page<InputView> list(AppPrincipal p,UUID caseId,int pageSize,String cursor){size(pageSize);Long position=cursor==null?null:cursors.inputPosition(cursor,p,caseId,pageSize);return transaction.execute(s->{guard(p,caseId);List<Object> args=new ArrayList<>(List.of(p.workspaceId(),caseId));String after="";if(position!=null){after=" AND v.ordinal<?";args.add(position);}args.add(pageSize+1);List<InputView> values=jdbc.query(descriptorSql(after+" ORDER BY v.ordinal DESC LIMIT ?"),(rs,n)->descriptor(rs),args.toArray());boolean more=values.size()>pageSize;if(more)values=new ArrayList<>(values.subList(0,pageSize));String next=more?cursors.inputs(p,caseId,pageSize,Long.parseLong(values.getLast().ordinal())):null;return new Page<>(List.copyOf(values),next);});}
    InputView detail(AppPrincipal p,UUID caseId,UUID inputId){return transaction.execute(s->{guard(p,caseId);var rows=jdbc.query(descriptorSql(" AND v.input_version_id=?"),(rs,n)->descriptor(rs),p.workspaceId(),caseId,inputId);if(rows.size()!=1)throw IntakeProblem.notFound();return rows.getFirst();});}
    Page<RecordView> records(AppPrincipal p,UUID caseId,UUID inputId,int pageSize,String cursor){size(pageSize);InputCursor.RecordPosition position=cursor==null?null:cursors.recordPosition(cursor,p,caseId,inputId,pageSize);return transaction.execute(s->{guard(p,caseId);requireInput(p.workspaceId(),caseId,inputId);List<Object> args=new ArrayList<>();for(int i=0;i<3;i++)args.addAll(List.of(p.workspaceId(),caseId,inputId));String after="";if(position!=null){after=" WHERE (kind_order,source_ordinal,record_id)>(?,?,?)";args.add(position.kind());args.add(position.ordinal());args.add(position.id());}args.add(pageSize+1);String sql="SELECT * FROM ("+recordUnion()+") records"+after+" ORDER BY kind_order,source_ordinal,record_id LIMIT ?";List<Row> rows=jdbc.query(sql,(rs,n)->new Row(rs.getInt("kind_order"),rs.getLong("source_ordinal"),rs.getString("record_id"),rs.getString("artifact_role"),StrictJson.object(StrictJson.parse(rs.getString("payload").getBytes(java.nio.charset.StandardCharsets.UTF_8)))),args.toArray());boolean more=rows.size()>pageSize;if(more)rows=new ArrayList<>(rows.subList(0,pageSize));List<RecordView> items=new ArrayList<>();for(Row row:rows)items.add(view(row));String next=more?cursors.records(p,caseId,inputId,pageSize,new InputCursor.RecordPosition(rows.getLast().kind(),rows.getLast().ordinal(),rows.getLast().id())):null;return new Page<>(List.copyOf(items),next);});}
    private void guard(AppPrincipal p,UUID caseId){limits();scope(p.workspaceId());var rows=jdbc.queryForList("SELECT c.case_id FROM rr.case_record c JOIN rr.workspace w ON w.workspace_id=c.workspace_id JOIN rr.account a ON a.account_id=w.account_id WHERE c.workspace_id=? AND c.case_id=? AND c.state IN ('ACTIVE','ARCHIVED') AND a.account_id=? AND a.generation=? AND a.state='ACTIVE'",p.workspaceId(),caseId,p.accountId(),p.generation());if(rows.size()!=1)throw IntakeProblem.notFound();}
    private void requireInput(UUID workspace,UUID caseId,UUID input){if(jdbc.queryForObject("SELECT count(*) FROM rr.input_version WHERE workspace_id=? AND case_id=? AND input_version_id=?",Integer.class,workspace,caseId,input)!=1)throw IntakeProblem.notFound();}

    /** Resolve only the normalized records referenced by one published finding. */
    public List<RecordView> referencedRecords(AppPrincipal principal, UUID caseId, UUID inputId,
                                               Map<String, List<Integer>> references) {
        if (references.isEmpty()) return List.of();
        if (references.values().stream().mapToInt(List::size).sum() > 16) throw IntakeProblem.invalid();
        return transaction.execute(status -> {
            guard(principal, caseId);
            requireInput(principal.workspaceId(), caseId, inputId);
            var args = new ArrayList<Object>();
            for (int branch = 0; branch < 3; branch++) {
                args.addAll(List.of(principal.workspaceId(), caseId, inputId));
            }
            var predicates = new ArrayList<String>();
            for (var entry : references.entrySet()) {
                String role = entry.getKey();
                var indexes = new TreeSet<>(entry.getValue());
                if (!Set.of("provider", "application").contains(role) || indexes.isEmpty()
                        || indexes.first() < 0 || indexes.last() >= 10000) throw IntakeProblem.invalid();
                predicates.add("(artifact_role=? AND source_ordinal IN ("
                        + String.join(",", Collections.nCopies(indexes.size(), "?")) + "))");
                args.add(role);
                indexes.forEach(index -> args.add((long) index + 1));
            }
            return List.copyOf(jdbc.query("SELECT * FROM (" + recordUnion() + ") records WHERE "
                    + String.join(" OR ", predicates) + " ORDER BY artifact_role,source_ordinal LIMIT 17",
                    (row, index) -> view(new Row(row.getInt("kind_order"), row.getLong("source_ordinal"),
                            row.getString("record_id"), row.getString("artifact_role"),
                            StrictJson.object(StrictJson.parse(row.getString("payload")
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8))))), args.toArray()));
        });
    }
    private static void size(int value){if(value<1||value>50)throw IntakeProblem.invalid();}
    private void scope(UUID workspace){jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());}
    private void limits(){jdbc.execute("SET LOCAL lock_timeout='250ms'");jdbc.execute("SET LOCAL statement_timeout='2s'");jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");}
    private static String descriptorSql(String suffix){return "SELECT v.input_version_id,v.ordinal,v.normalizer_version,v.provider_account,v.provider_sandbox,v.app_system,v.app_environment,v.context::text,v.validation_system_ms,encode(pa.sha256,'hex') provider_digest,encode(aa.sha256,'hex') application_digest,(SELECT count(*) FROM rr.provider_payment p WHERE p.workspace_id=v.workspace_id AND p.case_id=v.case_id AND p.input_version_id=v.input_version_id) payment_count,(SELECT count(*) FROM rr.provider_charge c WHERE c.workspace_id=v.workspace_id AND c.case_id=v.case_id AND c.input_version_id=v.input_version_id) charge_count,(SELECT count(*) FROM rr.application_order o WHERE o.workspace_id=v.workspace_id AND o.case_id=v.case_id AND o.input_version_id=v.input_version_id) order_count FROM rr.input_version v JOIN rr.artifact pa ON pa.workspace_id=v.workspace_id AND pa.case_id=v.case_id AND pa.input_version_id=v.input_version_id AND pa.role='provider' JOIN rr.artifact aa ON aa.workspace_id=v.workspace_id AND aa.case_id=v.case_id AND aa.input_version_id=v.input_version_id AND aa.role='application' WHERE v.workspace_id=? AND v.case_id=?"+suffix;}
    private static InputView descriptor(java.sql.ResultSet rs)throws java.sql.SQLException{return new InputView(rs.getObject("input_version_id",UUID.class).toString(),Long.toString(rs.getLong("ordinal")),new Digests(rs.getString("provider_digest"),rs.getString("application_digest")),new Versions(rs.getString("normalizer_version")),new Namespaces(map("provider","stripe","accountId",rs.getString("provider_account"),"sandboxId",rs.getString("provider_sandbox"),"livemode",false),map("systemId",rs.getString("app_system"),"environmentId",rs.getString("app_environment"))),StrictJson.object(StrictJson.parse(rs.getString("context").getBytes(java.nio.charset.StandardCharsets.UTF_8))),new Counts(Long.toString(rs.getLong("payment_count")),Long.toString(rs.getLong("charge_count")),Long.toString(rs.getLong("order_count"))),Long.toString(rs.getLong("validation_system_ms")));}
    private static String recordUnion(){return "SELECT 1 kind_order,p.source_ordinal,p.payment_id::text record_id,'provider' artifact_role,jsonb_build_object('kind','payment_intent','id',p.payment_id,'observation',jsonb_strip_nulls(jsonb_build_object('readStart',p.observed_start,'readEnd',p.observed_end,'clockErrorUs',p.clock_error_us::text)),'status',p.status,'captureMethod',p.capture_method,'amount',p.amount::text,'amountReceived',p.amount_received::text,'amountCapturable',p.amount_capturable::text,'currency',p.currency,'latestChargeId',p.latest_charge_id,'presence',p.presence)::text payload FROM rr.provider_payment p WHERE p.workspace_id=? AND p.case_id=? AND p.input_version_id=? UNION ALL SELECT 2,c.source_ordinal,c.charge_id::text,'provider',jsonb_build_object('kind','charge','id',c.charge_id,'observation',jsonb_strip_nulls(jsonb_build_object('readStart',c.observed_start,'readEnd',c.observed_end,'clockErrorUs',c.clock_error_us::text)),'paymentIntentId',c.payment_intent_id,'status',c.status,'paid',c.paid,'captured',c.captured,'disputed',c.disputed,'amount',c.amount::text,'amountCaptured',c.amount_captured::text,'amountRefunded',c.amount_refunded::text,'currency',c.currency,'actualMethodType',c.actual_method_type,'presence',c.presence)::text FROM rr.provider_charge c WHERE c.workspace_id=? AND c.case_id=? AND c.input_version_id=? UNION ALL SELECT 3,o.source_ordinal,o.order_id::text,'application',jsonb_build_object('kind','order','id',o.order_id,'observation',jsonb_strip_nulls(jsonb_build_object('readStart',o.observed_start,'readEnd',o.observed_end,'clockErrorUs',o.clock_error_us::text)),'paymentReference',o.payment_reference,'paymentState',o.payment_state,'rawPaymentState',o.raw_payment_state,'expectedAmount',o.expected_amount::text,'expectedCurrency',o.expected_currency,'expectationRevision',o.expectation_revision,'presence',o.presence)::text FROM rr.application_order o WHERE o.workspace_id=? AND o.case_id=? AND o.input_version_id=?";}
    private record Row(int kind,long ordinal,String id,String role,Map<String,Object> payload) {}
    private static RecordView view(Row row){Map<String,Object> sourcePayload=new LinkedHashMap<>(row.payload());Map<String,Object> presence=StrictJson.object(sourcePayload.remove("presence"));Map<String,Object> record=new LinkedHashMap<>();record.put("kind",sourcePayload.remove("kind"));record.put("id",sourcePayload.remove("id"));record.put("observation",sourcePayload.remove("observation"));for(var entry:sourcePayload.entrySet()){int state=((BigInteger)presence.getOrDefault(entry.getKey(),BigInteger.ZERO)).intValueExact();if(state==1)record.put(entry.getKey(),null);else if(state==2)record.put(entry.getKey(),entry.getValue());}return new RecordView(Collections.unmodifiableMap(record),map("artifactRole",row.role(),"recordIndex",row.ordinal()-1,"fieldPointer","/records/"+(row.ordinal()-1)));}
    private static Map<String,Object> map(Object... values){Map<String,Object> out=new LinkedHashMap<>();for(int i=0;i<values.length;i+=2)out.put((String)values[i],values[i+1]);return Collections.unmodifiableMap(out);}
}
