package com.reactor.rust.bridge;

import com.reactor.rust.annotations.RequestBody;
import com.reactor.rust.annotations.Valid;
import com.reactor.rust.exception.ExceptionHandlerRegistry;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ScopedDtoDecodeTest {
    public static final class Endpoint {
        final AtomicInteger calls = new AtomicInteger();
        final CompletableFuture<String> result = new CompletableFuture<>();
        ScopedDtoRequest seen;

        public CompletionStage<String> scoped(@RequestBody(scopedNativeDecode = true) @Valid ScopedDtoRequest value) {
            seen = value;
            calls.incrementAndGet();
            return result;
        }

        public CompletionStage<String> optional(
                @RequestBody(scopedNativeDecode = true, required = false) ScopedDtoRequest value) {
            return scoped(value);
        }

        public CompletionStage<String> legacy(@RequestBody ScopedDtoRequest value) { return scoped(value); }
    }

    public static final class Invalid {
        public String sync(@RequestBody(scopedNativeDecode = true) ScopedDtoRequest value) { return "unused"; }
        public CompletionStage<?> raw(@RequestBody(scopedNativeDecode = true) byte[] value) { return null; }
        public CompletionStage<?> buffer(@RequestBody(scopedNativeDecode = true) ByteBuffer value) { return null; }
        public CompletionStage<?> scalar(@RequestBody(scopedNativeDecode = true) String value) { return null; }
        public CompletionStage<?> multiple(@RequestBody(scopedNativeDecode = true) ScopedDtoRequest first,
                @RequestBody ScopedDtoRequest second) { return null; }
    }

    public static final class ReentrantEndpoint {
        Runnable nested;
        ScopedDtoRequest seen;
        int calls;

        public CompletionStage<String> scoped(@RequestBody(scopedNativeDecode = true) ScopedDtoRequest value) {
            seen = value;
            calls++;
            nested.run();
            return CompletableFuture.completedFuture(value.name());
        }
    }

    static HandlerRegistry registry() { return HandlerRegistry.create(ExceptionHandlerRegistry.create()); }

    static int register(HandlerRegistry registry, Endpoint endpoint, String method) throws Exception {
        return registry.registerHandler(endpoint, Endpoint.class.getMethod(method, ScopedDtoRequest.class),
                ScopedDtoRequest.class, String.class);
    }

    static RouteDef route(String path, int id) {
        return new RouteDef("POST", path, id, ScopedDtoRequest.class.getName(), String.class.getName(),
                false, false, false, false, true, 65536, 4096);
    }

    static ByteBuffer input(String json) {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocateDirect(bytes.length).put(bytes).clear();
    }

    static String body(HandlerRegistry registry, CompletableFuture<HandlerRegistry.AsyncResponseFrame> response,
            int status) {
        var frame = response.join();
        try {
            byte[] bytes = frame.toByteArray();
            var view = ByteBuffer.wrap(bytes);
            assertEquals(status, view.getShort(8) & 0xffff);
            return new String(bytes, 18 + view.getInt(10), view.getInt(14), StandardCharsets.UTF_8);
        } finally {
            registry.releaseAsyncResponseFrame(frame);
        }
    }

    @Test
    void startupMetadataRejectsRawScalarSyncAndMultipleBodies() {
        for (var method : Invalid.class.getMethods()) {
            if (method.getDeclaringClass() == Invalid.class) {
                assertThrows(IllegalArgumentException.class,
                        () -> MethodMetadata.getOrCreate(method, ScopedDtoRequest.class, String.class), method.toString());
            }
        }
    }

    @Test
    void defaultRoutesDoNotProbeCapabilityOrRegisterNativeIds() throws Exception {
        var registry = registry();
        int id = register(registry, new Endpoint(), "legacy");
        assertEquals(0, RouteScanner.registerScopedDtoDecodeRoutes(List.of(route("/legacy", id)), registry,
                () -> { fail("Default must not probe optional capability"); return false; },
                ignored -> fail("Default must not register scoped handlers")));
    }

    @Test
    void oldCapabilitySelectsHeapBeforeDecodingAndInvokesOnce() throws Exception {
        var registry = registry();
        var endpoint = new Endpoint();
        int id = register(registry, endpoint, "scoped");
        var registered = new ArrayList<Integer>();
        assertEquals(0, RouteScanner.registerScopedDtoDecodeRoutes(List.of(route("/scoped", id)), registry,
                () -> false, registered::add));
        assertTrue(registered.isEmpty());
        byte[] owned = "{\"name\":\"old-cap\"}".getBytes(StandardCharsets.UTF_8);
        var response = registry.invokeAsyncFrame(id, owned, "", "", "");
        java.util.Arrays.fill(owned, (byte) 0);
        assertEquals("old-cap", endpoint.seen.name());
        endpoint.result.complete(endpoint.seen.name());
        assertEquals("\"old-cap\"", body(registry, response, 200));
        assertEquals(1, endpoint.calls.get());
    }

    @Test
    void supportedStartupRegistersOnlyUnguardedOptInsAndDoesNotProbePerRequest() throws Exception {
        var registry = registry();
        int scoped = register(registry, new Endpoint(), "scoped");
        int guarded = register(registry, new Endpoint(), "scoped");
        int legacy = register(registry, new Endpoint(), "legacy");
        registry.attachGuard(guarded, request -> { });
        var registered = new ArrayList<Integer>();
        var probes = new AtomicInteger();
        assertEquals(1, RouteScanner.registerScopedDtoDecodeRoutes(
                List.of(route("/scoped", scoped), route("/guarded", guarded), route("/legacy", legacy)), registry,
                () -> { probes.incrementAndGet(); return true; }, registered::add));
        assertEquals(List.of(scoped), registered);
        assertEquals(1, probes.get());
        assertThrows(IllegalStateException.class, () -> RouteScanner.registerScopedDtoDecodeRoutes(
                List.of(route("/scoped", scoped)), registry, () -> true,
                ignored -> { throw new IllegalStateException("registration failed"); }));
    }

    @Test
    void delayedHandlerReadsHeapDtoAfterNativeInputIsReused() throws Exception {
        var registry = registry();
        var endpoint = new Endpoint();
        int id = register(registry, endpoint, "scoped");
        var input = input("{\"name\":\"\u0130pek\ud83d\ude80\"}");
        input.position(2).mark();
        var response = registry.invokeAsyncFrameScopedDto(id, input, input.capacity(), "", "", "");
        assertFalse(response.isDone());
        input.reset();
        assertEquals(2, input.position());
        for (int i = 0; i < input.capacity(); i++) input.put(i, (byte) 0);
        assertEquals("\u0130pek\ud83d\ude80", endpoint.seen.name());
        endpoint.result.complete(endpoint.seen.name());
        assertEquals("\"\u0130pek\ud83d\ude80\"", body(registry, response, 200));
        assertFalse(endpoint.result.complete("duplicate"));
        assertEquals(1, endpoint.calls.get());
    }

    @Test
    void scopedDtoPreservesCursorAndLimitForWritableAndReadOnlyDirectInput() throws Exception {
        for (boolean readOnly : new boolean[]{false, true}) {
            var registry = registry();
            var endpoint = new Endpoint();
            int id = register(registry, endpoint, "scoped");
            byte[] json = "{\"name\":\"bounded\"}".getBytes(StandardCharsets.UTF_8);
            var storage = ByteBuffer.allocateDirect(json.length + 16);
            storage.put(json).putLong(0x2121212121212121L).clear();
            var input = readOnly ? storage.asReadOnlyBuffer() : storage;
            int limit = json.length + 4;
            input.limit(limit).position(2).mark().position(4);

            body(registry, registry.invokeAsyncFrameScopedDto(id, input, limit + 1, "", "", ""), 400);
            assertEquals(0, endpoint.calls.get(), "Length beyond the input limit must fail before business code");
            body(registry, registry.invokeAsyncFrameScopedDto(id, input, json.length - 2, "", "", ""), 400);
            assertEquals(0, endpoint.calls.get(), "Decoder must not read the complete JSON beyond the declared length");
            var response = registry.invokeAsyncFrameScopedDto(id, input, json.length, "", "", "");
            assertEquals(4, input.position());
            assertEquals(limit, input.limit());
            assertEquals(readOnly, input.isReadOnly());
            input.reset();
            assertEquals(2, input.position());
            storage.put(0, (byte) 0);
            assertEquals("bounded", endpoint.seen.name());
            endpoint.result.complete(endpoint.seen.name());
            assertEquals("\"bounded\"", body(registry, response, 200));
            assertEquals(1, endpoint.calls.get());
        }
    }

    @Test
    void malformedScopedDtoRecoversOnSameThreadAndReusedNativeStorageWithoutReplay() throws Exception {
        var registry = registry();
        var endpoint = new Endpoint();
        int id = register(registry, endpoint, "scoped");
        var input = ByteBuffer.allocateDirect(64);
        byte[] malformed = "{\"name\":\"broken".getBytes(StandardCharsets.UTF_8);
        input.put(malformed).flip().position(2).mark().position(4);
        body(registry, registry.invokeAsyncFrameScopedDto(id, input, malformed.length, "", "", ""), 400);
        assertEquals(0, endpoint.calls.get());
        assertEquals(4, input.position());
        assertEquals(malformed.length, input.limit());
        input.reset();
        assertEquals(2, input.position());

        byte[] valid = "{\"name\":\"recovered\"}".getBytes(StandardCharsets.UTF_8);
        input.clear().put(valid).flip().position(3).mark().position(5);
        var response = registry.invokeAsyncFrameScopedDto(id, input, valid.length, "", "", "");
        assertEquals(5, input.position());
        assertEquals(valid.length, input.limit());
        input.reset();
        assertEquals(3, input.position());
        input.put(0, (byte) 0);
        assertEquals("recovered", endpoint.seen.name());
        endpoint.result.complete(endpoint.seen.name());
        assertEquals("\"recovered\"", body(registry, response, 200));
        assertEquals(1, endpoint.calls.get());
    }

    @Test
    void nestedScopedHandlerCanReuseNativeStorageWithoutChangingEitherDecodedDto() throws Exception {
        var registry = registry();
        var inner = new Endpoint();
        int innerId = register(registry, inner, "scoped");
        inner.result.complete("inner");
        var outer = new ReentrantEndpoint();
        int outerId = registry.registerHandler(outer,
                ReentrantEndpoint.class.getMethod("scoped", ScopedDtoRequest.class),
                ScopedDtoRequest.class, String.class);
        var input = ByteBuffer.allocateDirect(64);
        byte[] outerJson = "{\"name\":\"outer\"}".getBytes(StandardCharsets.UTF_8);
        input.put(outerJson).flip();
        outer.nested = () -> {
            byte[] innerJson = "{\"name\":\"inner\"}".getBytes(StandardCharsets.UTF_8);
            input.clear().put(innerJson).flip().position(2).mark().position(4);
            var nestedResponse = registry.invokeAsyncFrameScopedDto(innerId, input, innerJson.length, "", "", "");
            assertEquals(4, input.position());
            assertEquals(innerJson.length, input.limit());
            input.reset();
            assertEquals(2, input.position());
            assertEquals("\"inner\"", body(registry, nestedResponse, 200));
            input.put(0, (byte) 0);
            assertEquals("outer", outer.seen.name());
            assertEquals("inner", inner.seen.name());
        };
        assertEquals("\"outer\"", body(registry,
                registry.invokeAsyncFrameScopedDto(outerId, input, outerJson.length, "", "", ""), 200));
        assertEquals(1, outer.calls);
        assertEquals(1, inner.calls.get());
    }

    @Test
    void cancellationDoesNotInvalidateIndependentDtoReaderAndCompletesOnce() throws Exception {
        var registry = registry();
        var endpoint = new Endpoint();
        int id = register(registry, endpoint, "scoped");
        var input = input("{\"name\":\"retained-dto\"}");
        var response = registry.invokeAsyncFrameScopedDto(id, input, input.capacity(), "", "", "");
        var completions = new AtomicInteger();
        response.whenComplete((ignored, failure) -> completions.incrementAndGet());
        input.putLong(0, 0);
        assertTrue(endpoint.result.cancel(false));
        assertEquals("retained-dto", endpoint.seen.name());
        assertFalse(endpoint.result.complete("late"));
        body(registry, response, 500);
        assertEquals(1, endpoint.calls.get());
        assertEquals(1, completions.get());
    }

    @Test
    void guardedDirectEntryCopiesBeforeGuardAndPreservesAsyncGuardLifecycle() throws Exception {
        for (boolean cancel : new boolean[]{false, true}) {
            var registry = registry();
            var endpoint = new Endpoint();
            int id = register(registry, endpoint, "scoped");
            var captured = new AtomicReference<byte[]>();
            var before = new AtomicInteger();
            var after = new AtomicInteger();
            registry.attachGuard(id, new RequestGuard() {
                public void before(RequestGuardContext request) { captured.set(request.body()); before.incrementAndGet(); }
                public <T> CompletionStage<T> afterAsync(CompletionStage<T> stage) {
                    return stage.whenComplete((result, failure) -> after.incrementAndGet());
                }
            });
            String json = "{\"name\":\"guarded\"}";
            var input = input(json);
            var response = registry.invokeAsyncFrameScopedDto(id, input, input.capacity(), "", "", "");
            assertEquals(1, before.get());
            assertEquals(0, after.get());
            input.putLong(0, 0);
            assertEquals(json, new String(captured.get(), StandardCharsets.UTF_8));
            assertEquals("guarded", endpoint.seen.name());
            if (cancel) endpoint.result.cancel(false); else endpoint.result.complete(endpoint.seen.name());
            body(registry, response, cancel ? 500 : 200);
            assertEquals(1, after.get());
            assertEquals(1, endpoint.calls.get());
        }
    }

    @Test
    void invalidJsonEmptyAndInvalidLengthsNeverInvokeBusinessOrFallback() throws Exception {
        var registry = registry();
        var endpoint = new Endpoint();
        int id = register(registry, endpoint, "scoped");
        for (String json : List.of("{", "{\"name\":\"\u0000\"}", "{\"name\":\" \"}", "")) {
            var input = input(json);
            body(registry, registry.invokeAsyncFrameScopedDto(id, input, input.capacity(), "", "", ""), 400);
        }
        var input = input("{}");
        for (int length : new int[]{-1, input.capacity() + 1}) {
            body(registry, registry.invokeAsyncFrameScopedDto(id, input, length, "", "", ""), 400);
        }
        body(registry, registry.invokeAsyncFrameScopedDto(id, ByteBuffer.wrap(new byte[2]), 2, "", "", ""), 500);
        assertEquals(0, endpoint.calls.get());
    }

    @Test
    void optionalEmptyDecodesNullAndLegacyRouteCannotEnterScopedCallback() throws Exception {
        var registry = registry();
        var optional = new Endpoint();
        int id = register(registry, optional, "optional");
        var response = registry.invokeAsyncFrameScopedDto(id, null, 0, "", "", "");
        assertNull(optional.seen);
        optional.result.complete("empty");
        assertEquals("\"empty\"", body(registry, response, 200));
        var legacy = new Endpoint();
        int legacyId = register(registry, legacy, "legacy");
        body(registry, registry.invokeAsyncFrameScopedDto(legacyId, input("{}"), 2, "", "", ""), 500);
        assertEquals(0, legacy.calls.get());
        assertEquals(1, optional.calls.get());
    }
}
