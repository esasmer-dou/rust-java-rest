# Request Body Ownership

[English](request-body-ownership.md) | [Turkish](request-body-ownership.tr.md)

K-001: JNI; REST ABI 29 unchanged. No native async body lease is implemented.

## Current Paths

- Sync annotated ByteBuffer: read-only borrowed native storage, capacity and limit
  equal the declared body length. It is valid only during synchronous dispatch,
  including synchronous response serialization/retry. Never store it, capture it
  in a later callback, or return it inside a producer that outlives dispatch.
  duplicate(), slice(), and a Java reference do not retain native storage.
- Sync annotated byte[]: one explicit native-to-Java body copy. The handler owns
  the Java bytes. DTOs are decoded before invocation using the existing DSL-JSON
  path; existing validation remains unchanged.
- Default CompletionStage annotated ByteBuffer/byte[]/DTO: jni_workers creates a Java
  byte[] before handleRustAsyncRequest. ByteBuffer wraps that array without
  another payload copy; DTO decoding completes before the handler starts. A
  callback reference keeps Java storage alive through cancellation, timeout,
  and late completion. Raw async buffers never acquire a native lease.
  The default heap ByteBuffer remains writable and uses its existing single
  view allocation; explicit copy-on-retain heap views are read-only.
- V5 raw direct input/output ABI: input is read-only borrowed storage; output
  is writable borrowed storage. Neither may escape synchronous dispatch. Async
  handlers receiving framework output buffers are already rejected at startup.
  @RequestBody retention does not apply to this legacy raw ABI.

## Explicit Copy-on-Retain

Use `@RequestBody(maxRetainedBytes = 32768) ByteBuffer body` only when synchronous
input must escape into a callback or retained response producer. Positive limits
are ByteBuffer-only, validated by codegen and startup metadata. Native input is
copied exactly once into Java-owned read-only storage before the business method.
Already Java-owned async input is reused. No lease object, buffer pool, executor,
hidden callback, or default payload copy is introduced. The normal exact-capacity
JNI borrow keeps a single ByteBuffer view, as before.

The binding limit is checked before Java copying/decoding/invocation. On the
current async HTTP path, the first JNI array allocation has already happened;
this annotation cannot bound that allocation. Over-limit binding input
maps to the existing BadRequestException/400 contract on both heap and direct
paths. @MaxRequestBodySize/native global limits remain independent transport
limits (413); this option does not bypass or replace them. Route admission and
transport limits bound admitted requests and individual bodies, not Java storage
retained by application callbacks after HTTP timeout. Such work needs its own
bounded application admission/cancellation contract.
Java callers of the heap entry point must transfer ownership of the input array
and stop mutating it. Read-only views do not prevent an owner's concurrent writes.

Direct binding rejects negative, null/nonzero, and beyond-limit lengths instead
of silently truncating. Position/limit/mark of the supplied input are preserved.
Only the declared byte prefix is copied or decoded. Required/optional empty-body,
malformed JSON/UTF-8 error mapping, and DTO validation remain the existing paths.
Raw byte[]/ByteBuffer bodies are not JSON-decoded or UTF-8-normalized.

Output buffers must only be used within each synchronous writer invocation.
A response producer can be called again with a different output buffer after a
negative capacity result: retain input data, never retain output buffers. Existing
buffered-result retry reuses the response object rather than replaying business
code. Copy-on-retain provides Java ownership, not automatic business cancellation
or a deadline; those remain the existing route/application responsibilities.

## Async Direct-Binding Safety Gate

The compiled resolver uses the existing startup `MethodMetadata.isAsync` flag.
Non-empty direct `ByteBuffer` binding to a `CompletionStage` method is rejected
before business invocation unless `maxRetainedBytes > 0` selects a bounded,
Java-owned copy. The rejection is an internal configuration/lifetime error
(`IllegalStateException`, HTTP 500), not a malformed-body 400. Required empty
bodies, invalid lengths, and over-limit bodies retain their 400 behavior;
optional empty bodies still bind to null. Async DTOs decode within the direct
call; async `byte[]` binds to a Java-owned copy, never a native alias.

This guard protects Java direct-entry callers. It does not itself switch native
HTTP dispatch or remove its existing JNI copy. Normal async heap binding is unchanged:
default buffers are writable, explicit retained buffers are read-only, and both
reuse the same Java-owned payload. No close callback or lease is needed for
Java-owned storage. Cancelling a future does not stop independent application
work that still references it.

