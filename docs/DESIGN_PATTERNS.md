# Design Patterns & Code Hygiene

This document maps the design patterns intentionally used in `MultithreadedWebServer`, notes their trade-offs, and records the dead-code / pattern cleanups applied.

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
- **No external JSON library:** `JsonUtil` handles flat top-level string extraction and full JSON string escaping so the runtime stays at zero dependencies. Nested objects/arrays or non-string fields are intentionally out of scope for the demo controller.

## Dead Code & Design-Pattern Cleanups Applied

1. **Fixed JMM visibility race in `RateLimiter.Bucket.lastReset`:**
   - Marked `lastReset` as `volatile`. Previously, the GC loop read `e.getValue().lastReset` outside `synchronized (bucket)` while request threads updated it inside the lock — a data race under the Java Memory Model.
2. **Eliminated redundant work & per-hit allocation in `LRUCache`:**
   - Stored `CachedFile` directly on `Node` (removed duplicated `value`, `contentType`, and `etag` fields and avoided allocating a `new CachedFile(...)` on every cache hit).
   - Added `detach` / `attachToFront` / `moveToFront` so `get()` only relinks doubly-linked list pointers instead of calling `map.remove`, `map.put`, `currentBytes -= len`, and `currentBytes += len` on every hit.
3. **Deduplicated error handling & fixed stale Javadoc in `Router`:**
   - Collapsed duplicated `catch (InvocationTargetException)` and `catch (Exception)` blocks in `registerMethod` into a single handler.
   - Extracted `jsonError(HttpStatus, String)` shared by `405` and `500` responses.
   - Updated `registerController` Javadoc to include `@PutMapping`, `@DeleteMapping`, `@PatchMapping`, and `@RequestMapping` (previously only listed `@GetMapping` and `@PostMapping`).
4. **Made `StaticFileHandler.STATIC_DIRECTORY` a `static final` constant:**
   - Was previously an instance field holding an identical literal across every instance.
5. **Removed unused duplication in new demo controllers:**
   - Shared JSON escaping, UTF-8 body decoding, and flat field extraction in package-private `JsonUtil` instead of duplicating across `DemoItemController` and `RequestInspectController`.

### Public API Intentionally Retained
- `LRUCache.remove(String key)` and the 4-argument `RequestProcessor(Socket, Router, FilterChain, StaticFileHandler)` constructor have no internal callers inside `src/main`, but are clean, documented entry points for cache invalidation and standalone/test usage.
