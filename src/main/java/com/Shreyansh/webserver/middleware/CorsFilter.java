package com.Shreyansh.webserver.middleware;

import com.Shreyansh.webserver.http.HttpMethod;
import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;

/**
 * Adds CORS headers to responses and short-circuits OPTIONS preflight requests.
 */
public class CorsFilter implements Filter {
    private final String allowOrigin;

    public CorsFilter() {
        this("*");
    }

    public CorsFilter(String allowOrigin) {
        this.allowOrigin = allowOrigin == null ? "*" : allowOrigin;
    }

    @Override
    public boolean filter(HttpRequest request, HttpResponse response) {
        response.addHeaders("Access-Control-Allow-Origin", allowOrigin);
        response.addHeaders("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, PATCH, HEAD, OPTIONS");
        response.addHeaders("Access-Control-Allow-Headers", "Content-Type, Authorization");

        if (request.getMethod() == HttpMethod.OPTIONS) {
            response.setStatus(HttpStatus.OK);
            response.addHeaders("Content-Length", "0");
            return false;
        }
        return true;
    }
}