## Opt-In Scoped DTO Decode

Use `@RequestBody(scopedNativeDecode = true) MyRequest body` only on a
`CompletionStage` handler with exactly one concrete application DTO body.
Arrays, buffers, streams, scalar/JDK types, abstract/interface types and
synchronous handlers fail at code generation or startup. Existing defaults
and nested application flows are unchanged.

After normal route registration, startup probes the independent
`nativeScopedDtoDecodeVersion` capability once. Capability 1 registers only
unguarded opted-in handler ids, before the server starts. Older libraries
select the original heap dispatch before any request/business invocation.
Registration errors on a supported library fail startup; decode or business
failure never triggers replay through the heap route. REST ABI remains 29.

The native callback keeps its existing body owner only through initial
synchronous dispatch. DSL-JSON decodes and validation finishes before business
invocation. Its private input stream drops the native buffer reference in
`finally`, including parse failure. Only the heap-owned DTO may survive into
the returned future. DSL-JSON still uses Java scratch storage and allocates DTO
fields: this is not zero-copy parsing or a measured allocation/RSS improvement.

The scoped dispatch passes the borrowed input directly to that decoder. The
decoder uses a call-local absolute cursor. Normal reads do not create a duplicate
buffer view; only a declared length beyond the caller's current limit needs a
private view. The caller's position, limit and mark stay unchanged. Writable and
read-only native inputs follow the same bounds. No shared parser stream or extra
thread-local buffer is introduced. Keep the default heap binding unless this
opt-in passes your endpoint's memory and latency checks.

Removing the JNI body array does not remove every copy. The current DSL-JSON
2.0.2 stream reader copies input into its 4 KiB Java scratch buffer and refills
it for larger bodies. The heap path instead parses the JNI-created array
directly. Stream refill and scanning can cost throughput even when scoped decode
uses less memory. Compare RPS as well as p99 and RSS. No body-size threshold
automatically switches this opt-in to the heap path.

The 4 KiB scratch size is not a total parser-memory limit. DTO fields and
DSL-JSON character storage are separate allocations. Increasing the scratch
buffer or adding a pool would need its own memory budget and performance check;
neither is silently enabled by this option. If throughput matters more than
removing the JNI body array, leave `scopedNativeDecode` unset on that route.

Routes with request guards keep the existing Java-owned body path, including
guards that retain input through async completion. A defensive Java scoped
entry with a guard copies before decoding or invoking business code. Raw async
`ByteBuffer` binding still follows the safety gate above. Cancellation and
timeout use existing response completion handling; neither releases a retained
native request lease because this path creates none.

## Parameter Sources During Nested Dispatch

Path, query and header values belong to the current dispatch. The same key
in each source remains independent. For example, `/customers/7?id=9` with
header `id: outer` binds path `7`, query `9` and header `outer`.

If a custom validator or decoder invokes another route before all arguments
have been resolved, that nested call uses separate parameter maps. Its success
or failure does not clear the outer request's values. Normal calls reuse the
existing thread-local storage. Nested storage is not retained in that pool.
Maps are cleared when initial dispatch finishes, including binding and business
errors. Async work keeps resolved arguments, not the pooled maps.

No annotation or configuration change is required. This rule applies to sync,
direct, async and scoped DTO dispatch, for exact and generated invokers. It
does not change the native input lifetime or enable scoped decoding by default.

## Native Materialization Boundary

`rust-spring/src/jni_workers.rs` creates the async Java array in
`start_java_async_handler_with_env` before calling
`NativeBridge.handleRustAsyncRequest`. `execute_jni_async_start` only keeps
`JniAsyncStartWork.body` alive through that initial JNI callback. The pending
HTTP response registry is not a native request-body lease. HTTP timeout/removal
does not revoke Java callbacks or escaped `duplicate()`/`slice()` views.

This remains the default and old-capability behavior. Scoped initial DTO decode
does not lend raw input through arbitrary async work. A true retained-native
path would additionally need a separately
bounded body owner and read scopes that cannot expose a buffer beyond a lease.
Completing/cancelling the HTTP future is not proof that all buffer readers have
stopped. Releasing raw buffer storage on timeout/cancel is unsafe; keeping it
until arbitrary user futures finish does not provide a bounded lease lifetime.
No retained native async-borrow flag or performance claim is made.

## Callers and Remaining Evidence

