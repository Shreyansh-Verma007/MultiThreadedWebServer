package com.Shreyansh.webserver.controllers;

import com.Shreyansh.webserver.annotations.RestController;
import com.Shreyansh.webserver.annotations.GetMapping;
import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;

import java.lang.management.ManagementFactory;

@RestController
public class DemoController {

    @GetMapping("/api/status")
    public HttpResponse getStatus(HttpRequest request) {
        int activeThreads = ManagementFactory.getThreadMXBean().getThreadCount();
        String jsonResponse = "{\"status\": \"Online\", \"framework\": \"MultithreadedWebServer v1.0.0\", \"activeThreads\": " + activeThreads + "}";
        
        HttpResponse response = new HttpResponse();
        response.addHeaders("Content-Type", "application/json");
        response.setBody(jsonResponse);
        return response;
    }
}
