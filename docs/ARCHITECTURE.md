# Architecture & Implementation

`MultithreadedWebServer` is a zero-runtime-dependency HTTP/1.1 web server written in pure Java 21. It builds everything from raw TCP sockets up to annotation-driven REST controllers, middleware filters, static file caching, and runtime observability.

## High-Level Request Lifecycle

```mermaid
flowchart TD
    Main["Main (Composition Root)"] -->|"scanAndStart()"| Scanner["RouteScanner"]
    Scanner -->|"reflects @RestController"| Router["Router (Segment Trie)"]
    Main --> Server["Server (ServerSocket + ThreadPoolExecutor)"]
    Client["TCP Client"] --> Server
    Server -->|"queue full → 503"| Client
    Server --> Processor["RequestProcessor (Runnable)"]
    Processor --> Parser["HttpParser"]
    Parser -->|"parse error → 4xx/5xx + close"| Client
    Parser --> Chain["FilterChain"]
    Chain -->|"LoggingFilter → CorsFilter → RateLimiter"| Decision{"Continue?"}
    Decision -->|"false (e.g., 429 / OPTIONS)"| Send["HttpResponse (optional gzip) → Socket"]
    Decision -->|"true"| Router
    Router -->|"match"| Controller["@RestController Handler"]
    Router -->|"method mismatch"| M405["405 + Allow header"]
    Router -->|"404 on GET/HEAD"| Static["StaticFileHandler → LRUCache"]
    Static -->|"ETag match"| M304["304 Not Modified"]
    Static -->|"found"| Send
    Controller --> Send
    M405 --> Send
    M304 --> Send
    Send -->|"keep-alive (max 100 reqs)"| Parser
    Send -->|"close"| Close["Close Socket"]
```

## Subsystems

### 1. Startup & Composition Root (`Main`, `Server`)
- `Main` wires the `Router`, `FilterChain` (`LoggingFilter`, `CorsFilter`, `RateLimiter`), `LRUCache(50)` (default `64 MiB` byte cap), and `StaticFileHandler`, constructs `Server(8080, 100, ...)`, registers a JVM shutdown hook calling `server::stop`, and starts scanning `"com.Shreyansh.webserver"`.
- `Server` binds `ServerSocket(port, 10000)` and dispatches accepted sockets to a fixed `ThreadPoolExecutor`:
  - Core/max threads = `poolSize` (`100` in `Main`).
  - Bounded `ArrayBlockingQueue` with capacity `Math.max(poolSize * 4, 256)` (`400` in `Main`).
  - `AbortPolicy` catches saturation and hands the socket to a bounded daemon `rejectionExecutor` (`1–2` threads, queue `64`, `1 s` write timeout) that responds with `503 Service Unavailable`, `Retry-After: 1`, and closes the socket without blocking the accept loop (if the rejection queue is also full, the socket is closed immediately).
- Graceful shutdown stops accepting connections, marks the server as draining (so active keep-alive loops close after their current response), shuts down the metrics observer and rejection executor, logs any in-flight requests, and waits up to `30 s` for active tasks to drain before calling `shutdownNow()`.

### 2. Connection & Keep-Alive Loop (`RequestProcessor`)
- Each accepted socket is wrapped in a `BufferedInputStream` and processed in a loop up to `MAX_KEEP_ALIVE_REQUESTS = 100`.
- Initial read timeout (`SO_TIMEOUT`) is `5000 ms` (`Server.java`) to protect against Slowloris attacks; keep-alive idle timeout matches at `5000 ms` (`KEEP_ALIVE_TIMEOUT_SECONDS = 5` in `RequestProcessor.java`), aligned with `Keep-Alive: timeout=5, max=100`.
- Keep-alive is enabled when the server is not draining, the request count is below `100`, the client did not send `Connection: close`, and either `Connection: keep-alive` is present or the protocol is `HTTP/1.1`.
- Filter headers (e.g., `X-RateLimit-*`, `Access-Control-Allow-*`) are merged onto the routed response without overwriting headers explicitly set by the controller.
- For `HEAD` requests and `304 Not Modified` responses, the response headers are sent without a body and dynamic gzip compression is skipped.
- `If-None-Match` supports `*`, comma-separated lists, and weak (`W/`) validators; `Accept-Encoding` parses quality values (respecting `gzip;q=0`).

