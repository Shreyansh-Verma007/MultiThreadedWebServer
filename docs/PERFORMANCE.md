# Performance & Concurrency

This guide summarizes complexity, concurrency behavior, built-in resource limits, known bottlenecks, and ways to benchmark `MultithreadedWebServer`.

## Time & Space Complexity

| Component | Operation | Time | Space / Allocation Notes |
|---|---|---|---|
| `Router` | `route(request)` | $O(k)$ segments | Currently calls `String.split("/")` (regex) per request and allocates a `HashMap` only when path params are present. |
| `Router` | `addRoute(...)` | $O(k)$ segments | Startup-only; negligible runtime impact. |
| `LRUCache` | `get(key)` | $O(1)$ | Pointer relink only (`moveToFront`); returns cached `CachedFile` reference with zero allocation. |
| `LRUCache` | `put(key, ...)` | $O(1)$ amortized | Evicts from tail while over `capacity` or `maxBytes`; computes CRC32 ETag once on miss (via `StaticFileHandler`). |
| `RateLimiter` | `filter(...)` | $O(1)$ steady state, $O(n)$ on GC | GC runs at most once per `gcCooldownMillis` (`<= 1000 ms`) on one thread when `ipBuckets.size() >= gcThreshold`. |
| `ServerMetrics` | `onRequestStart/End` | $O(1)$ lock-free | Uses `LongAdder` (striped cells under contention) and `AtomicLong.accumulateAndGet`. |
| `HttpParser` | `parseRequest(...)` | $O(H + B)$ | $H$ header bytes + $B$ body bytes. `readLine` reads 1 byte at a time via `BufferedInputStream.read()`. |
| `HttpResponse` | `compressGzip()` | $O(B)$ | Only runs for compressible bodies `>= 256` bytes when client sends `Accept-Encoding: gzip` and output shrinks. |
| `DemoItemController` | `listItems` | $O(N \log N)$ | Filters and sorts in-memory `ConcurrentHashMap` values (demo dataset). |

## Concurrency & Contention Profile

- **Thread-per-connection (blocking I/O):** `Server` runs a fixed `ThreadPoolExecutor` (`100` worker threads in `Main`). Each worker handles one TCP connection across up to `100` keep-alive requests before returning to the pool.
  - Good for low-to-moderate concurrent connections with fast handlers.
  - Idle keep-alive connections hold a worker thread until either the client closes or `SO_TIMEOUT` (`2000 ms`) expires.
- **Locking hot spots:**
  - `LRUCache`: single intrinsic lock (`synchronized`) across `get`, `put`, `remove`, and metric getters.
  - `RateLimiter`: lock-free `ConcurrentHashMap.get` fast path + per-IP `synchronized (bucket)` lock; `lastReset` is `volatile` for safe lock-free GC reads.
  - `ServerMetrics`: lock-free counters on every request; `synchronized` only on `sampleRps()` (called once every `5 s` by the metrics observer).
  - `DemoItemController`: lock-free `ConcurrentHashMap` reads and atomic `computeIfPresent` / `remove`.

## Built-In Bounds & Safety Limits

