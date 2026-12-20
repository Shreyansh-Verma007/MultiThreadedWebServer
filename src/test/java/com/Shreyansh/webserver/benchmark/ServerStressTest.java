package com.Shreyansh.webserver.benchmark;

import com.Shreyansh.webserver.cache.LRUCache;
import com.Shreyansh.webserver.cache.StaticFileHandler;
import com.Shreyansh.webserver.core.Server;
import com.Shreyansh.webserver.middleware.FilterChain;
import com.Shreyansh.webserver.routing.Router;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.ThreadMXBean;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manual, duration-based stress test that dynamically scales server pool size,
 * client concurrency, and workload sizes to the host machine's CPU cores and heap.
 * Runs against the real Server, RouteScanner, demo controllers, StaticFileHandler,
 * and LRUCache. Not annotated with @Test so it is excluded from CI unit tests.
 *
 * Optional system properties:
 *   -Dstress.warmupMs=<ms>   (default: 1500)
 *   -Dstress.measureMs=<ms>  (default: 4000)
 *   -Dstress.poolSize=<n>    (default: scaled from availableProcessors)
 */
public final class ServerStressTest {
    private static final Logger APP_LOGGER = Logger.getLogger("com.Shreyansh.webserver");
    private static final OperatingSystemMXBean BASE_OS_BEAN = ManagementFactory.getOperatingSystemMXBean();
    private static final ThreadMXBean THREAD_BEAN = ManagementFactory.getThreadMXBean();
    private static final List<GarbageCollectorMXBean> GC_BEANS = ManagementFactory.getGarbageCollectorMXBeans();
    private static final String SCENARIO_HEADER = String.format(
            "%-37s  %3s  %10s  %4s  %8s  %6s  %6s  %6s  %6s  %6s  %6s  %6s",
            "Scenario", "Cli", "Reqs", "Err", "RPS", "Avg", "p50", "p95", "p99", "Max", "CPU", "HeapMB");
    private static final String SCENARIO_RULE = "-".repeat(SCENARIO_HEADER.length());
    private static final String SWEEP_HEADER = String.format(
            "%7s  %10s  %4s  %8s  %6s  %6s  %6s  %6s  %6s  %6s  %6s",
            "Clients", "Reqs", "Err", "RPS", "Avg", "p50", "p95", "p99", "Max", "CPU", "HeapMB");
    private static final String SWEEP_RULE = "-".repeat(SWEEP_HEADER.length());

    private ServerStressTest() {}

