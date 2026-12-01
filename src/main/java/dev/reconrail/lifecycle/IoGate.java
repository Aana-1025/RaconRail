package dev.reconrail.lifecycle;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * Process-local admission and drain barrier. The database remains the durable authority.
 * Stripe collisions share scheduling only; exact account/resource states are never shared.
 */
public final class IoGate {
    public static final int STRIPES = 64;
    public static final Duration ORDINARY_WAIT = Duration.ofMillis(250);
    public static final Duration LIFECYCLE_WAIT = Duration.ofSeconds(2);

    public enum DrainResult { DRAINED, PENDING }
    private enum State { ACTIVE, DRAINING, DENY_PENDING, FENCED }

    @FunctionalInterface
    public interface CheckedAction { void run() throws Exception; }
    @FunctionalInterface
    public interface CheckedSupplier<T> { T get() throws Exception; }

    private record AccountKey(UUID id, long generation) { }
    private record Aggregate(long revision, int pending) { }
    private static final Aggregate NO_DENIALS = new Aggregate(0, 0);

    private final ReentrantReadWriteLock[] stripes = new ReentrantReadWriteLock[STRIPES];
    private final ConcurrentHashMap<AccountKey, AtomicReference<State>> accounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<AuthorityScope, AtomicReference<State>> resources = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<AccountKey, Aggregate> aggregates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<AuthorityScope, Integer> work = new ConcurrentHashMap<>();
    private final UUID workIncarnation = UUID.randomUUID();

    public IoGate() {
        for (int i = 0; i < stripes.length; i++) stripes[i] = new ReentrantReadWriteLock(true);
    }

    public void withShared(AuthorityScope scope, CheckedAction action) throws Exception {
        withShared(scope, ORDINARY_WAIT, action);
    }

    public void withShared(AuthorityScope scope, Duration wait, CheckedAction action) throws Exception {
        callShared(scope, wait, () -> { action.run(); return null; });
    }

    public <T> T callShared(AuthorityScope scope, Duration wait, CheckedSupplier<T> action) throws Exception {
        return readStripe(scope, wait, () -> {
            requireActive(accounts.get(accountKey(scope)));
            if (scope.kind() == AuthorityScope.Kind.CASE) requireActive(resources.get(scope));
            return action.get();
        });
    }

    /** Maintenance callers must validate the exact committed fence inside the guarded transaction. */
    <T> T cleanup(AuthorityScope scope, CheckedSupplier<T> action) throws Exception {
        return readStripe(scope, ORDINARY_WAIT, action);
    }

    /** Track use across the entire callback without holding the short I/O lock while it runs. */
    public WorkHold holdWork(AuthorityScope scope, AuthorityProbe authority) throws IOException {
        if (scope.kind() != AuthorityScope.Kind.CASE) throw new IllegalArgumentException("CASE_SCOPE_REQUIRED");
        try {
            return callShared(scope, ORDINARY_WAIT, () -> {
                authority.requireCurrent(scope);
                work.merge(scope, 1, Math::addExact);
                return new WorkHold(scope);
            });
        } catch (IOException | RuntimeException failure) {
            throw failure;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AdmissionTimeoutException();
        } catch (Exception failure) {
            throw new IOException("WORK_AUTHORITY_UNAVAILABLE", failure);
        }
    }

    public UUID workIncarnation() { return workIncarnation; }

    // Only an exact durable denial makes a zero count safe to use for reclamation.
    boolean hasWork(AuthorityScope scope) { return work.containsKey(scope); }

    public final class WorkHold implements AutoCloseable {
        private final AuthorityScope scope;
        private final Thread owner = Thread.currentThread();
        private boolean closed;

        private WorkHold(AuthorityScope scope) { this.scope = scope; }

        @Override public void close() {
            if (Thread.currentThread() != owner) throw new IllegalStateException("WORK_RELEASE_REQUIRES_OWNER");
            if (closed) return;
            work.compute(scope, (key, count) -> count == 1 ? null : count - 1);
            closed = true;
        }
    }

    private <T> T readStripe(AuthorityScope scope, Duration wait, CheckedSupplier<T> action) throws Exception {
        requirePositive(wait);
        var stripe = stripe(scope.accountId());
        var read = stripe.readLock();
        if (!read.tryLock(wait.toNanos(), TimeUnit.NANOSECONDS)) {
            throw new AdmissionTimeoutException();
        }
        try {
            return action.get();
        } finally {
            read.unlock();
        }
    }