### 3. HTTP/1.1 Parsing & Serialization (`HttpParser`, `HttpRequest`, `HttpResponse`)
- `HttpParser.parseRequest` validates:
  - Request line has exactly 3 space-separated tokens (`METHOD PATH VERSION`), version must be `HTTP/1.0` or `HTTP/1.1`, and unknown methods throw `501 Not Implemented`.
  - Line length limit: `8192` bytes (`414 URI Too Long` on request line, `431` on headers).
  - Total request read deadline: `15 s` (`408 Request Timeout` against slow-drip clients).
  - Header count limit: `100` headers; rejects empty header names, whitespace before `:`, bare `\r` without `\n`, malformed header lines, and duplicate `Content-Length`. Repeated non-`Content-Length` headers are folded (`, `, or `; ` for `Cookie`).
  - `Transfer-Encoding`: rejected with `400` if combined with `Content-Length`, or `501` if sent alone (chunked encoding is not implemented).
  - Body framing: ASCII-digit `Content-Length` up to `10_485_760` bytes (`10 MiB`); truncated streams throw `400`.
  - Malformed query string percent-encoding throws `HttpParseException` (`400 Bad Request`).
- Request body bytes are decoded using `ISO-8859-1` so arbitrary binary payloads round-trip losslessly (controllers expecting UTF-8 text convert the raw bytes back via `StandardCharsets.UTF_8`, as `JsonUtil.readUtf8Body` does).
- `HttpRequest` stores case-insensitive headers (when supplied by `HttpParser`). Query parameters are parsed eagerly once in the constructor via `URLDecoder.decode(..., UTF_8)` and wrapped in `Collections.unmodifiableMap`. Path parameters are attached by `Router` after matching.
- `HttpResponse` stores headers in a case-insensitive `TreeMap`, rejects `CR`/`LF`/`NUL` in header keys and values (preventing CRLF response splitting), emits a per-second cached `Date` header, and exposes `tryGzip` / `compressGzip` when:
  - `Accept-Encoding` contains `gzip`,
  - `body.length >= 256`,
  - no `Content-Encoding` header is already present,
  - the MIME type is compressible (`text/*`, `application/json`, `application/javascript`, `application/xml`, `image/svg+xml`), and
  - the compressed output is strictly smaller than the original.

### 4. Routing & Controller Discovery (`RouteScanner`, `Router`, `TrieNode`)
- `RouteScanner` scans both exploded class directories and JAR archives under the configured base package, loading classes with `Class.forName(name, false, loader)` so unrelated static initializers are not executed.
- Classes annotated with `@RestController` are instantiated via their no-arg constructor and passed to `Router.registerController`.
- `Router` supports class-level `@RequestMapping` combined with `@GetMapping`, `@PostMapping`, `@PutMapping`, `@DeleteMapping`, and `@PatchMapping`. Every mapped method must match `HttpResponse method(HttpRequest)`.
- Routes are stored in a segment `TrieNode` tree:
  - Static segment matches take precedence over `{param}` child nodes.
  - Conflicting param names at the same trie level or duplicate `(HttpMethod, path)` registrations fail fast at startup with `IllegalArgumentException` (`RouteScanner` rethrows `IllegalArgumentException` while skipping only reflective/linkage errors).
  - Query strings are stripped prior to traversal. Path parameters preserve literal `+` per RFC 3986 and return `400 Bad Request` on malformed percent-encoding.
  - `HEAD` automatically falls back to `GET` when no explicit `HEAD` handler exists (RFC 9110 §9.3.2).
  - Path match with method mismatch returns `405 Method Not Allowed` with a sorted `Allow` header.
  - Exceptions thrown inside controller methods are logged and mapped to `500 Internal Server Error` JSON.

