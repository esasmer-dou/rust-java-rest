package com.reactor.rust.bridge;

import com.reactor.rust.annotations.CookieValue;
import com.reactor.rust.annotations.HeaderParam;
import com.reactor.rust.annotations.PathVariable;
import com.reactor.rust.annotations.RequestBody;
import com.reactor.rust.annotations.RequestParam;
import com.reactor.rust.http.RawResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Uses a dedicated JVM because the native callback class is fixed for its lifetime. */
@EnabledIfSystemProperty(named = "reactor.test.native-http", matches = "true")
class NativeRequestMetadataBodyHttpTest {
    private static final int MAX_BODY_BYTES = 256;

    public static final class Endpoint {
        private final AtomicInteger recordCalls = new AtomicInteger();
        private final AtomicInteger asyncCalls = new AtomicInteger();

        public CompletableFuture<RawResponse> list(
                @RequestParam(value = "segment", defaultValue = "standard") String segment,
                @RequestParam(value = "limit", defaultValue = "3") int limit) {
            asyncCalls.incrementAndGet();
            return CompletableFuture.supplyAsync(() -> RawResponse.text(segment + "|" + limit,
                    "text/plain; charset=utf-8"));
        }

        public RawResponse post(@RequestBody byte[] body, @PathVariable("id") int id,
                                @RequestParam("limit") int limit,
                                @HeaderParam(value = "X-Tenant", required = true) String tenant,
                                @CookieValue("session") String session) {
            byte[] prefix = (id + "|" + limit + "|" + tenant + "|" + session + "|")
                    .getBytes(StandardCharsets.UTF_8);
            byte[] result = new byte[prefix.length + body.length];
            System.arraycopy(prefix, 0, result, 0, prefix.length);
            System.arraycopy(body, 0, result, prefix.length, body.length);
            return RawResponse.bytes(result, "application/octet-stream");
        }

        public RawResponse postRecord(@RequestBody ParameterReentryRequest body,
                                      @PathVariable("id") int id, @RequestParam("limit") int limit,
                                      @HeaderParam(value = "X-Tenant", required = true) String tenant,
                                      @CookieValue("session") String session) {
            recordCalls.incrementAndGet();
            return RawResponse.text(id + "|" + limit + "|" + tenant + "|" + session + "|" + body.name(),
                    "text/plain; charset=utf-8");
        }
    }

