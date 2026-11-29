package com.reactor.rust.bridge;

import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.http.ResponseEntity;
import com.reactor.rust.http.JsonProducerResponse;
import com.reactor.rust.http.HttpStatus;
import com.reactor.rust.json.ManagedJsonBodyProducer;
import com.reactor.rust.json.NativeJsonPlan;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "rust.json.plan.nativeTests", matches = "true")
class NativeJsonPlanResponseLifecycleTest {
    public static final class NativeHandler {
        final NativeJsonPlan plan = NativeJsonPlan.register(
                new NativeJsonPlan.Field("id", NativeJsonPlan.Kind.LONG),
                new NativeJsonPlan.Field("name", NativeJsonPlan.Kind.STRING));
        // UTF-16 packet fits 16 KiB; escaped JSON exceeds the initial 16 KiB frame.
        final String name = "\u0130\u0001".repeat(3000);
        ManagedJsonBodyProducer body;
        int calls;

        public ResponseEntity<?> get() {
            calls++;
            body = plan.pack(values -> values.putLong(42).putString(name));
            return ResponseEntity.ok(body);
        }

        public CompletableFuture<ResponseEntity<?>> async() {
            return CompletableFuture.completedFuture(get());
        }

        public CompletableFuture<Optional<ResponseEntity<?>>> optional() {
            return CompletableFuture.completedFuture(Optional.of(get()));
        }

        public CompletableFuture<JsonProducerResponse> wrapped() {
            get();
            return CompletableFuture.completedFuture(JsonProducerResponse.ok(body));
        }

        public CompletableFuture<ResponseEntity<?>> failure() {
            return CompletableFuture.failedFuture(new IllegalArgumentException("mapped failure"));
        }
    }

    @Test
    void bareNativeBodySurvivesFrameworkRetryAndClosesOnCompletionOrAbort() throws Exception {
        for (boolean abort : new boolean[]{false, true}) {
            var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            registry.enableBufferedResultRetry(1);
            var handler = new NativeHandler();
            int id = registry.registerHandler(handler, NativeHandler.class.getMethod("get"), Void.class, Void.class);
            int first = registry.invokeBuffered(id, ByteBuffer.allocateDirect(128), 0, null, "", "", "");
            assertTrue(first < -(1 << 30));
            if (abort) {
                assertEquals(0, registry.retryBufferedResult(id, null, 0));
            } else {
                var frame = ByteBuffer.allocateDirect(-first & ~(1 << 30));
                assertEquals(frame.capacity(), registry.retryBufferedResult(id, frame, 0));
                assertBody(frame, handler.name);
            }
            assertEquals(1, handler.calls, "Capacity retry must not replay business logic");
            assertThrows(IllegalStateException.class, () -> handler.body.write(ByteBuffer.allocateDirect(16384), 0));
            handler.body.close();
        }
    }

    @Test
    void asynchronousResponseEntityReleasesBareNativeBodyAfterCapacityGrowth() throws Exception {
        for (String method : new String[]{"async", "optional", "wrapped"}) {
            var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            var handler = new NativeHandler();
            int id = registry.registerHandler(handler, NativeHandler.class.getMethod(method), Void.class, Void.class);
            var frame = registry.invokeAsyncFrame(id, null, "", "", "").join();
            try {
                assertTrue(frame.buffer().isDirect());
                assertTrue(frame.length() > 16384);
                assertBody(frame.buffer(), handler.name);
                assertEquals(1, handler.calls);
                assertThrows(IllegalStateException.class, () -> handler.body.write(ByteBuffer.allocateDirect(16384), 0));
            } finally {
                registry.releaseAsyncResponseFrame(frame);
                registry.releaseRetainedBuffers();
            }
        }
    }

    @Test
    void mappedAsyncErrorUsesDirectFrameAndReleasesNativeBody() throws Exception {
        var handler = new NativeHandler();
        var errors = ExceptionHandlerRegistry.create();
        errors.registerGenerated(new Object(), IllegalArgumentException.class, (owner, error) -> {
            handler.get();
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE, handler.body);
        });
        var registry = HandlerRegistry.create(errors);
        int id = registry.registerHandler(handler, NativeHandler.class.getMethod("failure"), Void.class, Void.class);
        var frame = registry.invokeAsyncFrame(id, null, "", "", "").join();
        try {
            assertEquals(503, frame.buffer().getShort(8));
            assertTrue(frame.buffer().isDirect());
            assertTrue(frame.length() > 16384);
            assertEquals(1, handler.calls);
            assertThrows(IllegalStateException.class, () -> handler.body.write(ByteBuffer.allocateDirect(32768), 0));
        } finally {
            registry.releaseAsyncResponseFrame(frame);
            registry.releaseRetainedBuffers();
        }
    }

    private static void assertBody(ByteBuffer frame, String name) {
        assertEquals(200, frame.getShort(8));
        int headersLength = frame.getInt(10);
        byte[] headers = new byte[headersLength];
        frame.get(18, headers);
        assertTrue(new String(headers, StandardCharsets.UTF_8).contains("application/json"));
        byte[] body = new byte[frame.getInt(14)];
        frame.get(18 + headersLength, body);
        assertEquals("{\"id\":42,\"name\":\"" + name.replace("\u0001", "\\u0001") + "\"}",
                new String(body, StandardCharsets.UTF_8));
    }
}
