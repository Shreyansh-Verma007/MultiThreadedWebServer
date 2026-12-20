package com.Shreyansh.webserver.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;

public class HttpResponse {
    private static volatile long cachedDateEpochSecond = -1L;
    private static volatile String cachedDateHeader = "";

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

    public void compressGzip() {
        if (body.length < 256 || headers.containsKey("Content-Encoding")) {
            return;
        }
        String contentType = headers.getOrDefault("Content-Type", "");
        byte[] compressed = tryGzip(body, contentType);
        if (compressed != null) {
            this.body = compressed;
            this.headers.put("Content-Encoding", "gzip");
            this.headers.put("Vary", "Accept-Encoding");
            this.headers.put("Content-Length", String.valueOf(compressed.length));
        }
    }

    /**
     * Compresses {@code raw} with gzip when it is at least 256 bytes, has a compressible MIME type,
     * and the compressed output is strictly smaller. Returns {@code null} otherwise.
     */
    public static byte[] tryGzip(byte[] raw, String contentType) {
        if (raw == null || raw.length < 256 || contentType == null || !isCompressible(contentType)) {
            return null;
        }
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(raw);
            gzip.finish();
            byte[] compressed = baos.toByteArray();
            return compressed.length < raw.length ? compressed : null;
        } catch (IOException ignored) {
            return null;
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
        boolean hasDate = false;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key.equalsIgnoreCase("Connection")) {
                hasConnection = true;
            } else if (key.equalsIgnoreCase("Date")) {
                hasDate = true;
            }
            head.append(key).append(": ").append(entry.getValue()).append("\r\n");
        }
        if (!hasDate) {
            head.append("Date: ").append(currentHttpDate()).append("\r\n");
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

    private static String currentHttpDate() {
        long nowSec = System.currentTimeMillis() / 1000L;
        if (nowSec != cachedDateEpochSecond) {
            cachedDateHeader = DateTimeFormatter.RFC_1123_DATE_TIME
                    .format(Instant.ofEpochSecond(nowSec).atOffset(ZoneOffset.UTC));
            cachedDateEpochSecond = nowSec;
        }
        return cachedDateHeader;
    }
}