    public static void main(String[] args) throws Exception {
        // Silence INFO logs (route mappings, periodic metrics) so terminal tables stay clean.
        APP_LOGGER.setLevel(Level.WARNING);

        StressConfig cfg = StressConfig.fromSystem();

        Router router = new Router();
        // Omit RateLimiter and console filters to stress raw server throughput and concurrency.
        FilterChain filterChain = new FilterChain();
        LRUCache cache = new LRUCache(50);
        StaticFileHandler fileHandler = new StaticFileHandler(cache);

        Server server = new Server(0, cfg.serverPoolSize, router, filterChain, fileHandler);
        Thread serverThread = new Thread(
                () -> server.scanAndStart("com.Shreyansh.webserver.controllers"),
                "stress-server"
        );
        serverThread.setDaemon(true);
        serverThread.start();
        if (!server.awaitStarted(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Server failed to start");
        }
        int port = server.getPort();

        long overallStart = System.nanoTime();
        long gcCountStart = totalGcCount();
        long gcTimeStart = totalGcTimeMs();

        try {
            printEnvironmentAndConfig(cfg);

            byte[] getStatusClose = rawGet("/api/status", "close", null);
            byte[] getStatusKeepAlive = rawGet("/api/status", "keep-alive", null);
            byte[] getItemsFiltered = rawGet("/api/items?category=networking&q=http&limit=5&offset=0", "keep-alive", null);
            byte[] getIndexPlain = rawGet("/index.html", "keep-alive", null);
            byte[] getIndexGzip = rawGet("/index.html", "keep-alive", "gzip");
            byte[] getPcJpg = rawGet("/pc.jpg", "keep-alive", null);
            String inspectBody = "{\"data\": \"" + "x".repeat(420) + "\"}";
            byte[] postInspectPlain = rawPost("/api/inspect", inspectBody, "keep-alive", null);
            byte[] postInspectGzip = rawPost("/api/inspect", inspectBody, "keep-alive", "gzip");

            ResponseSample jpgSample = null;
            if (cfg.maxHeapMb >= 128) {
                jpgSample = singleRequest(port, getPcJpg);
                System.out.printf("Static asset check: GET /pc.jpg -> status=%d, body=%d B (%.2f KiB)%n",
                        jpgSample.status, jpgSample.bodyLength, jpgSample.bodyLength / 1024.0);
            }

            System.out.printf("%n=== Sustained Endpoint Stress (%d clients, %dms warmup + %dms measure, latencies in ms) ===%n",
                    cfg.endpointClients, cfg.warmupMs, cfg.measureMs);
            System.out.println(SCENARIO_HEADER);
            System.out.println(SCENARIO_RULE);

            runDurationScenario(port, "GET /api/status (keep-alive)", getStatusKeepAlive, cfg.endpointClients, cfg.warmupMs, cfg.measureMs, cfg.cores);
            runDurationScenario(port, "GET /api/items (filtered, keep-alive)", getItemsFiltered, cfg.endpointClients, cfg.warmupMs, cfg.measureMs, cfg.cores);
            runDurationScenario(port, "GET /index.html (LRU hit, keep-alive)", getIndexPlain, cfg.endpointClients, cfg.warmupMs, cfg.measureMs, cfg.cores);
            runDurationScenario(port, "GET /index.html (gzip, keep-alive)", getIndexGzip, cfg.endpointClients, cfg.warmupMs, cfg.measureMs, cfg.cores);
            runDurationScenario(port, "POST /api/inspect (plain, keep-alive)", postInspectPlain, cfg.endpointClients, cfg.warmupMs, cfg.measureMs, cfg.cores);
            runDurationScenario(port, "POST /api/inspect (gzip, keep-alive)", postInspectGzip, cfg.endpointClients, cfg.warmupMs, cfg.measureMs, cfg.cores);
            if (jpgSample != null && jpgSample.status == 200) {
                long jpgWarmup = Math.min(cfg.warmupMs, 1000L);
                runDurationScenario(port, "GET /pc.jpg (keep-alive)", getPcJpg, cfg.largeAssetClients, jpgWarmup, cfg.measureMs, cfg.cores);
            }

            System.out.printf("%n=== Dynamic Concurrency Sweep: GET /api/items (keep-alive, %dms warmup + %dms measure, ms) ===%n",
                    cfg.warmupMs, cfg.measureMs);
            System.out.println(SWEEP_HEADER);
            System.out.println(SWEEP_RULE);
            for (int clients : cfg.concurrencySweep) {
                runDurationScenario(port, clients + " clients", getItemsFiltered, clients, cfg.warmupMs, cfg.measureMs, cfg.cores);
            }

            System.out.println("\n=== Connection-per-request (TCP accept/close churn, latencies in ms) ===");
            System.out.println(SCENARIO_HEADER);
            System.out.println(SCENARIO_RULE);
            runCountScenario(port, "GET /api/status (conn/req)", getStatusClose, cfg.connPerReqClients, cfg.connPerReqRequests, cfg.cores);

            long overallSec = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - overallStart);
            long hits = cache.getHits();
            long misses = cache.getMisses();
            double hitRate = (hits + misses) == 0 ? 0.0 : (hits * 100.0) / (hits + misses);
            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
            long totalMb = rt.totalMemory() / (1024 * 1024);

            System.out.println("\n=== Summary & System Resource Totals ===");
            System.out.printf("  %-20s : %d s%n", "Wall time", overallSec);
            System.out.printf("  %-20s : %d collections, %d ms%n", "GC",
                    totalGcCount() - gcCountStart, totalGcTimeMs() - gcTimeStart);
            System.out.printf("  %-20s : %d%n", "Peak JVM threads", THREAD_BEAN.getPeakThreadCount());
            System.out.printf("  %-20s : entries=%d, bytes=%,d, hits=%,d, misses=%,d, hitRate=%.2f%%%n",
                    "LRUCache", cache.getSize(), cache.getCurrentBytes(), hits, misses, hitRate);
            System.out.printf("  %-20s : used=%d MB, committed=%d MB, max=%d MB%n",
                    "JVM Heap (end)", usedMb, totalMb, cfg.maxHeapMb);
        } finally {
            server.stop();
            serverThread.join(5000);
        }
    }

