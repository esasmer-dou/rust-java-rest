# Bounded Outbound HTTP And Circuit Breakers

[English](README.md) | [Turkish](README.tr.md)

Circuit breakers and the opt-in native outbound transport were published in 4.8.0.
The default transport remains `jdk`. The next coordinated Java/native build adds
verified HTTPS over HTTP/1.1. Existing published native binaries do not gain TLS
support by changing a property; use matching Java and native artifacts.

## Protect A Slow Dependency

```java
package example;

import com.reactor.rust.annotations.PathVariable;
import com.reactor.rust.http.client.HttpCircuitBreaker;
import com.reactor.rust.http.client.HttpExchange;
import com.reactor.rust.http.client.ReactorHttpClient;
import java.util.concurrent.CompletionStage;

@ReactorHttpClient(baseUrlProperty = "app.stock.base-url")
public interface StockClient {
    @HttpExchange(path = "/stock/{id}", timeoutMs = 500, retries = 0, idempotent = true)
    @HttpCircuitBreaker(windowSize = 64, minimumCalls = 16,
            failureRateThreshold = 50, openDurationMs = 10_000, halfOpenMaxCalls = 2)
    CompletionStage<String> stock(@PathVariable("id") long id);
}
```

```properties
app.stock.base-url=http://stock-service:8080
```

The normal framework compiler generates the implementation. No dynamic proxy is
created. Here `String` contains the raw text response. Use your normal generated DTO
mapping when business code needs typed JSON values.

| Setting | Effect |
| --- | --- |
| `windowSize=64` | Remember the last 64 completed logical outcomes |
| `minimumCalls=16` | Do not open before 16 outcomes exist |
| `failureRateThreshold=50` | Open when at least half of that window failed |
| `openDurationMs=10000` | Reject calls without opening a socket during this period |
| `halfOpenMaxCalls=2` | Admit at most two recovery probes; both must succeed |
| `record5xxAsFailure=true` | Count final HTTP 5xx responses as dependency failures |

Transport/decode failures count as failures. An ordinary HTTP 4xx response is not a
transport failure. Returning `HttpClientResponse<T>` exposes its status, but a final
5xx still counts when configured. A method annotation replaces the entire interface
configuration, rather than inheriting individual attributes.

A decoder throwing `RuntimeException` or `Error` completes the result
exceptionally and records a failed outcome. It cannot leave the caller waiting
forever or retain a half-open recovery probe.

Native calls record their final breaker outcome inside the existing completion
boundary. They do not add a second observer future/continuation. Cancellation
and completion still compete for one outcome; a late reply cannot undo a cancel.
Unannotated calls do not allocate the protected call's breaker bookkeeping.
Native cancellation, resource completion and breaker-outcome flags share one
embedded atomic state word. They do not allocate separate flag objects.

Protected native methods returning `CompletionStage<T>` or `CompletionStage<List<T>>`
complete directly with the decoded body. They do not build an intermediate
`HttpClientResponse` or a future/continuation just to extract its body. Status,
header limits, retries and error classification still apply. Return
`CompletionStage<HttpClientResponse<T>>` when your business logic needs status or
headers. The Java method signatures and annotations do not change.

Body-only protected calls also avoid materializing unused Java header strings,
maps and lists. Rust still validates HTTP headers and their limits; Java still
checks every encoded field length and the completion frame. The full response
API keeps all response headers. Body bytes still cross JNI; this is not a claim
of end-to-end zero-copy.

## Prepare Fixed Requests Once

For parameterless generated native methods, the client prepares the URI and fixed
headers once at startup. No extra application code or setting is needed:

```java
@HttpExchange(path = "/stock/summary", timeoutMs = 500, retries = 0)
@HttpCircuitBreaker
CompletionStage<byte[]> summary();
```

This is not a response cache. Every call reaches the stock service. Requests,
futures, circuit permissions and response bodies remain call-owned. Unprotected
parameterless native methods use the same preparation. Retained metadata is
bounded by generated method count, not by arbitrary request values.

Methods with path, query, header or body parameters keep the dynamic path. When an
`OutboundHeaderProvider` exists, headers are still built per call on the caller
thread. User identity and `traceparent` are never frozen at startup. Mutating a
prepared Request also uses dynamic preparation. Invalid fixed URIs or headers
fail native client initialization. The existing JDK sending path is preserved.

### Optional Native Metadata Registry

Java preparation above remains automatic. A separate, **default-off** native
optimization can also retain the parsed method, URI and fixed headers in Rust:

