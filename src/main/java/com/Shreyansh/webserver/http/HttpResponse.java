package com.Shreyansh.webserver.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;

public class HttpResponse {
    private HttpStatus httpStatus;
    private final Map<String, String> headers;
    private byte[] body;

    public HttpResponse() {
        this.httpStatus = HttpStatus.OK;
        this.headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        this.body = new byte[0];
    }

    public HttpStatus getStatus() { return this.httpStatus; }

    public void setStatus(HttpStatus httpStatus) {
        this.httpStatus = httpStatus;
    }

    public Map<String, String> getHeaders() {
        return Collections.unmodifiableMap(headers);
    }

    public void addHeaders(String key, String value) {
        if (key == null || value == null) {
            throw new IllegalArgumentException("Header key and value must not be null");
        }
        if (containsControlChars(key) || containsControlChars(value)) {
            throw new IllegalArgumentException("Header key/value must not contain CR, LF, or NUL characters");
        }
        headers.put(key, value);
    }

    private static boolean containsControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                return true;
            }
        }
        return false;
    }

    public void setBody(String body) {
        this.body = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        this.headers.putIfAbsent("Content-Type", "text/plain; charset=UTF-8");
        this.headers.put("Content-Length", String.valueOf(this.body.length));
    }

    public void setBody(byte[] body, String contentType) {
        this.body = body == null ? new byte[0] : body;
        if (contentType != null) {
            this.addHeaders("Content-Type", contentType);
        }
        this.headers.put("Content-Length", String.valueOf(this.body.length));
    }

    /**
     * Compresses the response body with gzip when the payload is large enough and compressible.
     */
    public void compressGzip() {
        if (body.length < 256 || headers.containsKey("Content-Encoding")) {
            return;
        }
        String contentType = headers.getOrDefault("Content-Type", "");
        if (!isCompressible(contentType)) {
            return;
        }
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(body);
            gzip.finish();
            byte[] compressed = baos.toByteArray();
            if (compressed.length < body.length) {
                this.body = compressed;
                this.headers.put("Content-Encoding", "gzip");
                this.headers.put("Vary", "Accept-Encoding");
                this.headers.put("Content-Length", String.valueOf(compressed.length));
            }
        } catch (IOException ignored) {
            // Fall back to uncompressed body
        }
    }

    private static boolean isCompressible(String contentType) {
        String lower = contentType.toLowerCase();
        return lower.startsWith("text/")
                || lower.contains("application/json")
                || lower.contains("application/javascript")
                || lower.contains("application/xml")
                || lower.contains("image/svg+xml");
    }

    public void send(OutputStream out) throws IOException {
        send(out, true);
    }

    public void send(OutputStream out, boolean includeBody) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(httpStatus.getCode()).append(' ').append(httpStatus.getMessage()).append("\r\n");

        boolean hasConnection = false;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase("Connection")) {
                hasConnection = true;
            }
            head.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        }
        if (!hasConnection) {
            head.append("Connection: close\r\n");
        }
        head.append("\r\n");

        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (includeBody && body.length > 0) {
            out.write(body);
        }
        out.flush();
    }
}
