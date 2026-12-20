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
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Per-connection worker task that parses a single HTTP request, executes the
 * middleware pipeline, dispatches to a controller or static file, and writes the response.
 */
public class RequestProcessor implements Runnable {
    private static final Logger LOGGER = Logger.getLogger(RequestProcessor.class.getName());
    private static final int MAX_KEEP_ALIVE_REQUESTS = 100;
    private static final int KEEP_ALIVE_TIMEOUT_SECONDS = 5;

    private final Socket client;
    private final Router router;
    private final FilterChain filterChain;
    private final StaticFileHandler fileHandler;
    private final ServerMetrics metrics;
    private final BooleanSupplier draining;

    public RequestProcessor(Socket client, Router router, FilterChain filterChain, StaticFileHandler fileHandler) {
        this(client, router, filterChain, fileHandler, null, () -> false);
    }

    public RequestProcessor(Socket client, Router router, FilterChain filterChain, StaticFileHandler fileHandler, ServerMetrics metrics) {
        this(client, router, filterChain, fileHandler, metrics, () -> false);
    }

    public RequestProcessor(Socket client, Router router, FilterChain filterChain, StaticFileHandler fileHandler,
                            ServerMetrics metrics, BooleanSupplier draining) {
        this.client = client;
        this.router = router;
        this.filterChain = filterChain;
        this.fileHandler = fileHandler;
        this.metrics = metrics;
        this.draining = draining != null ? draining : () -> false;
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

                    boolean keepAlive = resolveKeepAlive(request, response, requestsHandled, draining.getAsBoolean());
                    boolean includeBody = request.getMethod() != HttpMethod.HEAD
                            && response.getStatus() != HttpStatus.NOT_MODIFIED;
                    if (includeBody && acceptsGzip(request.getHeaders().get("Accept-Encoding"))) {
                        response.compressGzip();
                    }
                    response.send(outputStream, includeBody);
                    statusCode = response.getStatus().getCode();

                    if (!keepAlive) {
                        break;
                    }
                    client.setSoTimeout(KEEP_ALIVE_TIMEOUT_SECONDS * 1000);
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
        if (matchesIfNoneMatch(ifNoneMatch, file.etag)) {
            response.setStatus(HttpStatus.NOT_MODIFIED);
            response.addHeaders("ETag", file.etag);
            response.addHeaders("Cache-Control", "public, max-age=3600");
            return;
        }
        response.setStatus(HttpStatus.OK);
        if (file.gzipData != null && acceptsGzip(request.getHeaders().get("Accept-Encoding"))) {
            response.setBody(file.gzipData, file.contentType);
            response.addHeaders("Content-Encoding", "gzip");
            response.addHeaders("Vary", "Accept-Encoding");
        } else {
            response.setBody(file.data, file.contentType);
        }
        if (file.etag != null) {
            response.addHeaders("ETag", file.etag);
        }
        response.addHeaders("Cache-Control", "public, max-age=3600");
    }

    private static boolean matchesIfNoneMatch(String header, String etag) {
        if (header == null || header.isBlank() || etag == null) {
            return false;
        }
        String target = stripWeakPrefix(etag.trim());
        int start = 0;
        int len = header.length();
        while (start < len) {
            int comma = header.indexOf(',', start);
            int end = comma == -1 ? len : comma;
            String candidate = header.substring(start, end).trim();
            if ("*".equals(candidate) || target.equals(stripWeakPrefix(candidate))) {
                return true;
            }
            start = end + 1;
        }
        return false;
    }

    private static String stripWeakPrefix(String tag) {
        return tag.startsWith("W/") ? tag.substring(2).trim() : tag;
    }

    private static boolean resolveKeepAlive(HttpRequest request, HttpResponse response, int requestsHandled, boolean isDraining) {
        String reqConn = request.getHeaders().get("Connection");
        boolean keepAlive = !isDraining
                && requestsHandled < MAX_KEEP_ALIVE_REQUESTS
                && !"close".equalsIgnoreCase(reqConn)
                && ("keep-alive".equalsIgnoreCase(reqConn) || "HTTP/1.1".equalsIgnoreCase(request.getVersion()));
        if (!response.getHeaders().containsKey("Connection")) {
            if (keepAlive) {
                response.addHeaders("Connection", "keep-alive");
                response.addHeaders("Keep-Alive", "timeout=" + KEEP_ALIVE_TIMEOUT_SECONDS + ", max=" + MAX_KEEP_ALIVE_REQUESTS);
            } else {
                response.addHeaders("Connection", "close");
            }
        } else if ("close".equalsIgnoreCase(response.getHeaders().get("Connection"))) {
            return false;
        }
        return keepAlive;
    }

    private static boolean acceptsGzip(String acceptEncoding) {
        if (acceptEncoding == null || acceptEncoding.isEmpty()) {
            return false;
        }
        int start = 0;
        int len = acceptEncoding.length();
        while (start < len) {
            int comma = acceptEncoding.indexOf(',', start);
            int end = comma == -1 ? len : comma;
            String part = acceptEncoding.substring(start, end).trim();
            int semi = part.indexOf(';');
            String coding = (semi == -1 ? part : part.substring(0, semi)).trim();
            if ("gzip".equalsIgnoreCase(coding) || "x-gzip".equalsIgnoreCase(coding)) {
                if (semi == -1) {
                    return true;
                }
                double q = parseQValue(part.substring(semi + 1));
                return q > 0.0;
            }
            start = end + 1;
        }
        return false;
    }

    private static double parseQValue(String params) {
        for (String param : params.split(";")) {
            String trimmed = param.trim();
            if (trimmed.regionMatches(true, 0, "q=", 0, 2)) {
                try {
                    return Double.parseDouble(trimmed.substring(2).trim());
                } catch (NumberFormatException e) {
                    return 0.0;
                }
            }
        }
        return 1.0;
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
