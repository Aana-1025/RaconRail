package dev.reconrail.evidence.intake;

import com.github.kagkarlsson.scheduler.serializer.Serializer;
import dev.reconrail.investigations.run.RunWork;
import dev.reconrail.lifecycle.CleanupSchedule;
import java.nio.ByteBuffer;
import java.util.UUID;

final class ValidationTaskSerializer implements Serializer {
    private static final int SIZE=1+16*3+8*2;
    private final CleanupSchedule.Codec cleanup = new CleanupSchedule.Codec();
    @Override public byte[] serialize(Object value){if(value instanceof CleanupSchedule.Work)return cleanup.serialize(value);ByteBuffer out=ByteBuffer.allocate(SIZE);if(value instanceof IntakeWork work){out.put((byte)work.version());uuid(out,work.workspaceId());uuid(out,work.caseId());uuid(out,work.intakeId());out.putLong(work.accountGeneration());out.putLong(work.caseGeneration());}else if(value instanceof RunWork work){out.put((byte)work.version());uuid(out,work.workspaceId());uuid(out,work.caseId());uuid(out,work.runId());out.putLong(work.accountGeneration());out.putLong(work.caseGeneration());}else throw new IllegalArgumentException("UNSUPPORTED_TASK_DATA");return out.array();}
    @Override public <T>T deserialize(Class<T> type,byte[] bytes){if(type==CleanupSchedule.Work.class)return cleanup.deserialize(type,bytes);if(bytes==null||bytes.length!=SIZE)throw new IllegalArgumentException("INVALID_TASK_DATA");ByteBuffer in=ByteBuffer.wrap(bytes);int version=Byte.toUnsignedInt(in.get());UUID workspace=uuid(in),caseId=uuid(in),resource=uuid(in);long account=in.getLong(),caseGeneration=in.getLong();if(type==IntakeWork.class)return type.cast(new IntakeWork(version,workspace,caseId,resource,account,caseGeneration));if(type==RunWork.class)return type.cast(new RunWork(version,workspace,caseId,resource,account,caseGeneration));throw new IllegalArgumentException("INVALID_TASK_DATA");}
    private static void uuid(ByteBuffer out,UUID value){out.putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());}
    private static UUID uuid(ByteBuffer in){return new UUID(in.getLong(),in.getLong());}
}