    private static void printEnvironmentAndConfig(StressConfig cfg) {
        System.out.println("=== Server Stress Test Environment & Dynamic Config ===");
        System.out.printf("  %-20s : %s (%s)%n", "Java", System.getProperty("java.version"), System.getProperty("java.vendor"));
        System.out.printf("  %-20s : %s %s (%s)%n", "OS", System.getProperty("os.name"), System.getProperty("os.version"), System.getProperty("os.arch"));
        System.out.printf("  %-20s : %d cores, %d MB max heap%n", "Hardware", cfg.cores, cfg.maxHeapMb);
        System.out.printf("  %-20s : %d threads, %d queue%n", "Server pool", cfg.serverPoolSize, Math.max(cfg.serverPoolSize * 4, 256));
        System.out.printf("  %-20s : endpoint=%d, large-asset=%d, conn/req=%d x %,d reqs%n",
                "Clients", cfg.endpointClients, cfg.largeAssetClients, cfg.connPerReqClients, cfg.connPerReqRequests);
        System.out.printf("  %-20s : %s%n", "Concurrency sweep", cfg.concurrencySweep);
        System.out.printf("  %-20s : warmup=%d ms, measure=%d ms%n", "Phase timing", cfg.warmupMs, cfg.measureMs);
    }

    private static void runCountScenario(int port, String name, byte[] request, int clients,
                                         int totalRequests, int cores) throws Exception {
        int warmupCount = Math.min(1000, Math.max(200, totalRequests / 4));
        for (int i = 0; i < warmupCount; i++) {
            singleRequest(port, request);
        }

        ExecutorService pool = Executors.newFixedThreadPool(clients);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(clients);
        AtomicLong errors = new AtomicLong();
        AtomicLong completed = new AtomicLong();
        List<LatencyHistogram> hists = new ArrayList<>(clients);

        int base = totalRequests / clients;
        int rem = totalRequests % clients;
        for (int c = 0; c < clients; c++) {
            int quota = base + (c < rem ? 1 : 0);
            LatencyHistogram hist = new LatencyHistogram();
            hists.add(hist);
            pool.submit(() -> {
                try {
                    startGate.await();
                    for (int i = 0; i < quota; i++) {
                        long t0 = System.nanoTime();
                        ResponseSample s = singleRequest(port, request);
                        long dt = System.nanoTime() - t0;
                        hist.record(dt);
                        completed.incrementAndGet();
                        if (s.status != 200) {
                            errors.incrementAndGet();
                        }
                    }
                } catch (Exception e) {
                    errors.incrementAndGet();
                    System.err.printf("Error in '%s': %s%n", name, e.getMessage());
                } finally {
                    doneGate.countDown();
                }
            });
        }

        long cpuStart = processCpuTimeNanos();
        long wallStart = System.nanoTime();
        startGate.countDown();
        doneGate.await();
        long wallNanos = System.nanoTime() - wallStart;
        long cpuEnd = processCpuTimeNanos();
        double procCpu = computeCpuPercent(cpuStart, cpuEnd, wallNanos, cores);
        pool.shutdownNow();

        printResult(name, clients, completed.get(), errors.get(), wallNanos, merge(hists), procCpu);
    }

    private static void runDurationScenario(int port, String name, byte[] request, int clients,
                                            long warmupMs, long measureMs, int cores) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(clients);
        AtomicBoolean warmup = new AtomicBoolean(true);
        AtomicBoolean stop = new AtomicBoolean(false);
        CountDownLatch ready = new CountDownLatch(clients);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(clients);
        AtomicLong errors = new AtomicLong();
        List<LatencyHistogram> hists = new ArrayList<>(clients);

        for (int c = 0; c < clients; c++) {
            LatencyHistogram hist = new LatencyHistogram();
            hists.add(hist);
            pool.submit(() -> {
                Socket socket = null;
                try {
                    ready.countDown();
                    go.await();
                    socket = openKeepAliveSocket(port);
                    OutputStream out = socket.getOutputStream();
                    BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
                    int onConn = 0;
                    while (!stop.get()) {
                        if (onConn >= 95) { // stay below MAX_KEEP_ALIVE_REQUESTS=100
                            closeWithReset(socket);
                            socket = openKeepAliveSocket(port);
                            out = socket.getOutputStream();
                            in = new BufferedInputStream(socket.getInputStream());
                            onConn = 0;
                        }
                        long t0 = System.nanoTime();
                        ResponseSample s = sendAndRead(out, in, request);
                        long dt = System.nanoTime() - t0;
                        onConn++;
                        if (!warmup.get()) {
                            hist.record(dt);
                            if (s.status != 200) {
                                errors.incrementAndGet();
                            }
                        }
                    }
                } catch (Exception e) {
                    if (!stop.get()) {
                        errors.incrementAndGet();
                        System.err.printf("Error in '%s': %s%n", name, e.getMessage());
                    }
                } finally {
                    closeWithReset(socket);
                    done.countDown();
                }
            });
        }

