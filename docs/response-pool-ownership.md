# Response Buffer Ownership

[English](response-pool-ownership.md) | [Turkish](response-pool-ownership.tr.md)

## What The Pool Holds

The response pool holds reusable memory buffers. It does not cache an endpoint's
response. Returning a buffer clears its logical length. The next response writes
its own body. Retained capacity reduces allocation during the next burst.

An HTTP body may keep a buffer alive while the transport still needs it. Cloned
body references share that ownership. The buffer is released only after the last
reference is dropped. Disconnects and normal completion follow the same rule.
Byte reservations remain attached to the transport owner until that release.

## Large Java Responses

In the current source checkout, a pooled Java response of at least 16 KiB keeps
its buffer through a pooled body owner. An outer owner keeps the in-flight byte
reservation attached to that body. The budget covers retained buffer capacity,
not just the logical body length. Cloning the body does not copy the buffer or
release its reservation. The last reference returns or frees the buffer before
releasing its reserved bytes.

An experiment combined these owners into one. Correctness tests passed, but the
combined memory and performance checks did not. That candidate was withdrawn;
it is not the default source path or a published optimization. Your handler,
small responses, file streams and native response handles are unchanged. No new
property is needed. Fewer ownership wrappers alone do not prove lower process
RSS or better latency.

## What Idle Trim Changes

The idle-only policy is configured through `reactor.rust.native-trim.*`. See the
[production runtime guide](production-runtime.md#idle-native-trim).
It does not run allocator work from a request handler.

In the source checkout, trim also retires the generation of existing pooled HTTP
body owners. A body already being sent remains valid. When its last reference is
dropped, its buffer is freed instead of refilling the trimmed pool. A body created
after trim may use the pool normally. No endpoint or handler change is needed.

If trim overlaps a return, bounded queue cleanup may discard newer reusable
buffers too. A configured retain count is therefore a best-effort warm floor,
not a minimum guaranteed during concurrent traffic. There is no global pool lock.
This rule concerns pooled HTTP body owners. It does not revoke another buffer
currently borrowed by a worker or change the JNI staging buffer contract.

Freeing a buffer does not guarantee that its pages leave RSS immediately. The
allocator, active owners, JVM memory and mapped libraries also affect RSS. A trim
counter is not proof of an equal RSS reduction. Compare process RSS and anon
before load, after load and after an idle interval.

## How To Read Pool Metrics

| Metric example | Meaning |
| --- | --- |
| `reactor_native_response_pool_medium_len` | Buffers currently available in the medium queue. It excludes bodies still in flight. |
| `reactor_native_response_pool_medium_capacity` | Maximum number of queue slots, not bytes. |
| `reactor_native_response_pool_medium_retained_bytes` | Queue length multiplied by the medium size-class capacity. This is an upper bound, not measured RSS or the exact sum of buffer capacities. |

The same suffixes exist for `small`, `large` and `huge`. For example, one medium
buffer with 20 KiB of actual capacity can be reported as 64 KiB by the size-class
upper bound. Do not add this estimate to RSS: the underlying pages are already
part of process memory when resident.
