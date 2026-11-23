package dev.reconrail.investigations.run;

import dev.reconrail.access.AppPrincipal;
import java.nio.ByteBuffer;import java.security.*;import java.time.*;import java.util.*;import javax.crypto.Mac;import javax.crypto.spec.SecretKeySpec;

final class RunCursor {
    private static final Base64.Encoder ENCODER=Base64.getUrlEncoder().withoutPadding();private static final Base64.Decoder DECODER=Base64.getUrlDecoder();private final byte[] key=new byte[32];private final Clock clock;
    record Position(Instant requestedAt,UUID runId){}
    RunCursor(Clock clock){this.clock=clock;new SecureRandom().nextBytes(key);}
    String encode(AppPrincipal p,UUID caseId,int size,Position last){ByteBuffer b=ByteBuffer.allocate(1+16+8+16+16+1+8+8+16);b.put((byte)1);uuid(b,p.accountId());b.putLong(p.generation());uuid(b,p.workspaceId());uuid(b,caseId);b.put((byte)size);b.putLong(clock.instant().getEpochSecond()+900);Instant i=last.requestedAt();b.putLong(Math.addExact(Math.multiplyExact(i.getEpochSecond(),1_000_000),i.getNano()/1_000));uuid(b,last.runId());byte[] body=b.array();return ENCODER.encodeToString(body)+"."+ENCODER.encodeToString(mac(body));}
    Position decode(String token,AppPrincipal p,UUID caseId,int size){try{if(token==null||token.length()>2048||token.chars().filter(c->c=='.').count()!=1)throw RunProblem.invalidCursor();String[] parts=token.split("\\.",-1);byte[] body=DECODER.decode(parts[0]),sig=DECODER.decode(parts[1]);if(!ENCODER.encodeToString(body).equals(parts[0])||!ENCODER.encodeToString(sig).equals(parts[1])||body.length!=90||sig.length!=32||!MessageDigest.isEqual(sig,mac(body)))throw RunProblem.invalidCursor();ByteBuffer b=ByteBuffer.wrap(body);if(b.get()!=1||!uuid(b).equals(p.accountId())||b.getLong()!=p.generation()||!uuid(b).equals(p.workspaceId())||!uuid(b).equals(caseId)||Byte.toUnsignedInt(b.get())!=size||clock.instant().getEpochSecond()>=b.getLong())throw RunProblem.invalidCursor();long micros=b.getLong();return new Position(Instant.ofEpochSecond(Math.floorDiv(micros,1_000_000),Math.floorMod(micros,1_000_000)*1_000L),uuid(b));}catch(RunProblem e){throw e;}catch(RuntimeException e){throw RunProblem.invalidCursor();}}
    private byte[] mac(byte[] value){try{Mac m=Mac.getInstance("HmacSHA256");m.init(new SecretKeySpec(key,"HmacSHA256"));return m.doFinal(value);}catch(GeneralSecurityException e){throw new IllegalStateException(e);}}
    private static void uuid(ByteBuffer b,UUID u){b.putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits());}private static UUID uuid(ByteBuffer b){return new UUID(b.getLong(),b.getLong());}
}
