package com.reactor.rust.bridge;

import com.reactor.rust.annotations.ResponseStatus;
import com.reactor.rust.annotations.HeaderParam;
import com.reactor.rust.annotations.RequestParam;
import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.http.RawResponse;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static org.junit.jupiter.api.Assertions.*;

class BodylessRawResponseTest {
    private static final int RETRY_FLAG = 1 << 30;

    public static final class Handler {
        final byte[] body = "abc".getBytes(StandardCharsets.UTF_8);
        final RawResponse response = RawResponse.json(body).header("X-Test", "kept");
        int calls;

        public RawResponse raw() { calls++; return response; }
        public Object dynamic() { calls++; return response; }
        public RawResponse failure() { calls++; throw new IllegalStateException("business failure"); }
        public RawResponse large() { calls++; return RawResponse.json(new byte[20_000]); }
        public RawResponse permanent() { calls++; return RawResponse.nativeResponse(92); }
        public RawResponse withBody(byte[] body) { calls++; return response; }
        public RawResponse selected(@RequestParam("name") String name,
                @HeaderParam("X-Tenant") String tenant) {
            calls++;
            return RawResponse.text(name + ":" + tenant, "text/plain; charset=utf-8")
                    .header("X-Test", "selected");
        }
        public CompletionStage<RawResponse> async() { calls++; return CompletableFuture.completedFuture(response); }
        @ResponseStatus(204)
        public RawResponse absent() { calls++; return null; }
    }

    private static int register(HandlerRegistry registry, Handler handler, String method) throws Exception {
        return registry.registerHandler(handler, Handler.class.getMethod(method), Void.class, RawResponse.class);
    }

    private static int invoke(HandlerRegistry registry, int id, ByteBuffer out, int offset, boolean direct) {
        return direct
                ? registry.invokeBufferedDirect(id, out, offset, null, 0, "", "", "")
                : registry.invokeBuffered(id, out, offset, null, "", "", "");
    }

