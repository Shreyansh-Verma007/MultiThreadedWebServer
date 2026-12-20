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
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manual end-to-end loopback benchmark using the real Server, RouteScanner,
 * existing demo controllers, StaticFileHandler, and LRUCache.
 * Not annotated with @Test so it does not run during CI unit tests.
 */
public final class ServerBenchmark {
    private static final int WARMUP_PER_SCENARIO = 2000;
    private static final int SERVER_POOL_SIZE = 100;

    private ServerBenchmark() {}

    public static void main(String[] args) throws Exception {
        Router router = new Router();
        // Omit RateLimiter to measure raw server throughput rather than the 100 req/s/IP limit.
        FilterChain filterChain = new FilterChain();
        LRUCache cache = new LRUCache(50);
        StaticFileHandler fileHandler = new StaticFileHandler(cache);

        Server server = new Server(0, SERVER_POOL_SIZE, router, filterChain, fileHandler);
        Thread serverThread = new Thread(() -> server.scanAndStart("com.Shreyansh.webserver.controllers"), "bench-server");
        serverThread.setDaemon(true);
        serverThread.start();
        if (!server.awaitStarted(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Server failed to start");
        }
        int port = server.getPort();

        try {
            printEnvironment();

            byte[] getStatusClose = rawGet("/api/status", "close", null);
            byte[] getStatusKeepAlive = rawGet("/api/status", "keep-alive", null);
            byte[] getItemsFiltered = rawGet("/api/items?category=networking&q=http&limit=5&offset=0", "keep-alive", null);
            byte[] getIndexPlain = rawGet("/index.html", "keep-alive", null);
            byte[] getIndexGzip = rawGet("/index.html", "keep-alive", "gzip");
            String inspectBody = "{\"data\": \"" + "x".repeat(420) + "\"}";
            byte[] postInspectPlain = rawPost("/api/inspect", inspectBody, "keep-alive", null);
            byte[] postInspectGzip = rawPost("/api/inspect", inspectBody, "keep-alive", "gzip");

            // Measure single-request raw vs gzip payload sizes
            ResponseSample idxPlain = singleRequest(port, getIndexPlain);
            ResponseSample idxGzip = singleRequest(port, getIndexGzip);
            ResponseSample postPlain = singleRequest(port, postInspectPlain);
            ResponseSample postGzip = singleRequest(port, postInspectGzip);

            System.out.println("\n=== Payload Size Comparison (Raw vs Gzip) ===");
            printSize("GET /index.html", idxPlain, idxGzip);
            printSize("POST /api/inspect (432B JSON)", postPlain, postGzip);

            System.out.println("\n=== Endpoint Benchmarks (8 clients, 4000 requests unless noted) ===");
            System.out.println("| Scenario | Clients | Requests | Errors | Throughput (req/s) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) |");
            System.out.println("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|");

            runScenario(port, "GET /api/status (conn/req)", getStatusClose, 8, 2000, false);
            runScenario(port, "GET /api/status (keep-alive)", getStatusKeepAlive, 8, 4000, true);
            runScenario(port, "GET /api/items?category=networking&q=http (keep-alive)", getItemsFiltered, 8, 4000, true);
            runScenario(port, "GET /index.html (LRU hit, keep-alive)", getIndexPlain, 8, 4000, true);
            runScenario(port, "GET /index.html (gzip, keep-alive)", getIndexGzip, 8, 4000, true);
            runScenario(port, "POST /api/inspect (plain, keep-alive)", postInspectPlain, 8, 4000, true);
            runScenario(port, "POST /api/inspect (gzip, keep-alive)", postInspectGzip, 8, 4000, true);

            System.out.println("\n=== Concurrency Sweep: GET /api/items (keep-alive, 4000 total reqs) ===");
            System.out.println("| Clients | Requests | Errors | Throughput (req/s) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) |");
            System.out.println("|---:|---:|---:|---:|---:|---:|---:|---:|---:|");
            for (int clients : new int[]{1, 8, 32, 64}) {
                runScenario(port, clients + " clients", getItemsFiltered, clients, 4000, true);
            }

            long hits = cache.getHits();
            long misses = cache.getMisses();
            double hitRate = (hits + misses) == 0 ? 0.0 : (hits * 100.0) / (hits + misses);
            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
            long totalMb = rt.totalMemory() / (1024 * 1024);
            System.out.printf("%n=== LRUCache Stats ===%nEntries: %d, Bytes: %d, Hits: %d, Misses: %d, Hit rate: %.2f%%%n",
                    cache.getSize(), cache.getCurrentBytes(), hits, misses, hitRate);
            System.out.printf("=== JVM Memory (end of run) ===%nUsed heap: %d MB, Committed heap: %d MB%n",
                    usedMb, totalMb);
        } finally {
            server.stop();
            serverThread.join(5000);
        }
    }

    private static void printEnvironment() {
        Runtime rt = Runtime.getRuntime();
        System.out.println("=== Benchmark Environment ===");
        System.out.printf("Java: %s (%s)%n", System.getProperty("java.version"), System.getProperty("java.vendor"));
        System.out.printf("OS: %s %s (%s)%n", System.getProperty("os.name"), System.getProperty("os.version"), System.getProperty("os.arch"));
        System.out.printf("Available processors: %d%n", rt.availableProcessors());
        System.out.printf("Max heap: %d MB%n", rt.maxMemory() / (1024 * 1024));
        System.out.printf("Server pool size: %d, queue capacity: %d%n", SERVER_POOL_SIZE, Math.max(SERVER_POOL_SIZE * 4, 256));
    }

    private static void printSize(String label, ResponseSample plain, ResponseSample gzip) {
        double saved = plain.bodyLength == 0 ? 0.0 : (1.0 - (double) gzip.bodyLength / plain.bodyLength) * 100.0;
        System.out.printf("%s: plain=%d B (status %d), gzip=%d B (status %d), saved=%.1f%%%n",
                label, plain.bodyLength, plain.status, gzip.bodyLength, gzip.status, saved);
    }

    private static void runScenario(int port, String name, byte[] request, int clients, int totalRequests, boolean keepAlive) throws Exception {
        // Warmup
        if (keepAlive) {
            Socket socket = new Socket("127.0.0.1", port);
            socket.setTcpNoDelay(true);
            OutputStream out = socket.getOutputStream();
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            int onConn = 0;
            try {
                for (int i = 0; i < WARMUP_PER_SCENARIO; i++) {
                    if (onConn >= 90) {
                        socket.close();
                        socket = new Socket("127.0.0.1", port);
                        socket.setTcpNoDelay(true);
                        out = socket.getOutputStream();
                        in = new BufferedInputStream(socket.getInputStream());
                        onConn = 0;
                    }
                    sendAndRead(out, in, request);
                    onConn++;
                }
            } finally {
                socket.close();
            }
        } else {
            for (int i = 0; i < WARMUP_PER_SCENARIO; i++) {
                singleRequest(port, request);
            }
        }

        int basePerClient = totalRequests / clients;
        int remainder = totalRequests % clients;
        int total = totalRequests;
        long[] allLatencies = new long[total];
        AtomicInteger errors = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(clients);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(clients);

        List<long[]> perClientLatencies = new ArrayList<>(clients);
        for (int c = 0; c < clients; c++) {
            int reqsPerClient = basePerClient + (c < remainder ? 1 : 0);
            long[] bucket = new long[reqsPerClient];
            perClientLatencies.add(bucket);
            pool.submit(() -> {
                int completed = 0;
                try {
                    startGate.await();
                    if (keepAlive) {
                        Socket socket = new Socket("127.0.0.1", port);
                        socket.setTcpNoDelay(true);
                        OutputStream out = socket.getOutputStream();
                        BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
                        int onConn = 0;
                        try {
                            for (int i = 0; i < reqsPerClient; i++) {
                                if (onConn >= 90) { // stay below MAX_KEEP_ALIVE_REQUESTS=100
                                    socket.close();
                                    socket = new Socket("127.0.0.1", port);
                                    socket.setTcpNoDelay(true);
                                    out = socket.getOutputStream();
                                    in = new BufferedInputStream(socket.getInputStream());
                                    onConn = 0;
                                }
                                long t0 = System.nanoTime();
                                ResponseSample sample = sendAndRead(out, in, request);
                                bucket[i] = System.nanoTime() - t0;
                                completed++;
                                onConn++;
                                if (sample.status != 200) {
                                    errors.incrementAndGet();
                                }
                            }
                        } finally {
                            socket.close();
                        }
                    } else {
                        for (int i = 0; i < reqsPerClient; i++) {
                            long t0 = System.nanoTime();
                            ResponseSample sample = singleRequest(port, request);
                            bucket[i] = System.nanoTime() - t0;
                            completed++;
                            if (sample.status != 200) {
                                errors.incrementAndGet();
                            }
                        }
                    }
                } catch (Exception e) {
                    int remaining = Math.max(1, reqsPerClient - completed);
                    errors.addAndGet(remaining);
                    System.err.printf("Benchmark client error in '%s' (%d skipped): %s%n",
                            name, remaining, e.getMessage());
                } finally {
                    doneGate.countDown();
                }
            });
        }

        long wallStart = System.nanoTime();
        startGate.countDown();
        doneGate.await();
        long wallNanos = System.nanoTime() - wallStart;
        pool.shutdown();

        int pos = 0;
        long sum = 0;
        for (long[] bucket : perClientLatencies) {
            System.arraycopy(bucket, 0, allLatencies, pos, bucket.length);
            pos += bucket.length;
            for (long l : bucket) {
                sum += l;
            }
        }
        Arrays.sort(allLatencies);

        double rps = total / (wallNanos / 1_000_000_000.0);
        double avgMs = (sum / (double) total) / 1_000_000.0;
        double p50Ms = percentile(allLatencies, 0.50);
        double p95Ms = percentile(allLatencies, 0.95);
        double p99Ms = percentile(allLatencies, 0.99);
        double maxMs = allLatencies[allLatencies.length - 1] / 1_000_000.0;

        if (name.endsWith("clients")) {
            System.out.printf("| %d | %d | %d | %.0f | %.2f | %.2f | %.2f | %.2f | %.2f |%n",
                    clients, total, errors.get(), rps, avgMs, p50Ms, p95Ms, p99Ms, maxMs);
        } else {
            System.out.printf("| %s | %d | %d | %d | %.0f | %.2f | %.2f | %.2f | %.2f | %.2f |%n",
                    name, clients, total, errors.get(), rps, avgMs, p50Ms, p95Ms, p99Ms, maxMs);
        }
    }

    private static double percentile(long[] sortedNanos, double p) {
        int idx = Math.min(sortedNanos.length - 1, Math.max(0, (int) Math.ceil(p * sortedNanos.length) - 1));
        return sortedNanos[idx] / 1_000_000.0;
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
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setTcpNoDelay(true);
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
        byte[] buf = new byte[1024];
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
