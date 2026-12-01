package dev.reconrail.lifecycle;

import com.github.kagkarlsson.scheduler.SchedulerClient;
import com.github.kagkarlsson.scheduler.serializer.Serializer;
import com.github.kagkarlsson.scheduler.task.TaskDescriptor;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Producer for CLEANUP v1. The task name carries the kind. All scope comes from the operation row. */
public final class CleanupSchedule {
    static final TaskDescriptor<Work> TASK = TaskDescriptor.of("rr-cleanup-deletion-v1", Work.class);
    public record Work(int version, UUID operationId, long expectedGeneration) {
        public Work {
            Objects.requireNonNull(operationId, "operationId");
            if (version != 1 || expectedGeneration < 1) throw new IllegalArgumentException("INVALID_CLEANUP_WORK");
        }
    }

    public static final class Codec implements Serializer {
        private static final int SIZE = 1 + 3 * Long.BYTES;

        @Override public byte[] serialize(Object value) {
            if (!(value instanceof Work work)) throw new IllegalArgumentException("INVALID_CLEANUP_WORK");
            return ByteBuffer.allocate(SIZE).put((byte) work.version())
                .putLong(work.operationId().getMostSignificantBits()).putLong(work.operationId().getLeastSignificantBits())
                .putLong(work.expectedGeneration()).array();
        }

        @Override public <T> T deserialize(Class<T> type, byte[] bytes) {
            if (type != Work.class || bytes == null || bytes.length != SIZE) {
                throw new IllegalArgumentException("INVALID_CLEANUP_WORK");
            }
            var input = ByteBuffer.wrap(bytes);
            return type.cast(new Work(Byte.toUnsignedInt(input.get()), new UUID(input.getLong(), input.getLong()), input.getLong()));
        }
    }

    private final DataSource maintenance;
    private final SchedulerClient client;

    CleanupSchedule(DataSource maintenance) {
        this.maintenance = maintenance;
        this.client = SchedulerClient.Builder.create(new TransactionAwareDataSourceProxy(maintenance))
            .tableName("rr_internal.scheduled_tasks").serializer(new Codec()).build();
    }

    void enqueue(JournalIntent intent, Instant at) {
        if (!TransactionSynchronizationManager.hasResource(maintenance)) {
            throw new IllegalStateException("CLEANUP_REQUIRES_FENCE_TRANSACTION");
        }
        var work = new Work(1, intent.commandId(), intent.scope().resourceGeneration());
        if (!client.scheduleIfNotExists(TASK.instance(work.operationId().toString()).data(work).build(), at)) {
            throw new IllegalStateException("DUPLICATE_CLEANUP_WORK");
        }
    }
}
