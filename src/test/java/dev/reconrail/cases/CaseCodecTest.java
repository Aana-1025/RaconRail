package dev.reconrail.cases;

import static org.junit.jupiter.api.Assertions.*;
import dev.reconrail.access.AppPrincipal;
import dev.reconrail.evidence.codec.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CaseCodecTest {
    private static final UUID ACCOUNT=UUID.fromString("00000000-0000-4000-8000-000000000801");
    private static final UUID WORKSPACE=UUID.fromString("00000000-0000-4000-8000-000000000802");
    private static final UUID CASE=UUID.fromString("00000000-0000-4000-8000-000000000803");
    private static final Instant NOW=Instant.parse("2026-11-21T05:00:00.123456Z");
    private static CaseJson.Create create(){return CaseJson.create("""
        {"title":"North star","purposeContext":{"purpose":"Review a saved mismatch"},
        "providerNamespace":{"provider":"stripe","accountId":"acct_demo","sandboxId":"sandbox_demo","livemode":false},
        "appNamespace":{"systemId":"demo_orders","environmentId":"sandbox"}}
        """.getBytes(java.nio.charset.StandardCharsets.UTF_8));}

    @Test void endpointFingerprintMatchesApprovedCanonicalRecordLayout(){
        var principal=new AppPrincipal(ACCOUNT,WORKSPACE,7,NOW,NOW,NOW);var input=create();
        Map<String,Object> command=new LinkedHashMap<>();command.put("accountId",ACCOUNT.toString());command.put("accountGeneration","7");command.put("apiVersion","v1");command.put("action","CREATE_CASE");command.put("title",input.title());command.put("purposeContext",input.purposeContext());command.put("providerNamespace",input.providerNamespace());command.put("appNamespace",input.appNamespace());
        byte[] canonical=CanonicalCodec.encode("rr.command.v1","Command:CREATE_CASE",command);
        assertArrayEquals(sha256(canonical),CaseFingerprint.create(principal,input));
    }

    @Test void caseAndCommandChargesMatchApprovedAccountingCodec(){
        var input=create();byte[] fingerprint=new byte[32];Arrays.fill(fingerprint,(byte)3);
        Map<String,Object> row=new LinkedHashMap<>();row.put("workspace_id",WORKSPACE.toString());row.put("case_id",CASE.toString());row.put("state","ACTIVE");row.put("generation","1");row.put("title",input.title());row.put("purpose_context",input.purposeContext());row.put("provider_namespace",input.providerNamespace());row.put("app_namespace",input.appNamespace());row.put("removed_at",null);row.put("created_at",NOW.toString());row.put("updated_at",NOW.toString());row.put("row_version","1");
        assertEquals(AccountingCodec.encode("rr.case_record",row).totalBytes(),CaseAccounting.caseRow(WORKSPACE,CASE,input.title(),input.purposeContext(),input.providerNamespace(),input.appNamespace(),NOW));
        Map<String,Object> effect=new LinkedHashMap<>();effect.put("account_id",ACCOUNT.toString());effect.put("account_generation","7");effect.put("action","CREATE_CASE");effect.put("client_key","command_key_0001");effect.put("fingerprint_version","FingerprintV1");effect.put("fingerprint",fingerprint);effect.put("effect_id",CASE.toString());effect.put("effect_kind","CASE");effect.put("outcome_code","CREATED");effect.put("created_at",NOW.toString());
        assertEquals(AccountingCodec.encode("rr.command_effect",effect).totalBytes(),CaseAccounting.commandRow(ACCOUNT,7,"command_key_0001",fingerprint,CASE,NOW));
    }

    @Test void patchFingerprintDistinguishesOmittedAndNullTitleAndUsesExactRevision() {
        var principal = new AppPrincipal(ACCOUNT,WORKSPACE,7,NOW,NOW,NOW);
        String tag = "\"case-" + CASE + "-4\"";
        var patch = CaseJson.patch("{\"title\":null,\"purposeContext\":{},\"state\":\"ARCHIVED\"}".getBytes());
        Map<String,Object> command = new LinkedHashMap<>();
        command.put("accountId",ACCOUNT.toString()); command.put("accountGeneration","7");
        command.put("apiVersion","v1"); command.put("action","PATCH_CASE"); command.put("caseId",CASE.toString());
        command.put("caseGeneration","1"); command.put("expectedRevision",tag); command.put("title",null);
        command.put("purposeContext",Map.of()); command.put("state","ARCHIVED");
        assertArrayEquals(sha256(CanonicalCodec.encode("rr.command.v1","Command:PATCH_CASE",command)),
            CaseFingerprint.patch(principal,CASE,1,tag,patch));
        var omitted = CaseJson.patch("{\"purposeContext\":{},\"state\":\"ARCHIVED\"}".getBytes());
        assertFalse(Arrays.equals(CaseFingerprint.patch(principal,CASE,1,tag,patch),
            CaseFingerprint.patch(principal,CASE,1,tag,omitted)));
    }

    @Test void strictCreateRejectsDuplicateUnknownLiveAndUtf8Overflow(){
        assertEquals("invalid_request",assertThrows(CaseProblem.class,()->CaseJson.create("{\"purposeContext\":{},\"purposeContext\":{},\"providerNamespace\":{},\"appNamespace\":{}}".getBytes())).code());
        assertThrows(CaseProblem.class,()->CaseJson.create("{\"purposeContext\":{},\"providerNamespace\":{\"provider\":\"stripe\",\"accountId\":\"a\",\"sandboxId\":\"s\",\"livemode\":true},\"appNamespace\":{\"systemId\":\"x\",\"environmentId\":\"y\"}}".getBytes()));
        assertThrows(CaseProblem.class,()->CaseJson.create(("{\"title\":\""+"é".repeat(513)+"\",\"purposeContext\":{},\"providerNamespace\":{\"provider\":\"stripe\",\"accountId\":\"a\",\"sandboxId\":\"s\",\"livemode\":false},\"appNamespace\":{\"systemId\":\"x\",\"environmentId\":\"y\"}}").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    @Test void cursorBindsIdentityFilterSizeExpiryAndMac(){
        var clock=new MutableClock(NOW);var cursor=new CaseCursor(clock);var a=new AppPrincipal(ACCOUNT,WORKSPACE,7,NOW,NOW,NOW);var position=new CaseCursor.Position(NOW,CASE);String token=cursor.encode(a,"ACTIVE",25,position);
        assertEquals(position,cursor.decode(token,a,"ACTIVE",25));
        assertThrows(CaseProblem.class,()->cursor.decode(token,new AppPrincipal(UUID.randomUUID(),WORKSPACE,7,NOW,NOW,NOW),"ACTIVE",25));
        assertThrows(CaseProblem.class,()->cursor.decode(token,a,"ARCHIVED",25));
        char changed=token.charAt(5)=='A'?'B':'A';assertThrows(CaseProblem.class,()->cursor.decode(token.substring(0,5)+changed+token.substring(6),a,"ACTIVE",25));
        clock.now=NOW.plusSeconds(901);assertThrows(CaseProblem.class,()->cursor.decode(token,a,"ACTIVE",25));
    }

    private static byte[] sha256(byte[] value){try{return java.security.MessageDigest.getInstance("SHA-256").digest(value);}catch(Exception e){throw new AssertionError(e);}}
    static final class MutableClock extends Clock{Instant now;MutableClock(Instant now){this.now=now;}public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return now;}}
}
