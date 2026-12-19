# MultithreadedWebServer

[![Java CI with Gradle](https://github.com/Shreyansh-Verma007/MultithreadedWebServer/actions/workflows/build.yml/badge.svg)](https://github.com/Shreyansh-Verma007/MultithreadedWebServer/actions/workflows/build.yml)

A multithreaded HTTP/1.1 web server framework built from scratch in pure Java 21 with zero runtime dependencies. It implements raw TCP socket handling, bounded thread-pool concurrency, Trie-based routing, annotation-driven controller discovery, middleware filtering, and a byte-bounded static file cache.

## Key Features

- **Bounded Concurrency:** `ServerSocket` listener backed by a bounded `ThreadPoolExecutor` and fixed `ArrayBlockingQueue` (returns `503 Service Unavailable` on saturation), `SO_TIMEOUT` Slowloris protection, and a graceful JVM shutdown hook.
- **HTTP/1.1 Parser & Response Builder:** Buffered stream parsing with header/body size bounds, `Content-Length` framing, `HEAD` support, and CRLF-safe `HttpResponse` serialization.
- **Trie-Based Routing & IoC:** Segment Trie separated by `HttpMethod` (returns `405 Method Not Allowed` with `Allow` headers on mismatch) populated at startup via `RouteScanner` (`@RestController`, `@GetMapping`, `@PostMapping`).
- **Middleware Pipeline:** Chain-of-responsibility `FilterChain` with a per-IP fixed-window `RateLimiter` (`X-RateLimit-*` and `Retry-After` headers, bounded IP bucket tracking).
- **Static File Serving & LRU Cache:** Dual-mode disk/JAR resource loader with URL decoding, path-traversal protection (`403 Forbidden`), and a thread-safe `LRUCache` bounded by entry count and byte budget.

## Architecture

```mermaid
flowchart LR
    Client["TCP Client"] --> Server["Server (ServerSocket + bounded ThreadPoolExecutor)"]
    Server -->|"503 if queue full"| Client
    Server --> Worker["RequestProcessor"]
    Worker --> Parser["HttpParser (BufferedInputStream)"]
    Parser --> FilterChain["FilterChain (RateLimiter)"]
    FilterChain -->|"429 + Retry-After"| Worker
    FilterChain --> Router["Router (Segment Trie)"]
    Router -->|"200 / 405 + Allow"| Controller["@RestController Handler"]
    Router -->|"404 on GET/HEAD"| Static["StaticFileHandler (Disk / JAR)"]
    Static --> Cache["LRUCache (count + byte budget)"]
    Controller --> Worker
    Static --> Worker
    Worker --> Response["HttpResponse (CRLF-safe)"]
    Response --> Client
```

## Getting Started

### Prerequisites

- Java JDK 21 or higher (`java -version`)

### Build, Test, and Run

```bash
git clone https://github.com/Shreyansh-Verma007/MultithreadedWebServer.git
cd MultithreadedWebServer

# Compile, run unit & integration tests, and package the JAR
./gradlew build

# Start the server on port 8080
java -jar build/libs/MultithreadedWebServer-1.0.0.jar
```

On Windows PowerShell, use `.\gradlew.bat build`.

### Smoke Test Endpoints

Once running on `http://localhost:8080`, test via `curl` or [`requests/demo.http`](requests/demo.http):

- `GET /api/status` — JSON status from `DemoController` (`@GetMapping`)
- `GET /index.html` — Static HTML served via `StaticFileHandler` and `LRUCache`
- `HEAD /index.html` — Response headers without body
- `GET /tech.jpg` — Cached binary static asset

## Project Structure

```plaintext
MultithreadedWebServer/
├── .github/workflows/
│   ├── build.yml                        # CI build, test, Javadoc check, and JAR artifact upload
│   └── docs.yml                         # Publish Javadoc to GitHub Pages
├── requests/
│   └── demo.http                        # HTTP smoke-test requests
├── src/main/java/com/Shreyansh/webserver/
│   ├── Main.java                        # Entry point and shutdown hook
│   ├── annotations/                     # @RestController, @GetMapping, @PostMapping
│   ├── cache/                           # LRUCache, StaticFileHandler
│   ├── controllers/                     # DemoController (/api/status)
│   ├── core/                            # Server, RequestProcessor, RouteScanner
│   ├── http/                            # HttpParser, HttpRequest, HttpResponse, HttpMethod, HttpStatus
│   ├── middleware/                      # Filter, FilterChain, RateLimiter
│   └── routing/                         # Router, TrieNode, RouteHandler
├── src/main/resources/                  # Static assets (index.html, images)
├── src/test/java/com/Shreyansh/webserver/
│   ├── CoreComponentsTest.java          # Unit tests (parser, response, cache, limiter, router)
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

Generate HTML Javadoc locally into `build/docs/javadoc/index.html`:

```bash
./gradlew javadoc
```

On pushes to `main` / `master`, [`.github/workflows/docs.yml`](.github/workflows/docs.yml) builds and deploys Javadoc to GitHub Pages (requires **Settings → Pages → Source: GitHub Actions**).

## License

Licensed under the [MIT License](LICENSE).
