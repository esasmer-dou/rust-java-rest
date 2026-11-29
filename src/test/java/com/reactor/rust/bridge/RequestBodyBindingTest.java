package com.reactor.rust.bridge;

import com.reactor.rust.annotations.RequestBody;
import com.reactor.rust.exception.BadRequestException;
import com.reactor.rust.exception.HttpErrorMapper;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class RequestBodyBindingTest {
    static final class Endpoint {
        public Object borrowed(@RequestBody ByteBuffer body) { return body; }
        public Object retained(@RequestBody(maxRetainedBytes = 8) ByteBuffer body) { return body; }
        public Object optional(@RequestBody(required = false) ByteBuffer body) { return body; }
        public Object bytes(@RequestBody byte[] body) { return body; }
        public Object text(@RequestBody String body) { return body; }
        public CompletionStage<String> async(@RequestBody ByteBuffer body) { return null; }
        public Object invalid(@RequestBody(maxRetainedBytes = 1) String body) { return body; }
        public Object negative(@RequestBody(maxRetainedBytes = -1) ByteBuffer body) { return body; }
    }

    @Test
    void syncBorrowIsReadOnlyCapacityBoundedAndDoesNotCopyOrChangeInputView() throws Throwable {
        ByteBuffer input = ByteBuffer.allocateDirect(16);
        input.put(new byte[]{1, 2, 3, 4}).position(2).limit(12).mark();
        ByteBuffer body = (ByteBuffer) compile("borrowed", ByteBuffer.class, Function.identity())
                .invokeDirect(input, 4, null, null);
        assertTrue(body.isDirect());
        assertTrue(body.isReadOnly());
        assertEquals(0, body.position());
        assertEquals(4, body.capacity());
        body.clear();
        assertEquals(4, body.limit());
        assertThrows(IndexOutOfBoundsException.class, () -> body.get(4));
        assertThrows(ReadOnlyBufferException.class, () -> body.put(0, (byte) 9));
        input.put(0, (byte) 7);
        assertEquals(7, body.get(0)); // Alias proves the default does not copy payloads.
        input.reset();
        assertEquals(2, input.position());
        assertEquals(12, input.limit());
    }

    @Test
    void copyOnRetainSurvivesNativeInputReuseAndChecksBoundBeforeInvocation() throws Throwable {
        AtomicReference<Object> seen = new AtomicReference<>();
        CompiledRouteInvoker invoker = compile("retained", ByteBuffer.class, value -> {
            seen.set(value);
            return value;
        });
        ByteBuffer input = ByteBuffer.allocateDirect(16);
        input.put("retained".getBytes(StandardCharsets.UTF_8));
        ByteBuffer retained = (ByteBuffer) invoker.invokeDirect(input, 8, null, null);
        assertFalse(retained.isDirect());
        assertTrue(retained.isReadOnly());
        input.putLong(0, 0L);
        assertEquals("retained", StandardCharsets.UTF_8.decode(retained).toString());
        seen.set(null);
        BadRequestException direct = assertThrows(BadRequestException.class,
                () -> invoker.invokeDirect(input, 9, null, null));
        BadRequestException heap = assertThrows(BadRequestException.class,
                () -> invoker.invoke(new byte[9], null, null));
        assertEquals(direct.getMessage(), heap.getMessage());
        assertEquals(400, HttpErrorMapper.map(direct).status());
        assertNull(seen.get());
    }

    @Test
    void completionStageRetainsJavaOwnedBodyWithoutAnotherPayloadCopy() throws Throwable {
        CompletableFuture<Void> gate = new CompletableFuture<>();
        AtomicReference<ByteBuffer> seen = new AtomicReference<>();
        CompiledRouteInvoker invoker = compile("async", ByteBuffer.class, value -> {
            ByteBuffer body = (ByteBuffer) value;
            seen.set(body);
            return gate.thenApply(ignored -> StandardCharsets.UTF_8.decode(body).toString());
        });
        byte[] owned = "safe".getBytes(StandardCharsets.UTF_8);
        CompletionStage<?> result = (CompletionStage<?>) invoker.invoke(owned, null, null);
        assertFalse(result.toCompletableFuture().isDone());
        assertFalse(seen.get().isDirect());
        assertFalse(seen.get().isReadOnly());
        // JNI transfers this array to Java. This controlled mutation only proves no second copy.
        owned[0] = 'S';
        gate.complete(null);
        assertEquals("Safe", result.toCompletableFuture().join());
    }

    @Test
    void cancellationAndExceptionalLateCompletionCannotInvalidateJavaBody() throws Throwable {
        for (boolean cancelled : new boolean[]{false, true}) {
            CompletableFuture<Void> gate = new CompletableFuture<>();
            AtomicReference<ByteBuffer> seen = new AtomicReference<>();
            CompiledRouteInvoker invoker = compile("async", ByteBuffer.class, value -> {
                seen.set((ByteBuffer) value);
                return gate.thenApply(ignored -> seen.get().get(0));
            });
            CompletionStage<?> result = (CompletionStage<?>) invoker.invoke(new byte[]{42}, null, null);
            if (cancelled) result.toCompletableFuture().cancel(false);
            gate.completeExceptionally(new IllegalStateException("late failure"));
            assertTrue(result.toCompletableFuture().isCompletedExceptionally());
            assertEquals(42, seen.get().get(0));
        }
    }

    @Test
    void javaOwnedRetainedBufferIsReusedAndByteArrayBindingCopiesOnlyNativeInput() throws Throwable {
        byte[] bytes = {1, 2, 3};
        ByteBuffer retained = (ByteBuffer) compile("retained", ByteBuffer.class, Function.identity())
                .invoke(bytes, null, null);
        bytes[0] = 4;
        assertEquals(4, retained.get(0));
        CompiledRouteInvoker invoker = compile("bytes", byte[].class, Function.identity());
        assertSame(bytes, invoker.invoke(bytes, null, null));
        ByteBuffer input = ByteBuffer.allocateDirect(8).put(bytes);
        byte[] copied = (byte[]) invoker.invokeDirect(input, bytes.length, null, null);
        input.put(0, (byte) 9);
        assertArrayEquals(new byte[]{4, 2, 3}, copied);
        Object[] legacy = ParameterResolver.resolveParameters(
                Endpoint.class.getMethod("bytes", byte[].class), bytes, "", "", "");
        assertSame(bytes, legacy[0]);
        Object[] legacyBuffer = ParameterResolver.resolveParameters(
                Endpoint.class.getMethod("retained", ByteBuffer.class), bytes, "", "", "");
        assertTrue(((ByteBuffer) legacyBuffer[0]).isReadOnly());
    }

    @Test
    void requiredOptionalAndInvalidLengthsHaveIdenticalBindingFailures() throws Throwable {
        CompiledRouteInvoker optional = compile("optional", ByteBuffer.class, Function.identity());
        assertNull(optional.invoke(null, null, null));
        assertNull(optional.invoke(new byte[0], null, null));
        assertNull(optional.invokeDirect(null, 0, null, null));
        for (String method : new String[]{"borrowed", "bytes", "text"}) {
            Class<?> type = method.equals("bytes") ? byte[].class
                    : method.equals("text") ? String.class : ByteBuffer.class;
            CompiledRouteInvoker required = compile(method, type, Function.identity());
            BadRequestException heap = assertThrows(BadRequestException.class,
                    () -> required.invoke(new byte[0], null, null));
            BadRequestException direct = assertThrows(BadRequestException.class,
                    () -> required.invokeDirect(null, 0, null, null));
            assertEquals(heap.getMessage(), direct.getMessage());
        }
        assertThrows(BadRequestException.class, () -> optional.invokeDirect(null, 1, null, null));
        assertThrows(BadRequestException.class, () -> optional.invokeDirect(null, -1, null, null));
        ByteBuffer input = ByteBuffer.allocateDirect(8).limit(4);
        for (int length : new int[]{-1, 5, 9, Integer.MAX_VALUE}) {
            assertThrows(BadRequestException.class,
                    () -> optional.invokeDirect(input, length, null, null));
        }
    }

    @Test
    void jsonDecodeIsBoundedAndPreservesUtf8AndMalformedErrorParity() throws Throwable {
        CompiledRouteInvoker invoker = compile("text", String.class, Function.identity());
        String value = "\u00e7\u011f\u0131\u015f\u00f6\u00fc\ud83d\ude80";
        byte[] json = ("\"" + value + "\"").getBytes(StandardCharsets.UTF_8);
        ByteBuffer direct = ByteBuffer.allocateDirect(json.length + 3);
        direct.put(json).put(new byte[]{'b', 'a', 'd'}).position(1);
        assertEquals(value, invoker.invoke(json, null, null));
        assertEquals(value, invoker.invokeDirect(direct, json.length, null, null));
        assertEquals(1, direct.position());
        for (byte[] invalid : new byte[][]{{'"'}, {'"', (byte) 0xc3, '"'}}) {
            ByteBuffer malformed = ByteBuffer.allocateDirect(invalid.length).put(invalid);
            BadRequestException heap = assertThrows(BadRequestException.class,
                    () -> invoker.invoke(invalid, null, null));
            BadRequestException nativeBody = assertThrows(BadRequestException.class,
                    () -> invoker.invokeDirect(malformed, invalid.length, null, null));
            assertEquals(heap.getMessage(), nativeBody.getMessage());
            assertEquals(400, HttpErrorMapper.map(nativeBody).status());
        }
    }

    @Test
    void invalidRetentionOptionsFailAtStartupWithoutInvokingBusinessCode() {
        assertThrows(IllegalArgumentException.class,
                () -> compile("invalid", String.class, Function.identity()));
        assertThrows(IllegalArgumentException.class,
                () -> compile("negative", ByteBuffer.class, Function.identity()));
    }

    private static CompiledRouteInvoker compile(String name, Class<?> type, Function<Object, Object> call)
            throws Exception {
        var method = Endpoint.class.getMethod(name, type);
        MethodMetadata metadata = MethodMetadata.getOrCreate(method, type, Object.class);
        return CompiledRouteInvoker.compile(null, metadata, new Endpoint(), new GeneratedRouteInvoker() {
            public int arity() { return 1; }
            public Object invoke1(Object bean, Object body) { return call.apply(body); }
        });
    }
}
