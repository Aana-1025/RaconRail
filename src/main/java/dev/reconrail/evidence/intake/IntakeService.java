package dev.reconrail.evidence.intake;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.reconrail.access.AppPrincipal;
import dev.reconrail.lifecycle.AuthorityScope;
import dev.reconrail.lifecycle.IoGate;
import dev.reconrail.lifecycle.JdbcAuthorityProbe;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("auth")
final class IntakeService {
    record ErrorEntry(String path,String reason) {}
    record Counts(long paymentIntents,long charges,long orders) {}
    record View(String id,String state,List<ErrorEntry> errors,@JsonInclude(JsonInclude.Include.NON_NULL) Counts counts,
                @JsonInclude(JsonInclude.Include.NON_NULL) String inputVersionId,@JsonInclude(JsonInclude.Include.NON_NULL) Long validationSystemMs,
                Instant expiresAt,@JsonInclude(JsonInclude.Include.NON_NULL) Boolean truncated) {}
    record Receipt(View view,boolean replay) {}
    private record Reservation(UUID intakeId,UUID handle,long caseGeneration,View replay) {}

    static final long RESERVED_PAIR_BYTES=20L*1024*1024;
    private final JdbcTemplate jdbc;private final TransactionTemplate transaction;private final Clock clock;private final StagingStore staging;private final IntakeSchedulerProducer scheduler;
    private final IoGate gate;
    private final JdbcAuthorityProbe authority;
    IntakeService(@Qualifier("accessJdbc") JdbcTemplate jdbc,@Qualifier("accessTransactions") PlatformTransactionManager manager,Clock clock,StagingStore staging,IntakeSchedulerProducer scheduler,IoGate gate,JdbcAuthorityProbe authority){this.jdbc=jdbc;this.clock=clock;this.staging=staging;this.scheduler=scheduler;this.gate=gate;this.authority=authority;transaction=new TransactionTemplate(manager);transaction.setTimeout(5);}

    Receipt receive(AppPrincipal principal,UUID caseId,String key,String providerDigest,String applicationDigest,String contentType,String contentEncoding,Long contentLength,InputStream body){
        commandKey(key);digest(providerDigest);digest(applicationDigest);if(contentEncoding!=null&&!contentEncoding.isBlank()&&!"identity".equalsIgnoreCase(contentEncoding))throw IntakeProblem.invalid();if(contentLength!=null&&(contentLength<0||contentLength>MultipartReceiptParser.REQUEST_LIMIT))throw IntakeProblem.tooLarge();
        AuthorityScope scope;
        try{scope=authority.ownedCase(principal.accountId(),principal.generation(),principal.workspaceId(),caseId);}
        catch(JdbcAuthorityProbe.NotCurrent stale){throw IntakeProblem.notFound();}
        catch(IOException failure){throw IntakeProblem.unavailable(failure);}
        try (var hold = gate.holdWork(scope, authority)) {
            return receiveHeld(principal, caseId, key, providerDigest, applicationDigest, contentType, body, scope);
        } catch (JdbcAuthorityProbe.NotCurrent stale) {
            throw IntakeProblem.notFound();
        } catch (IOException | IoGate.AuthorityDeniedException | IoGate.AdmissionTimeoutException failure) {
            throw IntakeProblem.unavailable(failure);
        }
    }

