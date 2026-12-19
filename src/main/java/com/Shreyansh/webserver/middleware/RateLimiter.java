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
    private final long windowMillis; // windowMillis: Window duration in milliseconds (default: 1000)
    private final int gcThreshold; // gcThreshold Maximum tracked IPs before triggering stale bucket cleanup (default: 10000)
    private final long gcStalenessMillis; // gcStalenessMillis Buckets older than this are evicted during GC (default: 60000)
    private final long gcCooldownMillis;
    private final AtomicBoolean gcInProgress = new AtomicBoolean(false);
    private volatile long lastGcTime = 0L;

    public RateLimiter(int maxRequestsPerSecond, long windowMillis, int gcThreshold, long gcStalenessMillis) {
        if (maxRequestsPerSecond <= 0 || windowMillis <= 0 || gcThreshold <= 0 || gcStalenessMillis <= 0) {
            throw new IllegalArgumentException("RateLimiter parameters must be positive");
        }
        this.maxRequestsPerSecond = maxRequestsPerSecond;
        this.windowMillis = windowMillis;
        this.gcThreshold = gcThreshold;
        this.gcStalenessMillis = gcStalenessMillis;
        this.gcCooldownMillis = Math.min(1000L, gcStalenessMillis);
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
        long now = System.currentTimeMillis();

        // Memory protection: run stale bucket cleanup at most once per cooldown on a single thread
        if (ipBuckets.size() >= gcThreshold
                && now - lastGcTime >= gcCooldownMillis
                && gcInProgress.compareAndSet(false, true)) {
            try {
                lastGcTime = now;
                ipBuckets.entrySet().removeIf(e -> now - e.getValue().lastReset > gcStalenessMillis);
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
            long currentTime = System.currentTimeMillis();
            if (currentTime - bucket.lastReset >= windowMillis) {
                bucket.count = 0;
                bucket.lastReset = currentTime;
            }
            current = ++bucket.count;
            long remainingMillis = Math.max(1L, windowMillis - (currentTime - bucket.lastReset));
            retryAfterSeconds = Math.max(1L, (remainingMillis + 999L) / 1000L);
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
