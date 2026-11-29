package com.reactor.rust.bridge;

import com.reactor.rust.di.BeanContainer;
import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.startup.ApplicationDescriptor;
import com.reactor.rust.startup.StartupIndex;
import com.reactor.rust.startup.StartupMode;
import com.reactor.scopedfixture.ScopedDtoController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Dedicated JVM per library: optional capability and native callback class are cached. */
@EnabledIfSystemProperty(named = "reactor.test.scoped-dto-http", matches = "true")
class ScopedDtoDecodeHttpTest {
    @Test
    void generatedStartupSelectsHeapOrScopedBeforeInvocationAndNeverReplays() throws Exception {
        boolean supported = Boolean.parseBoolean(System.getProperty("reactor.test.scoped-dto-capability"));
        System.setProperty("reactor.rust.jni.workers", "1");
        System.setProperty("reactor.rust.runtime.worker-threads", "1");
        System.setProperty("reactor.rust.async.response-timeout-ms", "2000");
        System.setProperty("reactor.startup.mode", "aot");
        System.setProperty("reactor.startup.generated-routes.required", "true");
        System.setProperty("reactor.startup.route-index.required", "true");
        StartupMode.configure(true);

        var container = BeanContainer.create();
        var errors = ExceptionHandlerRegistry.create();
        var registry = HandlerRegistry.create(errors);
        ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        var routeIndexUrl = new java.net.URL(ScopedDtoController.class.getProtectionDomain().getCodeSource().getLocation(),
                StartupIndex.ROUTES_RESOURCE);
        // The shared tooling classpath can contain unrelated sample indexes; validate this generated fixture only.
        Thread.currentThread().setContextClassLoader(new ClassLoader(previousLoader) {
            @Override
            public java.util.Enumeration<java.net.URL> getResources(String name) throws java.io.IOException {
                return name.equals(StartupIndex.ROUTES_RESOURCE)
                        ? java.util.Collections.enumeration(java.util.List.of(routeIndexUrl)) : super.getResources(name);
            }
        });
        HandlerRegistry.activate(registry);
        ExceptionHandlerRegistry.activate(errors);
        boolean started = false;
        try {
            var descriptor = (ApplicationDescriptor) Class.forName("com.reactor.generated.ReactorApplicationDescriptor")
                    .getConstructor().newInstance();
            assertEquals(1, descriptor.registerComponents(container, "com.reactor.scopedfixture"));
            assertEquals(1, descriptor.registerHandlers(container, registry, "com.reactor.scopedfixture"));
            assertTrue(StartupIndex.routeKeys().present(), "Actual annotation processor route index required");
            assertEquals(7, StartupIndex.routeKeys().entries().size());
            var endpoint = container.getBean(ScopedDtoController.class);

            NativeBridge.configureRuntimeFromProperties();
            // Pin the probe first; the native callback class is a OnceLock, not a resettable test seam.
            NativeBridge.passNativeBridgeClass(Callbacks.class);
            assertEquals(supported, NativeBridge.supportsScopedDtoDecode(), "Wrong native artifact for this phase");
            RouteScanner.scanAndRegister();
            Map<String, Integer> ids = new HashMap<>();
            var descriptors = registry.descriptorsSnapshot();
            for (int index = 0; index < descriptors.size(); index++) {
                int id = index + 1;
                assertTrue(registry.usesExactInvoker(id), "Generated invoker required for handler " + id);
                ids.put(descriptors.get(index).method.getName(), id);
            }
            assertEquals(7, ids.size());
            assertTrue(registry.isGuarded(ids.get("guarded")));
            assertEquals(0, Callbacks.total(), "Startup must not invoke business callbacks");

            int port = NativeBridge.startHttpServerAndGetPort(0);
            started = true;
            try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
                String name = "\u0130pek\ud83d\ude80".repeat(1200);
                var delayed = postAsync(client, port, "scoped", "{\"name\":\"" + name + "\"}");
                var pending = endpoint.pending.poll(1, TimeUnit.SECONDS);
                assertNotNull(pending);
                assertFalse(delayed.isDone());
                assertResponse(post(client, port, "legacy", "{\"name\":\"recycle\"}"), 200, "\"recycle\"");
                assertEquals(name, pending.dto().name());
                assertTrue(pending.result().complete(pending.dto().name()));
                assertResponse(delayed.get(5, TimeUnit.SECONDS), 200, "\"" + name + "\"");
                assertFalse(pending.result().complete("duplicate"));
                assertEquals(1, endpoint.scopedCalls.get());

                String guardedJson = "{\"name\":\"guarded\"}";
                var guarded = postAsync(client, port, "guarded/store-42?guard-key=%C4%B0stanbul&unused=1", guardedJson);
                var guardedPending = endpoint.pending.poll(1, TimeUnit.SECONDS);
                assertNotNull(guardedPending);
                assertEquals(guardedJson, new String(Guards.ownedBody, StandardCharsets.UTF_8));
                assertEquals("store=store-42", Guards.pathParameters);
                assertEquals("guard-key=%C4%B0stanbul&unused=1", Guards.query);
                assertEquals(0, Guards.after.get());
                assertTrue(guardedPending.result().complete(guardedPending.dto().name()));
                assertResponse(guarded.get(5, TimeUnit.SECONDS), 200, "\"guarded\"");
                assertEquals(1, Guards.before.get());
                assertEquals(1, Guards.after.get());
                assertEquals(1, endpoint.guardedCalls.get());

                assertResponse(post(client, port, "optional", ""), 200, "\"empty\"");
                assertEquals(400, post(client, port, "scoped", "{").statusCode());
                assertEquals(400, post(client, port, "scoped", "{\"name\":\" \"}").statusCode());
                assertEquals(1, endpoint.scopedCalls.get(), "Decode failure must not invoke/replay handler");
                assertEquals(500, post(client, port, "fail", "{\"name\":\"fail\"}").statusCode());
                assertEquals(1, endpoint.failCalls.get(), "Business failure must never replay through heap");
                assertEquals(500, post(client, port, "cancelled", "{\"name\":\"cancel\"}").statusCode());

                var timedOut = postAsync(client, port, "timeout", "{\"name\":\"late-dto\"}");
                var late = endpoint.pending.poll(1, TimeUnit.SECONDS);
                assertNotNull(late);
                assertEquals(504, timedOut.get(5, TimeUnit.SECONDS).statusCode());
                assertEquals("late-dto", late.dto().name());
                assertTrue(late.result().complete(late.dto().name()));
                assertResponse(post(client, port, "legacy", "{\"name\":\"recovered\"}"), 200, "\"recovered\"");

                assertEquals(2, Callbacks.heap(ids.get("legacy")));
                assertEquals(1, Callbacks.heap(ids.get("guarded")));
                assertEquals(0, Callbacks.scoped(ids.get("legacy")));
                assertEquals(0, Callbacks.scoped(ids.get("guarded")));
                for (String route : new String[]{"scoped", "optional", "fail", "cancelled", "timeout"}) {
                    int requests = route.equals("scoped") ? 3 : 1;
                    assertEquals(supported ? requests : 0, Callbacks.scoped(ids.get(route)), route);
                    assertEquals(supported ? 0 : requests, Callbacks.heap(ids.get(route)), route);
                }
                String diagnostics = NativeBridge.nativeMemoryDiagnosticsJson();
                assertTrue(diagnostics.contains("\"async\":{\"pending\":0,"), diagnostics);
                System.out.println("scoped-dto capability=" + (supported ? 1 : 0)
                        + " scoped_callbacks=" + Callbacks.scoped.values().stream().mapToInt(AtomicInteger::get).sum()
                        + " heap_callbacks=" + Callbacks.heap.values().stream().mapToInt(AtomicInteger::get).sum()
                        + " generated_routes=" + ids.size());
            }
        } finally {
            if (started) assertTrue(NativeBridge.stopHttpServer());
            registry.releaseRetainedBuffers();
            HandlerRegistry.deactivate(registry);
            ExceptionHandlerRegistry.deactivate(errors);
            container.shutdown();
            Thread.currentThread().setContextClassLoader(previousLoader);
        }
    }

    private static HttpRequest request(int port, String route, String json) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/scoped-fixture/" + route))
                .timeout(Duration.ofSeconds(6)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)).build();
    }

    private static HttpResponse<String> post(HttpClient client, int port, String route, String json) throws Exception {
        return client.send(request(port, route, json), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static CompletableFuture<HttpResponse<String>> postAsync(HttpClient client, int port,
            String route, String json) {
        return client.sendAsync(request(port, route, json), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void assertResponse(HttpResponse<String> response, int status, String body) {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(body, response.body());
    }

    public static final class Guards implements RequestGuardFactory {
        static volatile byte[] ownedBody;
        static volatile String pathParameters;
        static volatile String query;
        static final AtomicInteger before = new AtomicInteger();
        static final AtomicInteger after = new AtomicInteger();

        public RequestGuard create(Class<?> owner, Method method) {
            if (owner != ScopedDtoController.class || !method.getName().equals("guarded")) return null;
            return new RequestGuard() {
                public void before(RequestGuardContext context) {
                    ownedBody = context.body();
                    pathParameters = context.pathParameters();
                    query = context.query();
                    before.incrementAndGet();
                }
                public <T> java.util.concurrent.CompletionStage<T> afterAsync(
                        java.util.concurrent.CompletionStage<T> stage) {
                    return stage.whenComplete((value, failure) -> after.incrementAndGet());
                }
            };
        }
    }

    public static final class Callbacks extends NativeBridge {
        static final Map<Integer, AtomicInteger> scoped = new ConcurrentHashMap<>();
        static final Map<Integer, AtomicInteger> heap = new ConcurrentHashMap<>();

        static int scoped(int id) { return scoped.getOrDefault(id, new AtomicInteger()).get(); }
        static int heap(int id) { return heap.getOrDefault(id, new AtomicInteger()).get(); }
        static int total() { return scoped.size() + heap.size(); }

        public static boolean handleRustAsyncScopedDtoRequest(int id, long requestId, ByteBuffer body, int length,
                String path, String query, String headers) {
            if (length > 0) {
                assertNotNull(body);
                assertTrue(body.isDirect());
                assertEquals(length, body.capacity());
            }
            scoped.computeIfAbsent(id, ignored -> new AtomicInteger()).incrementAndGet();
            return NativeBridge.handleRustAsyncScopedDtoRequest(id, requestId, body, length, path, query, headers);
        }

        public static boolean handleRustAsyncRequest(int id, long requestId, byte[] body,
                String path, String query, String headers) {
            heap.computeIfAbsent(id, ignored -> new AtomicInteger()).incrementAndGet();
            return NativeBridge.handleRustAsyncRequest(id, requestId, body, path, query, headers);
        }

        public static boolean handleRustAsyncBodylessRequest(int id, long requestId,
                String path, String query, String headers) {
            heap.computeIfAbsent(id, ignored -> new AtomicInteger()).incrementAndGet();
            return NativeBridge.handleRustAsyncBodylessRequest(id, requestId, path, query, headers);
        }
    }
}
