package dev.reconrail.investigations.run;

import java.util.*;import java.util.concurrent.*;

/** No queue: a case token is obtained before either of two real callback permits. */
final class PhysicalRunGate {
    private final Set<UUID> cases=ConcurrentHashMap.newKeySet();private final Semaphore permits=new Semaphore(2,true);
    Optional<Lease> tryEnter(UUID caseId){if(!cases.add(caseId))return Optional.empty();if(!permits.tryAcquire()){cases.remove(caseId);return Optional.empty();}return Optional.of(new Lease(caseId));}
    int active(){return 2-permits.availablePermits();}
    final class Lease implements AutoCloseable {private final UUID caseId;private boolean closed;private Lease(UUID caseId){this.caseId=caseId;}@Override public synchronized void close(){if(!closed){closed=true;permits.release();cases.remove(caseId);}}}
}
