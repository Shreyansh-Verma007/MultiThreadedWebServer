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

## How to Measure Locally

Start the server:

```powershell
.\gradlew.bat build
java -jar build\libs\MultithreadedWebServer-1.0.0.jar
```

Watch the `[METRICS]` log line emitted every 5 seconds for live `rps`, `avgMs`, `maxMs`, `active/pool`, `queue`, `rejected503`, `hitRate`, and `heap`:

```text
[METRICS] Pool[active=.../100, queue=..., completed=..., rejected503=...] | Req[total=..., active=..., rps=..., avgMs=..., maxMs=..., 2xx=..., 4xx=..., 5xx=...] | Cache[entries=..., bytes=..., hitRate=...%] | RateLimit[ips=..., allowed=..., rejected429=...] | JVM[heap=.../...MB, threads=...]
```

When load-testing from localhost (e.g., `wrk`, `hey`, `ab`, or `k6`), remember `RateLimiter` allows **100 req/s per IP** by default — single-IP benchmarks will intentionally start seeing `429 Too Many Requests` past that threshold. Test with realistic limits or an isolated `Server` instance without `RateLimiter` when measuring raw framework throughput.
