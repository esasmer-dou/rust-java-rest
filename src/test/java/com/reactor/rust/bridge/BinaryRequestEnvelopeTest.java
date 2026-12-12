package com.reactor.rust.bridge;

import com.reactor.rust.annotations.CookieValue;
import com.reactor.rust.annotations.HeaderParam;
import com.reactor.rust.annotations.PathVariable;
import com.reactor.rust.annotations.RequestBody;
import com.reactor.rust.annotations.RequestParam;
import com.reactor.rust.exception.ExceptionHandlerRegistry;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BinaryRequestEnvelopeTest {

    private record Pair(String key, String value) {}

    private static Pair p(String key, String value) {
        return new Pair(key, value);
    }

    public static final class SampleEndpoints {
        Runnable nestedHook;

        public String multiParam(
                @PathVariable("id") long id,
                @RequestParam("count") int count,
                @RequestParam("level") short level,
                @RequestParam("active") boolean active,
                @RequestParam(value = "region", defaultValue = "us") String region,
                @HeaderParam(value = "X-Tenant", required = true) String tenant,
                @CookieValue(value = "sid", defaultValue = "anon") String sid) {
            if (nestedHook != null) {
                nestedHook.run();
            }
            return id + "|" + count + "|" + level + "|" + active + "|" + region + "|" + tenant + "|" + sid;
        }

        public String echoBodyAndHeader(
                @RequestBody ScopedDtoRequest body,
                @HeaderParam(value = "X-Tenant", required = true) String tenant) {
            return body.name() + ":" + tenant;
        }

        public String echoRawBody(
                @RequestBody byte[] body,
                @RequestParam("tag") String tag) {
            return new String(body, StandardCharsets.UTF_8) + ":" + tag;
        }

        public String guardedEndpoint(
                @PathVariable("item") String item,
                @RequestParam("q") String q,
                @HeaderParam("X-Auth") String auth) {
            return item + "|" + q + "|" + auth;
        }
    }

    private static ByteBuffer encodeEnvelope(
            List<Pair> path,
            List<Pair> query,
            List<Pair> headers,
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
        byte[] bytes = out.toByteArray();
        ByteBuffer direct = ByteBuffer.allocateDirect(Math.max(bytes.length, 64));
        direct.put(bytes);
        direct.flip();
        return direct;
    }

    private static void writePairs(ByteArrayOutputStream out, List<Pair> pairs) {
        for (Pair pair : pairs) {
            byte[] k = pair.key().getBytes(StandardCharsets.UTF_8);
            byte[] v = pair.value().getBytes(StandardCharsets.UTF_8);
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

    private static int frameStatus(ByteBuffer frame, int written) {
        assertTrue(written >= 18);
        return frame.getShort(8) & 0xFFFF;
    }

    private static String frameBody(ByteBuffer frame, int written) {
        assertTrue(written >= 18);
        int headerLen = frame.getInt(10);
        int bodyLen = frame.getInt(14);
        byte[] body = new byte[bodyLen];
        frame.get(18 + headerLen, body, 0, bodyLen);
        return new String(body, StandardCharsets.UTF_8);
    }

    @Test
    void capabilityNegotiationAcceptsProtocolV1Only() {
        assertTrue(NativeBridge.enableRustBinaryRequestEnvelope(1));
        assertFalse(NativeBridge.enableRustBinaryRequestEnvelope(0));
        assertFalse(NativeBridge.enableRustBinaryRequestEnvelope(2));
    }

    @Test
    void decodesMultiParamPrimitivesUtf8DefaultsDuplicatesAndCookies() throws Exception {
        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        SampleEndpoints bean = new SampleEndpoints();
        int id = registry.registerHandler(
                bean,
                SampleEndpoints.class.getMethod(
                        "multiParam", long.class, int.class, short.class, boolean.class,
                        String.class, String.class, String.class),
                Void.class,
                String.class);

        ByteBuffer env = encodeEnvelope(
                List.of(p("id", "9007199254740993")),
                List.of(
                        p("count", "10"),
                        p("count", "-42"),
                        p("level", "7"),
                        p("active", "TRUE"),
                        p("region", "türkiye")),
                List.of(
                        p("x-tenant", "acme"),
                        p("cookie", "other=1; sid=s42; z=9")),
                new byte[0]);
        ByteBuffer out = ByteBuffer.allocateDirect(4096);
        int written = registry.invokeBufferedBinary(id, out, 0, env, env.limit());
        assertEquals(200, frameStatus(out, written));
        assertEquals("\"9007199254740993|-42|7|true|türkiye|acme|s42\"", frameBody(out, written));

        // Missing optional params fall back to defaults; extreme bounds fall back to ValueConverter.
        ByteBuffer extreme = encodeEnvelope(
                List.of(p("id", String.valueOf(Long.MIN_VALUE))),
                List.of(
                        p("count", String.valueOf(Integer.MIN_VALUE)),
                        p("level", String.valueOf(Short.MIN_VALUE)),
                        p("active", "false")),
                List.of(p("x-tenant", "beta")),
                new byte[0]);
        out.clear();
        written = registry.invokeBufferedBinary(id, out, 0, extreme, extreme.limit());
        assertEquals(200, frameStatus(out, written));
        assertEquals(
                "\"" + Long.MIN_VALUE + "|" + Integer.MIN_VALUE + "|" + Short.MIN_VALUE + "|false|us|beta|anon\"",
                frameBody(out, written));
    }

    @Test
    void errorParityForInvalidNumbersMissingRequiredHeaderAndTruncatedEnvelope() throws Exception {
        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        SampleEndpoints bean = new SampleEndpoints();
        int id = registry.registerHandler(
                bean,
                SampleEndpoints.class.getMethod(
                        "multiParam", long.class, int.class, short.class, boolean.class,
                        String.class, String.class, String.class),
                Void.class,
                String.class);

        ByteBuffer out = ByteBuffer.allocateDirect(4096);

        // Missing required X-Tenant header -> 400
        ByteBuffer missingHeader = encodeEnvelope(
                List.of(p("id", "1")),
                List.of(
                        p("count", "2"),
                        p("level", "3"),
                        p("active", "true")),
                List.of(),
                new byte[0]);
        int written = registry.invokeBufferedBinary(id, out, 0, missingHeader, missingHeader.limit());
        assertEquals(400, frameStatus(out, written));

        // Invalid integer -> 400
        ByteBuffer badInt = encodeEnvelope(
                List.of(p("id", "1")),
                List.of(
                        p("count", "not-a-num"),
                        p("level", "3"),
                        p("active", "true")),
                List.of(p("x-tenant", "acme")),
                new byte[0]);
        out.clear();
        written = registry.invokeBufferedBinary(id, out, 0, badInt, badInt.limit());
        assertEquals(400, frameStatus(out, written));

        // Truncated envelope -> 400
        ByteBuffer truncated = ByteBuffer.allocateDirect(8);
        out.clear();
        written = registry.invokeBufferedBinary(id, out, 0, truncated, 8);
        assertEquals(400, frameStatus(out, written));
    }

    @Test
    void decodesInlineJsonDtoAndRawByteArrayBodies() throws Exception {
        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        SampleEndpoints bean = new SampleEndpoints();
        int dtoId = registry.registerHandler(
                bean,
                SampleEndpoints.class.getMethod("echoBodyAndHeader", ScopedDtoRequest.class, String.class),
                ScopedDtoRequest.class,
                String.class);
        int rawId = registry.registerHandler(
                bean,
                SampleEndpoints.class.getMethod("echoRawBody", byte[].class, String.class),
                byte[].class,
                String.class);

        ByteBuffer out = ByteBuffer.allocateDirect(4096);
        ByteBuffer dtoEnv = encodeEnvelope(
                List.of(),
                List.of(),
                List.of(p("x-tenant", "acme")),
                "{\"name\":\"alpha\"}".getBytes(StandardCharsets.UTF_8));
        int written = registry.invokeBufferedBinary(dtoId, out, 0, dtoEnv, dtoEnv.limit());
        assertEquals(200, frameStatus(out, written));
        assertEquals("\"alpha:acme\"", frameBody(out, written));

        out.clear();
        ByteBuffer rawEnv = encodeEnvelope(
                List.of(),
                List.of(p("tag", "v1")),
                List.of(),
                "hello-bytes".getBytes(StandardCharsets.UTF_8));
        written = registry.invokeBufferedBinary(rawId, out, 0, rawEnv, rawEnv.limit());
        assertEquals(200, frameStatus(out, written));
        assertEquals("\"hello-bytes:v1\"", frameBody(out, written));
    }

    @Test
    void guardedFallbackPreservesSpecialCharactersAndGuardContext() throws Exception {
        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        SampleEndpoints bean = new SampleEndpoints();
        int id = registry.registerHandler(
                bean,
                SampleEndpoints.class.getMethod("guardedEndpoint", String.class, String.class, String.class),
                Void.class,
                String.class);
        AtomicReference<RequestGuardContext> seen = new AtomicReference<>();
        registry.attachGuard(id, seen::set);

        ByteBuffer env = encodeEnvelope(
                List.of(p("item", "a&b=c%1")),
                List.of(p("q", "hello+world&more=1")),
                List.of(p("x-auth", "Bearer tok")),
                new byte[0]);
        ByteBuffer out = ByteBuffer.allocateDirect(4096);
        int written = registry.invokeBufferedBinary(id, out, 0, env, env.limit());
        assertEquals(200, frameStatus(out, written));
        assertEquals("\"a&b=c%1|hello+world&more=1|Bearer tok\"", frameBody(out, written));
        assertNotNull(seen.get());
        assertEquals("Bearer tok", seen.get().header("X-Auth"));
    }

    @Test
    void nestedReentrantBinaryDispatchDoesNotClobberOuterScratch() throws Exception {
        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        SampleEndpoints bean = new SampleEndpoints();
        int id = registry.registerHandler(
                bean,
                SampleEndpoints.class.getMethod(
                        "multiParam", long.class, int.class, short.class, boolean.class,
                        String.class, String.class, String.class),
                Void.class,
                String.class);
        int rawId = registry.registerHandler(
                bean,
                SampleEndpoints.class.getMethod("echoRawBody", byte[].class, String.class),
                byte[].class,
                String.class);

        AtomicReference<String> innerResult = new AtomicReference<>();
        bean.nestedHook = () -> {
            ByteBuffer innerEnv = encodeEnvelope(
                    List.of(),
                    List.of(p("tag", "inner")),
                    List.of(),
                    "nested".getBytes(StandardCharsets.UTF_8));
            ByteBuffer innerOut = ByteBuffer.allocateDirect(1024);
            int w = registry.invokeBufferedBinary(rawId, innerOut, 0, innerEnv, innerEnv.limit());
            innerResult.set(frameBody(innerOut, w));
        };

        ByteBuffer env = encodeEnvelope(
                List.of(p("id", "99")),
                List.of(
                        p("count", "5"),
                        p("level", "2"),
                        p("active", "true")),
                List.of(p("x-tenant", "outer")),
                new byte[0]);
        ByteBuffer out = ByteBuffer.allocateDirect(4096);
        int written = registry.invokeBufferedBinary(id, out, 0, env, env.limit());
        assertEquals(200, frameStatus(out, written));
        assertEquals("\"99|5|2|true|us|outer|anon\"", frameBody(out, written));
        assertEquals("\"nested:inner\"", innerResult.get());
    }
}
