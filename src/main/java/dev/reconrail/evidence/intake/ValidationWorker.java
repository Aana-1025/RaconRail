package dev.reconrail.evidence.intake;

import dev.reconrail.evidence.codec.*;
import dev.reconrail.lifecycle.AuthorityScope;
import dev.reconrail.lifecycle.IoGate;
import dev.reconrail.lifecycle.JdbcAuthorityProbe;
import java.io.IOException;
import java.math.*;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionTimedOutException;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("auth")
final class ValidationWorker {
    private static final Logger LOG = LoggerFactory.getLogger(ValidationWorker.class);
    // Larger batches reduce round trips while keeping each statement well within PostgreSQL's bind limit.
    static final int INSERT_BATCH_SIZE = 512;
    private record Receipt(UUID handle,String state,long bytes,byte[] providerDigest,byte[] applicationDigest,Map<String,Object> providerNamespace,Map<String,Object> applicationNamespace) {}
    private record Accepted(UUID inputId,long charge) {}
    private record PreparedInput(UUID id, Map<String,Object> providerNamespace, Map<String,Object> applicationNamespace,
                                 Map<String,Object> context, byte[] contextDigest, String contextJson,
                                 List<Object[]> payments, List<Object[]> charges, List<Object[]> orders,
                                 long artifactAndRecordCharge) {}
    private final JdbcTemplate jdbc;private final TransactionTemplate transaction;private final Clock clock;private final StagingStore staging;
    private final IoGate gate;
    private final JdbcAuthorityProbe authority;
    ValidationWorker(@Qualifier("workerJdbc")JdbcTemplate jdbc,@Qualifier("workerTransactions")PlatformTransactionManager manager,Clock clock,StagingStore staging,IoGate gate){this.jdbc=jdbc;this.clock=clock;this.staging=staging;this.gate=gate;this.authority=new JdbcAuthorityProbe(jdbc,manager);transaction=new TransactionTemplate(manager);transaction.setTimeout(5);}

    void execute(IntakeWork work){
        AuthorityScope scope;
        try{scope=authority.scheduledCase(work.workspaceId(),work.caseId(),work.accountGeneration(),work.caseGeneration());}
        catch(JdbcAuthorityProbe.NotCurrent stale){return;}
        catch(IOException failure){throw new IllegalStateException("VALIDATION_AUTHORITY_UNAVAILABLE",failure);}
        try (var hold = gate.holdWork(scope, authority)) {
            executeHeld(work, scope);
        } catch (JdbcAuthorityProbe.NotCurrent stale) {
            return;
        } catch (IOException failure) {
            throw new IllegalStateException("VALIDATION_AUTHORITY_UNAVAILABLE", failure);
        }
    }

    private void executeHeld(IntakeWork work, AuthorityScope scope) {
        Receipt receipt=gate.transaction(scope,()->transaction.execute(s->claim(work)));if(receipt==null)return;
        if("VALIDATED".equals(receipt.state())){cleanupAccepted(scope,work,receipt);return;}
        if("REJECTED".equals(receipt.state())||"LOST".equals(receipt.state())){cleanupTerminal(scope,work,receipt);return;}
        byte[] provider,application;long started=System.nanoTime();
        try{provider=staging.read(receipt.handle(),"provider");application=staging.read(receipt.handle(),"application");}
        catch(RuntimeException unavailable){throw new IllegalStateException("STAGING_READ_FAILED");}
        if(!MessageDigest.isEqual(receipt.providerDigest(),HexFormat.of().parseHex(EvidencePair.hash(provider)))||!MessageDigest.isEqual(receipt.applicationDigest(),HexFormat.of().parseHex(EvidencePair.hash(application)))){reject(scope,work,receipt,"DIGEST_MISMATCH");return;}
        EvidencePair.Pair pair;
        try{pair=EvidencePair.validate(provider,application,receipt.providerNamespace(),receipt.applicationNamespace());}
        catch(EvidenceException invalid){reject(scope,work,receipt,"INVALID_EVIDENCE");return;}
        long elapsed=Math.max(0,(System.nanoTime()-started)/1_000_000L);
        PreparedInput prepared = prepare(work, pair, provider, application);
        Accepted accepted = persist(scope, work, pair, prepared, provider, application, elapsed);
        if(accepted.inputId()==null)cleanupTerminal(scope,work,receipt);else cleanupAccepted(scope,work,receipt);
    }

