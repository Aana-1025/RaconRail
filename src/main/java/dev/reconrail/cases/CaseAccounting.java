package dev.reconrail.cases;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

/** D-022 AccountingCodecV1 subset for case and retained create-command rows. */
final class CaseAccounting {
    static final String VERSION = "AccountingCodecV1";
    private CaseAccounting() {}

    static long caseRow(UUID workspace, UUID caseId, String title, Map<String,Object> purpose,
                        Map<String,Object> provider, Map<String,Object> app, Instant created) {
        return encode(out -> {
            uuid(out,workspace); uuid(out,caseId); text(out,"ACTIVE"); integer(out,1);
            nullableText(out,title); json(out,purpose); json(out,provider); json(out,app);
            out.writeByte(1); instant(out,created); instant(out,created);
        });
    }

    static long commandRow(UUID account, long generation, String key, byte[] fingerprint,
                           UUID caseId, Instant created) {
        return encode(out -> {
            uuid(out,account); integer(out,generation); text(out,"CREATE_CASE"); text(out,key);
            text(out,CaseFingerprint.VERSION); bytes(out,fingerprint); uuid(out,caseId);
            text(out,"CASE"); text(out,"CREATED"); instant(out,created);
        });
    }

    private interface Writer { void write(DataOutputStream out) throws IOException; }
    private static long encode(Writer writer) {
        try { var bytes=new ByteArrayOutputStream();writer.write(new DataOutputStream(bytes));return Math.addExact(128,bytes.size()); }
        catch (IOException error) { throw new IllegalStateException(error); }
    }
    private static void uuid(DataOutputStream out, UUID value)throws IOException{out.writeByte(2);out.writeLong(value.getMostSignificantBits());out.writeLong(value.getLeastSignificantBits());}
    private static void integer(DataOutputStream out,long value)throws IOException{out.writeByte(2);out.writeLong(value);}
    private static void text(DataOutputStream out,String value)throws IOException{out.writeByte(2);sized(out,value.getBytes(StandardCharsets.UTF_8));}
    private static void nullableText(DataOutputStream out,String value)throws IOException{if(value==null)out.writeByte(1);else text(out,value);}
    private static void json(DataOutputStream out,Object value)throws IOException{out.writeByte(2);sized(out,CaseJson.canonicalJson(value).getBytes(StandardCharsets.UTF_8));}
    private static void bytes(DataOutputStream out,byte[] value)throws IOException{out.writeByte(2);sized(out,value);}
    private static void instant(DataOutputStream out,Instant value)throws IOException{out.writeByte(2);Instant v=value.truncatedTo(ChronoUnit.MICROS);out.writeLong(Math.addExact(Math.multiplyExact(v.getEpochSecond(),1_000_000),v.getNano()/1_000));}
    private static void sized(DataOutputStream out,byte[] value)throws IOException{out.writeInt(value.length);out.write(value);}
}
