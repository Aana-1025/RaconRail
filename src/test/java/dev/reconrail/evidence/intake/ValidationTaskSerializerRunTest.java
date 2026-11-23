package dev.reconrail.evidence.intake;

import static org.junit.jupiter.api.Assertions.*;import dev.reconrail.investigations.run.RunWork;import java.util.*;import org.junit.jupiter.api.Test;

class ValidationTaskSerializerRunTest {
    @Test void runWorkRoundTripsWithoutPayloadOrPath(){var serializer=new ValidationTaskSerializer();var work=new RunWork(1,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),7,9);byte[] bytes=serializer.serialize(work);assertEquals(65,bytes.length);assertEquals(work,serializer.deserialize(RunWork.class,bytes));assertThrows(IllegalArgumentException.class,()->serializer.deserialize(RunWork.class,Arrays.copyOf(bytes,64)));}
}