    private Accepted persist(AuthorityScope scope, IntakeWork work, EvidencePair.Pair pair, PreparedInput prepared,
                             byte[] provider, byte[] application, long elapsed) {
        long attemptStarted = System.nanoTime();
        try {
            return gate.transaction(scope, () -> transaction.execute(s -> accept(work, pair, prepared, provider, application, elapsed)));
        } catch (QueryTimeoutException | TransactionTimedOutException rolledBack) {
            // The first callback rolled back. Recheck authority and reuse the prepared pair in one fresh attempt.
            LOG.info("Retrying intake acceptance after a database timeout");
            long retryElapsed = elapsed + Math.max(0, (System.nanoTime() - attemptStarted) / 1_000_000L);
            return gate.transaction(scope, () -> transaction.execute(s -> accept(work, pair, prepared, provider, application, retryElapsed)));
        }
    }

    private Receipt claim(IntakeWork work){
        limits();scope(work.workspaceId());
        String sql="""
            SELECT i.temporary_handle,i.state,i.received_bytes,i.provider_sha256,i.application_sha256,
                c.provider_namespace::text,c.app_namespace::text,i.staging_incarnation
            FROM rr.intake i JOIN rr.case_record c USING(workspace_id,case_id)
            JOIN rr.workspace w USING(workspace_id) JOIN rr.account a ON a.account_id=w.account_id
            WHERE i.workspace_id=? AND i.case_id=? AND i.intake_id=? AND i.slot_held
                AND i.receipt_account_generation=? AND i.receipt_case_generation=?
                AND a.generation=? AND a.state='ACTIVE' AND c.generation=? AND c.state='ACTIVE'
            FOR UPDATE OF i,c,a
            """;
        var rows=jdbc.query(sql,(rs,n)->{
            if (!gate.workIncarnation().equals(rs.getObject("staging_incarnation", UUID.class))) {
                throw new IllegalStateException("STAGING_CONTINUITY_REQUIRED");
            }
            return new Receipt(rs.getObject(1,UUID.class),rs.getString(2),rs.getLong(3),rs.getBytes(4),rs.getBytes(5),
                StrictJson.object(StrictJson.parse(rs.getString(6).getBytes(java.nio.charset.StandardCharsets.UTF_8))),
                StrictJson.object(StrictJson.parse(rs.getString(7).getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        },work.workspaceId(),work.caseId(),work.intakeId(),work.accountGeneration(),work.caseGeneration(),work.accountGeneration(),work.caseGeneration());
        if(rows.size()!=1)return null;Receipt receipt=rows.getFirst();if("ACCEPTED".equals(receipt.state())||(!Set.of("VALIDATION_PENDING","VALIDATING","VALIDATED","REJECTED","LOST").contains(receipt.state())))return null;if("VALIDATION_PENDING".equals(receipt.state()))jdbc.update("UPDATE rr.intake SET state='VALIDATING',updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND intake_id=?",Timestamp.from(now()),work.workspaceId(),work.caseId(),work.intakeId());return receipt;
    }

    private PreparedInput prepare(IntakeWork work, EvidencePair.Pair pair, byte[] provider, byte[] application) {
        UUID input = UUID.randomUUID();
        // The codec charges timestamps at a fixed width. PostgreSQL still sets the persisted row times.
        String created = instant(now());
        var p = pair.provider().envelope();
        var a = pair.application().envelope();
        var context = capture(p, a);
        var providerRecords = (List<?>) p.get("records");
        var applicationRecords = (List<?>) a.get("records");
        long charge = AccountingCodec.encode("rr.artifact",
            artifact(work,input,"provider",provider,pair.provider().sha256(),providerRecords.size(),created)).totalBytes();
        charge = Math.addExact(charge, AccountingCodec.encode("rr.artifact",
            artifact(work,input,"application",application,pair.application().sha256(),applicationRecords.size(),created)).totalBytes());
        List<Object[]> payments = new ArrayList<>(), charges = new ArrayList<>(), orders = new ArrayList<>();
        int ordinal = 0;
        for (Object value : providerRecords) {
            ordinal++;
            var source = StrictJson.object(value);
            if ("payment_intent".equals(source.get("kind"))) {
                var row = payment(work,input,source,ordinal,created);
                charge = Math.addExact(charge, AccountingCodec.encode("rr.provider_payment",row).totalBytes());
                payments.add(paymentArgs(row));
            } else {
                var row = charge(work,input,source,ordinal,created);
                charge = Math.addExact(charge, AccountingCodec.encode("rr.provider_charge",row).totalBytes());
                charges.add(chargeArgs(row));
            }
        }
        ordinal = 0;
        for (Object value : applicationRecords) {
            var row = order(work,input,StrictJson.object(value),++ordinal,created);
            charge = Math.addExact(charge, AccountingCodec.encode("rr.application_order",row).totalBytes());
            orders.add(orderArgs(row));
        }
        return new PreparedInput(input, StrictJson.object(p.get("providerNamespace")),
            StrictJson.object(a.get("appNamespace")), context, sha(CanonicalCodec.encode("rr.review.v1","CaptureContext",context)),
            AccountingCodec.json(context), payments, charges, orders, charge);
    }

    private Accepted accept(IntakeWork work, EvidencePair.Pair pair, PreparedInput prepared, byte[] provider, byte[] application, long elapsed) {
        limits();scope(work.workspaceId());
        var gate=jdbc.queryForList("SELECT i.state FROM rr.intake i JOIN rr.case_record c ON c.workspace_id=i.workspace_id AND c.case_id=i.case_id JOIN rr.workspace w ON w.workspace_id=i.workspace_id JOIN rr.account a ON a.account_id=w.account_id WHERE i.workspace_id=? AND i.case_id=? AND i.intake_id=? AND i.state='VALIDATING' AND i.receipt_account_generation=? AND i.receipt_case_generation=? AND a.generation=? AND a.state='ACTIVE' AND c.generation=? AND c.state='ACTIVE' FOR UPDATE OF i,c,a",work.workspaceId(),work.caseId(),work.intakeId(),work.accountGeneration(),work.caseGeneration(),work.accountGeneration(),work.caseGeneration());if(gate.size()!=1)throw new IllegalStateException("INTAKE_AUTHORITY_CHANGED");
        var workspace=jdbc.queryForMap("SELECT used_bytes,reserved_bytes FROM rr.workspace WHERE workspace_id=? FOR UPDATE",work.workspaceId());
        Instant created=now();String createdText=instant(created),xid=jdbc.queryForObject("SELECT pg_current_xact_id()::text",String.class);
        UUID input=prepared.id();
        long ordinal=jdbc.queryForObject("SELECT coalesce(max(ordinal),0)+1 FROM rr.input_version WHERE workspace_id=? AND case_id=?",Long.class,work.workspaceId(),work.caseId());
        var pn=prepared.providerNamespace();var an=prepared.applicationNamespace();var context=prepared.context();byte[] contextDigest=prepared.contextDigest();
        Map<String,Object> inputRow=map("workspace_id",work.workspaceId().toString(),"case_id",work.caseId().toString(),"input_version_id",input.toString(),"ordinal",Long.toString(ordinal),"intake_id",work.intakeId().toString(),"normalizer_version","stripe-card-order-normalizer-v1","provider_account",pn.get("accountId"),"provider_sandbox",pn.get("sandboxId"),"app_system",an.get("systemId"),"app_environment",an.get("environmentId"),"context",context,"context_digest",contextDigest,"validation_system_ms",Long.toString(elapsed),"provider_role","provider","application_role","application","created_at",createdText,"accepted_transaction",xid);
        long charge=Math.addExact(AccountingCodec.encode("rr.input_version",inputRow).totalBytes(),prepared.artifactAndRecordCharge());
        long used=((Number)workspace.get("used_bytes")).longValue(),reserved=((Number)workspace.get("reserved_bytes")).longValue();if(charge>524_288_000L-used-reserved){jdbc.update("UPDATE rr.intake SET state='REJECTED',last_error_code='QUOTA_EXCEEDED',updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND intake_id=?",Timestamp.from(created),work.workspaceId(),work.caseId(),work.intakeId());return new Accepted(null,0);}
        jdbc.update("INSERT INTO rr.input_version(workspace_id,case_id,input_version_id,ordinal,intake_id,normalizer_version,provider_account,provider_sandbox,app_system,app_environment,context,context_digest,validation_system_ms) VALUES(?,?,?,?,?,'stripe-card-order-normalizer-v1',?,?,?,?,?::jsonb,?,?)",work.workspaceId(),work.caseId(),input,ordinal,work.intakeId(),pn.get("accountId"),pn.get("sandboxId"),an.get("systemId"),an.get("environmentId"),prepared.contextJson(),contextDigest,elapsed);
        insertArtifact(work,input,"provider",provider,pair.provider().sha256(),prepared.payments().size()+prepared.charges().size());
        insertArtifact(work,input,"application",application,pair.application().sha256(),prepared.orders().size());
        insertRows("""
            INSERT INTO rr.provider_payment(workspace_id,case_id,input_version_id,payment_id,source_ordinal,status,
                capture_method,amount,amount_received,amount_capturable,currency,latest_charge_id,
                observed_start,observed_end,clock_error_us,presence) VALUES
            """, prepared.payments());
        insertRows("""
            INSERT INTO rr.provider_charge(workspace_id,case_id,input_version_id,charge_id,source_ordinal,payment_intent_id,
                status,paid,captured,disputed,amount,amount_captured,amount_refunded,currency,actual_method_type,
                observed_start,observed_end,clock_error_us,presence) VALUES
            """, prepared.charges());
        insertRows("""
            INSERT INTO rr.application_order(workspace_id,case_id,input_version_id,order_id,source_ordinal,payment_reference,
                payment_state,raw_payment_state,expected_amount,expected_currency,expectation_revision,
                observed_start,observed_end,clock_error_us,presence) VALUES
            """, prepared.orders());
        jdbc.update("INSERT INTO rr.quota_allocation(workspace_id,case_id,allocation_id,resource_kind,resource_id,codec_version,state,reserved_bytes,charged_bytes,created_at,updated_at,row_version) VALUES(?,?,?,'INPUT_VERSION',?,'AccountingCodecV1','CHARGED',0,?,?,?,1)",work.workspaceId(),work.caseId(),UUID.randomUUID(),input,charge,Timestamp.from(created),Timestamp.from(created));
        if(jdbc.update("UPDATE rr.workspace SET used_bytes=used_bytes+?,updated_at=?,row_version=row_version+1 WHERE workspace_id=?",charge,Timestamp.from(created),work.workspaceId())!=1)throw new IllegalStateException("WORKSPACE_UPDATE_FAILED");
        if(jdbc.update("UPDATE rr.intake SET state='VALIDATED',last_error_code=NULL,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND intake_id=? AND state='VALIDATING'",Timestamp.from(created),work.workspaceId(),work.caseId(),work.intakeId())!=1)throw new IllegalStateException("INTAKE_STATE_CHANGED");
        return new Accepted(input,charge);
    }

    private void reject(AuthorityScope authorityScope, IntakeWork work, Receipt receipt, String code) {
        gate.transaction(authorityScope, () -> transaction.execute(status -> {
            limits();scope(work.workspaceId());
            jdbc.update("""
                UPDATE rr.intake SET state='REJECTED',last_error_code=?,updated_at=?,row_version=row_version+1
                WHERE workspace_id=? AND case_id=? AND intake_id=? AND staging_incarnation=?
                  AND state IN ('VALIDATION_PENDING','VALIDATING')
                """,code,Timestamp.from(now()),work.workspaceId(),work.caseId(),work.intakeId(),gate.workIncarnation());
            return null;
        }));
        cleanupTerminal(authorityScope, work, receipt);
    }
    private void cleanupAccepted(AuthorityScope authorityScope,IntakeWork work,Receipt receipt){
        if(!staging.delete(receipt.handle()))throw new IllegalStateException("STAGING_CLEANUP_FAILED");
        gate.transaction(authorityScope,()->transaction.execute(s->{
            limits();lockAdmission();scope(work.workspaceId());
            var current=jdbc.queryForList("""
                SELECT a.account_id
                FROM rr.account a JOIN rr.workspace w USING(account_id) JOIN rr.case_record c USING(workspace_id)
                WHERE a.account_id=? AND a.generation=? AND a.state='ACTIVE' AND w.workspace_id=? AND c.case_id=?
                    AND c.generation=? AND c.state='ACTIVE'
                FOR SHARE OF a,c
                """,authorityScope.accountId(),work.accountGeneration(),work.workspaceId(),work.caseId(),work.caseGeneration());
            if(current.size()!=1)throw new IllegalStateException("INTAKE_AUTHORITY_CHANGED");
            release(work,"VALIDATED","ACCEPTED");return null;
        }));
    }
    private void cleanupTerminal(AuthorityScope authorityScope, IntakeWork work, Receipt receipt) {
        if (!staging.delete(receipt.handle())) throw new IllegalStateException("STAGING_CLEANUP_FAILED");
        gate.transaction(authorityScope, () -> transaction.execute(status -> {
            limits();
            lockAdmission();
            scope(work.workspaceId());
            release(work, null, null);
            return null;
        }));
    }

    private void release(IntakeWork work, String required, String next) {
        var rows = jdbc.queryForList("""
            SELECT state,staged_charge_bytes,received_bytes,slot_held FROM rr.intake
            WHERE workspace_id=? AND case_id=? AND intake_id=? AND staging_incarnation=? FOR UPDATE
            """, work.workspaceId(), work.caseId(), work.intakeId(), gate.workIncarnation());
        if (rows.isEmpty() || !Boolean.TRUE.equals(rows.getFirst().get("slot_held"))) return;
        var row = rows.getFirst();
        String state = (String) row.get("state");
        if (required == null ? !Set.of("REJECTED", "LOST").contains(state) : !required.equals(state)) return;
        long bytes = ((Number) row.get("staged_charge_bytes")).longValue();
        String target = next == null ? state : next;
        jdbc.update("""
            UPDATE rr.intake SET state=?,slot_held=false,
                staged_charge_bytes=CASE WHEN staging_incarnation IS NULL THEN NULL ELSE 0 END,
                updated_at=?,row_version=row_version+1
            WHERE workspace_id=? AND case_id=? AND intake_id=?
            """, target, Timestamp.from(now()), work.workspaceId(), work.caseId(), work.intakeId());
        if (jdbc.update("""
            UPDATE rr.service_admission SET staged_pairs=staged_pairs-1,staged_bytes=staged_bytes-?,
                updated_at=?,row_version=row_version+1
            WHERE singleton=1 AND staged_pairs>0 AND staged_bytes>=?
            """, bytes, Timestamp.from(now()), bytes) != 1) {
            throw new IllegalStateException("ADMISSION_RECONCILIATION_FAILED");
        }
    }

    private void lockAdmission() {
        jdbc.queryForObject("SELECT singleton FROM rr.service_admission WHERE singleton=1 FOR UPDATE", Integer.class);
    }

    private void insertArtifact(IntakeWork w,UUID input,String role,byte[] raw,String digest,int records){jdbc.update("INSERT INTO rr.artifact(workspace_id,case_id,input_version_id,role,raw_bytes,sha256,logical_records) VALUES(?,?,?,?,?,?,?)",w.workspaceId(),w.caseId(),input,role,raw,HexFormat.of().parseHex(digest),records);}
    private void insertRows(String sql, List<Object[]> rows) {
        if (rows.isEmpty()) return;
        int width = rows.getFirst().length;
        // SQL contains only fixed column names and generated placeholders. All record fields stay bound.
        String tuple = "(" + "?,".repeat(width - 1) + "?::jsonb)";
        for (int first = 0; first < rows.size(); first += INSERT_BATCH_SIZE) {
            int count = Math.min(INSERT_BATCH_SIZE, rows.size() - first);
            var args = new Object[count * width];
            for (int index = 0; index < count; index++) {
                System.arraycopy(rows.get(first + index), 0, args, index * width, width);
            }
            String values = String.join(",", Collections.nCopies(count, tuple));
            if (jdbc.update(sql + values, args) != count) {
                throw new IllegalStateException("INTAKE_RECORD_COUNT_MISMATCH");
            }
        }
    }

    private static Object[] paymentArgs(Map<String,Object> r){return new Object[]{uuid(r,"workspace_id"),uuid(r,"case_id"),uuid(r,"input_version_id"),r.get("payment_id"),number(r,"source_ordinal"),r.get("status"),r.get("capture_method"),decimal(r,"amount"),decimal(r,"amount_received"),decimal(r,"amount_capturable"),r.get("currency"),r.get("latest_charge_id"),timestamp(r,"observed_start"),timestamp(r,"observed_end"),nullableLong(r,"clock_error_us"),AccountingCodec.json(r.get("presence"))};}
    private static Object[] chargeArgs(Map<String,Object> r){return new Object[]{uuid(r,"workspace_id"),uuid(r,"case_id"),uuid(r,"input_version_id"),r.get("charge_id"),number(r,"source_ordinal"),r.get("payment_intent_id"),r.get("status"),r.get("paid"),r.get("captured"),r.get("disputed"),decimal(r,"amount"),decimal(r,"amount_captured"),decimal(r,"amount_refunded"),r.get("currency"),r.get("actual_method_type"),timestamp(r,"observed_start"),timestamp(r,"observed_end"),nullableLong(r,"clock_error_us"),AccountingCodec.json(r.get("presence"))};}
    private static Object[] orderArgs(Map<String,Object> r){return new Object[]{uuid(r,"workspace_id"),uuid(r,"case_id"),uuid(r,"input_version_id"),r.get("order_id"),number(r,"source_ordinal"),r.get("payment_reference"),r.get("payment_state"),r.get("raw_payment_state"),decimal(r,"expected_amount"),r.get("expected_currency"),r.get("expectation_revision"),timestamp(r,"observed_start"),timestamp(r,"observed_end"),nullableLong(r,"clock_error_us"),AccountingCodec.json(r.get("presence"))};}

    private static Map<String,Object> capture(Map<String,Object> p,Map<String,Object> a){return map("captureId",p.get("captureId"),"providerCapturedAt",p.get("capturedAt"),"applicationCapturedAt",a.get("capturedAt"),"providerCoverage",p.get("coverage"),"applicationCoverage",a.get("coverage"),"providerSourceVersion",p.get("sourceVersion"),"applicationSourceVersion",a.get("sourceVersion"),"providerExporterVersion",p.get("exporterVersion"),"applicationExporterVersion",a.get("exporterVersion"));}
    private static Map<String,Object> artifact(IntakeWork w,UUID input,String role,byte[] raw,String digest,int records,String created){return map("workspace_id",w.workspaceId().toString(),"case_id",w.caseId().toString(),"input_version_id",input.toString(),"role",role,"raw_bytes",raw,"sha256",HexFormat.of().parseHex(digest),"logical_records",Integer.toString(records),"created_at",created);}
    private static Map<String,Object> payment(IntakeWork w,UUID input,Map<String,Object> source,int ordinal,String created){Map<String,Object> o=observation(source);return map("workspace_id",w.workspaceId().toString(),"case_id",w.caseId().toString(),"input_version_id",input.toString(),"payment_id",source.get("id"),"source_ordinal",Integer.toString(ordinal),"status",source.get("status"),"capture_method",source.get("captureMethod"),"amount",source.get("amount"),"amount_received",source.get("amountReceived"),"amount_capturable",source.get("amountCapturable"),"currency",source.get("currency"),"latest_charge_id",source.get("latestChargeId"),"observed_start",o.get("readStart"),"observed_end",o.get("readEnd"),"clock_error_us",o.get("clockErrorUs"),"presence",presence(source,List.of("status","captureMethod","amount","amountReceived","amountCapturable","currency","latestChargeId")),"created_at",created);}
    private static Map<String,Object> charge(IntakeWork w,UUID input,Map<String,Object> source,int ordinal,String created){Map<String,Object> o=observation(source);return map("workspace_id",w.workspaceId().toString(),"case_id",w.caseId().toString(),"input_version_id",input.toString(),"charge_id",source.get("id"),"source_ordinal",Integer.toString(ordinal),"payment_intent_id",source.get("paymentIntentId"),"status",source.get("status"),"paid",source.get("paid"),"captured",source.get("captured"),"disputed",source.get("disputed"),"amount",source.get("amount"),"amount_captured",source.get("amountCaptured"),"amount_refunded",source.get("amountRefunded"),"currency",source.get("currency"),"actual_method_type",source.get("actualMethodType"),"observed_start",o.get("readStart"),"observed_end",o.get("readEnd"),"clock_error_us",o.get("clockErrorUs"),"presence",presence(source,List.of("paymentIntentId","status","paid","captured","disputed","amount","amountCaptured","amountRefunded","currency","actualMethodType")),"created_at",created);}
    private static Map<String,Object> order(IntakeWork w,UUID input,Map<String,Object> source,int ordinal,String created){Map<String,Object> o=observation(source);return map("workspace_id",w.workspaceId().toString(),"case_id",w.caseId().toString(),"input_version_id",input.toString(),"order_id",source.get("id"),"source_ordinal",Integer.toString(ordinal),"payment_reference",source.get("paymentReference"),"payment_state",source.get("paymentState"),"raw_payment_state",source.get("rawPaymentState"),"expected_amount",source.get("expectedAmount"),"expected_currency",source.get("expectedCurrency"),"expectation_revision",source.get("expectationRevision"),"observed_start",o.get("readStart"),"observed_end",o.get("readEnd"),"clock_error_us",o.get("clockErrorUs"),"presence",presence(source,List.of("paymentReference","paymentState","rawPaymentState","expectedAmount","expectedCurrency","expectationRevision")),"created_at",created);}
    private static Map<String,Object> observation(Map<String,Object> source){return StrictJson.object(source.get("observation"));}
    private static Map<String,Object> presence(Map<String,Object> source,List<String> names){Map<String,Object> result=new LinkedHashMap<>();for(String name:names)result.put(name,BigInteger.valueOf(!source.containsKey(name)?0:source.get(name)==null?1:2));return result;}
    private static Map<String,Object> map(Object... values){Map<String,Object> out=new LinkedHashMap<>();for(int i=0;i<values.length;i+=2)out.put((String)values[i],values[i+1]);return out;}
    private static byte[] sha(byte[] value){try{return MessageDigest.getInstance("SHA-256").digest(value);}catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}
    private static String instant(Instant value){return value.truncatedTo(ChronoUnit.MICROS).toString();}
    private static UUID uuid(Map<String,Object> row,String key){return UUID.fromString((String)row.get(key));}
    private static long number(Map<String,Object> row,String key){return Long.parseLong((String)row.get(key));}
    private static BigDecimal decimal(Map<String,Object> row,String key){Object value=row.get(key);return value==null?null:new BigDecimal((String)value);}
    private static Long nullableLong(Map<String,Object> row,String key){Object value=row.get(key);return value==null?null:Long.valueOf((String)value);}
    private static Timestamp timestamp(Map<String,Object> row,String key){Object value=row.get(key);return value==null?null:Timestamp.from(StrictJson.instant(value));}
    private void scope(UUID workspace){jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());}
    private void limits(){jdbc.execute("SET LOCAL lock_timeout='250ms'");jdbc.execute("SET LOCAL statement_timeout='2s'");jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");}
    private Instant now(){return clock.instant().truncatedTo(ChronoUnit.MICROS);}
}
