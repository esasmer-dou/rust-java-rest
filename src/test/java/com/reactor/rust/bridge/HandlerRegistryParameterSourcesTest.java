package com.reactor.rust.bridge;

import com.reactor.rust.annotations.HeaderParam;
import com.reactor.rust.annotations.PathVariable;
import com.reactor.rust.annotations.RequestBody;
import com.reactor.rust.annotations.RequestParam;
import com.reactor.rust.annotations.Valid;
import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.util.RequestValueMap;
import com.reactor.rust.validation.GeneratedValidators;
import com.reactor.rust.validation.ValidationResult;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HandlerRegistryParameterSourcesTest {
    private enum Mode { SYNC, DIRECT, ASYNC, SCOPED }

    public static final class Endpoint {
        int calls;
        Runnable nested;
        boolean fail;

        public String sync(@PathVariable("id") int path, @RequestParam("id") int query,
                @HeaderParam(value = "id", required = true) String header) {
            calls++;
            if (nested != null) nested.run();
            if (fail) throw new IllegalStateException("injected business failure");
            return path + ":" + query + ":" + header;
        }

        public CompletionStage<String> async(@PathVariable("id") int path, @RequestParam("id") int query,
                @HeaderParam(value = "id", required = true) String header) {
            return CompletableFuture.completedFuture(sync(path, query, header));
        }

        public CompletionStage<String> scoped(@PathVariable("id") int path, @RequestParam("id") int query,
                @HeaderParam(value = "id", required = true) String header,
                @RequestBody(scopedNativeDecode = true) ScopedDtoRequest body) {
            return CompletableFuture.completedFuture(sync(path, query, header) + ":" + body.name());
        }

        public String optionalSync(@PathVariable("id") int path, @RequestParam("id") int query,
                @HeaderParam("id") String header) {
            return sync(path, query, header);
        }

        public CompletionStage<String> optionalAsync(@PathVariable("id") int path, @RequestParam("id") int query,
                @HeaderParam("id") String header) {
            return CompletableFuture.completedFuture(sync(path, query, header));
        }

        public CompletionStage<String> optionalScoped(@PathVariable("id") int path, @RequestParam("id") int query,
                @HeaderParam("id") String header,
                @RequestBody(scopedNativeDecode = true) ScopedDtoRequest body) {
            return CompletableFuture.completedFuture(sync(path, query, header) + ":" + body.name());
        }

        public String defaults(@PathVariable("id") int path,
                @RequestParam(value = "id", defaultValue = "11") int query,
                @HeaderParam(value = "id", required = true) String header) {
            return sync(path, query, header);
        }
    }

    private static final class Fixture {
        final HandlerRegistry registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        final Endpoint endpoint = new Endpoint();
        final Mode mode;
        final int id;

        Fixture(Mode mode) throws Exception {
            this(mode, true);
        }

        Fixture(Mode mode, boolean requiredHeader) throws Exception {
            this.mode = mode;
            String name = switch (mode) {
                case SYNC, DIRECT -> requiredHeader ? "sync" : "optionalSync";
                case ASYNC -> requiredHeader ? "async" : "optionalAsync";
                case SCOPED -> requiredHeader ? "scoped" : "optionalScoped";
            };
            Class<?>[] types = mode == Mode.SCOPED
                    ? new Class<?>[]{int.class, int.class, String.class, ScopedDtoRequest.class}
                    : new Class<?>[]{int.class, int.class, String.class};
            id = registry.registerHandler(endpoint, Endpoint.class.getMethod(name, types),
                    mode == Mode.SCOPED ? ScopedDtoRequest.class : Void.class, String.class);
        }

        String invoke(String path, String query, String headers, int status) {
            if (mode == Mode.ASYNC || mode == Mode.SCOPED) {
                var response = mode == Mode.ASYNC
                        ? registry.invokeAsyncFrame(id, new byte[0], path, query, headers)
                        : registry.invokeAsyncFrameScopedDto(id, input(), INPUT.length, path, query, headers);
                var frame = response.join();
                try {
                    return frameBody(ByteBuffer.wrap(frame.toByteArray()), status);
                } finally {
                    registry.releaseAsyncResponseFrame(frame);
                }
            }
            var out = ByteBuffer.allocateDirect(4096);
            int written = mode == Mode.DIRECT
                    ? registry.invokeBufferedDirect(id, out, 0, null, 0, path, query, headers)
                    : registry.invokeBuffered(id, out, 0, new byte[0], path, query, headers);
            assertTrue(written > 0);
            out.limit(written);
            return frameBody(out, status);
        }

        String expected(String values) { return "\"" + values + (mode == Mode.SCOPED ? ":dto" : "") + "\""; }
    }

    private static final byte[] INPUT = "{\"name\":\"dto\"}".getBytes(StandardCharsets.UTF_8);

    public static final class BodyFirstEndpoint {
        int calls;
        int generatedCalls;

        public String sync(@RequestBody @Valid ParameterReentryRequest body,
                @PathVariable("id") int path, @RequestParam("id") int query,
                @HeaderParam(value = "id", required = true) String header) {
            calls++;
            return body.name() + ":" + path + ":" + query + ":" + header;
        }

        public CompletionStage<String> async(@RequestBody @Valid ParameterReentryRequest body,
                @PathVariable("id") int path, @RequestParam("id") int query,
                @HeaderParam(value = "id", required = true) String header) {
            return CompletableFuture.completedFuture(sync(body, path, query, header));
        }

        public CompletionStage<String> scoped(@RequestBody(scopedNativeDecode = true) @Valid ParameterReentryRequest body,
                @PathVariable("id") int path, @RequestParam("id") int query,
                @HeaderParam(value = "id", required = true) String header) {
            return CompletableFuture.completedFuture(sync(body, path, query, header));
        }
    }

    @Test
    @Tag("p07-resolver-reentry")
    void resolverTimeReentryPreservesOuterSourcesForExactAndGeneratedInvokers() throws Exception {
        final Runnable[] callback = {() -> {}};
        GeneratedValidators.register(ParameterReentryRequest.class, value -> {
            callback[0].run();
            return ValidationResult.success();
        }, Map.of());
        try {
            for (boolean generated : new boolean[]{false, true}) {
                if (generated) registerBodyFirstInvokers();
                for (Mode outerMode : Mode.values()) {
                    for (Mode innerMode : Mode.values()) {
                        var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
                        var endpoint = new BodyFirstEndpoint();
                        String method = switch (outerMode) {
                            case SYNC, DIRECT -> "sync";
                            case ASYNC -> "async";
                            case SCOPED -> "scoped";
                        };
                        int id = registry.registerHandler(endpoint, BodyFirstEndpoint.class.getMethod(method,
                                ParameterReentryRequest.class, int.class, int.class, String.class),
                                ParameterReentryRequest.class, String.class);
                        var inner = new Fixture(innerMode);
                        callback[0] = () -> {
                            inner.endpoint.fail = true;
                            inner.invoke("id=2", "id=3", "id: inner\n", 500);
                            inner.endpoint.fail = false;
                            inner.invoke("id=2", "", "id: inner\n", 400);
                            assertEquals(inner.expected("2:3:inner"),
                                    inner.invoke("id=2", "id=3", "id: inner\n", 200));
                        };
                        assertEquals("\"dto:7:9:outer\"", invokeBodyFirst(registry, id, outerMode, "id=9", 200));
                        callback[0] = () -> {};
                        invokeBodyFirst(registry, id, outerMode, "", 400);
                        assertEquals("\"dto:7:10:outer\"", invokeBodyFirst(registry, id, outerMode, "id=10", 200));
                        assertEquals(2, endpoint.calls, outerMode + "/" + innerMode);
                        assertEquals(generated ? 2 : 0, endpoint.generatedCalls);
                        assertEquals(2, inner.endpoint.calls);
                    }
                }
            }
        } finally {
            // This DTO belongs only to this test; do not retain the callback or its registries.
            GeneratedValidators.register(ParameterReentryRequest.class, value -> ValidationResult.success(), Map.of());
        }
    }

    private static String invokeBodyFirst(HandlerRegistry registry, int id, Mode mode, String query, int status) {
        if (mode == Mode.ASYNC || mode == Mode.SCOPED) {
            var frame = (mode == Mode.ASYNC
                    ? registry.invokeAsyncFrame(id, INPUT, "id=7", query, "id: outer\n")
                    : registry.invokeAsyncFrameScopedDto(id, input(), INPUT.length, "id=7", query, "id: outer\n")).join();
            try {
                return frameBody(ByteBuffer.wrap(frame.toByteArray()), status);
            } finally {
                registry.releaseAsyncResponseFrame(frame);
            }
        }
        var out = ByteBuffer.allocateDirect(4096);
        int written = mode == Mode.DIRECT
                ? registry.invokeBufferedDirect(id, out, 0, input(), INPUT.length, "id=7", query, "id: outer\n")
                : registry.invokeBuffered(id, out, 0, INPUT, "id=7", query, "id: outer\n");
        assertTrue(written > 0);
        out.limit(written);
        return frameBody(out, status);
    }

    private static void registerBodyFirstInvokers() {
        for (String name : new String[]{"sync", "async", "scoped"}) {
            GeneratedRouteInvokers.register(BodyFirstEndpoint.class, name,
                    new Class<?>[]{ParameterReentryRequest.class, int.class, int.class, String.class},
                    new GeneratedRouteInvoker() {
                        @Override public int arity() { return 4; }
                        @Override public Object invoke4(Object bean, Object body, Object path, Object query, Object header) {
                            var endpoint = (BodyFirstEndpoint) bean;
                            endpoint.generatedCalls++;
                            return switch (name) {
                                case "sync" -> endpoint.sync((ParameterReentryRequest) body, (Integer) path, (Integer) query, (String) header);
                                case "async" -> endpoint.async((ParameterReentryRequest) body, (Integer) path, (Integer) query, (String) header);
                                default -> endpoint.scoped((ParameterReentryRequest) body, (Integer) path, (Integer) query, (String) header);
                            };
                        }
                    });
        }
    }

    private static ByteBuffer input() { return ByteBuffer.allocateDirect(INPUT.length).put(INPUT).clear(); }

    private static String frameBody(ByteBuffer frame, int status) {
        assertEquals(status, frame.getShort(8) & 0xffff);
        int headerLength = frame.getInt(10);
        byte[] body = new byte[frame.getInt(14)];
        frame.get(18 + headerLength, body);
        return new String(body, StandardCharsets.UTF_8);
    }

    @Test
    void sameNamePathQueryAndHeaderStayIndependentAcrossAllInvocationPaths() throws Exception {
        for (Mode mode : Mode.values()) {
            var fixture = new Fixture(mode);
            assertEquals(fixture.expected("7:9:header"), fixture.invoke("id=7", "id=9", "id: header\n", 200));
            assertEquals(1, fixture.endpoint.calls, mode.name());
        }
    }

    @Test
    void missingRequiredQueryCannotUsePathOrHeaderValue() throws Exception {
        for (Mode mode : Mode.values()) {
            var fixture = new Fixture(mode);
            for (String query : new String[]{"", "other=9", "id"}) {
                fixture.invoke("id=7", query, "id: 9\n", 400);
            }
            assertEquals(0, fixture.endpoint.calls, mode.name());
        }
    }

    @Test
    void lastDecodedQueryDuplicateWinsOnlyWithinItsSource() throws Exception {
        for (Mode mode : Mode.values()) {
            var fixture = new Fixture(mode);
            assertEquals(fixture.expected("7:9:header"), fixture.invoke(
                    "%69d=7", "id=1&%69%64=%2B9&unused=%ZZ", "ID: header\n", 200));
            assertEquals(1, fixture.endpoint.calls, mode.name());
        }
    }

    @Test
    void missingHeaderCannotUsePathOrQueryValue() throws Exception {
        for (Mode mode : Mode.values()) {
            var fixture = new Fixture(mode);
            fixture.invoke("id=7", "id=9", "other: header\n", 400);
            assertEquals(0, fixture.endpoint.calls, mode.name());
        }
    }

    @Test
    void absentOptionalHeaderRemainsNullAndDoesNotRetainPreviousValue() throws Exception {
        for (Mode mode : Mode.values()) {
            var fixture = new Fixture(mode, false);
            assertEquals(fixture.expected("7:9:null"), fixture.invoke("id=7", "id=9", "other: header\n", 200));
            assertEquals(fixture.expected("7:9:present"), fixture.invoke("id=7", "id=9", "id: present\n", 200));
            assertEquals(fixture.expected("8:10:null"), fixture.invoke("id=8", "id=10", "", 200));
            assertEquals(3, fixture.endpoint.calls, mode.name());
        }
    }

    @Test
    void queryDefaultCannotUseSameNamePathValue() throws Exception {
        var registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        var endpoint = new Endpoint();
        int id = registry.registerHandler(endpoint,
                Endpoint.class.getMethod("defaults", int.class, int.class, String.class), Void.class, String.class);
        var out = ByteBuffer.allocateDirect(4096);
        int written = registry.invokeBuffered(id, out, 0, new byte[0], "id=7", "", "id: header\n");
        assertTrue(written > 0);
        out.limit(written);
        assertEquals("\"7:11:header\"", frameBody(out, 200));
        assertEquals(1, endpoint.calls);
    }

    @Test
    void nestedDispatchAndCaughtFailuresDoNotLeakSourceValuesOrReplayBusiness() throws Exception {
        for (Mode mode : Mode.values()) {
            var outer = new Fixture(mode);
            var inner = new Fixture(mode);
            outer.endpoint.nested = () -> {
                inner.endpoint.fail = true;
                inner.invoke("id=2", "id=3", "id: inner\n", 500);
                inner.endpoint.fail = false;
                inner.invoke("id=2", "", "id: inner\n", 400);
                assertEquals(inner.expected("2:3:inner"), inner.invoke("id=2", "id=3", "id: inner\n", 200));
            };
            assertEquals(outer.expected("7:9:outer"), outer.invoke("id=7", "id=9", "id: outer\n", 200));
            outer.endpoint.nested = null;
            outer.invoke("id=7", "", "id: outer\n", 400);
            outer.invoke("id=7", "id=9", "", 400);
            assertEquals(outer.expected("8:10:next"), outer.invoke("id=8", "id=10", "id: next\n", 200));
            assertEquals(2, outer.endpoint.calls, mode.name());
            assertEquals(2, inner.endpoint.calls, mode.name());
        }
    }

    @Test
    void generatedInvokerReceivesSourceAwareArgumentsAndOldOverloadsRemainUsable() throws Throwable {
        var endpoint = new Endpoint();
        var method = Endpoint.class.getMethod("sync", int.class, int.class, String.class);
        var metadata = MethodMetadata.getOrCreate(method, Void.class, String.class);
        var handle = MethodHandles.lookup().unreflect(method).bindTo(endpoint);
        var generated = new GeneratedRouteInvoker() {
            @Override public int arity() { return 3; }
            @Override public Object invoke3(Object bean, Object path, Object query, Object header) {
                return ((Endpoint) bean).sync((Integer) path, (Integer) query, (String) header);
            }
        };
        var invoker = CompiledRouteInvoker.compile(handle, metadata, endpoint, generated);
        assertTrue(invoker.usesGeneratedInvoker());
        var path = new RequestValueMap();
        var query = new RequestValueMap();
        var headers = new RequestValueMap();
        path.put("id", "7");
        query.put("id", "9");
        headers.put("id", "header");
        assertEquals("7:9:header", invoker.invoke(new byte[0], path, query, headers));
        assertEquals("7:9:header", invoker.invokeDirect(null, 0, path, query, headers));
        assertEquals("7:7:header", invoker.invoke(new byte[0], path, headers));
        assertEquals("7:7:header", invoker.invokeDirect(null, 0, path, headers));
    }
}
