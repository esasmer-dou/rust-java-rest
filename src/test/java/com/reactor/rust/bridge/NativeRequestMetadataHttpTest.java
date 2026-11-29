package com.reactor.rust.bridge;

import com.reactor.rust.annotations.CookieValue;
import com.reactor.rust.annotations.HeaderParam;
import com.reactor.rust.annotations.RequestParam;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Uses a dedicated JVM because the native callback class is fixed for its lifetime. */
@EnabledIfSystemProperty(named = "reactor.test.native-http", matches = "true")
class NativeRequestMetadataHttpTest {
    public static void parameters(@RequestParam("id") String id,
            @HeaderParam("X-Tenant") String tenant, @CookieValue("session") String session) {}

    @Test
    void nativeTransferIsSelectiveWithoutChangingRawHandlerOrGuardMetadata() throws Exception {
        var method = getClass().getMethod("parameters", String.class, String.class, String.class);
        var metadata = MethodMetadata.getOrCreate(method, Void.class, String.class);
        var defaults = route("/default");
        var selected = route("/selected");
        var guarded = route("/guarded");
        var patterned = route("/pattern/{value}");
        String key = "reactor.rust.request-metadata.selective-enabled";
        String previous = System.getProperty(key);
        try {
            System.setProperty(key, "false");
            RouteScanner.selectRequestMetadata(defaults, metadata, false, false);
            System.setProperty(key, "true");
            RouteScanner.selectRequestMetadata(selected, metadata, false, false);
            RouteScanner.selectRequestMetadata(guarded, metadata, true, true);
            RouteScanner.selectRequestMetadata(patterned, metadata, false, false);
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
        var raw = route("/raw");
        var boundedFallback = route("/bounded");
        var excessive = metadata.queryParamNames[0];
        metadata.queryParamNames[0] = "x".repeat(8193);
        boundedFallback.selectRequestMetadata(metadata, false, false);
        metadata.queryParamNames[0] = excessive;
        NativeBridge.configureRuntimeFromProperties();
        assertEquals(29, NativeBridge.nativeAbiVersion());
        NativeBridge.passNativeBridgeClass(Callbacks.class);
        NativeBridge.registerRoutes(List.of(defaults, selected, guarded, raw, boundedFallback, patterned));
        int port = NativeBridge.startHttpServerAndGetPort(0);
        try (var client = HttpClient.newHttpClient()) {
            String query = "unused=large&id=1&id=%C4%B0stanbul+%2B&%69d=3";
            String result = get(client, port, "/selected?" + query);
            assertTrue(result.startsWith("id=1&id=%C4%B0stanbul+%2B&%69d=3\n--\n"), result);
            assertTrue(result.contains("x-tenant: last\n"), result);
            assertTrue(result.contains("cookie: session=a%2Bb\n"), result);
            assertFalse(result.contains("x-unused"), result);
            assertFalse(result.contains("unused=large"), result);
            assertTrue(get(client, port, "/raw?" + query).contains("x-unused: keep\n"));
            assertTrue(get(client, port, "/raw?" + query).startsWith(query));
            assertTrue(get(client, port, "/default?" + query).contains("x-unused: keep\n"));
            assertTrue(get(client, port, "/default?" + query).startsWith(query));
            assertTrue(get(client, port, "/guarded?" + query).contains("x-unused: keep\n"));
            assertTrue(get(client, port, "/guarded?" + query).startsWith(query));
            assertEquals(result, get(client, port, "/pattern/test?" + query));
            assertTrue(get(client, port, "/bounded?" + query).startsWith(query));
            assertTrue(get(client, port, "/selected").startsWith("\n--\n"));
        } finally {
            NativeBridge.stopHttpServer();
        }
    }

    private static RouteDef route(String path) {
        return new RouteDef("GET", path, 1, Void.class.getName(), String.class.getName(),
                true, false, true, true, false, 0, 32768);
    }

    private static String get(HttpClient client, int port, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Tenant", "first").header("x-tenant", "last")
                .header("Cookie", "session=a%2Bb").header("X-Unused", "keep").GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return response.body();
    }

    public static final class Callbacks {
        public static int handleRustBodylessRequestIntoBuffer(int id, ByteBuffer out, int offset,
                int capacity, String path, String query, String headers) {
            byte[] body = (query + "\n--\n" + headers).getBytes(StandardCharsets.UTF_8);
            int size = 18 + body.length;
            if (size > capacity) return -size;
            out.position(offset);
            out.put("RJRSPV1!".getBytes(StandardCharsets.US_ASCII)).putShort((short) 200)
                    .putInt(0).putInt(body.length).put(body);
            return size;
        }
    }
}
