package com.nexamall.gateway;

import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.LongSupplier;

/** Per-instance token buckets in access order, including denied attempts. */
final class Buckets {
    private static final long TOKEN = 1_000_000_000L;
    private static final long IDLE_NANOS = 60 * TOKEN;
    private final LinkedHashMap<String, Bucket> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final int limit;
    private final long ceiling;
    private final int perSecond;
    private final LongSupplier nanoClock;

    Buckets(int limit, int capacity, int perSecond, LongSupplier nanoClock) {
        if (limit <= 0 || capacity <= 0 || perSecond <= 0) {
            throw new IllegalArgumentException("Bucket settings must be positive");
        }
        this.limit = limit;
        this.ceiling = capacity * TOKEN;
        this.perSecond = perSecond;
        this.nanoClock = Objects.requireNonNull(nanoClock);
    }

    synchronized boolean take(String key) {
        Objects.requireNonNull(key);
        long now = nanoClock.getAsLong();
        // Reclaim one idle slot per call to bound work on the gateway event loop.
        var oldest = entries.firstEntry();
        if (oldest != null && now - oldest.getValue().last >= IDLE_NANOS) {
            entries.pollFirstEntry();
        }
        Bucket bucket = entries.get(key);
        if (bucket == null) {
            if (entries.size() >= limit) {
                return false;
            }
            bucket = new Bucket();
            entries.put(key, bucket);
            bucket.credit = ceiling;
        } else {
            long elapsed = now - bucket.last;
            // One token costs one billion units. Saturate before multiplying to avoid overflow.
            if (elapsed >= IDLE_NANOS || elapsed > (ceiling - bucket.credit) / perSecond) {
                bucket.credit = ceiling;
            } else {
                bucket.credit += elapsed * perSecond;
            }
        }
        bucket.last = now;
        if (bucket.credit < TOKEN) {
            return false;
        }
        bucket.credit -= TOKEN;
        return true;
    }

    private static final class Bucket {
        long last;
        long credit;
    }
}
