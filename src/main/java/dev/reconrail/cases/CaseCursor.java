package dev.reconrail.cases;

import dev.reconrail.access.AppPrincipal;
import java.nio.ByteBuffer;
import java.security.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Short-lived, process-bound authenticated keyset cursor. It is never authority. */
final class CaseCursor {
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private final byte[] key = new byte[32];
    private final Clock clock;

    record Position(Instant createdAt, UUID caseId) {}

    CaseCursor(Clock clock) { this.clock=clock;new SecureRandom().nextBytes(key); }

    String encode(AppPrincipal principal, String state, int pageSize, Position last) {
        Instant expiry=clock.instant().plusSeconds(900);ByteBuffer payload=ByteBuffer.allocate(1+16+8+16+1+1+8+8+16);
        payload.put((byte)1);uuid(payload,principal.accountId());payload.putLong(principal.generation());uuid(payload,principal.workspaceId());
        payload.put((byte)("ACTIVE".equals(state)?1:2));payload.put((byte)pageSize);payload.putLong(expiry.getEpochSecond());
        Instant created=last.createdAt().truncatedTo(ChronoUnit.MICROS);payload.putLong(Math.addExact(Math.multiplyExact(created.getEpochSecond(),1_000_000),created.getNano()/1_000));uuid(payload,last.caseId());
        byte[] body=payload.array();return ENCODER.encodeToString(body)+"."+ENCODER.encodeToString(mac(body));
    }

    Position decode(String token, AppPrincipal principal, String state, int pageSize) {
        try {
            if(token==null||token.length()>2048||token.chars().filter(c->c=='.').count()!=1)throw CaseProblem.invalidCursor();
            String[] parts=token.split("\\.",-1);byte[] body=DECODER.decode(parts[0]),signature=DECODER.decode(parts[1]);
            if(!ENCODER.encodeToString(body).equals(parts[0])||!ENCODER.encodeToString(signature).equals(parts[1])||body.length!=75||signature.length!=32||!MessageDigest.isEqual(signature,mac(body)))throw CaseProblem.invalidCursor();
            ByteBuffer in=ByteBuffer.wrap(body);if(in.get()!=1||!uuid(in).equals(principal.accountId())||in.getLong()!=principal.generation()||!uuid(in).equals(principal.workspaceId()))throw CaseProblem.invalidCursor();
            int encodedState=Byte.toUnsignedInt(in.get()),encodedSize=Byte.toUnsignedInt(in.get());
            if(encodedState!=("ACTIVE".equals(state)?1:2)||encodedSize!=pageSize||clock.instant().getEpochSecond()>=in.getLong())throw CaseProblem.invalidCursor();
            long micros=in.getLong();Instant created=Instant.ofEpochSecond(Math.floorDiv(micros,1_000_000),Math.floorMod(micros,1_000_000)*1_000L);
            return new Position(created,uuid(in));
        } catch (CaseProblem problem) { throw problem; }
        catch (RuntimeException error) { throw CaseProblem.invalidCursor(); }
    }

    private byte[] mac(byte[] input) {
        try { Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(key,"HmacSHA256"));return mac.doFinal(input); }
        catch (GeneralSecurityException error) { throw new IllegalStateException(error); }
    }
    private static void uuid(ByteBuffer buffer,UUID value){buffer.putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());}
    private static UUID uuid(ByteBuffer buffer){return new UUID(buffer.getLong(),buffer.getLong());}
}
