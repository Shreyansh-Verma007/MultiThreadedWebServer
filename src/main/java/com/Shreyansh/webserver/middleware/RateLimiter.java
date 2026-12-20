package com.Shreyansh.webserver.middleware;

import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

public class RateLimiter implements Filter {
    private final ConcurrentHashMap<String, Bucket> ipBuckets = new ConcurrentHashMap<>();
    private final LongAdder allowedCount = new LongAdder();
    private final LongAdder rejectedCount = new LongAdder();
    private final int maxRequestsPerSecond; // maxRequestsPerSecond: Maximum requests allowed per IP per window (default: 100)
    private final long windowNanos; // window duration in nanoseconds (monotonic clock)
    private final int gcThreshold; // gcThreshold Maximum tracked IPs before triggering stale bucket cleanup (default: 10000)
    private final long gcStalenessNanos; // Buckets older than this are evicted during GC
    private final long gcCooldownNanos;
    private final AtomicBoolean gcInProgress = new AtomicBoolean(false);
    private volatile long lastGcTimeNanos;

    public RateLimiter(int maxRequestsPerSecond, long windowMillis, int gcThreshold, long gcStalenessMillis) {
        if (maxRequestsPerSecond <= 0 || windowMillis <= 0 || gcThreshold <= 0 || gcStalenessMillis <= 0) {
            throw new IllegalArgumentException("RateLimiter parameters must be positive");
        }
        this.maxRequestsPerSecond = maxRequestsPerSecond;
        this.windowNanos = windowMillis * 1_000_000L;
        this.gcThreshold = gcThreshold;
        this.gcStalenessNanos = gcStalenessMillis * 1_000_000L;
        this.gcCooldownNanos = Math.min(1000L, gcStalenessMillis) * 1_000_000L;
        this.lastGcTimeNanos = System.nanoTime() - this.gcCooldownNanos;
    }

    public RateLimiter() {
        this(100, 1000, 10_000, 60_000);
    }

    private static class Bucket {
        int count = 0;
        volatile long lastReset;

        Bucket(long now) {
            this.lastReset = now;
        }
    }

    @Override
    public boolean filter(HttpRequest request, HttpResponse response) {
        long now = System.nanoTime();

        // Memory protection: run stale bucket cleanup at most once per cooldown on a single thread
        if (ipBuckets.size() >= gcThreshold
                && now - lastGcTimeNanos >= gcCooldownNanos
                && gcInProgress.compareAndSet(false, true)) {
            try {
                lastGcTimeNanos = now;
                ipBuckets.entrySet().removeIf(e -> now - e.getValue().lastReset > gcStalenessNanos);
            } finally {
                gcInProgress.set(false);
            }
        }

        String ip = request.getRemoteAddr();
        Bucket bucket = ipBuckets.get(ip);
        if (bucket == null) {
            // Hard bound against spoofed-IP floods when all tracked buckets are still active
            if (ipBuckets.size() >= gcThreshold) {
                reject(response, 1L);
                return false;
            }
            bucket = ipBuckets.computeIfAbsent(ip, k -> new Bucket(now));
        }

        int current;
        long retryAfterSeconds;
        // Per-bucket lock: check/reset window and increment atomically
        synchronized (bucket) {
            long currentTime = System.nanoTime();
            if (currentTime - bucket.lastReset >= windowNanos) {
                bucket.count = 0;
                bucket.lastReset = currentTime;
            }
            current = ++bucket.count;
            long remainingNanos = Math.max(1L, windowNanos - (currentTime - bucket.lastReset));
            retryAfterSeconds = Math.max(1L, (remainingNanos + 999_999_999L) / 1_000_000_000L);
        }

        response.addHeaders("X-RateLimit-Limit", String.valueOf(maxRequestsPerSecond));
        response.addHeaders("X-RateLimit-Remaining", String.valueOf(Math.max(0, maxRequestsPerSecond - current)));

        if (current > maxRequestsPerSecond) {
            reject(response, retryAfterSeconds);
            return false;
        }
        allowedCount.increment();
        return true;
    }

    public int getTrackedIpCount() {
        return ipBuckets.size();
    }

    public long getAllowedCount() {
        return allowedCount.sum();
    }

    public long getRejectedCount() {
        return rejectedCount.sum();
    }

    private void reject(HttpResponse response, long retryAfterSeconds) {
        rejectedCount.increment();
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS);
        response.addHeaders("Retry-After", String.valueOf(retryAfterSeconds));
        response.addHeaders("Content-Type", "application/json");
        response.setBody("{\"error\": \"IP Rate Limit Exceeded\"}");
    }
}
