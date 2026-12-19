package com.Shreyansh.webserver.http;

import java.util.Collections;
import java.util.Map;

public class HttpRequest {
    private final HttpMethod httpMethod; // HTTP request method
    private final String path; // Raw request target path (may include query string)
    private final Map<String, String> headers; // Case-insensitive request headers
    private final String body; // Request body decoded as ISO-8859-1 to preserve arbitrary bytes
    private final String version; // HTTP protocol version string
    private final String remoteAddr; // Client IP address

    public HttpRequest(HttpMethod httpMethod, String path, String version, Map<String, String> headers, String body, String remoteAddr) {
        this.httpMethod = httpMethod;
        this.path = path;
        this.version = version;
        this.headers = headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(headers);
        this.body = body;
        this.remoteAddr = remoteAddr;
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
}
