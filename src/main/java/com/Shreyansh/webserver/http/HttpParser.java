package com.Shreyansh.webserver.http;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

public class HttpParser {

    // Safety limits
    private static final int MAX_LINE_LENGTH = 8192;       // 8 KB max per header line (same as Apache/Nginx)
    private static final int MAX_HEADER_COUNT = 100;       // Max headers per request
    private static final int MAX_BODY_SIZE = 10_485_760;   // 10 MB max body size

    private HttpParser() {}

    // Raised when an incoming HTTP message violates syntax, framing, or size limits.

    public static class HttpParseException extends IOException {
        // HTTP status code associated with this parse error.
        private final HttpStatus status;

        public HttpParseException(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }

        public HttpStatus getStatus() {
            return status;
        }
    }

    public static HttpRequest parseRequest(InputStream inputStream, String clientIp) throws IOException {
        InputStream in = (inputStream instanceof BufferedInputStream)
                ? inputStream
                : new BufferedInputStream(inputStream);

        HttpMethod httpMethod;
        String path;
        String version;
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        String body = "";

        String firstLine = readLine(in, HttpStatus.URI_TOO_LONG);

        if (firstLine == null || firstLine.trim().isEmpty()) {
            return null;
        }

        // Validate request line has the required 3 parts: METHOD PATH VERSION
        String[] line1 = firstLine.split(" ");
        if (line1.length != 3 || line1[1].isEmpty() || line1[2].isEmpty()) {
            throw new HttpParseException(HttpStatus.BAD_REQUEST, "Malformed request line");
        }

        try {
            httpMethod = HttpMethod.valueOf(line1[0].toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new HttpParseException(HttpStatus.NOT_IMPLEMENTED, "Unsupported HTTP method: " + line1[0]);
        }

        path = line1[1];
        version = line1[2];

        // Parse headers with case-insensitive keys and count/duplicate validation
        String line2;
        int headerCount = 0;
        while ((line2 = readLine(in, HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE)) != null && !line2.isEmpty()) {
            if (++headerCount > MAX_HEADER_COUNT) {
                throw new HttpParseException(HttpStatus.REQUEST_HEADER_FIELDS_TOO_LARGE, "Too many headers");
            }
            String[] parts = line2.split(":", 2);
            if (parts.length != 2) {
                throw new HttpParseException(HttpStatus.BAD_REQUEST, "Malformed header line");
            }
            String name = parts[0].trim();
            String value = parts[1].trim();
            if (name.isEmpty()) {
                throw new HttpParseException(HttpStatus.BAD_REQUEST, "Empty header name");
            }
            if (name.equalsIgnoreCase("Content-Length") && headers.containsKey("Content-Length")) {
                throw new HttpParseException(HttpStatus.BAD_REQUEST, "Duplicate Content-Length header");
            }
            headers.put(name, value);
        }

        if (headers.containsKey("Transfer-Encoding")) {
            if (headers.containsKey("Content-Length")) {
                throw new HttpParseException(HttpStatus.BAD_REQUEST, "Conflicting Transfer-Encoding and Content-Length headers");
            }
            throw new HttpParseException(HttpStatus.NOT_IMPLEMENTED, "Transfer-Encoding is not supported");
        }

        // Parse body with bounds and truncation validation
        if (headers.containsKey("Content-Length")) {
            int length;
            try {
                length = Integer.parseInt(headers.get("Content-Length").trim());
            } catch (NumberFormatException e) {
                throw new HttpParseException(HttpStatus.BAD_REQUEST, "Invalid Content-Length header");
            }

            if (length < 0) {
                throw new HttpParseException(HttpStatus.BAD_REQUEST, "Negative Content-Length header");
            }

            if (length > MAX_BODY_SIZE) {
                throw new HttpParseException(HttpStatus.PAYLOAD_TOO_LARGE, "Content-Length exceeds limit of " + MAX_BODY_SIZE + " bytes");
            }

            byte[] bodyBytes = new byte[length];
            int bytesRead = 0;
            while (bytesRead < length) {
                int read = in.read(bodyBytes, bytesRead, length - bytesRead);
                if (read == -1) {
                    throw new HttpParseException(HttpStatus.BAD_REQUEST, "Truncated request body");
                }
                bytesRead += read;
            }
            body = new String(bodyBytes, StandardCharsets.ISO_8859_1);
        }

        return new HttpRequest(httpMethod, path, version, headers, body, clientIp);
    }

    private static String readLine(InputStream in, HttpStatus tooLongStatus) throws IOException {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\r') {
                int next = in.read();
                if (next == '\n') {
                    break;
                }
                throw new HttpParseException(HttpStatus.BAD_REQUEST, "Bare CR in request");
            } else if (c == '\n') {
                break;
            } else {
                sb.append((char) c);
                if (sb.length() > MAX_LINE_LENGTH) {
                    throw new HttpParseException(tooLongStatus, "Line exceeds maximum length of " + MAX_LINE_LENGTH + " bytes");
                }
            }
        }
        if (sb.length() == 0 && c == -1) return null;
        return sb.toString();
    }
}
