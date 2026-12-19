package com.Shreyansh.webserver.core;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Thread-safe runtime metrics for request throughput, latency, status codes, and rejections.
 */
public class ServerMetrics {
    private final LongAdder totalRequests = new LongAdder();
    private final AtomicInteger activeRequests = new AtomicInteger(0);
    private final LongAdder rejectedRequests = new LongAdder();
    private final LongAdder status2xx = new LongAdder();
    private final LongAdder status4xx = new LongAdder();
    private final LongAdder status5xx = new LongAdder();
    private final LongAdder totalLatencyNanos = new LongAdder();
    private final AtomicLong maxLatencyNanos = new AtomicLong(0);

    private long lastSampleRequests = 0;
    private long lastSampleTimeNanos = System.nanoTime();

    public void onRequestStart() {
        activeRequests.incrementAndGet();
    }

    public void onRequestEnd(int statusCode, long latencyNanos) {
        activeRequests.decrementAndGet();
        totalRequests.increment();
        totalLatencyNanos.add(latencyNanos);
        maxLatencyNanos.accumulateAndGet(latencyNanos, Math::max);

        if (statusCode >= 200 && statusCode < 300) {
            status2xx.increment();
        } else if (statusCode >= 400 && statusCode < 500) {
            status4xx.increment();
        } else if (statusCode >= 500) {
            status5xx.increment();
        }
    }

    public void incrementRejected() {
        rejectedRequests.increment();
    }

    public long getTotalRequests() {
        return totalRequests.sum();
    }

    public int getActiveRequests() {
        return activeRequests.get();
    }

    public long getRejectedRequests() {
        return rejectedRequests.sum();
    }

    public long getStatus2xx() {
        return status2xx.sum();
    }

    public long getStatus4xx() {
        return status4xx.sum();
    }

    public long getStatus5xx() {
        return status5xx.sum();
    }

    public double getAverageLatencyMs() {
        long count = totalRequests.sum();
        if (count == 0) {
            return 0.0;
        }
        return (totalLatencyNanos.sum() / (double) count) / 1_000_000.0;
    }

    public double getMaxLatencyMs() {
        return maxLatencyNanos.get() / 1_000_000.0;
    }

    /**
     * Computes requests per second since the previous call to this method.
     *
     * @return estimated requests per second over the elapsed interval
     */
    public synchronized double sampleRps() {
        long now = System.nanoTime();
        long currentRequests = totalRequests.sum();
        double elapsedSeconds = (now - lastSampleTimeNanos) / 1_000_000_000.0;
        long delta = currentRequests - lastSampleRequests;
        lastSampleRequests = currentRequests;
        lastSampleTimeNanos = now;
        if (elapsedSeconds <= 0.0) {
            return 0.0;
        }
        return delta / elapsedSeconds;
    }
}
