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
| `HttpResponse` | `compressGzip()` | $O(B)$ | Only runs for dynamic compressible bodies `>= 256` bytes when client accepts gzip and output shrinks. Static assets are pre-compressed once on cache miss (`LRUCache.CachedFile.gzipData`). |
| `DemoItemController` | `listItems` | $O(N \log N)$ | Filters and sorts in-memory `ConcurrentHashMap` values (demo dataset). |

## Concurrency & Contention Profile

- **Thread-per-connection (blocking I/O):** `Server` runs a fixed `ThreadPoolExecutor` (`100` worker threads in `Main`). Each worker handles one TCP connection across up to `100` keep-alive requests before returning to the pool.
  - Good for low-to-moderate concurrent connections with fast handlers.
  - Idle keep-alive connections hold a worker thread until either the client closes or `SO_TIMEOUT` (`5000 ms`) expires.
- **Locking hot spots:**
  - `LRUCache`: single intrinsic lock (`synchronized`) across `get`, `put`, `remove`, and metric getters.
  - `RateLimiter`: lock-free `ConcurrentHashMap.get` fast path + per-IP `synchronized (bucket)` lock; `lastReset` is `volatile` for safe lock-free GC reads.
  - `ServerMetrics`: lock-free counters on every request; `synchronized` only on `sampleRps()` (called once every `5 s` by the metrics observer).
  - `DemoItemController`: lock-free `ConcurrentHashMap` reads and atomic `computeIfPresent` / `remove`.

## Built-In Bounds & Safety Limits

| Limit | Default | Location | Behavior When Exceeded |
|---|---|---|---|
| Worker threads | `100` | `Main.java` | Tasks queue up to queue capacity. |
| Work queue capacity | `Math.max(poolSize * 4, 256)` (`400`) | `Server.java` | `AbortPolicy` → bounded `rejectionExecutor` sends `503` + `Retry-After: 1` (or drops if full). |
| TCP accept backlog | `10000` | `Server.java` | OS handles SYN/accept queue overflow. |
| Initial read timeout (`SO_TIMEOUT`) | `5000 ms` | `Server.java` | Closes slow/idle socket (Slowloris mitigation). |
| Keep-alive idle timeout | `5000 ms` | `RequestProcessor.java` | Matches `Keep-Alive: timeout=5, max=100` header. |
| Total request read deadline | `15 s` | `HttpParser.java` | `408 Request Timeout` against slow-drip clients. |
| Max keep-alive requests/conn | `100` | `RequestProcessor.java` | Sends `Connection: close` and closes socket. |
| Max header/request line | `8192` bytes | `HttpParser.java` | `414 URI Too Long` or `431 Request Header Fields Too Large`. |
| Max header count | `100` | `HttpParser.java` | `431 Request Header Fields Too Large`. |
| Max request body | `10 MiB` (`10_485_760` bytes) | `HttpParser.java` | `413 Payload Too Large`. |
| Max static file size | `50 MiB` (`52_428_800` bytes) | `StaticFileHandler.java` | Logs warning and returns `null` (`404`). |
| LRU cache limits | `50` entries / `64 MiB` | `Main.java` / `LRUCache.java` | Evicts LRU entries; counts raw + gzip bytes; skips oversized updates without dropping valid entries. |
| Rate limit | `100` req / `1000 ms` per IP | `RateLimiter.java` | `429 Too Many Requests` + `Retry-After`. |
| Max tracked rate-limit IPs | `10_000` | `RateLimiter.java` | Triggers GC if cooldown passed; rejects new IPs with `429` if still full. |
| Graceful shutdown drain | `30 s` | `Server.java` | Forces `shutdownNow()` after timeout. |

## Known Bottlenecks & Next-Step Optimizations

1. **Blocking worker threads on idle keep-alive sockets:** Java 21 virtual threads (`Executors.newVirtualThreadPerTaskExecutor()`) combined with a `Semaphore` for concurrency limiting would allow thousands of concurrent keep-alive connections without pinning OS threads.
2. **Byte-by-byte header parsing (`HttpParser.readLine`):** calling `BufferedInputStream.read()` one byte at a time acquires the stream's monitor per byte. Reading into a local `byte[]` buffer and scanning for `\n` cuts synchronization and method-call overhead on header-heavy traffic.
3. **Regex splitting on every request (`Router.route`):** `path.split("/")` allocates an array per request. Manual `indexOf('/')` slicing avoids both regex overhead and transient array allocations.
4. **Header `TreeMap` allocations:** `TreeMap<>(String.CASE_INSENSITIVE_ORDER)` gives $O(\log h)$ lookups with node allocations; for typical requests (~10–20 headers) this is small, though a compact open-addressed or lowercase-key `HashMap` reduces allocations slightly.
5. **Coarse `LRUCache` lock:** static assets are now pre-compressed once on cache miss (`gzipData`), eliminating per-request compression CPU cost. A single `synchronized` lock still guards cache operations (fine for static assets; potential contention under heavy multi-asset churn).
6. **Per-request `byte[]` body vs `ISO-8859-1` `String`:** keeping request bodies as `byte[]` instead of round-tripping through `String` would cut peak memory amplification on large `POST` payloads.

