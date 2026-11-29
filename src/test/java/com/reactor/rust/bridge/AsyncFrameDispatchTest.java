package com.reactor.rust.bridge;

import com.reactor.rust.annotations.DirectQueryInt;
import com.reactor.rust.annotations.RequestBody;
import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.http.RawResponse;
import com.reactor.rust.http.ResponseEntity;
import com.reactor.rust.json.JsonBodyProducer;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class AsyncFrameDispatchTest {
    public record Body(String value) {}

    static final class Endpoint {
        final CompletableFuture<ResponseEntity<RawResponse>> result = new CompletableFuture<>();
        final AtomicInteger calls = new AtomicInteger();
        Object immediateResult;

        public Object immediate() {
            calls.incrementAndGet();
            return immediateResult;
        }

        public CompletionStage<Object> ready() {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(immediateResult);
        }

        public CompletionStage<ResponseEntity<RawResponse>> pending() {
            calls.incrementAndGet();
            return result;
        }

        @DirectQueryInt("id")
        public CompletionStage<JsonBodyProducer> byId(int id) {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture((out, offset) -> {
                out.put(offset, (byte) ('0' + id / 10));
                out.put(offset + 1, (byte) ('0' + id % 10));
                return 2;
            });
        }

        public CompletionStage<ResponseEntity<RawResponse>> failed() {
            calls.incrementAndGet();
            throw new IllegalArgumentException("invalid request");
        }

        public CompletionStage<ResponseEntity<RawResponse>> scoped(
                @RequestBody(scopedNativeDecode = true, required = false) Body body) {
            calls.incrementAndGet();
            return result;
        }
    }

    static final class Guard implements RequestGuard {
        final AtomicInteger before = new AtomicInteger();
        final AtomicInteger after = new AtomicInteger();
        Throwable failure;
        public void before(RequestGuardContext context) { before.incrementAndGet(); }
        public void after(Throwable error) { failure = error; after.incrementAndGet(); }
        public <T> CompletionStage<T> afterAsync(CompletionStage<T> stage) {
            return stage.whenComplete((value, error) -> after(error));
        }
    }

    @Test void knownRawBodySizeAvoidsTheInitialBufferAndGrowthPass() throws Exception {
        for (boolean wrapped : new boolean[]{false, true}) {
            var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            var endpoint = new Endpoint();
            byte[] body = "x".repeat(48 * 1024).getBytes(StandardCharsets.UTF_8);
            var raw = RawResponse.json(body).header("X-Body", "sized");
            endpoint.immediateResult = wrapped ? ResponseEntity.created(raw) : raw;
            int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("ready"),
                    Void.class, Object.class);
            registry.resetAsyncFramePoolMetrics();
            var frame = registry.invokeAsyncFrame(id, new byte[0], "", "", "").join();
            try {
                assertTrue(frame.isDirect());
                assertEquals(wrapped ? 201 : 200, Short.toUnsignedInt(frame.buffer().getShort(8)));
                assertArrayEquals(body, java.util.Arrays.copyOfRange(
                        frame.toByteArray(), frame.length() - body.length, frame.length()));
                assertTrue(registry.asyncFramePoolDiagnosticsJson().contains("\"miss\":1"));
                assertTrue(registry.asyncFramePoolDiagnosticsJson().contains("\"returned\":0"));
                assertEquals(1, endpoint.calls.get());
            } finally {
                registry.releaseAsyncResponseFrame(frame);
                registry.releaseRetainedBuffers();
            }
        }
    }

    @Test void byteArrayCopyAndBorrowedViewDoNotChangeTheFrame() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            var endpoint = new Endpoint();
            endpoint.immediateResult = direct ? RawResponse.json("{\"id\":42}".getBytes(StandardCharsets.UTF_8))
                    : (JsonBodyProducer) (out, offset) -> { out.put(offset, (byte) '7'); return 1; };
            int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("ready"),
                    Void.class, Object.class);
            var frame = registry.invokeAsyncFrame(id, new byte[0], "", "", "").join();
            try {
                assertEquals(direct, frame.isDirect());
                var view = frame.buffer();
                view.position(7);
                view.limit(9);
                byte[] first = frame.toByteArray();
                assertEquals(7, view.position());
                assertEquals(9, view.limit());
                assertArrayEquals(first, frame.toByteArray());
                assertEquals(0, frame.buffer().position());
                assertEquals(frame.length(), frame.buffer().limit());
            } finally {
                registry.releaseAsyncResponseFrame(frame);
                registry.releaseRetainedBuffers();
            }
        }
    }

    @Test void bufferedNativeFastPathKeepsStatusHeadersAndOffset() throws Exception {
        for (boolean owned : new boolean[]{false, true}) {
            for (boolean wrapped : new boolean[]{false, true}) {
                var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
                var endpoint = new Endpoint();
                var raw = owned ? RawResponse.deferredNativeResponse(42) : RawResponse.nativeResponse(42);
                raw.header("X-Body", "native");
                endpoint.immediateResult = wrapped
                        ? ResponseEntity.created(raw).header("X-Entity", "kept") : raw;
                int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("immediate"),
                        Void.class, Object.class);
                var out = ByteBuffer.allocateDirect(256);
                int written = registry.invokeBuffered(id, out, 7, null, "", "", "");
                assertTrue(written > 18);
                assertEquals(wrapped ? 201 : owned ? 0 : 200, Short.toUnsignedInt(out.getShort(15)));
                assertEquals(42, out.getInt(21));
                int headers = out.getInt(17);
                byte[] bytes = new byte[headers];
                out.position(25);
                out.get(bytes);
                String text = new String(bytes, StandardCharsets.UTF_8);
                assertTrue(text.contains("X-Body: native\n"));
                assertEquals(wrapped, text.contains("X-Entity: kept\n"));
                assertEquals(18 + headers, written);
                assertEquals(1, endpoint.calls.get());
                raw.close();
            }
        }
    }

    @Test void bufferedNativeFastPathRetriesWithoutReinvokingAndReleasesOnAbort() throws Exception {
        var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        var endpoint = new Endpoint();
        int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("immediate"),
                Void.class, Object.class);
        assertTrue(registry.enableBufferedResultRetry(1));
        for (boolean abort : new boolean[]{false, true}) {
            var raw = RawResponse.deferredNativeResponse(43);
            endpoint.immediateResult = ResponseEntity.ok(raw);
            int first = registry.invokeBuffered(id, ByteBuffer.allocateDirect(1), 0, null, "", "", "");
            assertTrue(first < 0);
            assertTrue(raw.ownsNativeResponse());
            if (abort) {
                assertEquals(0, registry.retryBufferedResult(id, null, 0));
                assertFalse(raw.ownsNativeResponse());
            } else {
                var out = ByteBuffer.allocateDirect(128);
                assertEquals(18, registry.retryBufferedResult(id, out, 0));
                assertEquals(0, Short.toUnsignedInt(out.getShort(8)));
                assertEquals(43, out.getInt(14));
                assertTrue(raw.ownsNativeResponse());
                raw.close();
            }
            assertThrows(IllegalStateException.class,
                    () -> registry.retryBufferedResult(id, ByteBuffer.allocateDirect(128), 0));
        }
        assertEquals(2, endpoint.calls.get());
    }

    @Test void bufferedByteResponseStillUsesItsOrdinaryBodyFrame() throws Exception {
        var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        var endpoint = new Endpoint();
        byte[] body = "{\"city\":\"\u0130stanbul\"}".getBytes(StandardCharsets.UTF_8);
        endpoint.immediateResult = ResponseEntity.created(RawResponse.json(body));
        int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("immediate"),
                Void.class, Object.class);
        var out = ByteBuffer.allocateDirect(256);
        int written = registry.invokeBuffered(id, out, 0, null, "", "", "");
        byte[] encoded = new byte[written];
        out.position(0);
        out.get(encoded);
        assertEquals(201, Short.toUnsignedInt(out.getShort(8)));
        assertEquals(body.length, out.getInt(14));
        assertArrayEquals(body, java.util.Arrays.copyOfRange(encoded, written - body.length, written));
        assertEquals(1, endpoint.calls.get());
    }

    @Test void cachedRouteEncoderKeepsItsOwningRegistryForReadyAndDeferredFailures() throws Exception {
        for (boolean ready : new boolean[]{false, true}) {
            for (boolean useSink : new boolean[]{false, true}) {
                for (String owner : new String[]{"first", "second"}) {
                    byte[] expected = ("{\"owner\":\"" + owner + "\"}").getBytes(StandardCharsets.UTF_8);
                    var handlers = ExceptionHandlerRegistry.create();
                    handlers.registerGenerated(new Object(), IllegalArgumentException.class,
                            (bean, error) -> RawResponse.json(expected));
                    var registry = HandlerRegistry.create(handlers);
                    var endpoint = new Endpoint();
                    int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("pending"),
                            Void.class, ResponseEntity.class);
                    var failure = new IllegalArgumentException("business failure");
                    if (ready) endpoint.result.completeExceptionally(failure);
                    var delivered = new AtomicInteger();
                    var frame = new AtomicReference<HandlerRegistry.AsyncResponseFrame>();
                    CompletableFuture<HandlerRegistry.AsyncResponseFrame> future = null;
                    if (useSink) {
                        registry.dispatchAsyncFrame(id, 73, new byte[0], "", "", "",
                                new AsyncResponseCompletions<>((requestId, value, error) -> {
                                    assertEquals(73, requestId);
                                    assertNull(error);
                                    frame.set(value);
                                    delivered.incrementAndGet();
                                }));
                    } else {
                        future = registry.invokeAsyncFrame(id, new byte[0], "", "", "");
                    }
                    if (!ready) endpoint.result.completeExceptionally(failure);
                    if (!useSink) frame.set(future.join());
                    try {
                        byte[] encoded = frame.get().toByteArray();
                        assertArrayEquals(expected, java.util.Arrays.copyOfRange(
                                encoded, encoded.length - expected.length, encoded.length));
                        assertEquals(useSink ? 1 : 0, delivered.get());
                        assertEquals(1, endpoint.calls.get());
                    } finally {
                        registry.releaseAsyncResponseFrame(frame.get());
                    }
                }
            }
        }
    }

    @Test void deferredNativeHandleKeepsStatusAndNoFramePoolAllocation() throws Exception {
        var registry = HandlerRegistry.getInstance();
        var endpoint = new Endpoint();
        int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("pending"), Void.class, ResponseEntity.class);
        var frame = new AtomicReference<HandlerRegistry.AsyncResponseFrame>();
        var delivered = new AtomicInteger();
        var applicationCallback = new AtomicInteger();
        endpoint.result.thenRun(applicationCallback::incrementAndGet);
        registry.resetAsyncFramePoolMetrics();
        registry.dispatchAsyncFrame(id, 101, new byte[0], "", "", "",
                new AsyncResponseCompletions<>((requestId, value, error) -> {
                    assertEquals(101, requestId);
                    assertNull(error);
                    frame.set(value);
                    delivered.incrementAndGet();
                }));
        assertNull(frame.get());
        assertFalse(endpoint.result.isDone());
        assertTrue(endpoint.result.complete(ResponseEntity.created(RawResponse.nativeResponse(42))));
        assertFalse(endpoint.result.complete(ResponseEntity.ok(RawResponse.nativeResponse(43))));
        try {
            assertEquals(42, frame.get().nativeId());
            assertEquals(201, frame.get().nativeStatus());
            assertTrue(registry.asyncFramePoolDiagnosticsJson().contains("\"miss\":0"));
            assertEquals(1, delivered.get());
            assertEquals(1, endpoint.calls.get());
            assertEquals(1, applicationCallback.get());
        } finally {
            registry.releaseAsyncResponseFrame(frame.get());
        }
    }

    @Test void deferredNativePolicyKeepsRegisteredStatusUnlessApplicationOverridesIt() throws Exception {
        for (boolean override : new boolean[]{false, true}) {
            var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            var endpoint = new Endpoint();
            int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("pending"), Void.class, ResponseEntity.class);
            var raw = RawResponse.deferredNativeResponse(42);
            endpoint.result.complete(override ? ResponseEntity.created(raw) : ResponseEntity.ok(raw));
            var frame = registry.invokeAsyncFrame(id, new byte[0], "", "", "").join();
            try {
                assertEquals(42, frame.nativeId());
                assertEquals(override ? 201 : 0, frame.nativeStatus());
            } finally { registry.releaseAsyncResponseFrame(frame); }
        }
    }

    @Test void rawAsyncBodiesUseDirectFramesWithoutChangingStatusHeadersOrBytes() throws Exception {
        for (boolean ready : new boolean[]{false, true}) {
            var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            var endpoint = new Endpoint();
            int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("pending"),
                    Void.class, ResponseEntity.class);
            byte[] body = "{\"city\":\"\u0130stanbul\",\"value\":1}".getBytes(StandardCharsets.UTF_8);
            var response = ResponseEntity.created(RawResponse.json(body)).header("X-Cache-Test", "direct");
            if (ready) endpoint.result.complete(response);
            var future = registry.invokeAsyncFrame(id, new byte[0], "", "", "");
            if (!ready) endpoint.result.complete(response);
            var frame = future.join();
            try {
                assertTrue(frame.buffer().isDirect());
                byte[] encoded = frame.toByteArray();
                assertArrayEquals(body, java.util.Arrays.copyOfRange(
                        encoded, encoded.length - body.length, encoded.length));
                assertTrue(new String(encoded, StandardCharsets.UTF_8).contains("X-Cache-Test"));
            } finally {
                registry.releaseAsyncResponseFrame(frame);
            }
        }
    }

    @Test void guardAndErrorMappingRemainIdenticalToPublicFuturePath() throws Exception {
        for (boolean cancel : new boolean[]{false, true}) {
            var registry = HandlerRegistry.getInstance();
            var endpoint = new Endpoint();
            var guard = new Guard();
            int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("pending"), Void.class, ResponseEntity.class);
            registry.attachGuard(id, guard);
            var frame = new AtomicReference<HandlerRegistry.AsyncResponseFrame>();
            registry.dispatchAsyncFrame(id, 1, new byte[0], "", "", "",
                    new AsyncResponseCompletions<>((requestId, value, error) -> {
                        assertNull(error);
                        frame.set(value);
                    }));
            assertEquals(1, guard.before.get());
            assertEquals(0, guard.after.get());
            var error = new IllegalStateException("business failure");
            if (cancel) endpoint.result.cancel(false); else endpoint.result.completeExceptionally(error);
            try {
                assertNotNull(frame.get());
                assertEquals(1, guard.after.get());
                assertNotNull(guard.failure);
                var legacy = registry.invokeAsyncFrame(id, new byte[0], "", "", "").join();
                try { assertArrayEquals(legacy.toByteArray(), frame.get().toByteArray()); }
                finally { registry.releaseAsyncResponseFrame(legacy); }
            } finally { registry.releaseAsyncResponseFrame(frame.get()); }
        }
    }

    @Test void directQueryAndSynchronousFailureReachTheirSink() throws Exception {
        var registry = HandlerRegistry.getInstance();
        var endpoint = new Endpoint();
        int queryId = registry.registerHandler(endpoint, Endpoint.class.getMethod("byId", int.class), Void.class, JsonBodyProducer.class);
        var frame = new AtomicReference<HandlerRegistry.AsyncResponseFrame>();
        var completion = new AsyncResponseCompletions<HandlerRegistry.AsyncResponseFrame>((id, value, error) -> {
            assertNull(error);
            frame.set(value);
        });
        registry.dispatchAsyncFrameQueryInt(queryId, 1, 47, completion);
        var queryLegacy = registry.invokeAsyncFrameQueryInt(queryId, 47).join();
        try {
            assertArrayEquals(queryLegacy.toByteArray(), frame.get().toByteArray());
            byte[] bytes = frame.get().toByteArray();
            assertEquals('4', bytes[bytes.length - 2]);
            assertEquals('7', bytes[bytes.length - 1]);
        } finally {
            registry.releaseAsyncResponseFrame(queryLegacy);
            registry.releaseAsyncResponseFrame(frame.get());
        }
        int failureId = registry.registerHandler(endpoint, Endpoint.class.getMethod("failed"), Void.class, ResponseEntity.class);
        registry.dispatchAsyncFrame(failureId, 2, new byte[0], "", "", "", completion);
        var legacy = registry.invokeAsyncFrame(failureId, new byte[0], "", "", "").join();
        try { assertArrayEquals(legacy.toByteArray(), frame.get().toByteArray()); }
        finally {
            registry.releaseAsyncResponseFrame(legacy);
            registry.releaseAsyncResponseFrame(frame.get());
        }
    }

    @Test void scopedDispatchPreservesDeferredCompletionAndInputValidation() throws Exception {
        var registry = HandlerRegistry.getInstance();
        var endpoint = new Endpoint();
        int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("scoped", Body.class),
                Body.class, ResponseEntity.class);
        var frame = new AtomicReference<HandlerRegistry.AsyncResponseFrame>();
        var delivered = new AtomicInteger();
        var completion = new AsyncResponseCompletions<HandlerRegistry.AsyncResponseFrame>((requestId, value, error) -> {
            assertNull(error);
            frame.set(value);
            delivered.incrementAndGet();
        });
        registry.dispatchAsyncFrameScopedDto(id, 1, ByteBuffer.allocateDirect(0), 0, "", "", "", completion);
        assertNull(frame.get());
        assertEquals(1, endpoint.calls.get());
        endpoint.result.complete(ResponseEntity.ok(RawResponse.nativeResponse(48)));
        try {
            assertEquals(48, frame.get().nativeId());
            assertEquals(1, delivered.get());
        } finally { registry.releaseAsyncResponseFrame(frame.get()); }

        registry.dispatchAsyncFrameScopedDto(id, 2, ByteBuffer.allocate(1), 1, "", "", "", completion);
        var legacy = registry.invokeAsyncFrameScopedDto(id, ByteBuffer.allocate(1), 1, "", "", "").join();
        try {
            assertArrayEquals(legacy.toByteArray(), frame.get().toByteArray());
            assertEquals(1, endpoint.calls.get());
            assertEquals(2, delivered.get());
        } finally {
            registry.releaseAsyncResponseFrame(legacy);
            registry.releaseAsyncResponseFrame(frame.get());
        }
    }
}