    private Receipt receiveHeld(AppPrincipal principal, UUID caseId, String key, String providerDigest,
            String applicationDigest, String contentType, InputStream body, AuthorityScope scope) {
        byte[] fingerprint=fingerprint(principal,caseId,providerDigest,applicationDigest);
        Reservation reservation;
        try{reservation=gate.transaction(scope,()->transaction.execute(s->reserve(principal,caseId,key,fingerprint,providerDigest,applicationDigest)));}
        catch(IoGate.AuthorityDeniedException|IoGate.AdmissionTimeoutException denied){throw IntakeProblem.unavailable(denied);}
        if(reservation.replay()!=null)return new Receipt(reservation.replay(),true);
        MultipartReceiptParser.Pair pair;
        try{
            if(reservation.caseGeneration()!=scope.resourceGeneration())throw IntakeProblem.notFound();
            pair=staging.receive(scope,reservation.handle(),body,contentType).pair();
        }
        catch(RuntimeException failure){fail(principal,reservation.intakeId(),reservation.handle(),"RECEIPT_FAILED",0);throw failure;}
        if(!MessageDigest.isEqual(pair.provider().sha256().getBytes(StandardCharsets.US_ASCII),providerDigest.getBytes(StandardCharsets.US_ASCII))||!MessageDigest.isEqual(pair.application().sha256().getBytes(StandardCharsets.US_ASCII),applicationDigest.getBytes(StandardCharsets.US_ASCII))){
            fail(principal,reservation.intakeId(),reservation.handle(),"DIGEST_MISMATCH",pair.bytes());return new Receipt(detail(principal,caseId,reservation.intakeId()),false);
        }
        try{return new Receipt(gate.transaction(scope,()->transaction.execute(s->pending(principal,caseId,reservation,pair.bytes()))),false);}
        catch(RuntimeException failure){
            // A lost commit acknowledgement may mean validation now owns the staging files.
            throw IntakeProblem.unavailable(failure);
        }
    }

    View detail(AppPrincipal principal,UUID caseId,UUID intakeId){return transaction.execute(s->{limits();setWorkspace(principal.workspaceId());return read(principal,caseId,intakeId);});}

    private Reservation reserve(AppPrincipal principal,UUID caseId,String key,byte[] fingerprint,String providerDigest,String applicationDigest){
        limits();UUID intakeId=UUID.randomUUID(),handle=UUID.randomUUID();Instant now=now();
        int inserted=jdbc.update("INSERT INTO rr.command_effect(account_id,account_generation,action,client_key,fingerprint_version,fingerprint,effect_id,effect_kind,outcome_code,created_at) VALUES(?,?,'UPLOAD_INTAKE',?,'IntakeFingerprintV1',?,?,'INTAKE','RECEIVING',?) ON CONFLICT(account_id,account_generation,action,client_key) DO NOTHING",principal.accountId(),principal.generation(),key,fingerprint,intakeId,Timestamp.from(now));
        if(inserted==0){var rows=jdbc.queryForList("SELECT fingerprint_version,fingerprint,effect_id,effect_kind FROM rr.command_effect WHERE account_id=? AND account_generation=? AND action='UPLOAD_INTAKE' AND client_key=?",principal.accountId(),principal.generation(),key);if(rows.size()!=1)throw IntakeProblem.unavailable();var row=rows.getFirst();if(!"IntakeFingerprintV1".equals(row.get("fingerprint_version"))||!"INTAKE".equals(row.get("effect_kind"))||!MessageDigest.isEqual(fingerprint,(byte[])row.get("fingerprint")))throw IntakeProblem.conflict();setWorkspace(principal.workspaceId());return new Reservation((UUID)row.get("effect_id"),null,0,read(principal,caseId,(UUID)row.get("effect_id")));}
        var admission=jdbc.queryForMap("SELECT staged_pairs,staged_bytes FROM rr.service_admission WHERE singleton=1 FOR UPDATE");long pairs=((Number)admission.get("staged_pairs")).longValue(),bytes=((Number)admission.get("staged_bytes")).longValue();if(pairs>=2||bytes>40L*1024*1024-RESERVED_PAIR_BYTES)throw IntakeProblem.busy();
        lockActiveAccount(principal);setWorkspace(principal.workspaceId());jdbc.queryForMap("SELECT workspace_id FROM rr.workspace WHERE workspace_id=? AND account_id=? FOR UPDATE",principal.workspaceId(),principal.accountId());
        var cases=jdbc.queryForList("SELECT generation FROM rr.case_record WHERE workspace_id=? AND case_id=? AND state='ACTIVE' FOR UPDATE",principal.workspaceId(),caseId);if(cases.size()!=1)throw IntakeProblem.notFound();long caseGeneration=((Number)cases.getFirst().get("generation")).longValue();
        jdbc.update("INSERT INTO rr.intake(workspace_id,case_id,intake_id,state,first_received_at,expires_at,temporary_handle,received_bytes,slot_held,receipt_account_generation,receipt_case_generation,provider_sha256,application_sha256,staging_incarnation,staged_charge_bytes) VALUES(?,?,?,'RECEIVING',?,?,?,?,true,?,?,?,?,?,?)",principal.workspaceId(),caseId,intakeId,Timestamp.from(now),Timestamp.from(now.plus(Duration.ofHours(24))),handle,0,principal.generation(),caseGeneration,HexFormat.of().parseHex(providerDigest),HexFormat.of().parseHex(applicationDigest),gate.workIncarnation(),RESERVED_PAIR_BYTES);
        if(jdbc.update("UPDATE rr.service_admission SET staged_pairs=staged_pairs+1,staged_bytes=staged_bytes+?,updated_at=?,row_version=row_version+1 WHERE singleton=1",RESERVED_PAIR_BYTES,Timestamp.from(now))!=1)throw IntakeProblem.unavailable();
        return new Reservation(intakeId,handle,caseGeneration,null);
    }

