package com.Shreyansh.webserver.middleware;

import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;

// Middleware hook executed before routing for each incoming HTTP request.
@FunctionalInterface
public interface Filter {

    boolean filter(HttpRequest request, HttpResponse response);
}