    /** Caller executes a bounded transaction whose own predicates enforce durable authority. */
    public <T> T transaction(AuthorityScope scope, Supplier<T> commit) {
        try {
            return callShared(scope, ORDINARY_WAIT, commit::get);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AdmissionTimeoutException();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * Closes admission before waiting, so timeout or interruption cannot silently reopen work.
     */
    public DrainResult prepareDeny(AuthorityScope scope) throws InterruptedException {
        return prepareDeny(scope, LIFECYCLE_WAIT);
    }

    public DrainResult prepareDeny(AuthorityScope scope, Duration wait) throws InterruptedException {
        requirePositive(wait);
        var stripe = stripe(scope.accountId());
        if (stripe.getReadHoldCount() != 0) throw new IllegalStateException("READ_TO_WRITE_UPGRADE_FORBIDDEN");
        var state = denialState(scope);
        synchronized (state) {
            if (state.get() == State.ACTIVE) {
                if (scope.kind() == AuthorityScope.Kind.CASE)
                    aggregates.compute(accountKey(scope), (key, existing) -> {
                        var aggregate = existing == null ? NO_DENIALS : existing;
                        return new Aggregate(Math.addExact(aggregate.revision(), 1), Math.addExact(aggregate.pending(), 1));
                    });
                state.set(State.DRAINING);
            }
        }
        var write = stripe.writeLock();
        if (!write.tryLock(wait.toNanos(), TimeUnit.NANOSECONDS)) return DrainResult.PENDING;
        try {
            state.compareAndSet(State.DRAINING, State.DENY_PENDING);
            return DrainResult.DRAINED;
        } finally {
            write.unlock();
        }
    }

    /** Runs only the database fence callback under the exclusive local stripe. */
    public boolean fence(AuthorityScope scope, Duration wait, CheckedAction action) throws Exception {
        requirePositive(wait);
        var stripe = stripe(scope.accountId());
        if (stripe.getReadHoldCount() != 0) throw new IllegalStateException("READ_TO_WRITE_UPGRADE_FORBIDDEN");
        var state = denialState(scope);
        if (state.get() == State.ACTIVE || state.get() == State.DRAINING) {
            throw new IllegalStateException("DENIAL_NOT_DRAINED");
        }
        var write = stripe.writeLock();
        if (!write.tryLock(wait.toNanos(), TimeUnit.NANOSECONDS)) return false;
        try {
            action.run();
            if (state.getAndSet(State.FENCED) != State.FENCED && scope.kind() == AuthorityScope.Kind.CASE)
                aggregates.computeIfPresent(accountKey(scope), (key, aggregate) ->
                    new Aggregate(aggregate.revision(), aggregate.pending() - 1));
            return true;
        } finally {
            write.unlock();
        }
    }

    boolean locallyDenied(AuthorityScope scope) {
        return !isActive(accounts.get(accountKey(scope)))
                || (scope.kind() == AuthorityScope.Kind.CASE && !isActive(resources.get(scope)));
    }

    /** Capture before retrieving a response that can contain arbitrary case data. */
    public long aggregateRevision(AuthorityScope scope) {
        if (scope.kind() != AuthorityScope.Kind.ACCOUNT) throw new IllegalArgumentException("ACCOUNT_SCOPE_REQUIRED");
        var aggregate = aggregates.getOrDefault(accountKey(scope), NO_DENIALS);
        if (aggregate.pending() != 0) throw new AuthorityDeniedException();
        return aggregate.revision();
    }

    public void requireAggregateRevision(AuthorityScope scope, long revision) {
        if (aggregateRevision(scope) != revision) throw new AuthorityDeniedException();
    }

    int stripeIndex(UUID accountId) {
        return Math.floorMod(accountId.hashCode(), STRIPES);
    }

    private ReentrantReadWriteLock stripe(UUID accountId) { return stripes[stripeIndex(accountId)]; }
    private AccountKey accountKey(AuthorityScope scope) { return new AccountKey(scope.accountId(), scope.accountGeneration()); }
    private AtomicReference<State> accountState(AuthorityScope scope) {
        return accounts.computeIfAbsent(accountKey(scope), ignored -> new AtomicReference<>(State.ACTIVE));
    }
    private AtomicReference<State> resourceState(AuthorityScope scope) {
        return resources.computeIfAbsent(scope, ignored -> new AtomicReference<>(State.ACTIVE));
    }
    private AtomicReference<State> denialState(AuthorityScope scope) {
        return scope.kind() == AuthorityScope.Kind.ACCOUNT ? accountState(scope) : resourceState(scope);
    }
    private static void requireActive(AtomicReference<State> state) {
        if (!isActive(state)) throw new AuthorityDeniedException();
    }
    private static boolean isActive(AtomicReference<State> state) { return state == null || state.get() == State.ACTIVE; }
    private static void requirePositive(Duration duration) {
        if (duration == null || duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException("POSITIVE_WAIT_REQUIRED");
        }
    }

    public static final class AuthorityDeniedException extends RuntimeException {
        public AuthorityDeniedException() { super("AUTHORITY_DENIED", null, false, false); }
    }
    public static final class AdmissionTimeoutException extends RuntimeException {
        public AdmissionTimeoutException() { super("ADMISSION_TIMEOUT", null, false, false); }
    }
}