## Measured Loopback Benchmarks

Captured with [`ServerBenchmark`](../src/test/java/com/Shreyansh/webserver/benchmark/ServerBenchmark.java) running the real `Server`, `RouteScanner`, demo controllers, `StaticFileHandler`, and `LRUCache` (`LoggingFilter`, `CorsFilter`, and `RateLimiter` omitted to measure raw server throughput rather than console logging or the `100 req/s/IP` limit).

### Environment
- **JVM:** Java `21.0.13.1` (Microsoft), max heap `4002 MB`
- **OS / CPU:** Windows 11 `10.0` (`amd64`), `20` logical processors
- **Server config:** `poolSize = 100`, `queueCapacity = 400`, `LRUCache(50)` (`64 MiB` max, pre-compressed static gzip)
- **Workload:** `2000`-request warmup per scenario, `0` errors across all runs

### Endpoint Benchmarks (8 concurrent clients)

| Scenario | Clients | Requests | Errors | Throughput (req/s) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `GET /api/status` (conn/req) | 8 | 2000 | 0 | 11,139 | 0.70 | 0.69 | 0.98 | 1.16 | 2.40 |
| `GET /api/status` (keep-alive) | 8 | 4000 | 0 | 108,124 | 0.07 | 0.06 | 0.11 | 0.19 | 0.83 |
| `GET /api/items?category=networking&q=http` (keep-alive) | 8 | 4000 | 0 | 98,308 | 0.07 | 0.06 | 0.11 | 0.18 | 2.56 |
| `GET /index.html` (LRU hit, keep-alive) | 8 | 4000 | 0 | 101,366 | 0.05 | 0.05 | 0.09 | 0.14 | 1.20 |
| `GET /index.html` (gzip, keep-alive) | 8 | 4000 | 0 | 129,275 | 0.05 | 0.05 | 0.09 | 0.13 | 0.63 |
| `POST /api/inspect` (plain, keep-alive) | 8 | 4000 | 0 | 109,412 | 0.06 | 0.06 | 0.10 | 0.15 | 2.02 |
| `POST /api/inspect` (gzip, keep-alive) | 8 | 4000 | 0 | 68,564 | 0.11 | 0.09 | 0.18 | 0.27 | 3.06 |

### Concurrency Sweep (`GET /api/items`, keep-alive)

| Clients | Requests | Errors | Throughput (req/s) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 4000 | 0 | 19,442 | 0.05 | 0.03 | 0.08 | 0.15 | 1.97 |
| 8 | 4000 | 0 | 122,974 | 0.06 | 0.05 | 0.10 | 0.16 | 2.73 |
| 32 | 4000 | 0 | 221,192 | 0.11 | 0.05 | 0.25 | 1.17 | 6.48 |
| 64 | 4000 | 0 | 219,135 | 0.17 | 0.05 | 0.30 | 4.30 | 10.43 |

### Payload Compression, Cache & Memory Stats

| Metric | Measurement |
|---|---|
| `GET /index.html` | plain `357 B`, gzip `271 B` (**-24.1%**) |
| `POST /api/inspect` (`432 B` JSON) | plain `700 B`, gzip `227 B` (**-67.6%**) |
| `LRUCache` (across benchmark run) | `1` entry, `628 B` (`357 B` raw + `271 B` gzip), `12,001` hits / `2` misses (**99.98%** hit rate; cold miss double-checked under single-flight lock) |
| JVM heap (end of benchmark run, uncollected) | `129 MB` used / `252 MB` committed |

### Key Takeaways from Measurements
- **Keep-alive pays off heavily:** reusing sockets raises `GET /api/status` throughput from `11,139` to `108,124 req/s` (**~9.7×**) and cuts average latency from `0.70` to `0.07 ms`.
- **Pre-compressing static assets flips the gzip trade-off:** caching gzipped bytes on miss raised `GET /index.html` (gzip) from `67,892` to `129,275 req/s` (**+90%**, even faster than uncompressed `101,366 req/s` because less data is written per response).
- **Dynamic gzip still trades CPU for bandwidth:** `POST /api/inspect` compresses on the fly (`109,412` → `68,564 req/s`) to cut payload size by `67.6%`.
- **Tail latency grows under high concurrency:** `GET /api/items` scales to `221,192 req/s` at 32 clients with `p50` flat at `0.05 ms`, while `p99` rises from `0.16 ms` (8 clients) to `4.30 ms` (64 clients) due to contention and scheduling on loopback.
- **Static asset footprint:** `src/main/resources` includes `pc.jpg` (~`925 KiB`) and `tech.jpg` (~`10.1 MiB`), so serving both populates ~`11 MiB` inside the `64 MiB` `LRUCache` budget.

