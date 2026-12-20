package com.rayspay.payments.common;

import java.time.Clock;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Single-instance, in-memory fixed-window rate limiter with bounded memory and eviction.
 * Not shared across multiple instances.
 */
public class InMemoryRateLimiter {

    private static final long WINDOW_MILLIS = 60_000L;

    private final int maxRequestsPerMinute;
    private final int maxBuckets;
    private final Clock clock;
    private final LinkedHashMap<String, Bucket> buckets;

    public InMemoryRateLimiter(int maxRequestsPerMinute, int maxBuckets) {
        this(maxRequestsPerMinute, maxBuckets, Clock.systemUTC());
    }

    public InMemoryRateLimiter(int maxRequestsPerMinute, int maxBuckets, Clock clock) {
        if (maxRequestsPerMinute < 1) {
            throw new IllegalArgumentException("maxRequestsPerMinute must be >= 1");
        }
        if (maxBuckets < 1) {
            throw new IllegalArgumentException("maxBuckets must be >= 1");
        }
        this.maxRequestsPerMinute = maxRequestsPerMinute;
        this.maxBuckets = maxBuckets;
        this.clock = clock;
        this.buckets = new LinkedHashMap<>(Math.min(maxBuckets, 256), 0.75f, true);
    }

    public synchronized Decision tryAcquire(String key) {
        String safeKey = (key == null || key.isBlank()) ? "unknown" : key;
        long nowMs = clock.millis();
        Bucket bucket = buckets.get(safeKey);

        if (bucket == null || nowMs - bucket.windowStartMs >= WINDOW_MILLIS) {
            if (bucket == null && buckets.size() >= maxBuckets) {
                evict(nowMs);
            }
            bucket = new Bucket(nowMs, 1);
            buckets.put(safeKey, bucket);
            return new Decision(true, 0);
        }

        if (bucket.count >= maxRequestsPerMinute) {
            long remainingMs = Math.max(1L, WINDOW_MILLIS - (nowMs - bucket.windowStartMs));
            int retryAfterSeconds = (int) Math.max(1L, (remainingMs + 999L) / 1000L);
            return new Decision(false, retryAfterSeconds);
        }

        bucket.count++;
        return new Decision(true, 0);
    }

    public synchronized int trackedBucketCount() {
        return buckets.size();
    }

    private void evict(long nowMs) {
        Iterator<Map.Entry<String, Bucket>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Bucket> entry = it.next();
            if (nowMs - entry.getValue().windowStartMs >= WINDOW_MILLIS) {
                it.remove();
            }
        }
        if (buckets.size() >= maxBuckets) {
            Iterator<Map.Entry<String, Bucket>> oldest = buckets.entrySet().iterator();
            if (oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            }
        }
    }

    private static final class Bucket {
        final long windowStartMs;
        int count;

        Bucket(long windowStartMs, int count) {
            this.windowStartMs = windowStartMs;
            this.count = count;
        }
    }

    public record Decision(boolean allowed, int retryAfterSeconds) {
    }
}
