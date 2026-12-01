package dev.reconrail.cases;

import dev.reconrail.access.AppPrincipal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Map;
import java.util.UUID;

/** Exact endpoint-specific CanonicalRecordV1 layouts for case commands. */
final class CaseFingerprint {
    static final String VERSION = "FingerprintV1";
    private CaseFingerprint() {}

    static byte[] create(AppPrincipal principal, CaseJson.Create command) {
        try {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            out.write("rr.command.v1".getBytes(StandardCharsets.US_ASCII)); out.writeByte(0); out.writeInt(1); out.writeInt(11);
            uuid(out, principal.accountId()); integer(out, principal.generation()); text(out, "v1"); text(out, "CREATE_CASE");
            out.writeByte(0); out.writeByte(0); out.writeByte(0);
            if (command.title() == null) out.writeByte(0); else text(out, command.title());
            purpose(out, command.purposeContext()); provider(out, command.providerNamespace()); app(out, command.appNamespace());
            return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());
        } catch (IOException | GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    static byte[] patch(AppPrincipal principal, UUID caseId, long generation, String etag, CaseJson.Patch command) {
        try {
            var bytes = new ByteArrayOutputStream();
            var out = new DataOutputStream(bytes);
            out.write("rr.command.v1".getBytes(StandardCharsets.US_ASCII));
            out.writeByte(0);
            out.writeInt(1);
            out.writeInt(10);
            uuid(out, principal.accountId());
            integer(out, principal.generation());
            text(out, "v1");
            text(out, "PATCH_CASE");
            uuid(out, caseId);
            integer(out, generation);
            text(out, etag);
            if (!command.hasTitle()) out.writeByte(0);
            else if (command.title() == null) out.writeByte(1);
            else text(out, command.title());
            if (command.purposeContext() == null) out.writeByte(0);
            else purpose(out, command.purposeContext());
            if (command.state() == null) out.writeByte(0);
            else text(out, command.state());
            return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray());
        } catch (IOException | GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    private static void present(DataOutputStream out, int type) throws IOException { out.writeByte(2); out.writeByte(type); }
    private static void sized(DataOutputStream out, byte[] bytes) throws IOException { out.writeInt(bytes.length); out.write(bytes); }
    private static void text(DataOutputStream out, String value) throws IOException { present(out,1); sized(out,value.getBytes(StandardCharsets.UTF_8)); }
    private static void integer(DataOutputStream out, long value) throws IOException { present(out,2); sized(out,Long.toString(value).getBytes(StandardCharsets.US_ASCII)); }
    private static void uuid(DataOutputStream out, UUID value) throws IOException { present(out,3); out.writeLong(value.getMostSignificantBits()); out.writeLong(value.getLeastSignificantBits()); }
    private static void bool(DataOutputStream out, boolean value) throws IOException { present(out,5); out.writeBoolean(value); }
    private static void object(DataOutputStream out, int fields) throws IOException { present(out,8); out.writeInt(fields); }
    private static void purpose(DataOutputStream out, Map<String,Object> value) throws IOException {
        object(out,1); if (!value.containsKey("purpose")) out.writeByte(0); else text(out,(String)value.get("purpose"));
    }
    private static void provider(DataOutputStream out, Map<String,Object> value) throws IOException {
        object(out,4); text(out,(String)value.get("provider")); text(out,(String)value.get("accountId"));
        text(out,(String)value.get("sandboxId")); bool(out,(Boolean)value.get("livemode"));
    }
    private static void app(DataOutputStream out, Map<String,Object> value) throws IOException {
        object(out,2); text(out,(String)value.get("systemId")); text(out,(String)value.get("environmentId"));
    }
}