## Sustained Dynamic Stress Test (`ServerStressTest`)

Captured with [`ServerStressTest`](../src/test/java/com/Shreyansh/webserver/benchmark/ServerStressTest.java), a duration-based stress runner that **dynamically scales** its configuration to the host machine's CPU cores and max heap (`availableProcessors`, `maxMemory`):

- **`serverPoolSize`:** `clamp(cores * 5, 16, 200)` (`100` on 20 cores, matching `Main.java`; `queueCapacity = max(poolSize * 4, 256)`)
- **`endpointClients`:** `clamp(cores * 2, 4, serverPoolSize)` (`40` on 20 cores)
- **`largeAssetClients`:** scaled by both cores and max heap (`16` on 20 cores / 4 GB heap; skipped if max heap `< 128 MB`)
- **`concurrencySweep`:** sorted unique set covering `1`, `cores/2`, `cores`, `cores*2`, `cores*3`, `poolSize`, `1.25 * poolSize` (queued), and `2 * poolSize` (oversubscribed)
- **`conn/req` churn:** `clamp(cores, 2, 16)` clients × `clamp(cores * 200, 1000, 8000)` requests (capped to avoid exhausting OS ephemeral ports in `TIME_WAIT`)
- **Overrides:** `-Dstress.warmupMs=<ms>` (`1500`), `-Dstress.measureMs=<ms>` (`4000`), `-Dstress.poolSize=<n>`

> On Windows, proactive keep-alive socket recycling (every 95 requests, below `MAX_KEEP_ALIVE_REQUESTS = 100`) uses `SO_LINGER(true, 0)` to send TCP `RST` and prevent ephemeral port exhaustion in `TIME_WAIT` across multi-million-request runs. `ProcCPU` is measured via `OperatingSystemMXBean.getProcessCpuTime()` delta divided by `(wallNanos * cores)`.

### Dynamic Config & Environment
- **JVM:** Java `21.0.13.1` (Microsoft), max heap `4002 MB`
- **OS / CPU:** Windows 11 `10.0` (`amd64`), `20` logical processors
- **Derived config:** `poolSize = 100`, `queueCapacity = 400`, `endpointClients = 40`, `largeAssetClients = 16`, `conn/req = 16 × 4000`, `sweep = [1, 10, 20, 40, 60, 100, 125, 200]`, `warmup = 1500 ms`, `measure = 4000 ms`

### Sustained Endpoint Stress (40 clients unless noted)

| Scenario | Clients | Total Reqs | Errors | Throughput (req/s) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | ProcCPU | HeapUsed MB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `GET /api/status` (keep-alive) | 40 | 934,815 | 0 | 233,152 | 0.164 | 0.060 | 0.310 | 2.980 | 65.56 | 85.7% | 215 |
| `GET /api/items` (filtered, keep-alive) | 40 | 906,471 | 0 | 226,197 | 0.170 | 0.060 | 0.330 | 3.180 | 89.07 | 87.8% | 331 |
| `GET /index.html` (LRU hit, keep-alive) | 40 | 981,151 | 0 | 244,406 | 0.157 | 0.060 | 0.320 | 2.880 | 87.84 | 84.6% | 306 |
| `GET /index.html` (gzip, keep-alive) | 40 | 953,500 | 0 | 238,005 | 0.161 | 0.060 | 0.320 | 3.000 | 85.21 | 85.4% | 391 |
| `POST /api/inspect` (plain, keep-alive) | 40 | 894,281 | 0 | 223,027 | 0.173 | 0.060 | 0.370 | 3.320 | 106.52 | 86.4% | 175 |
| `POST /api/inspect` (gzip, keep-alive) | 40 | 147,234 | 0 | 36,693 | 1.084 | 0.920 | 2.540 | 3.500 | 6.52 | 54.1% | 46 |
| `GET /pc.jpg` (`925.16 KiB`, keep-alive) | 16 | 78,195 | 0 | 19,539 (~17.2 GiB/s) | 0.812 | 0.750 | 1.600 | 2.680 | 41.99 | 91.1% | 227 |
| `GET /api/status` (conn/req churn) | 16 | 4,000 | 0 | 12,894 | 1.234 | 1.200 | 1.640 | 2.400 | 3.62 | 28.5% | 416 |

### Dynamic Concurrency Sweep (`GET /api/items`, keep-alive)

