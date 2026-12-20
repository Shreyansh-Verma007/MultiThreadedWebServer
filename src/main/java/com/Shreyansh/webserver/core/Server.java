package com.Shreyansh.webserver.core;

import com.Shreyansh.webserver.cache.StaticFileHandler;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;
import com.Shreyansh.webserver.middleware.FilterChain;
import com.Shreyansh.webserver.middleware.RateLimiter;
import com.Shreyansh.webserver.routing.Router;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

public class Server {
    private static final Logger LOGGER = Logger.getLogger(Server.class.getName());

    private final int port;
    private final ThreadPoolExecutor executor;
    private final ThreadPoolExecutor rejectionExecutor;
    private volatile boolean isRunning;
    private final Router router;
    private final FilterChain filterChain;
    private final StaticFileHandler fileHandler;
    private volatile ServerSocket serverSocket;
    private final CountDownLatch startedLatch = new CountDownLatch(1);
    private final ServerMetrics metrics = new ServerMetrics();
    private ScheduledExecutorService observerExecutor;

    public Server(int port, int poolSize, Router router, FilterChain filterChain, StaticFileHandler fileHandler) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Port out of range: " + port);
        }
        if (poolSize <= 0) {
            throw new IllegalArgumentException("Pool size must be positive: " + poolSize);
        }
        this.port = port;
        this.fileHandler = Objects.requireNonNull(fileHandler, "fileHandler must not be null");
        this.isRunning = true;
        int queueCapacity = Math.max(poolSize * 4, 256);
        this.executor = new ThreadPoolExecutor(
                poolSize,
                poolSize,
                0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                new ThreadPoolExecutor.AbortPolicy()
        );
        this.rejectionExecutor = new ThreadPoolExecutor(
                1,
                2,
                30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(64),
                r -> {
                    Thread t = new Thread(r, "server-rejection-worker");
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> {
                    if (r instanceof RejectionTask task) {
                        closeQuietly(task.client);
                    }
                }
        );
        this.router = Objects.requireNonNull(router, "router must not be null");
        this.filterChain = Objects.requireNonNull(filterChain, "filterChain must not be null");
    }

    public int getPort() {
        ServerSocket socket = this.serverSocket;
        return socket != null ? socket.getLocalPort() : this.port;
    }

    public boolean awaitStarted(long timeout, TimeUnit unit) throws InterruptedException {
        return startedLatch.await(timeout, unit);
    }

    public void scanAndStart(String basePackage) {
        LOGGER.info("Scanning " + basePackage + " for controllers...");
        RouteScanner routeScanner = new RouteScanner(this.router);
        routeScanner.scan(basePackage);
        this.start();
    }

    public void start() {
        try {
            serverSocket = new ServerSocket(this.port, 10000);
            startedLatch.countDown();
            if (!this.isRunning) {
                return;
            }
            LOGGER.info("Server started on port " + getPort());
            startMetricsObserver();

            while (this.isRunning) {
                try {
                    Socket client = serverSocket.accept();
                    client.setSoTimeout(5000);
                    RequestProcessor processor = new RequestProcessor(
                            client, this.router, this.filterChain, this.fileHandler, this.metrics, () -> !this.isRunning);
                    try {
                        executor.execute(processor);
                    } catch (RejectedExecutionException rejected) {
                        metrics.incrementRejected();
                        rejectionExecutor.execute(new RejectionTask(client));
                    }
                } catch (IOException e) {
                    // accept() throws when serverSocket is closed during shutdown — expected
                    if (!isRunning) {
                        break;
                    }
                    LOGGER.log(Level.WARNING, "Error accepting connection", e);
                }
            }
        } catch (IOException e) {
            LOGGER.log(Level.SEVERE, "Server error", e);
        } finally {
            startedLatch.countDown();
            shutdown();
        }
    }

    private static final class RejectionTask implements Runnable {
        private final Socket client;

        RejectionTask(Socket client) {
            this.client = client;
        }

        @Override
        public void run() {
            sendServiceUnavailableAndClose(client);
        }
    }

    private static void closeQuietly(Socket client) {
        try {
            if (client != null && !client.isClosed()) {
                client.close();
            }
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Failed closing rejected client socket", e);
        }
    }

    private static void sendServiceUnavailableAndClose(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(1000);
            HttpResponse response = new HttpResponse();
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE);
            response.addHeaders("Content-Type", "application/json");
            response.addHeaders("Retry-After", "1");
            response.setBody("{\"error\": \"Server Busy\"}");
            response.send(socket.getOutputStream());
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Failed sending 503 response", e);
        }
    }

    public void stop() {
        isRunning = false;
        ServerSocket socket = this.serverSocket;
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Error closing server socket", e);
        }
    }

    private void startMetricsObserver() {
        observerExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "server-metrics-observer");
            t.setDaemon(true);
            return t;
        });
        observerExecutor.scheduleAtFixedRate(this::logServerMetrics, 5, 5, TimeUnit.SECONDS);
    }

    private void logServerMetrics() {
        try {
            Runtime rt = Runtime.getRuntime();
            long heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
            long heapMaxMb = rt.maxMemory() / (1024 * 1024);
            int liveThreads = ManagementFactory.getThreadMXBean().getThreadCount();

            var cache = fileHandler.getCache();
            long hits = cache.getHits();
            long misses = cache.getMisses();
            double hitRate = (hits + misses) == 0 ? 0.0 : (hits * 100.0) / (hits + misses);

            RateLimiter rateLimiter = filterChain.findFilter(RateLimiter.class);
            String rateLimitStats = rateLimiter == null
                    ? ""
                    : String.format(" | RateLimit[ips=%d, allowed=%d, rejected429=%d]",
                    rateLimiter.getTrackedIpCount(),
                    rateLimiter.getAllowedCount(),
                    rateLimiter.getRejectedCount());

            LOGGER.info(String.format(
                    "[METRICS] Pool[active=%d/%d, queue=%d, completed=%d, rejected503=%d] | "
                            + "Req[total=%d, active=%d, rps=%.1f, avgMs=%.2f, maxMs=%.2f, 2xx=%d, 3xx=%d, 4xx=%d, 5xx=%d] | "
                            + "Cache[entries=%d, bytes=%d, hitRate=%.1f%%]%s | JVM[heap=%d/%dMB, threads=%d]",
                    executor.getActiveCount(),
                    executor.getPoolSize(),
                    executor.getQueue().size(),
                    executor.getCompletedTaskCount(),
                    metrics.getRejectedRequests(),
                    metrics.getTotalRequests(),
                    metrics.getActiveRequests(),
                    metrics.sampleRps(),
                    metrics.getAverageLatencyMs(),
                    metrics.getMaxLatencyMs(),
                    metrics.getStatus2xx(),
                    metrics.getStatus3xx(),
                    metrics.getStatus4xx(),
                    metrics.getStatus5xx(),
                    cache.getSize(),
                    cache.getCurrentBytes(),
                    hitRate,
                    rateLimitStats,
                    heapUsedMb,
                    heapMaxMb,
                    liveThreads
            ));
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Metrics observer error", e);
        }
    }

    private void shutdown() {
        if (observerExecutor != null) {
            observerExecutor.shutdownNow();
        }
        rejectionExecutor.shutdownNow();
        int inFlight = metrics.getActiveRequests();
        if (inFlight > 0) {
            LOGGER.info("Draining " + inFlight + " active request(s) before shutdown...");
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
