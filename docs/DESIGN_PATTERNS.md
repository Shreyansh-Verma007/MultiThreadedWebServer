# Design Patterns & Code Hygiene

This document maps the design patterns used in `MultithreadedWebServer` and records the main architectural trade-offs.

## Patterns Used

| Pattern | Where | Why It's Used | Trade-offs |
|---|---|---|---|
| **Composition Root / Manual Dependency Injection** | `Main.java`, `Server` constructor | Wires `Router`, `FilterChain`, `LRUCache`, and `StaticFileHandler` explicitly with zero DI framework overhead. Makes isolated test servers trivial (`ServerIntegrationTest`). | Adding new global components requires updating `Main`. |
| **Chain of Responsibility** | `Filter`, `FilterChain`, `LoggingFilter`, `CorsFilter`, `RateLimiter` | Composable pre-routing pipeline where any filter can enrich headers or short-circuit the request (`false`). | `FilterChain` is an `ArrayList` — assumes registration only happens before `Server.start()`. |
| **Front Controller / Dispatcher** | `RequestProcessor` → `Router` | Centralizes parsing, filtering, error mapping, keep-alive, compression, and static fallback in one place. | Controllers cannot easily opt out of global behaviors like gzip or keep-alive headers. |
| **Strategy (Functional Interfaces)** | `RouteHandler`, `Filter` | Both are `@FunctionalInterface` types so lambdas and method references can register routes/filters cleanly in tests and code. | Controller reflection enforces a fixed `HttpResponse(HttpRequest)` signature. |
| **Trie / Prefix Tree** | `Router`, `TrieNode` | Separates route segments for $O(k)$ lookup (where $k$ is segment count), giving static segments priority over `{param}` wildcards and natural `405` detection per node. | Single `paramChild` per level means `{id}` and `{slug}` cannot coexist as siblings. |
| **Inversion of Control via Reflection** | `RouteScanner`, `@RestController`, `@*Mapping` | Decouples controller discovery from manual registration. `Class.forName(name, false, loader)` avoids triggering unrelated static initializers. | Startup scanning assumes public no-arg constructors; exceptions at invocation time are wrapped in `InvocationTargetException`. |
| **Immutable Data / Value Objects** | `HttpRequest`, `DemoItemController.Item`, `JsonUtil.ParsedString` | Prevents accidental mutation of parsed request fields and enables lock-free sharing of `Item` records inside `ConcurrentHashMap`. | `HttpRequest.headers` relies on the caller passing a case-insensitive map (`HttpParser` does; direct callers must do the same). `pathParams` is set once by `Router` after construction. |
| **Sentinel-Node Doubly Linked List + Hash Map** | `LRUCache` | Gives $O(1)$ lookup, promotion, insertion, and eviction without null-head/tail edge cases. | Coarse-grained `synchronized` lock on all cache operations (fine for static assets; potential contention under extreme write/hit concurrency). |
| **Bounded Resource / Load Shedding** | `Server` (`ArrayBlockingQueue` + `AbortPolicy`), `RateLimiter` (`gcThreshold`), `LRUCache` (`maxBytes`), `HttpParser` limits | Prevents unbounded memory/queue growth under traffic spikes, slow clients, or oversized payloads (`503`, `429`, `413`, `414`, `431`). | `AbortPolicy` drops connections with `503` instead of back-pressuring the OS accept queue. |
| **Per-Key Fine-Grained Locking** | `RateLimiter.Bucket` | Uses `ConcurrentHashMap` for IP lookup and `synchronized (bucket)` only for the individual client's window check/increment, minimizing cross-client contention. | Under extreme single-IP bursts, threads contend on that IP's monitor; fixed-window resets allow a brief 2× burst across window boundaries. |
| **Atomic State Transitions** | `DemoItemController` (`computeIfPresent`, `remove`), `ServerMetrics` (`LongAdder`, `accumulateAndGet`), `RateLimiter` (`AtomicBoolean`) | Eliminates check-then-act races on CRUD updates, reduces counter contention across worker threads, and guarantees single-flight stale-bucket GC. | — |

## Deliberate Coupling / Trade-Offs to Know

- **`Server` → `RateLimiter` metrics lookup (`filterChain.findFilter(RateLimiter.class)`):** lets the metrics observer log rate-limiter counters without polluting the `Filter` interface. Acceptable at this size, though a generic `Filter` stats hook would decouple it further.
- **`StaticFileHandler` fallback inside `RequestProcessor`:** ties static serving to `404` responses from `Router` for `GET`/`HEAD` requests. Keeps the `Router` focused purely on dynamic routes, at the cost of checking the `Trie` before static files.
- **No external JSON library:** `JsonUtil` handles flat top-level string extraction (safely skipping nested objects/arrays and quoted commas) and full JSON string escaping so the runtime stays at zero dependencies.

## Invariants & Implementation Notes

- **`RateLimiter.Bucket.lastReset` is `volatile`:** the single-flight GC loop scans bucket timestamps without acquiring each bucket's monitor, while request threads update `lastReset` under `synchronized (bucket)`.
- **`LRUCache.Node` holds `CachedFile` directly (including optional pre-compressed `gzipData`):** `get()` moves the node via pointer relinking (`detach` / `attachToFront`) without mutating the `HashMap`, recalculating byte totals, or allocating a new wrapper object.
- **`Router` shares `jsonError(HttpStatus, String)`:** `405` and `500` responses use a single JSON error builder, and `registerMethod` handles both `InvocationTargetException` and reflection errors in one path.
- **`StaticFileHandler.STATIC_DIRECTORY` is `static final`:** all handler instances share the same root directory constant.
- **Shared controller JSON helper:** `JsonUtil` centralizes JSON escaping, UTF-8 body decoding, and flat field extraction across `DemoItemController` and `RequestInspectController`.
- **Public API retained for external callers:** `LRUCache.remove(String key)` and the 4-argument `RequestProcessor(Socket, Router, FilterChain, StaticFileHandler)` constructor provide cache invalidation and metrics-free execution.

## Related Docs

- [README](../README.md) — quick start, endpoints, and project structure
- [Architecture & Implementation](ARCHITECTURE.md) — request lifecycle and subsystem internals
- [Performance & Concurrency](PERFORMANCE.md) — complexity, limits, bottlenecks, and benchmarks
