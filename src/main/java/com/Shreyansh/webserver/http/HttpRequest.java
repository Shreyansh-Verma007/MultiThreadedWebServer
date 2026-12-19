package com.Shreyansh.webserver.http;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

public class HttpRequest {
    private final HttpMethod httpMethod; // HTTP request method
    private final String path; // Raw request target path (may include query string)
    private final Map<String, String> headers; // Case-insensitive request headers
    private final String body; // Request body decoded as ISO-8859-1 to preserve arbitrary bytes
    private final String version; // HTTP protocol version string
    private final String remoteAddr; // Client IP address
    private final Map<String, String> queryParams;
    private Map<String, String> pathParams = Collections.emptyMap();

    public HttpRequest(HttpMethod httpMethod, String path, String version, Map<String, String> headers, String body, String remoteAddr) {
        this.httpMethod = httpMethod;
        this.path = path;
        this.version = version;
        this.headers = headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(headers);
        this.body = body;
        this.remoteAddr = remoteAddr;
        this.queryParams = parseQueryParams(path);
    }

    public HttpMethod getMethod() {
        return httpMethod;
    }

    public String getPath() {
        return path;
    }

    public String getVersion() {
        return version;
    }

    public String getBody() {
        return body;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public String getRemoteAddr() { return remoteAddr; }

    public String getQueryParam(String name) {
        return queryParams.get(name);
    }

    public String getQueryParam(String name, String defaultValue) {
        return queryParams.getOrDefault(name, defaultValue);
    }

    public Map<String, String> getQueryParams() {
        return queryParams;
    }

    public String getPathParam(String name) {
        return pathParams.get(name);
    }

    public Map<String, String> getPathParams() {
        return pathParams;
    }

    public void setPathParams(Map<String, String> pathParams) {
        this.pathParams = pathParams == null ? Collections.emptyMap() : Collections.unmodifiableMap(pathParams);
    }

    private static Map<String, String> parseQueryParams(String rawPath) {
        if (rawPath == null) {
            return Collections.emptyMap();
        }
        int queryIndex = rawPath.indexOf('?');
        if (queryIndex == -1 || queryIndex == rawPath.length() - 1) {
            return Collections.emptyMap();
        }
        String query = rawPath.substring(queryIndex + 1);
        Map<String, String> params = new HashMap<>();
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eqIndex = pair.indexOf('=');
            String key = eqIndex != -1 ? pair.substring(0, eqIndex) : pair;
            String value = eqIndex != -1 ? pair.substring(eqIndex + 1) : "";
            params.put(
                    URLDecoder.decode(key, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8)
            );
        }
        return Collections.unmodifiableMap(params);
    }
}
