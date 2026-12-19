package com.Shreyansh.webserver.core;

import com.Shreyansh.webserver.cache.LRUCache;
import com.Shreyansh.webserver.cache.StaticFileHandler;
import com.Shreyansh.webserver.http.*;
import com.Shreyansh.webserver.middleware.FilterChain;
import com.Shreyansh.webserver.routing.Router;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Per-connection worker task that parses a single HTTP request, executes the
 * middleware pipeline, dispatches to a controller or static file, and writes the response.
 */
public class RequestProcessor implements Runnable {
    private static final Logger LOGGER = Logger.getLogger(RequestProcessor.class.getName());
    private static final int MAX_KEEP_ALIVE_REQUESTS = 100;

    private final Socket client;
    private final Router router;
    private final FilterChain filterChain;
    private final StaticFileHandler fileHandler;
    private final ServerMetrics metrics;

    public RequestProcessor(Socket client, Router router, FilterChain filterChain, StaticFileHandler fileHandler) {
        this(client, router, filterChain, fileHandler, null);
    }

    public RequestProcessor(Socket client, Router router, FilterChain filterChain, StaticFileHandler fileHandler, ServerMetrics metrics) {
        this.client = client;
        this.router = router;
        this.filterChain = filterChain;
        this.fileHandler = fileHandler;
        this.metrics = metrics;
    }

    @Override
    public void run() {
        try {
            InputStream inputStream = new BufferedInputStream(client.getInputStream());
            OutputStream outputStream = client.getOutputStream();

            String clientIp = client.getInetAddress().getHostAddress();
            if (clientIp == null) clientIp = "0.0.0.0";

            int requestsHandled = 0;
            while (requestsHandled < MAX_KEEP_ALIVE_REQUESTS) {
                HttpRequest request;
                try {
                    request = HttpParser.parseRequest(inputStream, clientIp);
                } catch (HttpParser.HttpParseException e) {
                    long errStart = startMetrics();
                    HttpResponse errorResponse = new HttpResponse();
                    errorResponse.setStatus(e.getStatus());
                    errorResponse.addHeaders("Content-Type", "application/json");
                    errorResponse.addHeaders("Connection", "close");
                    errorResponse.setBody("{\"error\": \"" + escapeJson(e.getStatus().getMessage()) + "\"}");
                    errorResponse.send(outputStream);
                    endMetrics(e.getStatus().getCode(), errStart);
                    return;
                }

                if (request == null) {
                    return;
                }

                requestsHandled++;
                long startNanos = startMetrics();
                int statusCode = 0;

                try {
                    LOGGER.fine("Received: " + request.getMethod() + " " + request.getPath());

                    HttpResponse filterResponse = new HttpResponse();
                    HttpResponse response = filterResponse;
                    if (filterChain.execute(request, filterResponse)) {
                        response = router.route(request);
                        // Preserve headers added by filters (e.g., X-RateLimit-*) on the routed response
                        for (Map.Entry<String, String> entry : filterResponse.getHeaders().entrySet()) {
                            if (!response.getHeaders().containsKey(entry.getKey())) {
                                response.addHeaders(entry.getKey(), entry.getValue());
                            }
                        }
                        if (response.getStatus() == HttpStatus.NOT_FOUND &&
                                (request.getMethod() == HttpMethod.GET || request.getMethod() == HttpMethod.HEAD)) {

                            String rawPath = request.getPath();
                            int queryIndex = rawPath.indexOf('?');
                            String pathOnly = queryIndex != -1 ? rawPath.substring(0, queryIndex) : rawPath;
                            String path = pathOnly.equals("/") ? "/index.html" : pathOnly;

                            try {
                                LRUCache.CachedFile file = fileHandler.get(path);

                                if (file != null) {
                                    applyStaticFileResponse(request, response, file);
                                }
                            } catch (SecurityException e) {
                                LOGGER.warning("Forbidden static file request: " + e.getMessage());
                                response.setStatus(HttpStatus.FORBIDDEN);
                                response.addHeaders("Content-Type", "application/json");
                                response.setBody("{\"error\": \"Forbidden\"}");
                            } catch (Exception e) {
                                LOGGER.log(Level.WARNING, "File read error", e);
                                response.setStatus(HttpStatus.INTERNAL_ERROR);
                                response.addHeaders("Content-Type", "application/json");
                                response.setBody("{\"error\": \"Internal Server Error\"}");
                            }
                        }
                    }

                    boolean keepAlive = resolveKeepAlive(request, response, requestsHandled);
                    boolean includeBody = request.getMethod() != HttpMethod.HEAD
                            && response.getStatus() != HttpStatus.NOT_MODIFIED;
                    applyGzipIfAccepted(request, response, includeBody);
                    response.send(outputStream, includeBody);
                    statusCode = response.getStatus().getCode();

                    if (!keepAlive) {
                        break;
                    }
                    client.setSoTimeout(2000);
                } finally {
                    endMetrics(statusCode, startNanos);
                }
            }
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Error processing client", e);
        } finally {
            try {
                if (client != null && !client.isClosed()) {
                    client.close();
                }
            } catch (IOException e) {
                LOGGER.log(Level.FINE, "Error closing client socket", e);
            }
        }
    }

    private long startMetrics() {
        if (metrics != null) {
            metrics.onRequestStart();
        }
        return System.nanoTime();
    }

    private void endMetrics(int statusCode, long startNanos) {
        if (metrics != null) {
            metrics.onRequestEnd(statusCode, System.nanoTime() - startNanos);
        }
    }

    private static void applyStaticFileResponse(HttpRequest request, HttpResponse response, LRUCache.CachedFile file) {
        String ifNoneMatch = request.getHeaders().get("If-None-Match");
        if (file.etag != null && file.etag.equals(ifNoneMatch)) {
            response.setStatus(HttpStatus.NOT_MODIFIED);
            response.addHeaders("ETag", file.etag);
            return;
        }
        response.setStatus(HttpStatus.OK);
        response.setBody(file.data, file.contentType);
        if (file.etag != null) {
            response.addHeaders("ETag", file.etag);
        }
    }

    private static boolean resolveKeepAlive(HttpRequest request, HttpResponse response, int requestsHandled) {
        boolean keepAlive = shouldKeepAlive(request, requestsHandled);
        if (!response.getHeaders().containsKey("Connection")) {
            if (keepAlive) {
                response.addHeaders("Connection", "keep-alive");
                response.addHeaders("Keep-Alive", "timeout=5, max=" + MAX_KEEP_ALIVE_REQUESTS);
            } else {
                response.addHeaders("Connection", "close");
            }
        } else if ("close".equalsIgnoreCase(response.getHeaders().get("Connection"))) {
            return false;
        }
        return keepAlive;
    }

    private static void applyGzipIfAccepted(HttpRequest request, HttpResponse response, boolean includeBody) {
        if (!includeBody) {
            return;
        }
        String acceptEncoding = request.getHeaders().get("Accept-Encoding");
        if (acceptEncoding != null && acceptEncoding.toLowerCase().contains("gzip")) {
            response.compressGzip();
        }
    }

    private static boolean shouldKeepAlive(HttpRequest request, int requestsHandled) {
        if (requestsHandled >= MAX_KEEP_ALIVE_REQUESTS) {
            return false;
        }
        String conn = request.getHeaders().get("Connection");
        if ("close".equalsIgnoreCase(conn)) {
            return false;
        }
        if ("keep-alive".equalsIgnoreCase(conn)) {
            return true;
        }
        return "HTTP/1.1".equalsIgnoreCase(request.getVersion());
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