    private View pending(AppPrincipal principal,UUID caseId,Reservation reservation,long received){
        limits();lockAdmission();lockActiveAccount(principal);setWorkspace(principal.workspaceId());
        if(jdbc.update("UPDATE rr.intake SET state='VALIDATION_PENDING',received_bytes=?,staged_charge_bytes=?,updated_at=?,row_version=row_version+1 WHERE workspace_id=? AND case_id=? AND intake_id=? AND state='RECEIVING' AND temporary_handle=?",received,received,Timestamp.from(now()),principal.workspaceId(),caseId,reservation.intakeId(),reservation.handle())!=1)throw IntakeProblem.unavailable();
        long slack=RESERVED_PAIR_BYTES-received;if(jdbc.update("UPDATE rr.service_admission SET staged_bytes=staged_bytes-?,updated_at=?,row_version=row_version+1 WHERE singleton=1 AND staged_bytes>=?",slack,Timestamp.from(now()),slack)!=1)throw IntakeProblem.unavailable();
        scheduler.schedule(new IntakeWork(1,principal.workspaceId(),caseId,reservation.intakeId(),principal.generation(),reservation.caseGeneration()),now());return read(principal,caseId,reservation.intakeId());
    }

    private void fail(AppPrincipal principal, UUID intakeId, UUID handle, String code, long received) {
        boolean removed = staging.delete(handle);
        try {
            transaction.executeWithoutResult(status -> {
                limits();
                lockAdmission();
                setWorkspace(principal.workspaceId());
                var rows = jdbc.queryForList("""
                    SELECT staged_charge_bytes FROM rr.intake
                    WHERE workspace_id=? AND intake_id=? AND temporary_handle=? AND slot_held
                    FOR UPDATE
                    """, principal.workspaceId(), intakeId, handle);
                if (rows.isEmpty()) return;
                long charge = ((Number) rows.getFirst().get("staged_charge_bytes")).longValue();
                jdbc.update("""
                    UPDATE rr.intake SET state=?,received_bytes=?,slot_held=?,last_error_code=?,
                        staged_charge_bytes=?,updated_at=?,row_version=row_version+1
                    WHERE workspace_id=? AND intake_id=?
                    """, code.equals("DIGEST_MISMATCH") ? "REJECTED" : "LOST",
                    Math.min(received, MultipartReceiptParser.PAIR_LIMIT), !removed, code, removed ? 0L : charge,
                    Timestamp.from(now()), principal.workspaceId(), intakeId);
                if (removed && jdbc.update("""
                    UPDATE rr.service_admission SET staged_pairs=staged_pairs-1,staged_bytes=staged_bytes-?,
                        updated_at=?,row_version=row_version+1
                    WHERE singleton=1 AND staged_pairs>0 AND staged_bytes>=?
                    """, charge, Timestamp.from(now()), charge) != 1) throw IntakeProblem.unavailable();
            });
        } catch (RuntimeException failure) {
            // A failed metadata transaction leaves the durable reservation available for retry.
        }
    }