| Limit | Default | Location | Behavior When Exceeded |
|---|---|---|---|
| Worker threads | `100` | `Main.java` | Tasks queue up to queue capacity. |
| Work queue capacity | `Math.max(poolSize * 4, 256)` (`400`) | `Server.java` | `AbortPolicy` → `503 Service Unavailable` + `Retry-After: 1`. |
| TCP accept backlog | `10000` | `Server.java` | OS handles SYN/accept queue overflow. |
| Initial read timeout (`SO_TIMEOUT`) | `5000 ms` | `Server.java` | Closes slow/idle socket (Slowloris mitigation). |
| Keep-alive idle timeout | `2000 ms` | `RequestProcessor.java` | Closes idle keep-alive socket (note: `Keep-Alive` response header currently advertises `timeout=5, max=100`). |
| Max keep-alive requests/conn | `100` | `RequestProcessor.java` | Sends `Connection: close` and closes socket. |
| Max header/request line | `8192` bytes | `HttpParser.java` | `414 URI Too Long` or `431 Request Header Fields Too Large`. |
| Max header count | `100` | `HttpParser.java` | `431 Request Header Fields Too Large`. |
| Max request body | `10 MiB` (`10_485_760` bytes) | `HttpParser.java` | `413 Payload Too Large`. |
| Max static file size | `50 MiB` (`52_428_800` bytes) | `StaticFileHandler.java` | Logs warning and returns `null` (`404`). |
| LRU cache limits | `50` entries / `64 MiB` | `Main.java` / `LRUCache.java` | Evicts LRU entries; skips files larger than `maxBytes`. |
| Rate limit | `100` req / `1000 ms` per IP | `RateLimiter.java` | `429 Too Many Requests` + `Retry-After`. |
| Max tracked rate-limit IPs | `10_000` | `RateLimiter.java` | Triggers GC if cooldown passed; rejects new IPs with `429` if still full. |
| Graceful shutdown drain | `30 s` | `Server.java` | Forces `shutdownNow()` after timeout. |

## Known Bottlenecks & Next-Step Optimizations

1. **Blocking worker threads on idle keep-alive sockets:** Java 21 virtual threads (`Executors.newVirtualThreadPerTaskExecutor()`) combined with a `Semaphore` for concurrency limiting would allow thousands of concurrent keep-alive connections without pinning OS threads.
2. **Byte-by-byte header parsing (`HttpParser.readLine`):** calling `BufferedInputStream.read()` one byte at a time acquires the stream's monitor per byte. Reading into a local `byte[]` buffer and scanning for `\n` cuts synchronization and method-call overhead on header-heavy traffic.
3. **Regex splitting on every request (`Router.route`):** `path.split("/")` allocates an array per request. Manual `indexOf('/')` slicing avoids both regex overhead and transient array allocations.
4. **Header `TreeMap` allocations:** `TreeMap<>(String.CASE_INSENSITIVE_ORDER)` gives $O(\log h)$ lookups with node allocations; for typical requests (~10–20 headers) this is small, though a compact open-addressed or lowercase-key `HashMap` reduces allocations slightly.
5. **Coarse `LRUCache` lock & uncompressed static caching:** static files are re-compressed on every gzip request rather than caching the compressed `byte[]` alongside the raw `byte[]`. Pre-compressing small static assets avoids repeated CPU work under load.
6. **Keep-alive header mismatch:** `RequestProcessor.resolveKeepAlive` advertises `Keep-Alive: timeout=5, max=100`, while line `129` sets `client.setSoTimeout(2000)`. Aligning both values avoids clients reusing a socket right as the server closes it.

## Measured Loopback Benchmarks

Captured with [`ServerBenchmark`](../src/test/java/com/Shreyansh/webserver/benchmark/ServerBenchmark.java) running the real `Server`, `RouteScanner`, demo controllers, `StaticFileHandler`, and `LRUCache` (`RateLimiter` omitted to measure raw server throughput rather than the `100 req/s/IP` limit).

### Environment
- **JVM:** Java `21.0.13.1` (Microsoft), max heap `4002 MB`
- **OS / CPU:** Windows 11 `10.0` (`amd64`), `20` logical processors
- **Server config:** `poolSize = 100`, `queueCapacity = 400`, `LRUCache(50)` (`64 MiB` max)
- **Workload:** `400`-request warmup per scenario, `0` errors across all runs

### Endpoint Benchmarks (8 concurrent clients)