| Clients | Total Reqs | Errors | Throughput (req/s) | Avg (ms) | p50 (ms) | p95 (ms) | p99 (ms) | Max (ms) | ProcCPU | HeapUsed MB |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 85,784 | 0 | 21,444 | 0.044 | 0.040 | 0.090 | 0.160 | 2.11 | 6.1% | 232 |
| 10 | 635,313 | 0 | 158,710 | 0.060 | 0.060 | 0.100 | 0.140 | 9.93 | 62.9% | 398 |
| 20 | 774,597 | 0 | 193,424 | 0.099 | 0.060 | 0.190 | 1.110 | 89.13 | 74.2% | 150 |
| 40 | 878,138 | 0 | 218,966 | 0.176 | 0.060 | 0.340 | 3.380 | 97.25 | 84.3% | 278 |
| 60 | 911,200 | 0 | 227,266 | 0.258 | 0.060 | 0.400 | 5.780 | 109.61 | 86.0% | 376 |
| 100 | 835,350 | 0 | 208,569 | 0.472 | 0.060 | 0.420 | 15.800 | 115.75 | 81.8% | 163 |
| 125 | 891,780 | 0 | 221,016 | 0.554 | 0.060 | 0.400 | 23.100 | 146.02 | 86.5% | 456 |
| 200 | 862,756 | 0 | 214,874 | 0.924 | 0.060 | 0.360 | 56.700 | 142.88 | 85.0% | 256 |

### Resource Totals (83 s run)

| Metric | Measurement |
|---|---|
| Total requests served | **>14.1M** (`14,101,451` logged by `ServerMetrics` before final `4,000` `conn/req` batch), **0 errors**, **0 `503` rejections** |
| Peak process CPU | **91.1%** (`GET /pc.jpg`) / **87.8%** (`GET /api/items`, 40 clients) across 20 logical cores (client + server in same JVM) |
| GC overhead | `633` collections, **`993 ms`** total GC time (~`1.2%` of wall time) |
| Peak JVM threads | `309` |
| `LRUCache` | `2` entries (`947,987 B`), `2,712,572` hits / `43` misses (**100.00%** rounded hit rate) |
| JVM heap (end) | `416 MB` used / `776 MB` committed / `4002 MB` max |

## How to Reproduce

Run the in-process benchmark or dynamic stress test (both excluded from `./gradlew test` since neither has `@Test` annotations):

```powershell
# Windows PowerShell
.\gradlew.bat testClasses
java -cp "build\classes\java\main;build\classes\java\test;build\resources\main" com.Shreyansh.webserver.benchmark.ServerBenchmark
java -cp "build\classes\java\main;build\classes\java\test;build\resources\main" com.Shreyansh.webserver.benchmark.ServerStressTest
# Optional overrides: -Dstress.warmupMs=2000 -Dstress.measureMs=8000 -Dstress.poolSize=100
```

```bash
# macOS / Linux (if gradlew is not executable, run: chmod +x gradlew)
./gradlew testClasses
java -cp "build/classes/java/main:build/classes/java/test:build/resources/main" com.Shreyansh.webserver.benchmark.ServerBenchmark
java -cp "build/classes/java/main:build/classes/java/test:build/resources/main" com.Shreyansh.webserver.benchmark.ServerStressTest
# Optional overrides: -Dstress.warmupMs=2000 -Dstress.measureMs=8000 -Dstress.poolSize=100
```

For live monitoring of the full server (`Main`, with `RateLimiter` enabled):

```powershell
# Windows PowerShell
.\gradlew.bat build
java -jar build\libs\MultithreadedWebServer-1.0.0.jar
```

```bash
# macOS / Linux (if gradlew is not executable, run: chmod +x gradlew)
./gradlew build
java -jar build/libs/MultithreadedWebServer-1.0.0.jar
```

Watch the `[METRICS]` log line emitted every 5 seconds:

```text
[METRICS] Pool[active=.../100, queue=..., completed=..., rejected503=...] | Req[total=..., active=..., rps=..., avgMs=..., maxMs=..., 2xx=..., 3xx=..., 4xx=..., 5xx=...] | Cache[entries=..., bytes=..., hitRate=...%] | RateLimit[ips=..., allowed=..., rejected429=...] | JVM[heap=.../...MB, threads=...]
```

When load-testing from localhost (e.g., `wrk`, `hey`, `ab`, or `k6`), remember `RateLimiter` allows **100 req/s per IP** by default — single-IP benchmarks will start seeing `429 Too Many Requests` past that threshold.

## Related Docs

- [README](../README.md) — quick start, endpoints, and project structure
- [Architecture & Implementation](ARCHITECTURE.md) — request lifecycle and subsystem internals
- [Design Patterns & Code Hygiene](DESIGN_PATTERNS.md) — patterns used, invariants, and trade-offs
