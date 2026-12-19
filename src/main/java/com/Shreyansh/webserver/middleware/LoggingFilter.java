package com.Shreyansh.webserver.middleware;

import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;

import java.util.logging.Logger;

/**
 * Logs incoming HTTP requests before routing.
 */
public class LoggingFilter implements Filter {
    private static final Logger LOGGER = Logger.getLogger(LoggingFilter.class.getName());

    @Override
    public boolean filter(HttpRequest request, HttpResponse response) {
        LOGGER.info(request.getMethod() + " " + request.getPath() + " from " + request.getRemoteAddr());
        return true;
    }
}
