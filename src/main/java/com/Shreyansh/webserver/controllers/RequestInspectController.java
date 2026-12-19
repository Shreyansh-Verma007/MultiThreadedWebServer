package com.Shreyansh.webserver.controllers;

import com.Shreyansh.webserver.annotations.GetMapping;
import com.Shreyansh.webserver.annotations.PostMapping;
import com.Shreyansh.webserver.annotations.RequestMapping;
import com.Shreyansh.webserver.annotations.RestController;
import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;

/**
 * Stateless request-inspection controller that echoes parsed HTTP request details as JSON.
 */
@RestController
@RequestMapping("/api/inspect")
public class RequestInspectController {

    @GetMapping("")
    public HttpResponse inspectGet(HttpRequest request) {
        return buildInspectionResponse(request);
    }

    @GetMapping("/{id}")
    public HttpResponse inspectGetWithPathParam(HttpRequest request) {
        return buildInspectionResponse(request);
    }

    @PostMapping("")
    public HttpResponse inspectPost(HttpRequest request) {
        return buildInspectionResponse(request);
    }

    private static HttpResponse buildInspectionResponse(HttpRequest request) {
        String body = "{\"method\": \"" + JsonUtil.escape(request.getMethod().name())
                + "\", \"path\": \"" + JsonUtil.escape(request.getPath())
                + "\", \"version\": \"" + JsonUtil.escape(request.getVersion())
                + "\", \"remoteAddr\": \"" + JsonUtil.escape(request.getRemoteAddr())
                + "\", \"queryParams\": " + JsonUtil.toJsonObject(request.getQueryParams())
                + ", \"pathParams\": " + JsonUtil.toJsonObject(request.getPathParams())
                + ", \"headers\": " + JsonUtil.toJsonObject(request.getHeaders())
                + ", \"body\": \"" + JsonUtil.escape(JsonUtil.readUtf8Body(request)) + "\"}";
        return JsonUtil.json(HttpStatus.OK, body);
    }
}