    private void lockAdmission() {
        jdbc.queryForObject("SELECT singleton FROM rr.service_admission WHERE singleton=1 FOR UPDATE", Integer.class);
    }

    private View read(AppPrincipal principal,UUID caseId,UUID intakeId){
        String sql="SELECT i.intake_id,i.state,i.last_error_code,i.expires_at,v.input_version_id,v.validation_system_ms,"+
            "(SELECT count(*) FROM rr.provider_payment p WHERE p.workspace_id=i.workspace_id AND p.case_id=i.case_id AND p.input_version_id=v.input_version_id) payments,"+
            "(SELECT count(*) FROM rr.provider_charge c WHERE c.workspace_id=i.workspace_id AND c.case_id=i.case_id AND c.input_version_id=v.input_version_id) charges,"+
            "(SELECT count(*) FROM rr.application_order o WHERE o.workspace_id=i.workspace_id AND o.case_id=i.case_id AND o.input_version_id=v.input_version_id) orders "+
            "FROM rr.intake i JOIN rr.case_record c ON c.workspace_id=i.workspace_id AND c.case_id=i.case_id JOIN rr.workspace w ON w.workspace_id=i.workspace_id JOIN rr.account a ON a.account_id=w.account_id LEFT JOIN rr.input_version v ON v.workspace_id=i.workspace_id AND v.case_id=i.case_id AND v.intake_id=i.intake_id WHERE i.workspace_id=? AND i.case_id=? AND i.intake_id=? AND c.state IN ('ACTIVE','ARCHIVED') AND a.account_id=? AND a.generation=? AND a.state='ACTIVE'";
        var rows=jdbc.query(sql,(rs,n)->{String state=rs.getString("state"),error=rs.getString("last_error_code");UUID input=rs.getObject("input_version_id",UUID.class);boolean accepted="ACCEPTED".equals(state)&&input!=null;return new View(rs.getObject("intake_id",UUID.class).toString(),state,error==null?List.of():List.of(new ErrorEntry("/",error)),accepted?new Counts(rs.getLong("payments"),rs.getLong("charges"),rs.getLong("orders")):null,accepted?input.toString():null,accepted?rs.getLong("validation_system_ms"):null,rs.getTimestamp("expires_at").toInstant(),null);},principal.workspaceId(),caseId,intakeId,principal.accountId(),principal.generation());if(rows.size()!=1)throw IntakeProblem.notFound();return rows.getFirst();
    }

    private void lockActiveAccount(AppPrincipal principal) {
        // Lock against generation/state changes while allowing command records' foreign-key checks.
        var rows = jdbc.queryForList("""
            SELECT account_id FROM rr.account WHERE account_id=? AND generation=? AND state='ACTIVE'
            FOR NO KEY UPDATE
            """, principal.accountId(), principal.generation());
        if (rows.size() != 1) throw IntakeProblem.notFound();
    }
    private void setWorkspace(UUID workspace){jdbc.queryForObject("SELECT set_config('rr.workspace_id',?,true)",String.class,workspace.toString());}
    private void limits(){jdbc.execute("SET LOCAL lock_timeout='250ms'");jdbc.execute("SET LOCAL statement_timeout='2s'");jdbc.execute("SET LOCAL idle_in_transaction_session_timeout='2s'");}
    private Instant now(){return clock.instant().truncatedTo(ChronoUnit.MICROS);}
    private static void commandKey(String key){if(key==null||!key.matches("[A-Za-z0-9_-]{16,128}"))throw IntakeProblem.invalid();}
    private static void digest(String value){if(value==null||!value.matches("[0-9a-f]{64}"))throw IntakeProblem.invalid();}
    private static byte[] fingerprint(AppPrincipal p,UUID caseId,String provider,String application){try{MessageDigest d=MessageDigest.getInstance("SHA-256");String value="IntakeFingerprintV1\n"+p.accountId()+"\n"+p.generation()+"\n"+p.workspaceId()+"\n"+caseId+"\n"+provider+"\n"+application;return d.digest(value.getBytes(StandardCharsets.US_ASCII));}catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}
}
