package dev.reconrail.lifecycle;

import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.LongSupplier;

/** Bounded process-local admission before receipt queries reach PostgreSQL. */
final class ReceiptRateLimit {
    private static final long RETAIN = Duration.ofMinutes(10).toNanos();
    private static final long SOURCE_INTERVAL = Duration.ofSeconds(6).toNanos();
    private static final long GLOBAL_INTERVAL = Duration.ofMillis(200).toNanos();
    private static final int MAX_BUCKETS = 4096;
    private final Map<String, Bucket> sources = new HashMap<>();
    private final Map<String, Bucket> receipts = new HashMap<>();
    private final LongSupplier clock;
    private final Bucket aggregate;

    ReceiptRateLimit(LongSupplier clock) {
        this.clock = clock;
        aggregate = new Bucket(clock.getAsLong(), 30);
    }

    synchronized boolean admit(String source, byte[] receiptDigest) {
        long now = clock.getAsLong();
        if (!aggregate.take(now, GLOBAL_INTERVAL, 30)) return false;
        if (!take(sources, source, now)) return false;
        return receiptDigest == null || take(receipts, HexFormat.of().formatHex(receiptDigest), now);
    }

    private static boolean take(Map<String, Bucket> group, String key, long now) {
        Bucket bucket = group.get(key);
        if (bucket == null) {
            if (group.size() >= MAX_BUCKETS) group.values().removeIf(value -> now - value.lastUse >= RETAIN);
            if (group.size() >= MAX_BUCKETS) return false;
            bucket = new Bucket(now, 3);
            group.put(key, bucket);
        }
        return bucket.take(now, SOURCE_INTERVAL, 3);
    }

    private static final class Bucket {
        private long refill;
        private long lastUse;
        private int tokens;

        Bucket(long now, int tokens) { refill = now; lastUse = now; this.tokens = tokens; }

        boolean take(long now, long interval, int burst) {
            lastUse = now;
            long add = (now - refill) / interval;
            if (add > 0) {
                tokens = Math.min(burst, tokens + (int) Math.min(add, burst));
                refill = now;
            }
            if (tokens == 0) return false;
            tokens--;
            return true;
        }
    }
}
