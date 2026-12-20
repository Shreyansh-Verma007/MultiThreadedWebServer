# MultithreadedWebServer

[![Java CI with Gradle](https://github.com/Shreyansh-Verma007/MultiThreadedWebServer/actions/workflows/build.yml/badge.svg)](https://github.com/Shreyansh-Verma007/MultiThreadedWebServer/actions/workflows/build.yml)

A multithreaded HTTP/1.1 web server framework built from scratch in pure Java 21 with zero runtime dependencies. It implements raw TCP socket handling, bounded thread-pool concurrency, Trie-based routing, annotation-driven controller discovery, middleware filtering, and a byte-bounded static file cache.

## Key Features

- **Bounded Concurrency & Keep-Alive:** `ServerSocket` listener backed by a fixed `ThreadPoolExecutor` and bounded `ArrayBlockingQueue` (returns `503 Service Unavailable` + `Retry-After: 1` on saturation), `SO_TIMEOUT` Slowloris protection, HTTP/1.1 keep-alive (up to 100 requests per connection), and graceful JVM shutdown (`30 s` drain).
- **HTTP/1.1 Parser & Response Builder:** Buffered stream parsing with line/header/body size bounds, `Content-Length` framing, `HEAD` support, query/path parameter parsing, CRLF-safe `HttpResponse` serialization, and conditional `gzip` compression.
- **Trie-Based Routing & IoC:** Segment Trie with static-before-`{param}` precedence, `HEAD` → `GET` fallback, and `405 Method Not Allowed` with `Allow` headers, populated at startup via `RouteScanner` (`@RestController`, `@RequestMapping`, `@GetMapping`, `@PostMapping`, `@PutMapping`, `@DeleteMapping`, `@PatchMapping`).
- **Middleware Pipeline:** Chain-of-responsibility `FilterChain` running `LoggingFilter`, `CorsFilter` (`OPTIONS` preflight handling), and a per-IP fixed-window `RateLimiter` (`X-RateLimit-*` and `Retry-After` headers, bounded IP bucket tracking).
- **Static File Serving & LRU Cache:** Dual-mode disk/JAR resource loader with URL decoding, traversal and symlink protection (`403 Forbidden`), CRC32 `ETag` / `304 Not Modified` support, and a thread-safe `LRUCache` bounded by entry count (`50`) and byte budget (`64 MiB`).
- **Observability:** Lock-free `ServerMetrics` collector with a daemon reporter logging structured `[METRICS]` snapshots every 5 seconds (thread pool, queue depth, `503` rejections, RPS, avg/max latency, `2xx`/`3xx`/`4xx`/`5xx` status counts, cache hit rate, rate limiter stats, JVM heap, and live threads).

## Architecture

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full request lifecycle diagram, subsystem breakdown, and startup/shutdown behavior.

- **Keep-alive gain:** `~9.7×` on `GET /api/status` (`11,139` → `108,124 req/s`).
- **Pre-compressed static gzip:** `GET /index.html` with gzip hits **`129,275 req/s`** (vs `101,366 req/s` plain) because the `271 B` gzipped bytes are cached once on miss.
- **Peak sweep (`GET /api/items`, keep-alive, `RateLimiter` omitted):** up to **`221k req/s`** at 32 clients (`p50 = 0.05 ms`).

See [docs/PERFORMANCE.md](docs/PERFORMANCE.md) for the full benchmark tables, resource limits, and caveats.

## Getting Started

### Prerequisites

- Java JDK 21 or higher (`java -version`)

### Build, Test, and Run

```bash
# macOS / Linux (gradlew is currently tracked without +x)
git clone https://github.com/Shreyansh-Verma007/MultiThreadedWebServer.git
cd MultiThreadedWebServer
chmod +x gradlew
./gradlew build
java -jar build/libs/MultithreadedWebServer-1.0.0.jar
```

```powershell
# Windows PowerShell
git clone https://github.com/Shreyansh-Verma007/MultiThreadedWebServer.git
cd MultiThreadedWebServer
.\gradlew.bat build
java -jar build\libs\MultithreadedWebServer-1.0.0.jar
```

### Smoke Test Endpoints

Once running on `http://localhost:8080`, test via `curl` or [`requests/demo.http`](requests/demo.http):

- `GET /api/status` — JSON health status and active thread count (`DemoController`)
- `GET /api/items` — List/filter/paginate seeded items (`?q=`, `?category=`, `?limit=`, `?offset=`)
- `GET /api/items/{id}`, `POST /api/items`, `PUT /api/items/{id}`, `PATCH /api/items/{id}`, `DELETE /api/items/{id}` — In-memory CRUD (`DemoItemController`)
- `GET /api/inspect`, `GET /api/inspect/{id}`, `POST /api/inspect` — Echo parsed request metadata, headers, params, and body (`RequestInspectController`)
- `GET /index.html`, `HEAD /index.html`, `GET /tech.jpg` — Static assets served via `StaticFileHandler` and `LRUCache` (with `ETag` / `304 Not Modified`)

### Benchmarks

Run the in-process loopback benchmark from the repo root (excluded from `./gradlew test`):

```bash
# macOS / Linux
./gradlew testClasses
java -cp "build/classes/java/main:build/classes/java/test:build/resources/main" com.Shreyansh.webserver.benchmark.ServerBenchmark
```

```powershell
# Windows PowerShell
.\gradlew.bat testClasses
java -cp "build\classes\java\main;build\classes\java\test;build\resources\main" com.Shreyansh.webserver.benchmark.ServerBenchmark
```

See [docs/PERFORMANCE.md](docs/PERFORMANCE.md#how-to-reproduce) for results and caveats.

## Project Structure

```plaintext
MultithreadedWebServer/
├── .github/workflows/
│   ├── build.yml                        # CI build, test, Javadoc check, and JAR artifact/release
│   └── docs.yml                         # Publish Javadoc to GitHub Pages
├── docs/
│   ├── ARCHITECTURE.md                  # Request lifecycle diagram and subsystem internals
│   ├── DESIGN_PATTERNS.md               # Design patterns, invariants, and trade-offs
│   └── PERFORMANCE.md                   # Complexity, limits, bottlenecks, and benchmarks
├── requests/
│   └── demo.http                        # HTTP smoke-test requests
├── src/main/java/com/Shreyansh/webserver/
│   ├── Main.java                        # Composition root and shutdown hook
│   ├── annotations/                     # @RestController, @RequestMapping, @Get/@Post/@Put/@Delete/@PatchMapping
│   ├── cache/                           # LRUCache, StaticFileHandler
│   ├── controllers/                     # DemoController, DemoItemController, RequestInspectController, JsonUtil
│   ├── core/                            # Server, RequestProcessor, RouteScanner, ServerMetrics
│   ├── http/                            # HttpParser, HttpRequest, HttpResponse, HttpMethod, HttpStatus
│   ├── middleware/                      # Filter, FilterChain, LoggingFilter, CorsFilter, RateLimiter
│   └── routing/                         # Router, TrieNode, RouteHandler
├── src/main/resources/                  # Static assets (index.html, pc.jpg, tech.jpg)
├── src/test/java/com/Shreyansh/webserver/
│   ├── benchmark/ServerBenchmark.java   # Manual loopback throughput/latency benchmark runner
│   ├── CoreComponentsTest.java          # Unit tests (parser, response, cache, limiter, router, metrics, CORS, gzip)
│   └── ServerIntegrationTest.java       # End-to-end TCP/HTTP integration tests
├── .gitattributes
├── .gitignore
├── build.gradle
├── gradle.properties
├── gradlew / gradlew.bat
├── LICENSE
└── settings.gradle
```

## Documentation

- [Architecture & Implementation](docs/ARCHITECTURE.md) — request lifecycle, subsystems, and invariants
- [Design Patterns & Code Hygiene](docs/DESIGN_PATTERNS.md) — patterns used, deliberate coupling, and trade-offs
- [Performance & Concurrency](docs/PERFORMANCE.md) — complexity, limits, known bottlenecks, and benchmark results

Generate HTML Javadoc locally into `build/docs/javadoc/index.html`:

```bash
# macOS / Linux
./gradlew javadoc
```

```powershell
# Windows PowerShell
.\gradlew.bat javadoc
```

On pushes to `main` / `master`, [`.github/workflows/docs.yml`](.github/workflows/docs.yml) builds and deploys Javadoc to GitHub Pages (requires **Settings → Pages → Source: GitHub Actions**).

## License

Licensed under the [MIT License](LICENSE).
