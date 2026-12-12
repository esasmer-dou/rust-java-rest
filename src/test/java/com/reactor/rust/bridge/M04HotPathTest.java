package com.reactor.rust.bridge;

import com.reactor.rust.annotations.CookieValue;
import com.reactor.rust.annotations.DirectQueryBoolean;
import com.reactor.rust.annotations.DirectQueryDouble;
import com.reactor.rust.annotations.DirectQueryInt;
import com.reactor.rust.annotations.DirectQueryLong;
import com.reactor.rust.annotations.DirectQueryShort;
import com.reactor.rust.annotations.HeaderParam;
import com.reactor.rust.annotations.PathVariable;
import com.reactor.rust.annotations.RequestBody;
import com.reactor.rust.annotations.RequestParam;
import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.json.DslJsonService;
import com.reactor.rust.json.JsonBodyProducer;
import com.reactor.rust.json.JsonBufferWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class M04HotPathTest {

    @AfterEach
    void tearDown() {
        GeneratedRouteInvokers.releaseStartupMetadata();
    }

    static final class MultiParamController {
        public String binaryUnboxed(
                @PathVariable("id") long id,
                @RequestParam("tenant") String tenant,
                @RequestParam(value = "limit", defaultValue = "25") int limit,
                @RequestParam(value = "rank", defaultValue = "7") short rank,
                @RequestParam(value = "active", defaultValue = "false") boolean active,
                @HeaderParam(value = "X-Trace", required = false) String trace
        ) {
            return id + "|" + tenant + "|" + limit + "|" + rank + "|" + active + "|" + trace;
        }

        public String twoCookies(
                @CookieValue("a") String a,
                @CookieValue("b") String b
        ) {
            return a + "+" + b;
        }

        public String postBody(
                @PathVariable("id") long id,
                @RequestBody String payload
        ) {
            return id + ":" + payload;
        }

        @DirectQueryInt("n")
        public int directInt(ByteBuffer out, int offset, int n) {
            return JsonBufferWriter.reusableStaged(out, offset).beginObject().fieldInt("n", n).endObject().result();
        }

        @DirectQueryLong("n")
        public int directLong(ByteBuffer out, int offset, long n) {
            return JsonBufferWriter.reusableStaged(out, offset).beginObject().fieldLong("n", n).endObject().result();
        }

        @DirectQueryBoolean("b")
        public int directBool(ByteBuffer out, int offset, boolean b) {
            return JsonBufferWriter.reusableStaged(out, offset).beginObject().fieldBoolean("b", b).endObject().result();
        }

        @DirectQueryDouble("d")
        public int directDouble(ByteBuffer out, int offset, double d) {
            return JsonBufferWriter.reusableStaged(out, offset).beginObject().fieldDouble("d", d).endObject().result();
        }

        @DirectQueryShort("s")
        public int directShort(ByteBuffer out, int offset, short s) {
            return JsonBufferWriter.reusableStaged(out, offset).beginObject().fieldInt("s", s).endObject().result();
        }

        public int bodyless(ByteBuffer out, int offset) {
            return JsonBufferWriter.reusableStaged(out, offset).beginObject().fieldString("ok", "yes").endObject().result();
        }

        @DirectQueryInt("n")
        public CompletableFuture<JsonBodyProducer> asyncScalarInt(int n) {
            JsonBodyProducer body = (out, off) ->
                    JsonBufferWriter.reusableStaged(out, off).beginObject().fieldInt("async", n).endObject().result();
            return CompletableFuture.completedFuture(body);
        }
    }

    @Test
    void generatedBinaryArgumentsUnboxesPrimitivesHandlesUtf8AndDefaults() throws Exception {
        Method method = MultiParamController.class.getMethod(
                "binaryUnboxed", long.class, String.class, int.class, short.class, boolean.class, String.class);
        GeneratedRouteInvokers.register(
                MultiParamController.class,
                "binaryUnboxed",
                new Class<?>[]{long.class, String.class, int.class, short.class, boolean.class, String.class},
                new GeneratedRouteInvoker() {
                    @Override
                    public int arity() {
                        return 6;
                    }

                    @Override
                    public Object invoke6(Object bean, Object a0, Object a1, Object a2, Object a3, Object a4, Object a5) {
                        throw new AssertionError("Should use invokeBinary fast path");
                    }

                    @Override
                    public boolean supportsBinaryArguments() {
                        return true;
                    }

                    @Override
                    public Object invokeBinary(Object bean, BinaryArguments args) {
                        return ((MultiParamController) bean).binaryUnboxed(
                                args.longArg(0),
                                args.stringArg(1),
                                args.intArg(2),
                                args.shortArg(3),
                                args.booleanArg(4),
                                args.stringArg(5));
                    }
                },
                new GeneratedRouteMetadata("GET", "/items/{id}", Void.class, String.class, 0L, 4096L));

        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        int id = registry.registerHandler(new MultiParamController(), method, Void.class, String.class);
        registry.freeze();

        // ASCII + all present
        byte[] env1 = encodeBinaryEnvelope(
                List.of(Map.entry("id", "9876543210")),
                List.of(Map.entry("tenant", "acme"), Map.entry("limit", "50"),
                        Map.entry("rank", "-12"), Map.entry("active", "TRUE")),
                List.of(Map.entry("x-trace", "tr-1"), Map.entry("user-agent", "bench")),
                new byte[0]);
        ByteBuffer out = ByteBuffer.allocateDirect(512);
        int written = registry.invokeBufferedBinary(id, out, 0, directOf(env1), env1.length);
        assertEquals("\"9876543210|acme|50|-12|true|tr-1\"", frameBody(out, written));

        // UTF-8 multibyte + defaults + missing optional header
        byte[] env2 = encodeBinaryEnvelope(
                List.of(Map.entry("id", "-42")),
                List.of(Map.entry("tenant", "İstanbul-😀")),
                List.of(),
                new byte[0]);
        int written2 = registry.invokeBufferedBinary(id, out, 0, directOf(env2), env2.length);
        assertEquals("\"-42|İstanbul-😀|25|7|false|null\"", frameBody(out, written2));
    }

    @Test
    void binaryEnvelopeSupportsDuplicateCookieKeysAndZeroCopyBodyScratch() throws Exception {
        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        Method cookiesMethod = MultiParamController.class.getMethod("twoCookies", String.class, String.class);
        Method postMethod = MultiParamController.class.getMethod("postBody", long.class, String.class);
        int cookiesId = registry.registerHandler(new MultiParamController(), cookiesMethod, Void.class, String.class);
        int postId = registry.registerHandler(new MultiParamController(), postMethod, String.class, String.class);
        registry.freeze();

        ByteBuffer out = ByteBuffer.allocateDirect(512);
        byte[] cookieEnv = encodeBinaryEnvelope(
                List.of(),
                List.of(),
                List.of(Map.entry("cookie", "a=one; b=two")),
                new byte[0]);
        int w1 = registry.invokeBufferedBinary(cookiesId, out, 0, directOf(cookieEnv), cookieEnv.length);
        assertEquals("\"one+two\"", frameBody(out, w1));

        byte[] bodyJson = "\"hello-istanbul-ğ\"".getBytes(StandardCharsets.UTF_8);
        byte[] postEnv = encodeBinaryEnvelope(
                List.of(Map.entry("id", "77")),
                List.of(),
                List.of(),
                bodyJson);
        int w2 = registry.invokeBufferedBinary(postId, out, 0, directOf(postEnv), postEnv.length);
        assertEquals("\"77:hello-istanbul-ğ\"", frameBody(out, w2));

        // Verify DslJsonService.parseBytes(byte[], int, Class) prefix parsing directly
        byte[] padded = "\"prefix-ok\"GARBAGE".getBytes(StandardCharsets.UTF_8);
        assertEquals("prefix-ok", DslJsonService.parseBytes(padded, "\"prefix-ok\"".length(), String.class));
    }

    @Test
    void exactDirectHandlesAndAsyncScalarIntWorkWithoutBoxing() throws Exception {
        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        MultiParamController ctrl = new MultiParamController();
        int intId = registry.registerHandler(ctrl, MultiParamController.class.getMethod("directInt", ByteBuffer.class, int.class, int.class), Void.class, int.class);
        int longId = registry.registerHandler(ctrl, MultiParamController.class.getMethod("directLong", ByteBuffer.class, int.class, long.class), Void.class, int.class);
        int boolId = registry.registerHandler(ctrl, MultiParamController.class.getMethod("directBool", ByteBuffer.class, int.class, boolean.class), Void.class, int.class);
        int doubleId = registry.registerHandler(ctrl, MultiParamController.class.getMethod("directDouble", ByteBuffer.class, int.class, double.class), Void.class, int.class);
        int shortId = registry.registerHandler(ctrl, MultiParamController.class.getMethod("directShort", ByteBuffer.class, int.class, short.class), Void.class, int.class);
        int bodylessId = registry.registerHandler(ctrl, MultiParamController.class.getMethod("bodyless", ByteBuffer.class, int.class), Void.class, int.class);
        int asyncId = registry.registerHandler(ctrl, MultiParamController.class.getMethod("asyncScalarInt", int.class), Void.class, JsonBodyProducer.class);
        registry.freeze();

        ByteBuffer out = ByteBuffer.allocateDirect(256);
        assertEquals("{\"n\":123}", rawBody(out, registry.invokeBufferedQueryInt(intId, out, 0, 123)));
        assertEquals("{\"n\":9999999999}", rawBody(out, registry.invokeBufferedQueryLong(longId, out, 0, 9999999999L)));
        assertEquals("{\"b\":true}", rawBody(out, registry.invokeBufferedQueryBoolean(boolId, out, 0, true)));
        assertEquals("{\"d\":19.99}", rawBody(out, registry.invokeBufferedQueryDouble(doubleId, out, 0, 19.99)));
        assertEquals("{\"s\":-7}", rawBody(out, registry.invokeBufferedQueryShort(shortId, out, 0, (short) -7)));
        assertEquals("{\"ok\":\"yes\"}", rawBody(out, registry.invokeBufferedBodylessOutput(bodylessId, out, 0)));

        HandlerRegistry.AsyncResponseFrame frame = registry.invokeAsyncFrameQueryInt(asyncId, 55).join();
        assertNotNull(frame);
        try {
            String body = frameBody(frame.buffer(), frame.length());
            assertEquals("{\"async\":55}", body);
        } finally {
            registry.releaseAsyncResponseFrame(frame);
        }
    }

    private static ByteBuffer directOf(byte[] bytes) {
        ByteBuffer buf = ByteBuffer.allocateDirect(bytes.length);
        buf.put(bytes).flip();
        return buf;
    }

    private static byte[] encodeBinaryEnvelope(
            List<Map.Entry<String, String>> path,
            List<Map.Entry<String, String>> query,
            List<Map.Entry<String, String>> headers,
            byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeU16(out, path.size());
        writeU16(out, query.size());
        writeU16(out, headers.size());
        writeU32(out, body.length);
        writePairs(out, path);
        writePairs(out, query);
        writePairs(out, headers);
        out.writeBytes(body);
        return out.toByteArray();
    }

    private static void writePairs(ByteArrayOutputStream out, List<Map.Entry<String, String>> pairs) {
        for (Map.Entry<String, String> e : pairs) {
            byte[] k = e.getKey().getBytes(StandardCharsets.UTF_8);
            byte[] v = e.getValue().getBytes(StandardCharsets.UTF_8);
            writeU16(out, k.length);
            out.writeBytes(k);
            writeU16(out, v.length);
            out.writeBytes(v);
        }
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static String rawBody(ByteBuffer out, int len) {
        byte[] bytes = new byte[len];
        out.get(0, bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String frameBody(ByteBuffer out, int written) {
        byte[] frameBytes = new byte[written];
        out.get(0, frameBytes);
        ByteBuffer frame = ByteBuffer.wrap(frameBytes);
        frame.position(8);
        frame.getShort();
        int headersLen = frame.getInt();
        int bodyLen = frame.getInt();
        return new String(frameBytes, 18 + headersLen, bodyLen, StandardCharsets.UTF_8);
    }
}