The current rest-sample-dubbo-consumer CustomerHandler command routes use async
byte[] or CreateCustomerCommand. They already use the safe Java-owned path; no
production sample uses retained async native ByteBuffer, so no business handler
was changed. Raw/annotated ByteBuffer fixtures exist in codegen/bridge tests.
No sample was migrated to a native async body lease.

Source tests: RequestBodyBindingTest and the ownership/invalid-option cases in
ReactorSwitchDispatchProcessorTest. Existing
HandlerRegistryNativeFrameTest.rejectsAsyncHandlerThatBorrowsFrameworkOutputBuffer
continues to cover output-buffer rejection. The selected request-binding tests
passed on EmaTech/OpenJ9 21. This establishes the tested ownership and error
contracts, not an allocation, RSS or throughput improvement. No local runtime
test was used.

`AsyncRequestBodyOwnershipTest` adds eight Java source tests for the direct
safety gate, independent reads after cancellation, exactly-once late completion,
deferred producer capacity retry without business replay, retained-size bounds,
legacy array ownership, empty/invalid lengths, and bounded UTF-8 decode/error
parity. EmaTech/OpenJ9 21 execution on 2 November 2026 passed all eight, plus
27 existing binding/completion/codegen tests: 35 passed, zero failed/skipped.
The isolated fixture used native-v13/ABI 29; it does not prove a native HTTP
borrowed-body path or retained-native cleanup. Local execution was compile-only.

Scoped DTO tests are separate: `ScopedDtoDecodeTest`,
`ScopedDtoInputStreamTest`, generated startup cases in
`ReactorSwitchDispatchProcessorTest`, and `ScopedDtoDecodeHttpTest` against
old/new capability libraries in separate JVMs. Source availability or compilation
does not establish runtime PASS. The final EmaTech/OpenJ9 21 run passed 49 unit
tests plus both real HTTP tests: 51 passed, zero failed/skipped. Actual JNI
counters were 0 scoped/10 heap on v16 and 7 scoped/3 heap on v17; both used seven
generated routes. Guards/defaults stayed heap. Retained parser references lost
their native alias on success and failure; cancellation/timeout caused no replay.
Evidence: `P07-scoped-current.md` and `evidence-p07-scoped-java-v17.tar.gz` under
`.tmp/rust-heavy-20261101`. This is separate from the historical 35-test result
and makes no performance claim.

After removing the redundant dispatch view, a separate EmaTech/OpenJ9 run passed
all 15 tests in `ScopedDtoDecodeTest` and `ScopedDtoInputStreamTest`, with no skips.
They cover cursor/limit/mark preservation, read-only input, malformed input recovery
and nested storage reuse. This focused run does not replace the HTTP capability
suite or qualify throughput/RSS. The default binding is unchanged.

The current absolute-cursor adapter passed 40 tests on EmaTech/OpenJ9 21:
eight parameter-source tests, 12 scoped DTO tests and 20 input-stream tests.
There were no failures or skips. They cover heap, direct and read-only input,
UTF-8, caller position/limit/mark, malformed input and access after close.
Bulk reads validate array bounds before EOF handling. A zero-length read returns
zero at EOF. After dispatch, every read throws `IOException`, and the closed
stream no longer retains the borrowed native buffer. These checks cover the
private parser adapter. Additional checks cover mixed single/bulk reads, multi-refill
UTF-8 input with Turkish text and emoji, and retained readers after a private limit
expansion. Caller state and native-alias release are checked on success and failure.
These tests do not create a retained-native lease or make scoped decoding the default.
The latest focused EmaTech run passed 45 tests on each decoder arm, with no
failures, skips or aborts. The additional checks cover 4095/4096/4097-byte and
60 KiB input, registered array-element readers, empty arrays, JSON null, and
recovery after malformed arrays. The resolver reentry check also verifies that
an inner route does not overwrite the outer path/query/header bindings.
The declared input length prevents reads into stale bytes from a previous
request, including a long-input, malformed-input, short-input sequence.
DSL-JSON still copies stream data into its own reader buffer. Avoiding the initial
JNI array copy is not a guarantee of lower RSS, higher RPS or lower p99.
The stream and array APIs reuse the same DSL-JSON thread-local reader; the
stream path does not allocate a new 4 KiB reader buffer for every request.
Experimental decoder changes were removed because their combined performance
checks did not pass. The existing stream decoder and production defaults remain.
This functional result is not throughput/RSS qualification.
No local runtime test was used.