    @Test
    void annotatedRawResponsePreservesBindingsHeadersAndRetryWithoutReplay() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            Handler handler = new Handler();
            HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            assertTrue(registry.enableBufferedResultRetry(1));
            int id = registry.registerHandler(handler,
                    Handler.class.getMethod("selected", String.class, String.class), Void.class, RawResponse.class);
            ByteBuffer tiny = ByteBuffer.allocateDirect(16);
            int first = direct
                    ? registry.invokeBufferedDirect(id, tiny, 0, null, 0, "", "name=%C4%B0stanbul", "X-Tenant: shop\n")
                    : registry.invokeBuffered(id, tiny, 0, null, "", "name=%C4%B0stanbul", "X-Tenant: shop\n");
            assertTrue(first < -RETRY_FLAG);
            int needed = -first & ~RETRY_FLAG;
            ByteBuffer out = ByteBuffer.allocateDirect(needed + 7);
            assertEquals(needed, registry.retryBufferedResult(id, out, 7));
            assertEquals(1, handler.calls);
            assertEquals(200, out.getShort(15));
            int headers = out.getInt(17);
            byte[] headerBytes = new byte[headers];
            out.position(25);
            out.get(headerBytes);
            assertTrue(new String(headerBytes, StandardCharsets.UTF_8).contains("X-Test: selected"));
            byte[] body = new byte[out.getInt(21)];
            out.get(body);
            assertEquals("\u0130stanbul:shop", new String(body, StandardCharsets.UTF_8));
        }
    }

    @Test
    void annotatedRawParsingPreservesBoundariesEmptyValuesAndLastDuplicate() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            Handler handler = new Handler();
            HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            int id = registry.registerHandler(handler,
                    Handler.class.getMethod("selected", String.class, String.class), Void.class, RawResponse.class);
            String[] queries = {"&&ignored&name=old&name=a%2Bb=c&&", "name=", "ignored&name=last&ignored"};
            String[] expected = {"a+b=c:last:value", ":last:value", "last:last:value"};
            for (int i = 0; i < queries.length; i++) {
                ByteBuffer out = ByteBuffer.allocateDirect(512);
                String headers = "\nmalformed\nX-Tenant: first\n x-tenant : last:value\r\n\n";
                int written = direct
                        ? registry.invokeBufferedDirect(id, out, 0, null, 0, "", queries[i], headers)
                        : registry.invokeBuffered(id, out, 0, null, "", queries[i], headers);
                assertTrue(written > 0);
                assertEquals(200, out.getShort(8));
                byte[] body = new byte[out.getInt(14)];
                out.position(18 + out.getInt(10));
                out.get(body);
                assertEquals(expected[i], new String(body, StandardCharsets.UTF_8));
            }
            assertEquals(3, handler.calls);
        }
    }

    @Test
    void retainsJavaInvocationHeadersOffsetsAndMutableBodyOnOrdinaryAndDirectEntries() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            Handler handler = new Handler();
            HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            int id = register(registry, handler, "raw");
            ByteBuffer out = ByteBuffer.allocateDirect(256);
            for (byte first : new byte[]{'x', 'y'}) {
                handler.body[0] = first;
                int offset = 7;
                int written = invoke(registry, id, out, offset, direct);
                assertEquals(200, out.getShort(offset + 8));
                int headers = out.getInt(offset + 10);
                assertEquals(3, out.getInt(offset + 14));
                byte[] headerBytes = new byte[headers];
                out.position(offset + 18);
                out.get(headerBytes);
                assertTrue(new String(headerBytes, StandardCharsets.UTF_8).contains("X-Test: kept"));
                assertEquals(first, out.get(offset + 18 + headers));
                assertEquals(18 + headers + 3, written);
            }
            assertEquals(2, handler.calls, "The Java handler must run for every request");
        }
    }

    @Test
    void retriesAndAbortsDoNotReplayTheHandler() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            Handler handler = new Handler();
            HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            assertTrue(registry.enableBufferedResultRetry(1));
            int id = register(registry, handler, "large");
            int first = invoke(registry, id, ByteBuffer.allocateDirect(128), 0, direct);
            assertTrue(first < -RETRY_FLAG);
            int needed = -first & ~RETRY_FLAG;
            assertEquals(first, registry.retryBufferedResult(id, ByteBuffer.allocateDirect(256), 0));
            assertEquals(needed, registry.retryBufferedResult(id, ByteBuffer.allocateDirect(needed), 0));
            assertEquals(1, handler.calls);
            assertThrows(IllegalStateException.class,
                    () -> registry.retryBufferedResult(id, ByteBuffer.allocateDirect(needed), 0));
            invoke(registry, id, ByteBuffer.allocateDirect(128), 0, direct);
            assertEquals(0, registry.retryBufferedResult(id, null, 0));
            assertEquals(2, handler.calls);
        }
    }

    @Test
    void preservesNullStatusNativeFrameAndDynamicallyDeclaredResults() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            Handler handler = new Handler();
            HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
            for (String method : new String[]{"absent", "permanent", "dynamic"}) {
                int id = register(registry, handler, method);
                ByteBuffer out = ByteBuffer.allocateDirect(256);
                assertTrue(invoke(registry, id, out, 0, direct) > 0);
                assertEquals(method.equals("absent") ? 204 : 200, out.getShort(8), method);
                if (method.equals("permanent")) {
                    assertEquals('S', out.get(2));
                    assertEquals(92, out.getInt(14));
                }
            }
            assertEquals(3, handler.calls);
        }
    }

    @Test
    void headerlessEntryRejectsOrdinaryHandlersWithoutInvokingJava() throws Exception {
        Handler handler = new Handler();
        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        int guarded = register(registry, handler, "raw");
        registry.attachGuard(guarded, request -> fail("Headerless dispatch must not enter a guard without metadata"));
        for (int id : new int[]{-1, guarded, register(registry, handler, "raw"),
                register(registry, handler, "absent"), register(registry, handler, "permanent"),
                register(registry, handler, "failure"), register(registry, handler, "dynamic"),
                register(registry, handler, "async"),
                registry.registerHandler(handler, Handler.class.getMethod("withBody", byte[].class),
                        byte[].class, RawResponse.class)}) {
            ByteBuffer out = ByteBuffer.allocateDirect(512);
            assertTrue(registry.invokeBufferedBodylessOutput(id, out, 0) > 0);
            assertEquals(500, out.getShort(8));
        }
        assertEquals(0, handler.calls);
        ByteBuffer out = ByteBuffer.allocateDirect(256);
        assertTrue(invoke(registry, register(registry, handler, "raw"), out, 0, false) > 0);
        assertEquals(1, handler.calls);
    }

    @Test
    void frozenRegistryPreservesOrdinaryDispatchAndRejectsLateGuards() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            for (boolean guarded : new boolean[]{false, true}) {
                Handler handler = new Handler();
                HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
                int id = register(registry, handler, "raw");
                int[] lifecycle = new int[2];
                if (guarded) {
                    registry.attachGuard(id, new RequestGuard() {
                        public void before(RequestGuardContext request) { lifecycle[0]++; }
                        public void after(Throwable failure) { lifecycle[1]++; }
                    });
                }
                registry.freeze();
                registry.freeze();
                assertThrows(IllegalStateException.class,
                        () -> registry.attachGuard(id, request -> fail("A frozen registry cannot acquire a guard")));
                assertEquals(guarded, registry.isGuarded(id));
                for (int call = 0; call < 2; call++) {
                    ByteBuffer out = ByteBuffer.allocateDirect(512);
                    assertTrue(invoke(registry, id, out, 0, direct) > 0);
                    assertEquals(200, out.getShort(8));
                }
                assertEquals(2, handler.calls);
                int expectedGuardCalls = guarded ? 2 : 0;
                assertArrayEquals(new int[]{expectedGuardCalls, expectedGuardCalls}, lifecycle);
            }
        }
    }

    @Test
    void ordinaryRawPlanReportsItsCompiledJavaInvocationWithoutHeaderlessPromotion() throws Exception {
        Handler handler = new Handler();
        HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        var method = Handler.class.getMethod("raw");
        int id = register(registry, handler, "raw");
        RouteDef route = new RouteDef("GET", "/raw", id, Void.class.getName(), RawResponse.class.getName(),
                true, false, false, false, false, 0, 0);
        RouteExecutionPlan plan = RouteExecutionPlan.from(route, handler, method, false, false,
                false, false, false, false, false, false, false, false, false, false,
                false, false, registry.usesExactInvoker(id));
        assertFalse(plan.directBodylessOutput);
        assertTrue(plan.compiledInvoker);
        assertTrue(plan.exactInvoker);
    }

    @Test
    void preservesGuardLifecycleAndExceptionMapping() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            Handler handler = new Handler();
            ExceptionHandlerRegistry exceptions = ExceptionHandlerRegistry.create();
            exceptions.registerGenerated(handler, IllegalStateException.class, (bean, error) -> handler.response);
            HandlerRegistry registry = HandlerRegistry.create(exceptions);
            for (String method : new String[]{"raw", "failure"}) {
                int[] lifecycle = new int[2];
                int id = register(registry, handler, method);
                registry.attachGuard(id, new RequestGuard() {
                    public void before(RequestGuardContext request) { lifecycle[0]++; }
                    public void after(Throwable failure) {
                        lifecycle[1]++;
                        assertEquals(method.equals("failure"), failure != null);
                    }
                });
                ByteBuffer out = ByteBuffer.allocateDirect(256);
                assertTrue(invoke(registry, id, out, 0, direct) > 0);
                assertEquals(method.equals("failure") ? 500 : 200, out.getShort(8));
                assertArrayEquals(new int[]{1, 1}, lifecycle);
            }
            assertEquals(2, handler.calls);
        }
    }
}