    @Test
    void selectiveMetadataPreservesBodyBindingAndValidationOnHyper() throws Exception {
        Class<?>[] types = {byte[].class, int.class, int.class, String.class, String.class};
        var method = Endpoint.class.getMethod("post", types);
        var metadata = MethodMetadata.getOrCreate(method, byte[].class, RawResponse.class);
        var registry = HandlerRegistry.getInstance();
        var endpoint = new Endpoint();
        int id = registry.registerHandler(endpoint, method, byte[].class, RawResponse.class);
        var full = route("/full/{id}", id, byte[].class);
        var selective = route("/selective/{id}", id, byte[].class);
        selective.selectRequestMetadata(metadata, false, false);

        var recordType = ParameterReentryRequest.class;
        types[0] = recordType;
        var recordMethod = Endpoint.class.getMethod("postRecord", types);
        int recordId = registry.registerHandler(endpoint, recordMethod, recordType, RawResponse.class);
        var fullRecord = route("/record/full/{id}", recordId, recordType);
        var selectiveRecord = route("/record/selective/{id}", recordId, recordType);
        selectiveRecord.selectRequestMetadata(MethodMetadata.getOrCreate(recordMethod, recordType, RawResponse.class),
                false, false);

        var listMethod = Endpoint.class.getMethod("list", String.class, int.class);
        int listId = registry.registerHandler(endpoint, listMethod, Void.class, RawResponse.class);
        var fullList = listRoute("/list/full", listId);
        var selectiveList = listRoute("/list/selective", listId);
        selectiveList.selectRequestMetadata(MethodMetadata.getOrCreate(listMethod, Void.class, RawResponse.class),
                false, false);
        registry.freeze();

        NativeBridge.configureRuntimeFromProperties();
        assertEquals(29, NativeBridge.nativeAbiVersion());
        NativeBridge.passNativeBridgeClass(NativeBridge.class);
        NativeBridge.registerRoutes(List.of(full, selective, fullRecord, selectiveRecord, fullList, selectiveList));
        int port = NativeBridge.startHttpServerAndGetPort(0);
        try (var client = HttpClient.newHttpClient()) {
            String payload = "{\"name\":\"\u0130stanbul\"}";
            var ok = compare(client, port, "", "unused=present&%6Cimit=7", payload, 200);
            assertEquals("application/octet-stream", ok.headers().firstValue("content-type").orElseThrow());
            assertEquals("42|7|retail|a+b|" + payload, new String(ok.body(), StandardCharsets.UTF_8));
            compare(client, port, "", "unused=present", payload, 400);
            compare(client, port, "", "limit=invalid", payload, 400);
            compare(client, port, "", "limit=7", "x".repeat(MAX_BODY_BYTES + 1), 413);
            compare(client, port, "", "limit=7", payload, 200);

            var recordOk = compare(client, port, "/record", "unused=present&%6Cimit=7", payload, 200);
            assertEquals("42|7|retail|a+b|\u0130stanbul", new String(recordOk.body(), StandardCharsets.UTF_8));
            compare(client, port, "/record", "limit=7", "{\"name\":", 400);
            compare(client, port, "/record", "unused=present", payload, 400);
            compare(client, port, "/record", "limit=7", payload, 200);
            assertEquals(4, endpoint.recordCalls.get());

            compareList(client, port, "unused=1", 200, "standard|3");
            compareList(client, port, "segment=%C4%B0stanbul&%6Cimit=7", 200, "\u0130stanbul|7");
            compareList(client, port, "segment=retail&limit=invalid", 400, null);
            compareList(client, port, "segment=retail&limit=2", 200, "retail|2");
            assertEquals(6, endpoint.asyncCalls.get());
        } finally {
            assertTrue(NativeBridge.stopHttpServer());
        }
    }

    private static RouteDef route(String path, int id, Class<?> requestType) {
        return new RouteDef("POST", path, id, requestType.getName(), RawResponse.class.getName(),
                false, true, true, true, false, MAX_BODY_BYTES, 4096);
    }

    private static RouteDef listRoute(String path, int id) {
        return new RouteDef("GET", path, id, Void.class.getName(), RawResponse.class.getName(),
                true, false, true, false, true, MAX_BODY_BYTES, 4096);
    }

    private static void compareList(HttpClient client, int port, String query, int status, String body)
            throws Exception {
        var full = get(client, port, "/list/full?" + query);
        var selective = get(client, port, "/list/selective?" + query);
        assertEquals(status, full.statusCode());
        assertEquals(status, selective.statusCode());
        assertEquals(full.headers().allValues("content-type"), selective.headers().allValues("content-type"));
        assertArrayEquals(full.body(), selective.body());
        if (body != null) {
            assertEquals(body, new String(selective.body(), StandardCharsets.UTF_8));
        }
    }

    private static HttpResponse<byte[]> get(HttpClient client, int port, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private static HttpResponse<byte[]> compare(HttpClient client, int port, String prefix, String query,
                                                 String payload, int status) throws Exception {
        var full = post(client, port, prefix + "/full/42?" + query, payload);
        var selective = post(client, port, prefix + "/selective/42?" + query, payload);
        assertEquals(status, full.statusCode());
        assertEquals(status, selective.statusCode());
        assertEquals(full.headers().allValues("content-type"), selective.headers().allValues("content-type"));
        assertArrayEquals(full.body(), selective.body());
        return selective;
    }

    private static HttpResponse<byte[]> post(HttpClient client, int port, String path,
                                               String payload) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .header("Cookie", "session=a%2Bb")
                .header("X-Tenant", "retail")
                .header("X-Unused", "discard")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }
}
