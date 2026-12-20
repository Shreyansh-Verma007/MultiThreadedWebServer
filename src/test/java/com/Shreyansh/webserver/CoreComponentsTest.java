package com.Shreyansh.webserver;

import com.Shreyansh.webserver.annotations.GetMapping;
import com.Shreyansh.webserver.annotations.RestController;
import com.Shreyansh.webserver.cache.LRUCache;
import com.Shreyansh.webserver.http.HttpMethod;
import com.Shreyansh.webserver.http.HttpParser;
import com.Shreyansh.webserver.http.HttpRequest;
import com.Shreyansh.webserver.http.HttpResponse;
import com.Shreyansh.webserver.http.HttpStatus;
import com.Shreyansh.webserver.middleware.RateLimiter;
import com.Shreyansh.webserver.routing.Router;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

public class CoreComponentsTest {

    @Test
    public void testCaseInsensitiveContentLengthHeader() throws Exception {
        String raw = "POST /items HTTP/1.1\r\nHost: localhost\r\ncontent-length: 5\r\n\r\nhello";
        HttpRequest req = HttpParser.parseRequest(
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)), "127.0.0.1");
        assertNotNull(req);
        assertEquals("HTTP/1.1", req.getVersion());
        assertEquals("hello", req.getBody());
        assertEquals("5", req.getHeaders().get("Content-Length"));
    }

    @Test
    public void testRejectsDuplicateContentLength() {
        String raw = "POST /items HTTP/1.1\r\nContent-Length: 5\r\ncontent-length: 5\r\n\r\nhello";
        HttpParser.HttpParseException ex = assertThrows(HttpParser.HttpParseException.class, () ->
                HttpParser.parseRequest(new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)), "127.0.0.1"));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    public void testRejectsBareCarriageReturn() {
        String raw = "GET /test HTTP/1.1\rX-Bad: 1\r\n\r\n";
        HttpParser.HttpParseException ex = assertThrows(HttpParser.HttpParseException.class, () ->
                HttpParser.parseRequest(new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)), "127.0.0.1"));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    public void testRejectsTruncatedBody() {
        String raw = "POST /items HTTP/1.1\r\nContent-Length: 10\r\n\r\nshort";
        HttpParser.HttpParseException ex = assertThrows(HttpParser.HttpParseException.class, () ->
                HttpParser.parseRequest(new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)), "127.0.0.1"));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatus());
    }

    @Test
    public void testResponseRejectsHeaderCrlfInjection() {
        HttpResponse response = new HttpResponse();
        assertThrows(IllegalArgumentException.class, () ->
                response.addHeaders("X-Test", "ok\r\nSet-Cookie: evil=1"));
        assertThrows(IllegalArgumentException.class, () ->
                response.addHeaders("X-Bad\nName", "value"));

        response.setBody((String) null);
        assertEquals("0", response.getHeaders().get("Content-Length"));
        response.setBody((byte[]) null, "application/octet-stream");
        assertEquals("0", response.getHeaders().get("Content-Length"));
    }

    @Test
    public void testLruCacheEnforcesByteBudgetAndPositiveBounds() {
        assertThrows(IllegalArgumentException.class, () -> new LRUCache(0));
        assertThrows(IllegalArgumentException.class, () -> new LRUCache(10, 0));

        LRUCache cache = new LRUCache(10, 6);
        cache.put("/a", new byte[4], "text/plain");
        cache.put("/b", new byte[4], "text/plain"); // Evicts /a because 4 + 4 > 6
        assertNull(cache.get("/a"));
        assertNotNull(cache.get("/b"));
        assertEquals(4L, cache.getCurrentBytes());

        // Oversized entry is skipped without evicting existing entries
        cache.put("/huge", new byte[10], "text/plain");
        assertNotNull(cache.get("/b"));
        assertNull(cache.get("/huge"));
    }

    @Test
    public void testRateLimiterCapsTrackedIps() {
        RateLimiter limiter = new RateLimiter(10, 1000, 2, 60_000);
        HttpRequest req1 = new HttpRequest(HttpMethod.GET, "/", "HTTP/1.1", Collections.emptyMap(), "", "1.1.1.1");
        HttpRequest req2 = new HttpRequest(HttpMethod.GET, "/", "HTTP/1.1", Collections.emptyMap(), "", "2.2.2.2");
        HttpRequest req3 = new HttpRequest(HttpMethod.GET, "/", "HTTP/1.1", Collections.emptyMap(), "", "3.3.3.3");

        assertTrue(limiter.filter(req1, new HttpResponse()));
        assertTrue(limiter.filter(req2, new HttpResponse()));
        HttpResponse thirdResp = new HttpResponse();
        assertFalse(limiter.filter(req3, thirdResp));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, thirdResp.getStatus());
        assertEquals(2, limiter.getTrackedIpCount());
        assertEquals(2L, limiter.getAllowedCount());
        assertEquals(1L, limiter.getRejectedCount());
    }

    @Test
    public void testRouterRejectsDuplicateAndInvalidControllerMethods() {
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/ping", req -> new HttpResponse());
        assertThrows(IllegalArgumentException.class, () ->
                router.addRoute(HttpMethod.GET, "/ping", req -> new HttpResponse()));
        assertThrows(IllegalArgumentException.class, () ->
                router.registerController(new InvalidController()));
    }

    @RestController
    public static class InvalidController {
        @GetMapping("/broken")
        public String wrongSignature() {
            return "nope";
        }
    }

    @Test
    public void testQueryParamsAndPathVariables() {
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/users/{id}/orders/{orderId}", req -> {
            HttpResponse resp = new HttpResponse();
            String id = req.getPathParam("id");
            String orderId = req.getPathParam("orderId");
            String filter = req.getQueryParam("filter", "all");
            resp.setBody(id + ":" + orderId + ":" + filter);
            return resp;
        });

        HttpRequest req = new HttpRequest(
                HttpMethod.GET,
                "/users/42/orders/abc%20123?filter=recent&unused=1",
                "HTTP/1.1",
                Collections.emptyMap(),
                "",
                "127.0.0.1"
        );
        HttpResponse resp = router.route(req);
        assertEquals(HttpStatus.OK, resp.getStatus());
        assertEquals("42", req.getPathParam("id"));
        assertEquals("abc 123", req.getPathParam("orderId"));
        assertEquals("recent", req.getQueryParam("filter"));
        assertEquals("default", req.getQueryParam("missing", "default"));
    }

    @Test
    public void testServerMetricsRecording() {
        com.Shreyansh.webserver.core.ServerMetrics metrics = new com.Shreyansh.webserver.core.ServerMetrics();
        metrics.onRequestStart();
        assertEquals(1, metrics.getActiveRequests());
        metrics.onRequestEnd(200, 2_000_000L);
        metrics.onRequestStart();
        metrics.onRequestEnd(404, 4_000_000L);
        metrics.incrementRejected();

        assertEquals(0, metrics.getActiveRequests());
        assertEquals(2L, metrics.getTotalRequests());
        assertEquals(1L, metrics.getStatus2xx());
        assertEquals(1L, metrics.getStatus4xx());
        assertEquals(0L, metrics.getStatus5xx());
        assertEquals(1L, metrics.getRejectedRequests());
        assertTrue(metrics.getAverageLatencyMs() >= 2.5);
        assertTrue(metrics.getMaxLatencyMs() >= 4.0);
    }

    @Test
    public void testRestAnnotationsAndClassLevelRequestMapping() {
        Router router = new Router();
        router.registerController(new CrudController());

        HttpResponse putResp = router.route(new HttpRequest(
                HttpMethod.PUT, "/api/items/7", "HTTP/1.1", Collections.emptyMap(), "", "127.0.0.1"));
        assertEquals(HttpStatus.OK, putResp.getStatus());

        HttpResponse patchResp = router.route(new HttpRequest(
                HttpMethod.PATCH, "/api/items/7", "HTTP/1.1", Collections.emptyMap(), "", "127.0.0.1"));
        assertEquals(HttpStatus.OK, patchResp.getStatus());

        HttpResponse deleteResp = router.route(new HttpRequest(
                HttpMethod.DELETE, "/api/items/7", "HTTP/1.1", Collections.emptyMap(), "", "127.0.0.1"));
        assertEquals(HttpStatus.OK, deleteResp.getStatus());
    }

    @com.Shreyansh.webserver.annotations.RequestMapping("/api/items")
    @RestController
    public static class CrudController {
        @com.Shreyansh.webserver.annotations.PutMapping("/{id}")
        public HttpResponse update(HttpRequest req) {
            HttpResponse r = new HttpResponse();
            r.setBody("put:" + req.getPathParam("id"));
            return r;
        }

        @com.Shreyansh.webserver.annotations.PatchMapping("/{id}")
        public HttpResponse patch(HttpRequest req) {
            HttpResponse r = new HttpResponse();
            r.setBody("patch:" + req.getPathParam("id"));
            return r;
        }

        @com.Shreyansh.webserver.annotations.DeleteMapping("/{id}")
        public HttpResponse delete(HttpRequest req) {
            HttpResponse r = new HttpResponse();
            r.setBody("delete:" + req.getPathParam("id"));
            return r;
        }
    }

    @Test
    public void testCorsFilterAndGzipCompression() {
        com.Shreyansh.webserver.middleware.CorsFilter cors = new com.Shreyansh.webserver.middleware.CorsFilter();
        HttpRequest optionsReq = new HttpRequest(
                HttpMethod.OPTIONS, "/api/test", "HTTP/1.1", Collections.emptyMap(), "", "127.0.0.1");
        HttpResponse optionsResp = new HttpResponse();
        assertFalse(cors.filter(optionsReq, optionsResp));
        assertEquals(HttpStatus.OK, optionsResp.getStatus());
        assertEquals("*", optionsResp.getHeaders().get("Access-Control-Allow-Origin"));

        HttpResponse gzipResp = new HttpResponse();
        gzipResp.addHeaders("Content-Type", "application/json");
        gzipResp.setBody("{\"data\": \"" + "a".repeat(512) + "\"}");
        gzipResp.compressGzip();
        assertEquals("gzip", gzipResp.getHeaders().get("Content-Encoding"));
    }

    @Test
    public void testMalformedPercentEncodingAndHeaderValidation() {
        String badQuery = "GET /api/items?q=%ZZ HTTP/1.1\r\nHost: localhost\r\n\r\n";
        HttpParser.HttpParseException qEx = assertThrows(HttpParser.HttpParseException.class, () ->
                HttpParser.parseRequest(new ByteArrayInputStream(badQuery.getBytes(StandardCharsets.ISO_8859_1)), "127.0.0.1"));
        assertEquals(HttpStatus.BAD_REQUEST, qEx.getStatus());

        String badHeaderName = "GET /test HTTP/1.1\r\nHost : localhost\r\n\r\n";
        HttpParser.HttpParseException hEx = assertThrows(HttpParser.HttpParseException.class, () ->
                HttpParser.parseRequest(new ByteArrayInputStream(badHeaderName.getBytes(StandardCharsets.ISO_8859_1)), "127.0.0.1"));
        assertEquals(HttpStatus.BAD_REQUEST, hEx.getStatus());

        String plusLength = "POST /test HTTP/1.1\r\nContent-Length: +5\r\n\r\nhello";
        HttpParser.HttpParseException clEx = assertThrows(HttpParser.HttpParseException.class, () ->
                HttpParser.parseRequest(new ByteArrayInputStream(plusLength.getBytes(StandardCharsets.ISO_8859_1)), "127.0.0.1"));
        assertEquals(HttpStatus.BAD_REQUEST, clEx.getStatus());

        String badVersion = "GET /test HTTP/9.9\r\nHost: localhost\r\n\r\n";
        HttpParser.HttpParseException vEx = assertThrows(HttpParser.HttpParseException.class, () ->
                HttpParser.parseRequest(new ByteArrayInputStream(badVersion.getBytes(StandardCharsets.ISO_8859_1)), "127.0.0.1"));
        assertEquals(HttpStatus.BAD_REQUEST, vEx.getStatus());
    }

    @Test
    public void testRouterHandlesMalformedPathEncodingAndPreservesPlus() {
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/tags/{tag}", req -> {
            HttpResponse r = new HttpResponse();
            r.setBody(req.getPathParam("tag"));
            return r;
        });

        HttpRequest bad = new HttpRequest(HttpMethod.GET, "/tags/%ZZ", "HTTP/1.1", Collections.emptyMap(), "", "127.0.0.1");
        assertEquals(HttpStatus.BAD_REQUEST, router.route(bad).getStatus());

        HttpRequest plus = new HttpRequest(HttpMethod.GET, "/tags/c++", "HTTP/1.1", Collections.emptyMap(), "", "127.0.0.1");
        assertEquals(HttpStatus.OK, router.route(plus).getStatus());
        assertEquals("c++", plus.getPathParam("tag"));
    }

    @Test
    public void testDuplicateHeaderFoldingAndServerMetrics3xx() throws Exception {
        String raw = "GET /test HTTP/1.1\r\nHost: localhost\r\nAccept-Encoding: br\r\nAccept-Encoding: gzip\r\nCookie: a=1\r\nCookie: b=2\r\n\r\n";
        HttpRequest req = HttpParser.parseRequest(
                new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)), "127.0.0.1");
        assertNotNull(req);
        assertEquals("br, gzip", req.getHeaders().get("Accept-Encoding"));
        assertEquals("a=1; b=2", req.getHeaders().get("Cookie"));

        com.Shreyansh.webserver.core.ServerMetrics metrics = new com.Shreyansh.webserver.core.ServerMetrics();
        metrics.onRequestStart();
        metrics.onRequestEnd(304, 1_000_000L);
        assertEquals(1L, metrics.getTotalRequests());
        assertEquals(1L, metrics.getStatus3xx());
    }

    @Test
    public void testOversizedReplacementPreservesExistingCacheEntry() {
        LRUCache cache = new LRUCache(4, 10);
        cache.put("/a", new byte[6], "text/plain");
        cache.put("/a", new byte[20], "text/plain");
        assertNotNull(cache.get("/a"));
        assertEquals(6L, cache.getCurrentBytes());
    }
}
