package com.Shreyansh.webserver.core;

import com.Shreyansh.webserver.cache.StaticFileHandler;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;
import com.Shreyansh.webserver.middleware.FilterChain;
import com.Shreyansh.webserver.routing.Router;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

public class Server {
    private static final Logger LOGGER = Logger.getLogger(Server.class.getName());

    private final int port;
    private final ThreadPoolExecutor executor;
    private volatile boolean isRunning;
    private final Router router;
    private final FilterChain filterChain;
    private final StaticFileHandler fileHandler;
    private volatile ServerSocket serverSocket;
    private final CountDownLatch startedLatch = new CountDownLatch(1);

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

            while (this.isRunning) {
                try {
                    Socket client = serverSocket.accept();
                    client.setSoTimeout(5000);
                    RequestProcessor processor = new RequestProcessor(client, this.router, this.filterChain, this.fileHandler);
                    try {
                        executor.execute(processor);
                    } catch (RejectedExecutionException rejected) {
                        sendServiceUnavailableAndClose(client);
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

    private void sendServiceUnavailableAndClose(Socket client) {
        try (Socket socket = client) {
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

    private void shutdown() {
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
