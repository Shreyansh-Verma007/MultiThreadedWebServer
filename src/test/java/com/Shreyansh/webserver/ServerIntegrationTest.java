package com.Shreyansh.webserver;

import com.Shreyansh.webserver.annotations.GetMapping;
import com.Shreyansh.webserver.annotations.PostMapping;
import com.Shreyansh.webserver.annotations.RestController;
import com.Shreyansh.webserver.cache.LRUCache;
import com.Shreyansh.webserver.cache.StaticFileHandler;
import com.Shreyansh.webserver.core.Server;
import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;
import com.Shreyansh.webserver.middleware.FilterChain;
import com.Shreyansh.webserver.middleware.RateLimiter;
import com.Shreyansh.webserver.routing.Router;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class ServerIntegrationTest {

    private static Server server;
    private static Thread serverThread;
    private static int port;

    @BeforeAll
    public static void setup() throws Exception {
        Router router = new Router();
        router.registerController(new TestApiController());

        FilterChain filterChain = new FilterChain();
        filterChain.addFilter(new RateLimiter(1000, 1000, 1000, 60_000));
        LRUCache cache = new LRUCache(50);
        StaticFileHandler fileHandler = new StaticFileHandler(cache);

        // Bind ephemeral port 0 to avoid conflicts in parallel/CI runs
        server = new Server(0, 10, router, filterChain, fileHandler);

        serverThread = new Thread(() -> server.scanAndStart("com.Shreyansh.webserver.controllers"));
        serverThread.start();
        assertTrue(server.awaitStarted(5, TimeUnit.SECONDS), "Server did not start in time");
        port = server.getPort();
    }

    @AfterAll
    public static void teardown() throws Exception {
        server.stop();
        serverThread.join(5000);
    }

    @Test
    public void testSlowlorisTimeout() {
        assertDoesNotThrow(() -> {
            try (Socket socket = new Socket("localhost", port)) {
                long start = System.currentTimeMillis();
                int read = socket.getInputStream().read();
                long elapsed = System.currentTimeMillis() - start;

                assertEquals(-1, read, "Server did not close the slow connection correctly.");
                assertTrue(elapsed >= 4000 && elapsed <= 12000, "Timeout should be ~5 seconds. Elapsed: " + elapsed);
            }
        });
    }

    @Test
    public void testGetApiAndScannedController() throws Exception {
        URL url = URI.create("http://localhost:" + port + "/api/test").toURL();
        HttpURLConnection con = (HttpURLConnection) url.openConnection();
        con.setRequestMethod("GET");

        assertEquals(200, con.getResponseCode());
        assertNotNull(con.getHeaderField("X-RateLimit-Limit"));
        assertNotNull(con.getHeaderField("X-RateLimit-Remaining"));

        try (InputStream in = con.getInputStream()) {
            String responseBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals("Hello Test", responseBody);
        }

        URL statusUrl = URI.create("http://localhost:" + port + "/api/status").toURL();
        HttpURLConnection statusCon = (HttpURLConnection) statusUrl.openConnection();
        statusCon.setRequestMethod("GET");
        assertEquals(200, statusCon.getResponseCode());
        assertEquals("application/json", statusCon.getHeaderField("Content-Type"));
    }

    @Test
    public void testPostBinaryEcho() throws Exception {
        URL url = URI.create("http://localhost:" + port + "/api/echo").toURL();
        HttpURLConnection con = (HttpURLConnection) url.openConnection();
        con.setRequestMethod("POST");
        con.setDoOutput(true);
        con.setRequestProperty("Content-Type", "application/octet-stream");

        byte[] payload = new byte[]{0x00, 0x01, (byte) 0xFF, (byte) 0x8A, 0x00, 0x05, 0x7F};
        con.setRequestProperty("Content-Length", String.valueOf(payload.length));

        try (OutputStream out = con.getOutputStream()) {
            out.write(payload);
            out.flush();
        }

        assertEquals(200, con.getResponseCode());

        try (InputStream in = con.getInputStream()) {
            byte[] responseBytes = in.readAllBytes();
            assertArrayEquals(payload, responseBytes, "Binary data should not be corrupted.");
        }
    }

    @Test
    public void testMethodNotAllowedIncludesAllowHeader() throws Exception {
        URL url = URI.create("http://localhost:" + port + "/api/test").toURL();
        HttpURLConnection con = (HttpURLConnection) url.openConnection();
        con.setRequestMethod("POST");

        assertEquals(405, con.getResponseCode());
        assertEquals("GET", con.getHeaderField("Allow"));
        assertEquals("application/json", con.getHeaderField("Content-Type"));
    }

    @Test
    public void testHeadStaticFileReturnsHeadersWithoutBody() throws Exception {
        String rawResponse = sendRaw("HEAD /index.html HTTP/1.1\r\nHost: localhost\r\n\r\n");
        assertTrue(rawResponse.startsWith("HTTP/1.1 200 OK\r\n"), "Unexpected status: " + rawResponse);
        int bodySplit = rawResponse.indexOf("\r\n\r\n");
        assertTrue(bodySplit != -1);
        assertEquals("", rawResponse.substring(bodySplit + 4), "HEAD response must not include a body");
    }

    @Test
    public void testHeadDynamicRouteReturnsHeadersWithoutBody() throws Exception {
        String rawResponse = sendRaw("HEAD /api/status HTTP/1.1\r\nHost: localhost\r\n\r\n");
        assertTrue(rawResponse.startsWith("HTTP/1.1 200 OK\r\n"), "Unexpected status: " + rawResponse);
        assertTrue(rawResponse.contains("Content-Type: application/json\r\n"));
        int bodySplit = rawResponse.indexOf("\r\n\r\n");
        assertTrue(bodySplit != -1);
        assertEquals("", rawResponse.substring(bodySplit + 4), "HEAD response must not include a body");
    }

    @Test
    public void testEncodedPathTraversalReturns403() throws Exception {
        String rawResponse = sendRaw("GET /%2e%2e/build.gradle HTTP/1.1\r\nHost: localhost\r\n\r\n");
        assertTrue(rawResponse.startsWith("HTTP/1.1 403 Forbidden\r\n"), "Unexpected status: " + rawResponse);
    }

    @Test
    public void testMalformedRequestReturns400() throws Exception {
        String rawResponse = sendRaw("BADREQUEST\r\n\r\n");
        assertTrue(rawResponse.startsWith("HTTP/1.1 400 Bad Request\r\n"), "Unexpected status: " + rawResponse);
    }

    @Test
    public void testRateLimiterLimits() throws Exception {
        // Use an isolated server so this test never interferes with shared test buckets
        Router isolatedRouter = new Router();
        isolatedRouter.registerController(new TestApiController());
        FilterChain isolatedFilters = new FilterChain();
        isolatedFilters.addFilter(new RateLimiter(5, 1000, 100, 60_000));
        Server isolatedServer = new Server(0, 4, isolatedRouter, isolatedFilters, new StaticFileHandler(new LRUCache(10)));
        Thread isolatedThread = new Thread(isolatedServer::start);
        isolatedThread.start();
        try {
            assertTrue(isolatedServer.awaitStarted(5, TimeUnit.SECONDS));
            int isolatedPort = isolatedServer.getPort();
            URL url = URI.create("http://localhost:" + isolatedPort + "/api/test").toURL();

            int responseCode = 200;
            String retryAfter = null;
            for (int i = 0; i < 10; i++) {
                HttpURLConnection con = (HttpURLConnection) url.openConnection();
                con.setRequestMethod("GET");
                responseCode = con.getResponseCode();
                if (responseCode == 429) {
                    retryAfter = con.getHeaderField("Retry-After");
                    con.disconnect();
                    break;
                }
                try (InputStream in = con.getInputStream()) {
                    in.readAllBytes();
                }
            }

            assertEquals(429, responseCode, "Rate limiter should trigger 429 Too Many Requests");
            assertNotNull(retryAfter, "429 response should include Retry-After header");
        } finally {
            isolatedServer.stop();
            isolatedThread.join(5000);
        }
    }

    private String sendRaw(String request) throws Exception {
        String effectiveRequest = request;
        if (request.contains("HTTP/1.1") && !request.toLowerCase().contains("connection:")) {
            effectiveRequest = request.replace("\r\n\r\n", "\r\nConnection: close\r\n\r\n");
        }
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(3000);
            OutputStream out = socket.getOutputStream();
            out.write(effectiveRequest.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    public void testKeepAliveMultipleRequestsOnSingleSocket() throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(3000);
            OutputStream out = socket.getOutputStream();

            // First request keeps connection open (HTTP/1.1 default), second closes it
            String twoRequests = "GET /api/test HTTP/1.1\r\nHost: localhost\r\n\r\n"
                    + "GET /api/test HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n";
            out.write(twoRequests.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            int first = response.indexOf("HTTP/1.1 200 OK");
            int second = response.indexOf("HTTP/1.1 200 OK", first + 1);
            assertTrue(first != -1 && second != -1, "Expected two 200 OK responses on same socket: " + response);
            assertTrue(response.contains("Connection: keep-alive\r\n"));
        }
    }

    @Test
    public void testStaticFileEtagReturns304NotModified() throws Exception {
        URL url = URI.create("http://localhost:" + port + "/index.html").toURL();
        HttpURLConnection first = (HttpURLConnection) url.openConnection();
        first.setRequestMethod("GET");
        assertEquals(200, first.getResponseCode());
        String etag = first.getHeaderField("ETag");
        assertNotNull(etag, "Static file response should include ETag");
        try (InputStream in = first.getInputStream()) {
            in.readAllBytes();
        }

        HttpURLConnection second = (HttpURLConnection) url.openConnection();
        second.setRequestMethod("GET");
        second.setRequestProperty("If-None-Match", etag);
        assertEquals(304, second.getResponseCode());
        second.disconnect();
    }

    @RestController
    public static class TestApiController {
        @GetMapping("/api/test")
        public HttpResponse handleGet(HttpRequest request) {
            HttpResponse response = new HttpResponse();
            response.setStatus(HttpStatus.OK);
            response.setBody("Hello Test");
            return response;
        }

        @PostMapping("/api/echo")
        public HttpResponse handleEcho(HttpRequest request) {
            HttpResponse response = new HttpResponse();
            response.setStatus(HttpStatus.OK);

            // Return exactly what was posted to verify binary corruption fixes
            byte[] rawBytes = request.getBody().getBytes(StandardCharsets.ISO_8859_1);
            response.setBody(rawBytes, "application/octet-stream");
            return response;
        }
    }
}
