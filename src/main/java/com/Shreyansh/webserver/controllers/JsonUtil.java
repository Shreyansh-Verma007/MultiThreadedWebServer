package com.Shreyansh.webserver.controllers;

import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Package-private JSON formatting and minimal field-extraction helpers for demo controllers.
 */
final class JsonUtil {
    private JsonUtil() {}

    static HttpResponse json(HttpStatus status, String body) {
        HttpResponse response = new HttpResponse();
        response.setStatus(status);
        response.addHeaders("Content-Type", "application/json");
        response.setBody(body);
        return response;
    }

    static HttpResponse error(HttpStatus status, String message) {
        return json(status, "{\"error\": \"" + escape(message) + "\"}");
    }

    static String readUtf8Body(HttpRequest request) {
        String raw = request.getBody();
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return new String(raw.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }

    static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    static String toJsonObject(Map<String, String> map) {
        return map.entrySet().stream()
                .map(e -> "\"" + escape(e.getKey()) + "\": \"" + escape(e.getValue()) + "\"")
                .collect(Collectors.joining(", ", "{", "}"));
    }

    /**
     * Extracts a top-level string field from a flat JSON object.
     * Returns {@code null} if the field is absent or the body is not a JSON object.
     */
    static String extractStringField(String json, String fieldName) {
        if (json == null || fieldName == null) {
            return null;
        }
        String trimmed = json.trim();
        if (trimmed.length() < 2 || trimmed.charAt(0) != '{' || trimmed.charAt(trimmed.length() - 1) != '}') {
            return null;
        }
        int i = 1;
        int end = trimmed.length() - 1;
        while (i < end) {
            i = skipWhitespace(trimmed, i, end);
            if (i >= end || trimmed.charAt(i) != '"') {
                return null;
            }
            ParsedString key = parseString(trimmed, i, end);
            if (key == null) {
                return null;
            }
            i = skipWhitespace(trimmed, key.nextIndex, end);
            if (i >= end || trimmed.charAt(i) != ':') {
                return null;
            }
            i = skipWhitespace(trimmed, i + 1, end);
            if (i >= end) {
                return null;
            }
            if (trimmed.charAt(i) == '"') {
                ParsedString value = parseString(trimmed, i, end);
                if (value == null) {
                    return null;
                }
                if (key.value.equals(fieldName)) {
                    return value.value;
                }
                i = value.nextIndex;
            } else {
                // Skip non-string value while tracking nested structures and quoted strings
                i = skipValue(trimmed, i, end);
                if (i < 0) {
                    return null;
                }
            }
            i = skipWhitespace(trimmed, i, end);
            if (i < end && trimmed.charAt(i) == ',') {
                i++;
            } else {
                break;
            }
        }
        return null;
    }

    private static int skipValue(String s, int i, int end) {
        int depth = 0;
        boolean inString = false;
        while (i < end) {
            char c = s.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i += 2;
                    continue;
                }
                if (c == '"') {
                    inString = false;
                }
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '{' || c == '[') {
                    depth++;
                } else if (c == '}' || c == ']') {
                    if (depth == 0) {
                        return i;
                    }
                    depth--;
                } else if (c == ',' && depth == 0) {
                    return i;
                }
            }
            i++;
        }
        return inString || depth != 0 ? -1 : i;
    }

    private static int skipWhitespace(String s, int i, int end) {
        while (i < end && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }

    private static ParsedString parseString(String s, int startQuote, int end) {
        StringBuilder sb = new StringBuilder();
        int i = startQuote + 1;
        while (i < end) {
            char c = s.charAt(i++);
            if (c == '\\') {
                if (i >= end) {
                    return null;
                }
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    default -> sb.append(esc);
                }
            } else if (c == '"') {
                return new ParsedString(sb.toString(), i);
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private record ParsedString(String value, int nextIndex) {}
}
