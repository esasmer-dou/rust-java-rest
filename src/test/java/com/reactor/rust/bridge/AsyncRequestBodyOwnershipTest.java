package com.reactor.rust.bridge;

import com.reactor.rust.annotations.RequestBody;
import com.reactor.rust.exception.BadRequestException;
import com.reactor.rust.exception.HttpErrorMapper;
import com.reactor.rust.json.JsonBodyProducer;
import com.reactor.rust.json.JsonBufferWriter;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class AsyncRequestBodyOwnershipTest {
    static final class Endpoint {
        public CompletionStage<?> buffer(@RequestBody ByteBuffer body) { return null; }
        public CompletionStage<?> retained(@RequestBody(maxRetainedBytes = 8) ByteBuffer body) { return null; }
        public CompletionStage<?> optional(@RequestBody(required = false) ByteBuffer body) { return null; }
        public CompletionStage<?> bytes(@RequestBody byte[] body) { return null; }
        public CompletionStage<?> text(@RequestBody String body) { return null; }
    }

    @Test
    void directAsyncBufferWithoutOwnershipOptInFailsBeforeBusinessInvocation() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        CompiledRouteInvoker invoker = compile("buffer", ByteBuffer.class, body -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(body);
        });
        ByteBuffer input = ByteBuffer.allocateDirect(8).putLong(42).position(2).mark();
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> invoker.invokeDirect(input, 8, null, null));
        assertTrue(error.getMessage().contains("native borrowing is unsupported"));
        assertEquals(500, HttpErrorMapper.map(error).status());
        assertEquals(0, calls.get());
        input.reset();
        assertEquals(2, input.position());
        assertEquals(8, input.limit());
    }

    @Test
    void directAsyncCopySurvivesCancellationWhileIndependentWorkStillReadsBody() throws Throwable {
        String expected = "a\u00e7\ud83d\ude80!";
        byte[] utf8 = expected.getBytes(StandardCharsets.UTF_8);
        assertEquals(8, utf8.length);
        for (boolean cancel : new boolean[]{false, true}) {
            AtomicInteger calls = new AtomicInteger();
            AtomicInteger completions = new AtomicInteger();
            AtomicReference<String> lateRead = new AtomicReference<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicReference<ByteBuffer> retained = new AtomicReference<>();
            CompletableFuture<Void> independentWork = new CompletableFuture<>();
            CompletableFuture<String> result = new CompletableFuture<>();
            CompiledRouteInvoker invoker = compile("retained", ByteBuffer.class, value -> {
                calls.incrementAndGet();
                ByteBuffer body = (ByteBuffer) value;
                retained.set(body);
                independentWork.thenRun(() -> {
                    String text = StandardCharsets.UTF_8.decode(body.duplicate()).toString();
                    lateRead.set(text);
                    result.complete(text);
                });
                return result;
            });
            ByteBuffer nativeInput = ByteBuffer.allocateDirect(16);
            nativeInput.put(utf8).putLong(99).position(3).limit(12).mark();
            assertSame(result, invoker.invokeDirect(nativeInput, utf8.length, null, null));
            new AsyncResponseCompletions<String>((id, frame, error) -> {
                assertEquals(11, id);
                completions.incrementAndGet();
                failure.set(error);
                if (!cancel) assertEquals(expected, frame);
            }).observe(11, result);
            assertFalse(retained.get().isDirect());
            assertTrue(retained.get().isReadOnly());
            assertEquals(8, retained.get().clear().capacity());
            assertThrows(ReadOnlyBufferException.class, () -> retained.get().put(0, (byte) 0));
            nativeInput.reset();
            assertEquals(3, nativeInput.position());
            assertEquals(12, nativeInput.limit());
            nativeInput.putLong(0, 0);
            if (cancel) assertTrue(result.cancel(false));
            assertTrue(independentWork.complete(null));
            assertEquals(expected, lateRead.get(), "Cancellation did not stop independent application work");
            if (cancel) assertInstanceOf(CancellationException.class, failure.get());
            else assertEquals(expected, result.join());
            assertFalse(independentWork.complete(null));
            assertFalse(result.complete("duplicate"));
            assertEquals(1, calls.get());
            assertEquals(1, completions.get());
        }
    }

    @Test
    void lateHeapBodyCompletionIsForwardedOnceWithoutBusinessReplay() throws Throwable {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger completions = new AtomicInteger();
        AtomicReference<ByteBuffer> body = new AtomicReference<>();
        CompletableFuture<String> result = new CompletableFuture<>();
        CompiledRouteInvoker invoker = compile("buffer", ByteBuffer.class, value -> {
            calls.incrementAndGet();
            body.set((ByteBuffer) value);
            return result;
        });
        byte[] owned = "late".getBytes(StandardCharsets.UTF_8);
        assertSame(result, invoker.invoke(owned, null, null));
        // HTTP expiry is native-owned; this unit test covers the Java late-completion boundary only.
        new AsyncResponseCompletions<String>((id, frame, error) -> {
            assertEquals(19, id);
            assertNull(error);
            assertEquals("late", frame);
            completions.incrementAndGet();
        }).observe(19, result);
        assertSame(owned, body.get().array());
        assertFalse(body.get().isDirect());
        assertFalse(body.get().isReadOnly());
        assertTrue(result.complete(StandardCharsets.UTF_8.decode(body.get()).toString()));
        assertFalse(result.complete("duplicate"));
        assertEquals(1, completions.get());
        assertEquals(1, calls.get());
    }

    @Test
    void directAsyncCopyCanFeedDeferredProducerRetryWithoutBusinessReplay() throws Throwable {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        CompletableFuture<Void> gate = new CompletableFuture<>();
        CompiledRouteInvoker invoker = compile("retained", ByteBuffer.class, value -> {
            calls.incrementAndGet();
            ByteBuffer body = (ByteBuffer) value;
            return gate.thenApply(ignored -> (JsonBodyProducer) (out, offset) -> {
                writes.incrementAndGet();
                JsonBufferWriter writer = JsonBufferWriter.reusable(out, offset);
                writer.beginObject().fieldString("body",
                        StandardCharsets.UTF_8.decode(body.duplicate()).toString()).endObject();
                return writer.result();
            });
        });
        ByteBuffer input = ByteBuffer.allocateDirect(8).put("retained".getBytes(StandardCharsets.UTF_8));
        CompletionStage<?> result = (CompletionStage<?>) invoker.invokeDirect(input, 8, null, null);
        input.putLong(0, 0);
        gate.complete(null);
        JsonBodyProducer producer = (JsonBodyProducer) result.toCompletableFuture().join();
        ByteBuffer small = ByteBuffer.allocateDirect(2);
        int required = -producer.write(small, 0);
        assertTrue(required > small.capacity());
        ByteBuffer large = ByteBuffer.allocateDirect(required);
        assertEquals(required, producer.write(large, 0));
        assertEquals("{\"body\":\"retained\"}", StandardCharsets.UTF_8.decode(large).toString());
        assertEquals(1, calls.get());
        assertEquals(2, writes.get());
    }

    @Test
    void heapOptInReusesOwnedPayloadWhileDirectCopyChecksExactBoundBeforeInvocation() throws Throwable {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<ByteBuffer> body = new AtomicReference<>();
        CompiledRouteInvoker invoker = compile("retained", ByteBuffer.class, value -> {
            calls.incrementAndGet();
            body.set((ByteBuffer) value);
            return CompletableFuture.completedFuture(value);
        });
        byte[] owned = new byte[8];
        invoker.invoke(owned, null, null);
        owned[0] = 42; // Controlled mutation proves the existing JNI-owned array is not copied again.
        assertEquals(42, body.get().get(0));
        assertTrue(body.get().isReadOnly());
        BadRequestException heap = assertThrows(BadRequestException.class,
                () -> invoker.invoke(new byte[9], null, null));
        BadRequestException direct = assertThrows(BadRequestException.class,
                () -> invoker.invokeDirect(ByteBuffer.allocateDirect(9), 9, null, null));
        assertEquals(heap.getMessage(), direct.getMessage());
        assertEquals(400, HttpErrorMapper.map(direct).status());
        assertEquals(1, calls.get());
    }

    @Test
    void directAsyncByteArrayKeepsLegacyCopyAndOwnedHeapIdentity() throws Throwable {
        CompiledRouteInvoker invoker = compile("bytes", byte[].class, CompletableFuture::completedFuture);
        byte[] owned = {1, 2, 3};
        assertSame(owned, ((CompletionStage<?>) invoker.invoke(owned, null, null)).toCompletableFuture().join());
        ByteBuffer input = ByteBuffer.allocateDirect(8).put(owned);
        byte[] copied = (byte[]) ((CompletionStage<?>) invoker.invokeDirect(input, 3, null, null))
                .toCompletableFuture().join();
        input.put(0, (byte) 9);
        assertArrayEquals(owned, copied);
    }

    @Test
    void requiredOptionalAndInvalidDirectLengthsPrecedeAsyncBorrowRejection() throws Throwable {
        CompiledRouteInvoker required = compile("buffer", ByteBuffer.class, CompletableFuture::completedFuture);
        BadRequestException heap = assertThrows(BadRequestException.class,
                () -> required.invoke(new byte[0], null, null));
        BadRequestException direct = assertThrows(BadRequestException.class,
                () -> required.invokeDirect(null, 0, null, null));
        assertEquals(heap.getMessage(), direct.getMessage());
        CompiledRouteInvoker optional = compile("optional", ByteBuffer.class, CompletableFuture::completedFuture);
        assertNull(((CompletionStage<?>) optional.invokeDirect(null, 0, null, null))
                .toCompletableFuture().join());
        assertThrows(BadRequestException.class, () -> optional.invokeDirect(null, 1, null, null));
        ByteBuffer limited = ByteBuffer.allocateDirect(8).limit(4);
        for (int length : new int[]{-1, 5, Integer.MAX_VALUE}) {
            assertThrows(BadRequestException.class, () -> optional.invokeDirect(limited, length, null, null));
        }
    }

    @Test
    void asyncDirectDecodeUsesOnlyDeclaredUtf8PrefixAndRejectsMalformedInputBeforeBusiness() throws Throwable {
        AtomicInteger calls = new AtomicInteger();
        CompiledRouteInvoker invoker = compile("text", String.class, value -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(value);
        });
        String text = "\u00e7\u011f\u0131\u015f\ud83d\ude80";
        byte[] json = ("\"" + text + "\"").getBytes(StandardCharsets.UTF_8);
        ByteBuffer input = ByteBuffer.allocateDirect(json.length + 1).put(json).put((byte) 'x').position(2);
        assertEquals(text, ((CompletionStage<?>) invoker.invokeDirect(input, json.length, null, null))
                .toCompletableFuture().join());
        assertEquals(2, input.position());
        for (byte[] malformed : new byte[][]{{'"'}, {'"', (byte) 0xc3, '"'}}) {
            BadRequestException heap = assertThrows(BadRequestException.class,
                    () -> invoker.invoke(malformed, null, null));
            ByteBuffer nativeInput = ByteBuffer.allocateDirect(malformed.length).put(malformed);
            BadRequestException direct = assertThrows(BadRequestException.class,
                    () -> invoker.invokeDirect(nativeInput, malformed.length, null, null));
            assertEquals(heap.getMessage(), direct.getMessage());
            assertEquals(400, HttpErrorMapper.map(direct).status());
        }
        assertEquals(1, calls.get());
    }

    private static CompiledRouteInvoker compile(String name, Class<?> type, Function<Object, Object> call)
            throws Exception {
        var method = Endpoint.class.getMethod(name, type);
        MethodMetadata metadata = MethodMetadata.getOrCreate(method, type, Object.class);
        assertTrue(metadata.isAsync);
        return CompiledRouteInvoker.compile(null, metadata, new Endpoint(), new GeneratedRouteInvoker() {
            public int arity() { return 1; }
            public Object invoke1(Object bean, Object body) { return call.apply(body); }
        });
    }
}