| Scenario | Clients | Requests | Errors | Throughput (req/s) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `GET /api/status` (conn/req) | 8 | 2000 | 0 | 9,839 | 0.80 | 0.78 | 1.05 | 1.35 | 3.48 |
| `GET /api/status` (keep-alive) | 8 | 4000 | 0 | 64,353 | 0.11 | 0.10 | 0.18 | 0.28 | 1.93 |
| `GET /api/items?category=networking&q=http` (keep-alive) | 8 | 4000 | 0 | 53,486 | 0.14 | 0.13 | 0.23 | 0.33 | 0.93 |
| `GET /index.html` (LRU hit, keep-alive) | 8 | 4000 | 0 | 76,703 | 0.09 | 0.08 | 0.15 | 0.30 | 1.59 |
| `GET /index.html` (gzip, keep-alive) | 8 | 4000 | 0 | 35,938 | 0.20 | 0.16 | 0.36 | 0.74 | 4.99 |
| `POST /api/inspect` (plain, keep-alive) | 8 | 4000 | 0 | 38,851 | 0.18 | 0.13 | 0.33 | 1.33 | 1.86 |
| `POST /api/inspect` (gzip, keep-alive) | 8 | 4000 | 0 | 34,482 | 0.22 | 0.18 | 0.36 | 0.51 | 6.58 |

### Concurrency Sweep (`GET /api/items`, keep-alive)

| Clients | Requests | Errors | Throughput (req/s) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 4000 | 0 | 12,342 | 0.07 | 0.06 | 0.15 | 0.24 | 1.16 |
| 8 | 4000 | 0 | 63,286 | 0.11 | 0.10 | 0.19 | 0.23 | 0.81 |
| 32 | 4000 | 0 | 97,741 | 0.19 | 0.09 | 0.25 | 2.50 | 12.56 |
| 64 | 3968 | 0 | 112,825 | 0.28 | 0.09 | 0.26 | 8.47 | 15.42 |

### Payload Compression & Cache Stats

| Metric | Measurement |
|---|---|
| `GET /index.html` | plain `357 B`, gzip `271 B` (**-24.1%**) |
| `POST /api/inspect` (`432 B` JSON) | plain `700 B`, gzip `227 B` (**-67.6%**) |
| `LRUCache` (across benchmark run) | `1` entry, `357 B`, `8801` hits / `1` miss (**99.99%** hit rate) |

### Key Takeaways from Measurements
- **Keep-alive pays off heavily:** reusing sockets raises `GET /api/status` throughput from `9,839` to `64,353 req/s` (**~6.5×**) and cuts average latency from `0.80` to `0.11 ms`.
- **On-the-fly gzip trades CPU for bandwidth:** compressing the `357 B` static `index.html` on every request halves throughput (`76,703` → `35,938 req/s`) to save `86 B`. Caching pre-compressed static bytes removes that overhead.
- **Tail latency grows under high concurrency:** `GET /api/items` scales to `112,825 req/s` at 64 clients with `p50` flat at `0.09 ms`, while `p99` rises from `0.23 ms` (8 clients) to `8.47 ms` (64 clients) due to contention and scheduling on loopback.

## How to Reproduce

Run the in-process benchmark runner (excluded from `./gradlew test` since it has no `@Test` annotations):

```powershell
.\gradlew.bat testClasses
java -cp "build\classes\java\main;build\classes\java\test;build\resources\main" com.Shreyansh.webserver.benchmark.ServerBenchmark
```

For live monitoring of the full server (`Main`, with `RateLimiter` enabled):

```powershell
.\gradlew.bat build
java -jar build\libs\MultithreadedWebServer-1.0.0.jar
```

Watch the `[METRICS]` log line emitted every 5 seconds:

```text
[METRICS] Pool[active=.../100, queue=..., completed=..., rejected503=...] | Req[total=..., active=..., rps=..., avgMs=..., maxMs=..., 2xx=..., 4xx=..., 5xx=...] | Cache[entries=..., bytes=..., hitRate=...%] | RateLimit[ips=..., allowed=..., rejected429=...] | JVM[heap=.../...MB, threads=...]
```

When load-testing from localhost (e.g., `wrk`, `hey`, `ab`, or `k6`), remember `RateLimiter` allows **100 req/s per IP** by default — single-IP benchmarks will start seeing `429 Too Many Requests` past that threshold.
