# Selected Flat JSON Responses

[English](native-json-plan.md) | [Turkish](native-json-plan.tr.md)

K-001: JNI. This opt-in API keeps business decisions in Java. It packs selected
scalar values once and asks Rust to write JSON into the framework output buffer.
The generated Java writer remains the default. This guide describes the current
source work; it does not imply that an older published native binary has these exports.

## When To Use It

Use `NativeJsonPlan` for a measured hot route with a small, fixed, flat schema.
Keep the Java writer for nested objects, lists, maps, decimal or floating-point
numbers. Register a plan once during startup, not once per request.

Start with the Java writer. In the selected customer example, the native plan
reduced Java allocation but did not preserve serialization speed or p99. It is
not a general performance upgrade. Enable it only when your own route comparison
passes both memory and latency limits.

```java
import com.reactor.rust.json.NativeJsonPlan;

final class CustomerReply {
    private final NativeJsonPlan plan = NativeJsonPlan.register(
            new NativeJsonPlan.Field("id", NativeJsonPlan.Kind.LONG),
            new NativeJsonPlan.Field("name", NativeJsonPlan.Kind.STRING),
            new NativeJsonPlan.Field("active", NativeJsonPlan.Kind.BOOLEAN));

    NativeJsonPlan.Packed body(long id, String name, boolean active) {
        return plan.pack(values -> values
                .putLong(id).putString(name).putBoolean(active));
    }
}
```

Create one `CustomerReply` instance during application startup and reuse it.
Do not construct it inside the handler. Call `body(...)` after validation and
business work have produced those values.
The packing callback runs once. It must not perform database calls or other
side effects. Buffer-capacity retry serializes the existing packet again; it
does not run the callback or Java handler again.

Return the response to the framework. Do not retain or reuse its packet.
Returning `Packed` directly produces HTTP 200 JSON without an extra response
wrapper. `ResponseEntity.ok(packed)` also preserves ownership. Use
`JsonProducerResponse.status(..., packed)` when you need its custom status or
header API. These choices do not remove the packet owner or its memory limit.
When using a packed producer outside an HTTP response, close it explicitly.
Completion, cancellation and serialization failure release its bounded packet.
Input and output buffers are not retained by Rust.

For `CompletionStage` responses, the framework selects a direct output buffer
for this producer automatically. No global direct-buffer setting is required.
Other producers keep the configured buffer kind. Both kinds share the existing
`reactor.rust.async.frame-pool-capacity` and
`reactor.rust.async.frame-retain-max-bytes` limits; this does not add a second pool.
An undersized buffer is grown without invoking the handler again. Returned pool
buffers may remain resident until reuse or idle cleanup; closing a packet is
not a promise that the operating system immediately lowers RSS.

## Synchronous Cache Writes

Keep `pack(...)` for an HTTP response. Its owner can remain alive across framework
output-capacity retry. Use `withPacket(producer, consumer)` only when another API
consumes the packet synchronously, before the callback returns.

For example, add this method to `CustomerReply` above when the application also
uses the current `java-rust-cache` snapshot API:

```java
void appendTo(com.reactor.rust.cache.versioned.VersionedJsonSnapshot snapshot,
        long id, String name, boolean active) {
    snapshot.putByIdPlan(id, sink -> plan.withPacket(values -> values
            .putLong(id).putString(name).putBoolean(active), sink::append));
}
```

Perform validation and business I/O before calling this method. An owned snapshot
and the additive native plan-append capability are required. Rust encodes and
appends the packet in one guarded JNI call. The packet itself is not JSON and
must not be returned as an HTTP body. See the complete, isolated
[flat writer example](../../rest-sample-cache-writer/docs/fused-flat-snapshot.md).

Packet storage grows lazily to at most 32 slots of 16 KiB each: 512 KiB of
direct packet capacity. This is a storage cap, not total RSS. Java objects,
native batches and other response buffers have separate costs and limits.

The producer runs once. Its `Values` are closed before the consumer receives a
read-only, little-endian direct view. View position is zero; capacity and limit
equal the packet length. The lease stays borrowed until the consumer returns,
including failures. Do not retain either callback argument or use another thread.
Reentrant calls borrow a separate packet under the same global limit. Neither
callback is replayed after failure. A retained view is unsupported: read-only does
not prevent observing later reuse of the underlying storage.

The synchronous path does not create a `Packed` owner for each call. Its consumer
boundary belongs to the exclusively leased slot, not to a global callback lock.
This limits the producer/consumer JIT compilation graph without sharing mutable
packet state between concurrent callers. The storage cap and failure rules above
still apply; this is not a guarantee of lower total RSS for every workload.

`Packed.consumePacket` remains available when an existing caller already owns a
`Packed` producer. Do not re-enter or close that owner during its callback. The
ordinary HTTP producer retry contract is unchanged. Removing an owner does not
by itself prove lower allocation or RSS; packet views and native owned storage
still have a cost.

## Supported Surface And Limits

For adjacent `STRING` fields, `Values.putStrings(String[])` accepts an existing
array in schema order. For example, replace `.putString(name).putString(segment)`
with `.putStrings(fields)` when `fields` already contains those two values.
Null elements remain JSON `null`. This is not a varargs API: do not create an
extra array per row only to batch a few fields.

The current native capability packs the array in one JNI call. Older compatible
libraries use the existing individual string path. Neither path retains the
array. Do not modify it until the synchronous call returns. An invalid field,
malformed Unicode or an oversized packet rejects the batch without advancing
the writer; it does not publish a partial snapshot. This reduces boundary calls,
not the packet size, and does not guarantee lower RSS or latency.

| Choice | Behavior |
| --- | --- |
| `INT`, `LONG`, `BOOLEAN`, `STRING`, `NULL` | Explicit schema order; matching typed values are required. |
| Nullable strings | Use `putString(null)` for JSON `null`; use the same declared field order. |
| Nested, collection, decimal and floating-point values | Not supported by this plan; keep the generated Java writer. |
| Schema limit | At most 32 plans, 16 fields per plan and 128 UTF-8 bytes per field name. |
| Packet limit | At most 16 KiB per packet and 32 packets in flight for this API. |
| Capacity exhaustion | Rejects rather than creating an unbounded spill buffer or queue. |
| Missing native capability | Startup registration fails clearly; it does not silently switch codecs. |

Do not turn monetary decimals into floating-point values to fit the schema.
Keep time formatting and validation in Java. Malformed Unicode is rejected,
not silently rewritten. This API avoids a general DTO serializer but still
packs a small Java-owned direct packet. It is not a no-allocation promise.

## Sample And Rollback

The consumer sample uses an explicit seven-field `CustomerSummary` plan in
`handler/JsonResponseSupport.java`. Its native route is a separate opt-in;
existing DTO routes keep their response shape and generated Java serialization.
Select the normal Java route when the schema is unsupported or when an A/B
comparison does not preserve RSS, RPS and p99. Smaller heap allocation alone
does not prove lower total process memory.