```properties
reactor.http-client.transport=rust-native
reactor.http-client.native.prepared-requests-enabled=true
```

Choose this only for fixed calls that pass your own small/large-response load
comparison. It is not a general low-memory preset. The choice is read when the
HTTP runtime is constructed; changing it requires a new runtime or restart.

Rust registers at most 64 fixed requests per runtime. The index is created lazily,
and its storage and retained metadata consume the existing native byte budget.
There is no new worker or unbounded map. Runtime shutdown releases the registry
when its last active owner finishes. A full registry or insufficient preparation
budget keeps the existing dynamic native sending path. An older outbound API 1
binary without this optional capability also keeps that path, not a JDK fallback.

Each invocation still owns its request, body, timeout, retries and completion.
Per-call mutations and header providers do not use frozen metadata. Rust still
clones HTTP headers into each request; this is not zero-allocation or end-to-end
zero-copy. Existing ABI and cancellation rules do not change. Use a coordinated
Java/native build containing the optional capability before enabling it.

## Failure And Retry Rules

OPEN rejection uses one shared stackless `HttpCircuitOpenException`. The common REST
error mapper returns `503` without exposing dependency addresses. Rejected calls do
not open sockets. No queue, scheduler or maintenance thread is added by the breaker.

The breaker records **one final outcome**, after the existing retry policy finishes.
It does not add retries or make a write idempotent. The example deliberately uses
`retries=0`. Do not enable retries for a payment/order write without a real idempotency
contract. Cancelling a JDK result retains its existing timeout/drain behavior. Native
cancellation, including generated breaker wrappers, propagates to I/O; capacity is
not reclaimed before native acknowledgment and completion work actually finish.

Methods without the annotation retain the existing generated path: no breaker field
or check. Breaker state, outcome windows and probes have fixed bounds. Sample rejection
timings and allocation tests are not a container RPS/RSS guarantee.

Allocation acceptance includes repeated small retained-object controls. Coarse or
unsupported JVM counters skip the measurement rather than report a false zero.
The separate calibrated HotSpot Java 21 oracle does not change the production JVM.

## Trace Propagation

Outbound headers are built once on the caller thread. Retries reuse the same request
and traceparent, not another thread's context. The tracing starter also provides
`W3cTraceparent.write(context, target, offset)` for a caller-owned 55-byte buffer.
That writer does not allocate for valid IDs. Parsing still materializes the two IDs.
`TraceSpan.parentSpanId()` retains the incoming remote parent. These changes do not
turn JDK HTTP headers into a native zero-copy transport.

## Select The Transport At Startup

```properties
# Default; no native outbound queues, runtime, workers or adapter are created.
reactor.http-client.transport=jdk

# Opt-in alternative, requiring the outbound-http Cargo feature in the DLL/SO.
# reactor.http-client.transport=rust-native
```

Set an absolute `-Drust.lib.path=C:/native/rust_hyper.dll` or the corresponding SO
path when using a custom artifact. The existing `NativeLibraryLoader` is used;
missing additive JNI symbols fail startup with a build-feature diagnostic. There
is no implicit JDK fallback. REST ABI 29 is unchanged; the outbound API is version 1.
See [native build instructions](NATIVE-INTEGRATION.md) for source feature and artifact requirements.

Generated clients bind their base URL during construction. Native binding accepts
HTTP and HTTPS, but rejects userinfo and excess retained origins before sending.
Bind clients once at startup, not per request. Native transport does not support
HTTP/2, proxies, redirects, cookie/authenticator automation, upgrades, or
application-set framing/hop-by-hop headers. Select JDK for those capabilities.

## Call An HTTPS Service

```properties
reactor.http-client.transport=native
app.stock.base-url=https://stock.example.com
reactor.http-client.native.tls.enabled=true
# Optional: add your organization's trusted CA. Use an absolute PEM file path.
# reactor.http-client.native.tls.ca-pem-path=/etc/company-ca/roots.pem
```

The generated Java client and its annotations stay the same. Rust performs TLS
on the dedicated outbound executor, not on the REST server executor. Certificate
chain, expiry and hostname checks are mandatory. There is no insecure switch.
The connect timeout covers DNS, TCP and TLS together. Request and connection
reservations include TLS state; a failed or cancelled handshake must release them.