        ready.await();
        go.countDown();
        Thread.sleep(warmupMs);

        long cpuStart = processCpuTimeNanos();
        warmup.set(false);
        long wallStart = System.nanoTime();
        Thread.sleep(measureMs);
        stop.set(true);
        done.await(15, TimeUnit.SECONDS);
        long wallNanos = System.nanoTime() - wallStart;
        long cpuEnd = processCpuTimeNanos();
        pool.shutdownNow();
        pool.awaitTermination(5, TimeUnit.SECONDS);

        LatencyHistogram totalHist = merge(hists);
        double procCpu = computeCpuPercent(cpuStart, cpuEnd, wallNanos, cores);
        printResult(name, clients, totalHist.count, errors.get(), wallNanos, totalHist, procCpu);
    }

    private static Socket openSocket(int port) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(10_000);
        return socket;
    }

    private static Socket openKeepAliveSocket(int port) throws IOException {
        Socket socket = openSocket(port);
        // Send RST on proactive client recycle to avoid Windows TIME_WAIT ephemeral port exhaustion.
        socket.setSoLinger(true, 0);
        return socket;
    }

    private static void closeWithReset(Socket socket) {
        if (socket != null) {
            try {
                socket.setSoLinger(true, 0);
            } catch (IOException ignored) {}
            try {
                socket.close();
            } catch (IOException ignored) {}
        }
    }

    private static long processCpuTimeNanos() {
        if (BASE_OS_BEAN instanceof com.sun.management.OperatingSystemMXBean sunOs) {
            return sunOs.getProcessCpuTime();
        }
        return -1L;
    }

    private static double computeCpuPercent(long cpuStart, long cpuEnd, long wallNanos, int cores) {
        if (cpuStart < 0 || cpuEnd < cpuStart || wallNanos <= 0 || cores <= 0) {
            return -1.0;
        }
        return ((cpuEnd - cpuStart) / (double) (wallNanos * (long) cores)) * 100.0;
    }

    private static void printResult(String name, int clients, long total, long errors,
                                    long wallNanos, LatencyHistogram hist, double procCpu) {
        double rps = total / (wallNanos / 1_000_000_000.0);
        double avgMs = hist.avgMs();
        double p50Ms = hist.percentileMs(0.50);
        double p95Ms = hist.percentileMs(0.95);
        double p99Ms = hist.percentileMs(0.99);
        double maxMs = hist.maxNanos / 1_000_000.0;
        String cpuStr = procCpu < 0 ? "n/a" : String.format("%.1f%%", procCpu);
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);

        if (name.endsWith("clients")) {
            System.out.printf("%7d  %,10d  %4d  %,8.0f  %6.3f  %6.3f  %6.3f  %6.3f  %6.2f  %6s  %6d%n",
                    clients, total, errors, rps, avgMs, p50Ms, p95Ms, p99Ms, maxMs, cpuStr, usedMb);
        } else {
            System.out.printf("%-37s  %3d  %,10d  %4d  %,8.0f  %6.3f  %6.3f  %6.3f  %6.3f  %6.2f  %6s  %6d%n",
                    name, clients, total, errors, rps, avgMs, p50Ms, p95Ms, p99Ms, maxMs, cpuStr, usedMb);
        }
        System.out.flush();
    }

    private static LatencyHistogram merge(List<LatencyHistogram> hists) {
        LatencyHistogram merged = new LatencyHistogram();
        for (LatencyHistogram h : hists) {
            merged.mergeFrom(h);
        }
        return merged;
    }

    private static long totalGcCount() {
        long sum = 0;
        for (GarbageCollectorMXBean bean : GC_BEANS) {
            long c = bean.getCollectionCount();
            if (c > 0) sum += c;
        }
        return sum;
    }

    private static long totalGcTimeMs() {
        long sum = 0;
        for (GarbageCollectorMXBean bean : GC_BEANS) {
            long t = bean.getCollectionTime();
            if (t > 0) sum += t;
        }
        return sum;
    }

    private static final class StressConfig {
        final int cores;
        final long maxHeapMb;
        final int serverPoolSize;
        final int endpointClients;
        final int largeAssetClients;
        final int connPerReqClients;
        final int connPerReqRequests;
        final List<Integer> concurrencySweep;
        final long warmupMs;
        final long measureMs;

        private StressConfig(int cores, long maxHeapMb, int serverPoolSize, int endpointClients,
                             int largeAssetClients, int connPerReqClients, int connPerReqRequests,
                             List<Integer> concurrencySweep, long warmupMs, long measureMs) {
            this.cores = cores;
            this.maxHeapMb = maxHeapMb;
            this.serverPoolSize = serverPoolSize;
            this.endpointClients = endpointClients;
            this.largeAssetClients = largeAssetClients;
            this.connPerReqClients = connPerReqClients;
            this.connPerReqRequests = connPerReqRequests;
            this.concurrencySweep = concurrencySweep;
            this.warmupMs = warmupMs;
            this.measureMs = measureMs;
        }

        static StressConfig fromSystem() {
            int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
            long maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024);

            int defaultPool = Math.max(16, Math.min(200, cores * 5));
            int serverPoolSize = Math.max(1, readIntProp("stress.poolSize", defaultPool));
            long warmupMs = Math.max(0L, readLongProp("stress.warmupMs", 1500L));
            long measureMs = Math.max(500L, readLongProp("stress.measureMs", 4000L));

            int endpointClients = Math.max(4, Math.min(serverPoolSize, cores * 2));
            int heapClientCap = maxHeapMb < 512 ? 4 : (maxHeapMb < 1024 ? 8 : 20);
            int largeAssetClients = Math.max(2, Math.min(heapClientCap, Math.max(2, (int) Math.round(cores * 0.8))));

            int connPerReqClients = Math.max(2, Math.min(16, cores));
            // Cap conn/req count to reduce risk of ephemeral port exhaustion in TIME_WAIT on Windows.
            int connPerReqRequests = Math.min(8000, Math.max(1000, cores * 200));

            Set<Integer> sweep = new TreeSet<>();
            sweep.add(1);
            sweep.add(Math.max(2, cores / 2));
            sweep.add(cores);
            sweep.add(Math.min(serverPoolSize, cores * 2));
            sweep.add(Math.min(serverPoolSize, cores * 3));
            sweep.add(serverPoolSize);
            sweep.add(Math.max(serverPoolSize + 1, (int) Math.ceil(serverPoolSize * 1.25)));
            sweep.add(serverPoolSize * 2);

            return new StressConfig(
                    cores,
                    maxHeapMb,
                    serverPoolSize,
                    endpointClients,
                    largeAssetClients,
                    connPerReqClients,
                    connPerReqRequests,
                    new ArrayList<>(sweep),
                    warmupMs,
                    measureMs
            );
        }

        private static int readIntProp(String key, int defaultValue) {
            String value = System.getProperty(key);
            if (value == null || value.isBlank()) {
                return defaultValue;
            }
            return Integer.parseInt(value.trim());
        }

        private static long readLongProp(String key, long defaultValue) {
            String value = System.getProperty(key);
            if (value == null || value.isBlank()) {
                return defaultValue;
            }
            return Long.parseLong(value.trim());
        }
    }

    /**
     * Low-overhead latency histogram:
     * - 0..10 ms in 10 us buckets (1,000 buckets)
     * - 10..100 ms in 100 us buckets (900 buckets)
     * - 100..10,000 ms in 1 ms buckets (9,900 buckets)
     */
    private static final class LatencyHistogram {
        private static final int B1_END = 10_000;      // 10 ms in us
        private static final int B1_COUNT = 1_000;     // 10 us step
        private static final int B2_END = 100_000;     // 100 ms in us
        private static final int B2_COUNT = 900;       // 100 us step
        private static final int B3_END = 10_000_000;  // 10 s in us
        private static final int B3_COUNT = 9_900;     // 1 ms step
        private static final int TOTAL_BUCKETS = B1_COUNT + B2_COUNT + B3_COUNT + 1;

        private final long[] buckets = new long[TOTAL_BUCKETS];
        private long count = 0;
        private long sumNanos = 0;
        private long maxNanos = 0;

        void record(long nanos) {
            count++;
            sumNanos += nanos;
            if (nanos > maxNanos) {
                maxNanos = nanos;
            }
            long us = nanos / 1_000L;
            int idx;
            if (us < B1_END) {
                idx = (int) (us / 10L);
            } else if (us < B2_END) {
                idx = B1_COUNT + (int) ((us - B1_END) / 100L);
            } else if (us < B3_END) {
                idx = B1_COUNT + B2_COUNT + (int) ((us - B2_END) / 1_000L);
            } else {
                idx = TOTAL_BUCKETS - 1;
            }
            buckets[idx]++;
        }

        void mergeFrom(LatencyHistogram other) {
            for (int i = 0; i < TOTAL_BUCKETS; i++) {
                this.buckets[i] += other.buckets[i];
            }
            this.count += other.count;
            this.sumNanos += other.sumNanos;
            if (other.maxNanos > this.maxNanos) {
                this.maxNanos = other.maxNanos;
            }
        }

        double avgMs() {
            return count == 0 ? 0.0 : (sumNanos / (double) count) / 1_000_000.0;
        }

        double percentileMs(double p) {
            if (count == 0) return 0.0;
            long target = Math.max(1, (long) Math.ceil(p * count));
            long seen = 0;
            for (int i = 0; i < TOTAL_BUCKETS; i++) {
                seen += buckets[i];
                if (seen >= target) {
                    return bucketUpperMs(i);
                }
            }
            return maxNanos / 1_000_000.0;
        }

        private double bucketUpperMs(int idx) {
            if (idx < B1_COUNT) {
                return ((idx + 1) * 10L) / 1000.0;
            } else if (idx < B1_COUNT + B2_COUNT) {
                return (B1_END + (idx - B1_COUNT + 1) * 100L) / 1000.0;
            } else if (idx < B1_COUNT + B2_COUNT + B3_COUNT) {
                return (B2_END + (idx - B1_COUNT - B2_COUNT + 1) * 1_000L) / 1000.0;
            }
            return maxNanos / 1_000_000.0;
        }
    }

    private static byte[] rawGet(String path, String connection, String acceptEncoding) {
        StringBuilder sb = new StringBuilder();
        sb.append("GET ").append(path).append(" HTTP/1.1\r\n");
        sb.append("Host: 127.0.0.1\r\n");
        sb.append("Connection: ").append(connection).append("\r\n");
        if (acceptEncoding != null) {
            sb.append("Accept-Encoding: ").append(acceptEncoding).append("\r\n");
        }
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] rawPost(String path, String body, String connection, String acceptEncoding) {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("POST ").append(path).append(" HTTP/1.1\r\n");
        sb.append("Host: 127.0.0.1\r\n");
        sb.append("Content-Type: application/json\r\n");
        sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        sb.append("Connection: ").append(connection).append("\r\n");
        if (acceptEncoding != null) {
            sb.append("Accept-Encoding: ").append(acceptEncoding).append("\r\n");
        }
        sb.append("\r\n");
        byte[] head = sb.toString().getBytes(StandardCharsets.ISO_8859_1);
        byte[] full = new byte[head.length + bodyBytes.length];
        System.arraycopy(head, 0, full, 0, head.length);
        System.arraycopy(bodyBytes, 0, full, head.length, bodyBytes.length);
        return full;
    }

    private static ResponseSample singleRequest(int port, byte[] request) throws IOException {
        try (Socket socket = openSocket(port)) {
            return sendAndRead(socket.getOutputStream(), new BufferedInputStream(socket.getInputStream()), request);
        }
    }

    private static ResponseSample sendAndRead(OutputStream out, InputStream in, byte[] request) throws IOException {
        out.write(request);
        out.flush();

        String statusLine = readLine(in);
        if (statusLine == null) {
            throw new IOException("Unexpected EOF reading status line");
        }
        int status = 0;
        String[] parts = statusLine.split(" ");
        if (parts.length >= 2) {
            status = Integer.parseInt(parts[1]);
        }
        int contentLength = 0;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                contentLength = Integer.parseInt(line.substring(15).trim());
            }
        }
        int remaining = contentLength;
        byte[] buf = new byte[8192];
        while (remaining > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, remaining));
            if (n == -1) {
                throw new IOException("Truncated response body");
            }
            remaining -= n;
        }
        return new ResponseSample(status, contentLength);
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\r') {
                int next = in.read();
                if (next != '\n') {
                    throw new IOException("Expected LF after CR in response");
                }
                break;
            }
            if (c == '\n') {
                break;
            }
            sb.append((char) c);
        }
        if (sb.isEmpty() && c == -1) {
            return null;
        }
        return sb.toString();
    }

    private record ResponseSample(int status, int bodyLength) {}
}
