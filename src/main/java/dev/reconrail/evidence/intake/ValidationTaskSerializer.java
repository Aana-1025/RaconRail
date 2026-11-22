package dev.reconrail.evidence.intake;

import com.github.kagkarlsson.scheduler.serializer.Serializer;
import java.nio.ByteBuffer;
import java.util.UUID;

final class ValidationTaskSerializer implements Serializer {
    private static final int SIZE=1+16*3+8*2;
    @Override public byte[] serialize(Object value){if(!(value instanceof IntakeWork work))throw new IllegalArgumentException("UNSUPPORTED_TASK_DATA");ByteBuffer out=ByteBuffer.allocate(SIZE);out.put((byte)work.version());uuid(out,work.workspaceId());uuid(out,work.caseId());uuid(out,work.intakeId());out.putLong(work.accountGeneration());out.putLong(work.caseGeneration());return out.array();}
    @Override public <T>T deserialize(Class<T> type,byte[] bytes){if(type!=IntakeWork.class||bytes==null||bytes.length!=SIZE)throw new IllegalArgumentException("INVALID_TASK_DATA");ByteBuffer in=ByteBuffer.wrap(bytes);IntakeWork work=new IntakeWork(Byte.toUnsignedInt(in.get()),uuid(in),uuid(in),uuid(in),in.getLong(),in.getLong());return type.cast(work);}
    private static void uuid(ByteBuffer out,UUID value){out.putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());}
    private static UUID uuid(ByteBuffer in){return new UUID(in.getLong(),in.getLong());}
}