Set `reactor.http-client.native.tls.enabled=false` **before startup** to select the
JDK transport for the whole HTTP client runtime. This does not disable certificate
validation or send HTTPS as plaintext. The JDK path may create its own threads.
The native alias `rust-native` remains supported. TLS session resumption is
disabled; HTTP keep-alive still reuses connections. Budget reservations include
64 KiB per active TLS call, 128 KiB per connection and 16 KiB per client plus
its trust-anchor vector. Custom PEM files are limited to 256 KiB and 32 anchors.
See [TLS allocation limits](NATIVE-INTEGRATION.md#configure-the-application) for
scratch reservations. New TLS connections may cost more CPU without resumption.
The byte budget is not a promise about total JVM/container RSS.

Generated client factories respect `@RequiresProperty` and profile conditions
at startup. A disabled client is not constructed. There is no per-request property
lookup. See the [complete outbound sample](https://github.com/esasmer-dou/rest-sample-cache-reader/blob/master/OUTBOUND.md).

## Native Resource Limits

All values below are native defaults. Explicit existing `reactor.http-client.*`
system properties, environment variables or application configuration take
precedence over native-specific defaults for threads, in-flight calls, body sizes
and header count. Bundled framework defaults are not mistaken for explicit values.

| Property suffix after `reactor.http-client.` | Native default |
| --- | --- |
| `threads` | 1 dedicated Tokio worker, not the server executor |
| `native.completion-threads` | 1 Java worker, 256 KiB requested stack, no inherited thread locals |
| `max-inflight` | 8 fixed generation-tagged logical slots |
| `max-request-bytes` / `max-response-bytes` | 16 KiB / 64 KiB |
| `max-headers` / `native.max-header-bytes` | 16 fields / 8 KiB each request or response head |
| `native.byte-budget-bytes` | 1 MiB; configurable maximum 3 MiB per runtime |
| `native.max-connections` | 4 total connecting, active and retained connections |
| `native.max-origins` / `native.max-idle-per-origin` | 8 retained origins / 1 idle connection per origin |
| `native.prepared-requests-enabled` | `false`; opt-in fixed request metadata registry, at most 64 entries per runtime |
| `connect-timeout-ms` / `request-timeout-ms` | 1000 / 2000 ms, per attempt |
| `native.idle-timeout-ms` / `shutdown-timeout-ms` | 30000 / 5000 ms |

There are at most **8 live native runtimes per process**. A runtime reserves
`4 * (maxRequest + maxResponse + 4 * maxHeaderBytes + 8192)` bytes per logical call,
including retry waits and Java completion work. Each native connection also reserves
`2 * maxHeaderBytes + 16384` bytes. Default call reservation is 491520 bytes, so the
1 MiB budget admits at most two such calls, not eight. Raised body limits must fit
one reservation or startup fails; connection reservations can reject admission
earlier. Limits never create an unbounded wait queue.

`max-inflight` is a ceiling, not a promise to admit that many calls. A full byte
budget or connection limit can reject a call earlier. Native admission failures
use `NativeHttpAdmissionException`; the common REST error mapper returns `503`,
not `500`. A Java admission rejection does not send the request upstream or retry
it. Once completed work releases its reservation, new calls can be admitted again.
Keep response and header limits close to your actual contract before raising
concurrency; do not remove the byte budget to hide overload.

Origin metadata and its fixed idle queue are also charged to the byte budget at
startup. Allow headroom for completion work when combining a route bulkhead with
the client: eight concurrent route operations and one completion worker can use
nine logical slots while keeping eight socket connections. A completed future may
wake the next route before its continuation returns; freeing its slot earlier
would hide still-live application work from the memory bound.
The extra slots must also fit the existing byte budget; this example is not a
general concurrency or zero-rejection guarantee.

Hostname lookup admits at most one queued/running OS DNS job per runtime and at
most eight returned addresses. The job retains its resolver permit and
`maxHeaderBytes + 8192` byte reservation until it actually ends, even when the
request times out. IP literals bypass DNS. A busy resolver rejects admission;
it does not accumulate canceled jobs in Tokio's blocking queue.

These reservations bound transport buffers, not total JVM/native RSS, kernel socket
buffers, caller-owned request objects, transient allocations in the existing shared
DTO encoder, or application decoder/continuation allocations. Raw strings remain
raw UTF-8 and raw bytes are not JSON-encoded. A 3 MiB transport budget is not a
3 MiB total-RSS guarantee. Measure your payload, decoder and callbacks with your
chosen JVM and pod limits before setting a production memory budget.

### Response Buffer Sizing (Unreleased)

The updated native source uses the HTTP framing's exact body length, within the
configured response limit. An empty response needs no body allocation; a 128-byte
response starts with 128 bytes instead of 4096. A known 48 KiB response starts with
48 KiB, so incoming frames do not repeatedly grow and copy its body buffer.
Unknown-length or chunked responses still start small and grow within the limit.
No property or Java API change is needed. Use the matching native build.

A known body reserves its capacity before all bytes arrive. This capacity stays
inside the existing call reservation; the byte budget and timeout do not increase.
Direct HTTP/1 requests also reuse the parsed URI target's shared bytes instead of
parsing and copying the path and query again. Encoded characters, duplicate query
values and the upstream Host remain unchanged.

The hard body limit is unchanged. Accounting still follows retained capacity,
including headers and the response envelope. With native-owned responses, that
reservation stays live until the last response consumer releases it. Smaller body
buffers do not imply an equal reduction in total JVM or container RSS.

### Forward A Response Without Decoding It (Unreleased)

Use `executeNativeResponse()` when your REST endpoint forwards an upstream body
without changing it. Java still decides which request to make. Rust retains the
response body, status and forwardable headers until the HTTP response is consumed.
Use `executeResponse(...)` instead when Java must read headers or inspect the body.

For native-owned responses, `RawResponse.getBody()` returns an empty array. The
payload remains in Rust; it is not missing from the HTTP response. Do not use
`getBody().length` to check the forwarded payload size. Return the handle to the
framework, or choose the decoded API when Java needs the body bytes.

```properties
reactor.http-client.transport=rust-native
reactor.http-client.native.tls.enabled=true
sample.stock.base-url=http://stock-service:8080
reactor.http-client.max-response-bytes=65536
```

```java
import com.reactor.rust.annotations.GetMapping;
import com.reactor.rust.annotations.RestController;
import com.reactor.rust.http.RawResponse;
import com.reactor.rust.http.client.ReactorHttpClientRuntime;
import java.util.concurrent.CompletionStage;

@RestController("/api/v1")
public final class StockProxy {
    private final ReactorHttpClientRuntime.PreparedRequest stock;

    public StockProxy(ReactorHttpClientRuntime runtime) {
        stock = runtime.client("sample.stock.base-url")
                .prepare("GET", "/stock/small", null, "application/json", 2000, 0, true);
    }

    @GetMapping("/stock")
    public CompletionStage<RawResponse> stock() {
        return stock.request().executeNativeResponse();
    }
}
```

Return the response once. Do not close it before returning it to the framework.
If your code receives a response but decides not to return it, call `close()`.
Do not cache or share this one-shot handle between requests. Upstream error status
codes are forwarded too; Java can use the decoded API when it needs a different
error response. Hop-by-hop headers and the upstream `Content-Length` are not copied
as response headers. Duplicate end-to-end headers remain intact.

The updated native completion sends a fixed 28-byte metadata array to Java.
It no longer copies headers that this API does not read. The Java body array is
empty; the payload stays native. Limits and cancellation remain enforced. This
reduces per-response copying, not the whole process to 28 bytes. It is not a total
RSS or throughput guarantee. Use a matching native build; the REST ABI stays 29.

## Contention, Cancellation And Shutdown

Java admission and completion use CAS counters and a fixed `AtomicReferenceArray`;
no per-request transport-mode check, pending map or Java request lock is added to
the JDK body path. Native call slots and cancellation generations are atomic.
The fixed eight-slot runtime registry uses generation-checked `ArcSwapOption`
entries. Each startup-bound origin owns a bounded `ArrayQueue` of exclusive idle
connections. Request lookup, idle checkout/return, cancellation and completion do
not acquire a registry or pool mutex. Stale handles cannot reach a replacement
runtime in the same slot. Startup registration and destruction still use lifecycle
locks. This is not a claim that all Tokio, Hyper, JVM or allocator internals are lock-free.

For the decoded response API, completion metadata and body cross JNI separately. The body gets one owned Java
`byte[]`; it is not packed into another body-sized event array and copied again
by Java. Callers never share a worker body buffer. Each worker reuses one metadata
holder slot and clears its reference in the same iteration. Native reservations
remain live until the JNI copies finish; a failed JNI allocation also clears the
native slot. This is not full zero-copy: the Rust body is copied into Java once.
The old `poll` symbol and frame format remain available. This source set requires
a matching binary with split completion. Missing symbols fail at startup rather
than silently selecting JDK transport. REST ABI 29 is unchanged.

Tokio never calls Java. Bounded Java completion workers pull native results and run
decoding/completion there. Cancellation uses generation-tagged bounded slots;
I/O keeps its deadline while completion acknowledgment is pending.
On a healthy circuit, successful outcomes advance its logical window with one
CAS instead of rewriting zero ring slots. The exact window and generation rules
still apply after a failure. This needs no new setting, memory pool or timer.
Completion claims "finished" and the circuit outcome together in one CAS.
A cancellation that already claimed the outcome still wins; it is not counted twice.
Workers start parked. After activity, one bounded native wait absorbs short gaps;
an arriving response wakes it immediately. If no work arrives, the worker parks
indefinitely instead of polling JNI every 50 ms. This is not a fixed request delay.
Submission/close preserve the lost-wakeup barrier. No spin loop, timer or extra
thread is added. Call and byte reservations remain held until callbacks return.
Only completely drained responses enter the idle pool. A socket permit is released
when its driver really terminates, not merely when abort is requested.

The original once-only caller-thread header providers and idempotency/retry rules
remain. GET/PUT/DELETE retain their existing idempotency classification. POST is not
retried by default; enabling write retries requires a real idempotency contract.
No native library-level reconnect/replay occurs after a possibly delivered send.

Close stops new admission and cancels active/backoff I/O. It drains completion
workers up to the configured timeout and is safe from a completion worker itself.
Arbitrary blocked application code cannot be forcibly terminated: its runtime slot
stays charged until the worker really exits. Uncancellable OS DNS work retains
its native runtime and process client slot until the OS call returns. The shared
runtime cache holds only weak references; it cannot keep a closed client alive.
The last owner shuts down the executor without blocking an I/O worker. There is
no separate shutdown-reaper thread.

### Several Independent HTTP Clients

Prefer one `ReactorHttpClientRuntime` with several `client(...)` handles when the
services can share admission and byte limits. These handles already reuse one
runtime; no extra switch is needed.

If independent limits require several runtimes, the following startup-only option
lets equal `reactor.http-client.threads` values share their Rust I/O executor:

```sh
export REACTOR_OUTBOUND_SHARED_RUNTIME=true
```

This does not share client connection pools, TLS settings, DNS admission, byte
budgets or Java completion workers. HTTP server and telemetry executors remain
separate. The process still accepts at most eight native client runtimes. Removing
the variable or setting it to `false` restores private executors after restart.
Sharing remains opt-in: compare your single-client and multi-client workloads
before enabling it. Fewer threads alone do not prove better RSS or p99.

## Verify The Integrated Artifact

From the `rust-java-rest` source checkout, use the actual matching native library:

```sh
mvn -f platform/starter-http-client/pom.xml -Dreactor.http-client.native-test-library=/absolute/path/librust_hyper.so test
```

Without that explicit artifact property, socket-level native tests are skipped, not
reported as native proof. Tests use actual JNI/loopback HTTP and fresh child JVMs
with real VM class-load logs. The JDK control must load/start its real client; the
native child must have exactly zero JDK HTTP client threads and no HttpClientImpl,
HttpClientFacade or SelectorManager class load. Bytecode checks require the genuine
pre-change 4.8.0 starter in the local Maven cache, never a transport stub.

The fresh-child native checks explicitly test both private and shared executors.
They do not inherit the parent test process's sharing switch. Both modes must keep
HTTP connection reuse, avoid JDK HTTP fallback and reject a ninth live runtime.
These checks validate isolation and lifecycle, not RSS or throughput.

The missing-feature startup test also needs a real, loadable REST ABI 29 library
built without `outbound-http`. Pass its absolute path with
`-Dreactor.http-client.featureless-test-library=/absolute/path/featureless.so`.
The test checks that ABI first, then requires startup failure with no JDK fallback.
A missing file or an incompatible library is not valid proof.

For the allocation check on OpenJ9, use a separate test fork. Disable allocation
inlining and use small thread-local heap blocks so the test can calibrate its counter:

```sh
mvn -B -ntp -f platform/starter-http-client/pom.xml \
  -Dtest=HttpCircuitBreakerTest#warmedRejectionsAllocateAtMostThirtyTwoKiB \
  '-DargLine=-Xjit:disableAllocationInlining -Xgc:tlhMaximumSize=768,tlhMinimumSize=768' test
```

This is an OpenJ9-only test setting, not an application tuning recommendation.
The test still requires both small-object calibration and a positive allocation
control. Small heap blocks alone did not consistently pass calibration on the
tested VM. An unavailable counter is not a pass. Use normal JVM settings for RPS,
RSS and p99 comparisons; do not compare those metrics with this test fork.
