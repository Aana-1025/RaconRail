package dev.reconrail.evidence.intake;

import dev.reconrail.access.AppPrincipal;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Clock;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Short-lived process-bound keyset positions. A cursor never grants authority. */
final class InputCursor {
    private static final Base64.Encoder ENCODER=Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER=Base64.getUrlDecoder();
    private final byte[] key=new byte[32];private final Clock clock;
    record RecordPosition(int kind,long ordinal,String id) {}
    InputCursor(Clock clock){this.clock=clock;new SecureRandom().nextBytes(key);}
    String inputs(AppPrincipal p,UUID caseId,int pageSize,long ordinal){return encode(out->{header(out,1,p,caseId,pageSize);out.writeLong(ordinal);});}
    long inputPosition(String token,AppPrincipal p,UUID caseId,int pageSize){return decode(token,in->{header(in,1,p,caseId,pageSize);long value=in.readLong();if(value<1)throw IntakeProblem.invalidCursor();return value;});}
    String records(AppPrincipal p,UUID caseId,UUID inputId,int pageSize,RecordPosition position){return encode(out->{header(out,2,p,caseId,pageSize);uuid(out,inputId);out.writeByte(position.kind());out.writeLong(position.ordinal());bytes(out,position.id());});}
    RecordPosition recordPosition(String token,AppPrincipal p,UUID caseId,UUID inputId,int pageSize){return decode(token,in->{header(in,2,p,caseId,pageSize);if(!uuid(in).equals(inputId))throw IntakeProblem.invalidCursor();int kind=in.readUnsignedByte();long ordinal=in.readLong();String id=bytes(in);if(kind<1||kind>3||ordinal<1)throw IntakeProblem.invalidCursor();return new RecordPosition(kind,ordinal,id);});}
    private void header(DataOutputStream out,int kind,AppPrincipal p,UUID caseId,int pageSize)throws IOException{out.writeByte(1);out.writeByte(kind);uuid(out,p.accountId());out.writeLong(p.generation());uuid(out,p.workspaceId());uuid(out,caseId);out.writeByte(pageSize);out.writeLong(clock.instant().getEpochSecond()+900);}
    private void header(DataInputStream in,int kind,AppPrincipal p,UUID caseId,int pageSize)throws IOException{if(in.readUnsignedByte()!=1||in.readUnsignedByte()!=kind||!uuid(in).equals(p.accountId())||in.readLong()!=p.generation()||!uuid(in).equals(p.workspaceId())||!uuid(in).equals(caseId)||in.readUnsignedByte()!=pageSize||clock.instant().getEpochSecond()>=in.readLong())throw IntakeProblem.invalidCursor();}
    private String encode(Writer writer){try{var bytes=new ByteArrayOutputStream();var out=new DataOutputStream(bytes);writer.write(out);out.flush();byte[] body=bytes.toByteArray();return ENCODER.encodeToString(body)+"."+ENCODER.encodeToString(mac(body));}catch(IOException impossible){throw new IllegalStateException(impossible);}}
    private <T>T decode(String token,Reader<T> reader){try{if(token==null||token.length()>2048||token.chars().filter(c->c=='.').count()!=1)throw IntakeProblem.invalidCursor();String[] parts=token.split("\\.",-1);byte[] body=DECODER.decode(parts[0]),signature=DECODER.decode(parts[1]);if(!ENCODER.encodeToString(body).equals(parts[0])||!ENCODER.encodeToString(signature).equals(parts[1])||signature.length!=32||!MessageDigest.isEqual(signature,mac(body)))throw IntakeProblem.invalidCursor();var in=new DataInputStream(new ByteArrayInputStream(body));T value=reader.read(in);if(in.read()!=-1)throw IntakeProblem.invalidCursor();return value;}catch(IntakeProblem problem){throw problem;}catch(Exception invalid){throw IntakeProblem.invalidCursor();}}
    private byte[] mac(byte[] body){try{Mac value=Mac.getInstance("HmacSHA256");value.init(new SecretKeySpec(key,"HmacSHA256"));return value.doFinal(body);}catch(GeneralSecurityException impossible){throw new IllegalStateException(impossible);}}
    private static void uuid(DataOutputStream out,UUID id)throws IOException{out.writeLong(id.getMostSignificantBits());out.writeLong(id.getLeastSignificantBits());}
    private static UUID uuid(DataInputStream in)throws IOException{return new UUID(in.readLong(),in.readLong());}
    private static void bytes(DataOutputStream out,String value)throws IOException{byte[] bytes=value.getBytes(StandardCharsets.UTF_8);if(bytes.length<1||bytes.length>255)throw IntakeProblem.invalidCursor();out.writeShort(bytes.length);out.write(bytes);}
    private static String bytes(DataInputStream in)throws IOException{int size=in.readUnsignedShort();if(size<1||size>255)throw IntakeProblem.invalidCursor();byte[] bytes=in.readNBytes(size);if(bytes.length!=size)throw IntakeProblem.invalidCursor();return new String(bytes,StandardCharsets.UTF_8);}
    @FunctionalInterface private interface Writer{void write(DataOutputStream out)throws IOException;}
    @FunctionalInterface private interface Reader<T>{T read(DataInputStream in)throws IOException;}
}