### 5. Middleware Pipeline (`Filter`, `FilterChain`, built-in filters)
Filters execute sequentially before routing. Returning `false` short-circuits the pipeline and immediately writes `filterResponse`:
- **`LoggingFilter`**: logs `METHOD PATH from IP` with ASCII control characters sanitized.
- **`CorsFilter`**: attaches `Access-Control-Allow-*` headers and short-circuits `OPTIONS` preflight requests with `200 OK` and `Content-Length: 0`.
- **`RateLimiter`**: per-IP fixed-window limiter using monotonic `System.nanoTime()` with defaults `100` requests / `1000 ms`, `10_000` max tracked IPs, and `60_000 ms` staleness eviction. Uses a single-flight `AtomicBoolean` cooldown (`<= 1000 ms`) for GC, rejects new IPs with `429` if all tracked buckets are active (bounding memory under spoofed-IP floods), and sets `X-RateLimit-Limit`, `X-RateLimit-Remaining`, and `Retry-After` headers.

> **Concurrency invariant:** `FilterChain` uses an unsynchronized `ArrayList`. All filters must be registered at startup before `Server.start()`.

### 6. Static Files & LRU Cache (`StaticFileHandler`, `LRUCache`)
- Only consulted when `Router` returns `404` on `GET` or `HEAD`. `"/"` maps to `"/index.html"`.
- Resolves from `src/main/resources` on disk first, then falls back to `ClassLoader.getResourceAsStream` for packaged JAR execution.
- Security checks:
  - Strips query string, decodes percent-encoding (preserving literal `+`).
  - Rejects `NUL`, `\`, and `..` path segments.
  - Verifies normalized path stays inside root and checks `toRealPath()` to block symlink escapes (`403 Forbidden`).
  - Caps static file reads at `50 MiB` (`52_428_800` bytes) with bounded streaming on classpath resources and single-flight per-path loading to prevent cold-cache stampedes.
  - Emits `charset=UTF-8` for text/JSON/JS/XML MIME types and `Cache-Control: public, max-age=3600`.
- `LRUCache` enforces both an entry-count limit (`capacity`) and a byte budget (`maxBytes`, default `64 MiB`, counting raw + pre-compressed `gzipData` bytes), checks the budget before replacing an existing key so oversized updates cannot evict valid entries, and caches CRC32-based ETags (`"<hex>-<length>"`) plus pre-compressed gzip bytes for compressible static assets.

### 7. Demo Controllers (`DemoController`, `DemoItemController`, `RequestInspectController`)
- `GET /api/status` — server health and JVM thread count.
- `/api/items` (`DemoItemController`) — thread-safe in-memory CRUD (`ConcurrentHashMap` + `AtomicInteger`) supporting `GET` (with `?q=`, `?category=`, `?limit=`, `?offset=`), `GET /{id}`, `POST` (`201 Created` + `Location`), `PUT /{id}`, `PATCH /{id}`, and `DELETE /{id}`.
- `/api/inspect` (`RequestInspectController`) — stateless JSON echo of parsed method, path, version, remote IP, query params, path params, headers, and UTF-8 body (`GET`, `GET /{id}`, `POST`).

### 8. Observability (`ServerMetrics`, `Server.logServerMetrics`)
- A daemon `ScheduledExecutorService` logs a single structured `[METRICS]` line every `5 s` covering thread-pool utilization, queue depth, `503` rejections, request totals/RPS/avg & max latency, `2xx`/`3xx`/`4xx`/`5xx` counts, LRU cache hit rate & memory usage, `RateLimiter` stats, JVM heap, and live thread count.

## Related Docs

- [README](../README.md) — quick start, endpoints, and project structure
- [Design Patterns & Code Hygiene](DESIGN_PATTERNS.md) — patterns used, invariants, and trade-offs
- [Performance & Concurrency](PERFORMANCE.md) — complexity, limits, bottlenecks, and benchmarks
