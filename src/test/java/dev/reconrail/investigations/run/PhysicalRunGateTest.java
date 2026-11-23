package dev.reconrail.investigations.run;

import static org.junit.jupiter.api.Assertions.*;import java.util.*;import org.junit.jupiter.api.Test;

class PhysicalRunGateTest {
    @Test void caseTokenPrecedesAndTwoPhysicalPermitsAreExact(){PhysicalRunGate gate=new PhysicalRunGate();UUID a=UUID.randomUUID(),b=UUID.randomUUID(),c=UUID.randomUUID();var first=gate.tryEnter(a).orElseThrow();assertTrue(gate.tryEnter(a).isEmpty());var second=gate.tryEnter(b).orElseThrow();assertEquals(2,gate.active());assertTrue(gate.tryEnter(c).isEmpty());first.close();assertEquals(1,gate.active());var third=gate.tryEnter(c).orElseThrow();second.close();third.close();assertEquals(0,gate.active());}
    @Test void leaseReleaseIsIdempotent(){PhysicalRunGate gate=new PhysicalRunGate();var lease=gate.tryEnter(UUID.randomUUID()).orElseThrow();lease.close();lease.close();assertEquals(0,gate.active());}
}
