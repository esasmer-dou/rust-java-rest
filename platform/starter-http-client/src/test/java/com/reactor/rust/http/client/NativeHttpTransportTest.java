package com.reactor.rust.http.client;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

/** No simulated transport: every success/failure below crosses a real loopback socket and JNI. */
@EnabledIfSystemProperty(named = "reactor.http-client.native-test-library", matches = ".+")
class NativeHttpTransportTest {
    @Test
    void byteArrayDecoderPreservesEmptyAndBinaryBodiesWithAndWithoutBreaker() throws Exception {
        byte[] binary = {0, (byte) 0xff, 31};
        server.createContext("/binary", exchange -> respond(exchange, 200, binary));
        server.createContext("/empty", exchange -> respond(exchange, 200, new byte[0]));
        open();
        var breaker = new CircuitBreakerState(8, 8, 50, 1000, 1, true);
        for (String path : List.of("/binary", "/empty")) {
            byte[] expected = path.equals("/binary") ? binary : new byte[0];
            assertArrayEquals(expected, get(path, 2000, 0).execute(byte[].class)
                    .toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertArrayEquals(expected, get(path, 2000, 0).executeResponse(byte[].class)
                    .toCompletableFuture().get(3, TimeUnit.SECONDS).body());
            assertArrayEquals(expected, get(path, 2000, 0)
                    .circuitExecute(byte[].class, breaker, breaker.acquirePermission())
                    .toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertArrayEquals(expected, get(path, 2000, 0)
                    .circuitExecuteResponse(byte[].class, breaker, breaker.acquirePermission())
                    .toCompletableFuture().get(3, TimeUnit.SECONDS).body());
        }
        assertEquals(CircuitBreakerState.Phase.CLOSED, breaker.phase());
    }

    private HttpServer server;
    private ThreadPoolExecutor serverWorkers;
    private final List<ReactorHttpClientRuntime> runtimes = new ArrayList<>();
    private final Map<String, String> previous = new HashMap<>();
    private ReactorHttpClientRuntime runtime;
    private ReactorHttpClientRuntime.Client client;

    @Test
    void localCapacityFailureKeepsThe503RestContract() throws Exception {
        property("reactor.http-client.max-inflight", "1");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/held", exchange -> {
            entered.countDown();
            try { release.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            respond(exchange, 200, "ok");
        });
        open();
        var admitted = get("/held", 2000, 0).execute(String.class).toCompletableFuture();
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            var rejected = assertThrows(CompletionException.class,
                    () -> get("/held", 2000, 0).execute(String.class).toCompletableFuture().join());
            assertInstanceOf(NativeHttpAdmissionException.class, rejected.getCause());
            assertEquals(503, com.reactor.rust.exception.HttpErrorMapper.map(rejected).status());
        } finally { release.countDown(); }
        assertEquals("ok", admitted.get(3, TimeUnit.SECONDS));
    }

    @Test
    void nativeTargetsMatchUriValidationAndEscapingWithoutReparsingOrdinaryPaths() {
        open();
        String origin = System.getProperty("test.native.base-url");
        for (String basePath : List.of("", "/base%20path", "/m\u00fc\u015fteri", "/e\u0301", "/\ud83d\ude00")) {
            property("test.native.base-url", origin + basePath);
            var owner = runtime.client("test.native.base-url");
            for (int ch = 0; ch < 128; ch++) {
                for (String prefix : List.of("/a", "/a?value=")) {
                    String path = prefix + (char) ch + "b";
                    String expected;
                    try {
                        expected = java.net.URI.create(origin + basePath + path).toASCIIString();
                    } catch (IllegalArgumentException invalid) {
                        assertThrows(IllegalArgumentException.class, () -> owner
                                .request("GET", path, null, null, 2000, 0, true).prepareNative(null));
                        continue;
                    }
                    assertEquals(expected, owner.request("GET", path, null, null, 2000, 0, true)
                            .prepareNative(null).uri, basePath + " char=" + ch);
                }
            }
            for (String path : List.of("/ordinary", "//not-an-origin/path", "/%2f%2F%20", "/%252F%00%0D%0A", "/./../item",
                    "/a-._~!$&'()*+,;=:@/b?x=a/b?c", "/a?x=[value]", "/fragment#part",
                    "/m\u00fc\u015fteri", "/e\u0301")) {
                String expected = java.net.URI.create(origin + basePath + path).toASCIIString();
                assertEquals(expected, owner.request("GET", path, null, null, 2000, 0, true)
                        .prepareNative(null).uri, basePath + path);
                assertEquals(java.net.URI.create(origin + basePath + path + "?city=%C4%B0stanbul%20%2B").toASCIIString(),
                        owner.request("GET", path, null, null, 2000, 0, true)
                                .query("city", "\u0130stanbul +").prepareNative(null).uri);
            }
            for (String path : List.of("/bad space", "/bad\\path", "/bad\r\nInjected", "/%", "/%2", "/%xz",
                    "/bad[value]", "/bad\u0000", "/{unresolved}")) {
                assertThrows(IllegalArgumentException.class, () -> owner
                        .request("GET", path, null, null, 2000, 0, true).prepareNative(null), basePath + path);
            }
        }
        for (String basePath : List.of("/\ud800", "/\udc00")) {
            property("test.native.base-url", origin + basePath);
            var owner = assertDoesNotThrow(() -> runtime.client("test.native.base-url"));
            for (String path : List.of("/ordinary", "/e\u0301")) {
                var original = java.net.URI.create(origin + basePath + path);
                String expected;
                try {
                    expected = original.toASCIIString();
                } catch (RuntimeException failure) {
                    assertThrows(failure.getClass(), () -> owner
                            .request("GET", path, null, null, 2000, 0, true).prepareNative(null));
                    continue;
                }
                assertEquals(expected, owner.request("GET", path, null, null, 2000, 0, true)
                        .prepareNative(null).uri);
            }
        }
    }

    @Test
    void nativeMetadataPreservesJdkHeaderValuesAndMethodValidationWithoutJdkRequestGraph() {
        open();
        var request = get("/headers-parity", 2000, 0)
                .header("X-Case", " \tvalue \t").header("x-case", "value")
                .header("X-Case", "second").header("X-Empty", "  ")
                .header("X-Latin", "\u00e9\u00ff").header("X-Tab", "a\tb");
        var expected = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://localhost/"))
                .header("Accept", "application/json")
                .header("X-Case", " \tvalue \t").header("x-case", "value")
                .header("X-Case", "second").header("X-Empty", "  ")
                .header("X-Latin", "\u00e9\u00ff").header("X-Tab", "a\tb").build().headers();
        var actual = request.prepareNative(null);
        var grouped = new java.util.TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < actual.headers.length; i += 2) {
            grouped.computeIfAbsent(actual.headers[i], ignored -> new ArrayList<>()).add(actual.headers[i + 1]);
        }
        assertEquals(expected.map(), grouped);
        assertEquals(2000, actual.timeoutMs);
        var padded = get("/headers-parity", 2000, 0)
                .header("X-Padded", " ".repeat(8192) + "value\t ").prepareNative(null);
        assertEquals("value", padded.headers[padded.headers.length - 1]);
        for (String value : List.of("\rvalue", "value\n", "a\u0000b", "a\u007fb", "\u0100")) {
            assertThrows(IllegalArgumentException.class, () -> java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("http://localhost/")).header("X-Bad", value));
            assertThrows(IllegalArgumentException.class, () -> get("/headers-parity", 2000, 0)
                    .header("X-Bad", value).prepareNative(null));
        }
        for (String name : List.of("", " X-Bad", "X Bad", "X-\u00e9", "X-Bad:")) {
            assertThrows(IllegalArgumentException.class, () -> get("/headers-parity", 2000, 0)
                    .header(name, "value").prepareNative(null));
        }
        for (String method : List.of("", "BAD METHOD", "GET\r", "CONNECT")) {
            assertThrows(IllegalArgumentException.class, () -> client
                    .request(method, "/headers-parity", null, null, 2000, 0, false).prepareNative(null));
        }
        assertEquals("CUSTOM-VERB", client.request("custom-verb", "/headers-parity", null, null, 2000, 0, false)
                .prepareNative(null).method);
    }

    @Test
    void nativeNullAndEmptyBodyKeepDistinctContentTypesAndInvalidHeadersReleaseAdmission() throws Exception {
        // A completed future may still be unwinding its bounded completion callback.
        property("reactor.http-client.max-inflight", "2");
        var calls = new AtomicInteger();
        server.createContext("/body-policy", exchange -> {
            calls.incrementAndGet();
            respond(exchange, 200, String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type")));
        });
        open();
        assertEquals("null", get("/body-policy", 2000, 0).execute(String.class).toCompletableFuture().join());
        assertEquals("application/json; charset=utf-8", client.request("POST", "/body-policy", null, null, 2000, 0, false)
                .body(new byte[0]).execute(String.class).toCompletableFuture().join());
        for (String name : List.of("Host", "Content-Length", "Transfer-Encoding", "Connection", "Expect", "Upgrade")) {
            var failure = assertThrows(CompletionException.class, () -> get("/body-policy", 2000, 0).header(name, "invalid")
                    .execute(String.class).toCompletableFuture().join());
            try {
                java.net.http.HttpRequest.newBuilder().header(name, "invalid");
                assertInstanceOf(IllegalStateException.class, failure.getCause());
            } catch (IllegalArgumentException rejectedByJdk) {
                assertInstanceOf(IllegalArgumentException.class, failure.getCause());
            }
            assertEquals("null", get("/body-policy", 2000, 0).execute(String.class).toCompletableFuture().join());
        }
        assertEquals(8, calls.get(), "Invalid requests must never reach the socket");
    }

    @Test
    void nativeEncodedByteLimitAndRawProviderHeaderBudgetSurviveFlatMetadata() {
        property("reactor.http-client.max-request-bytes", "8");
        property("test.native.header-provider", "true");
        property("test.native.header-count", "1");
        property("test.native.header-value", " ".repeat(8180) + "ok");
        server.createContext("/limits", exchange -> respond(exchange, 200, "ok"));
        open();
        var bytes = assertThrows(CompletionException.class, () -> client
                .request("POST", "/limits", null, null, 2000, 0, false).body("\u00e9".repeat(5))
                .execute(String.class).toCompletableFuture().join());
        assertEquals(413, assertInstanceOf(HttpClientException.class, bytes.getCause()).status());
        var headers = assertThrows(CompletionException.class, () -> get("/limits", 2000, 0)
                .execute(String.class).toCompletableFuture().join());
        assertEquals(413, assertInstanceOf(HttpClientException.class, headers.getCause()).status());
        property("test.native.header-value", "value");
        assertEquals("ok", get("/limits", 2000, 0).execute(String.class).toCompletableFuture().join());
    }

    @Test
    void framedEmptySmallAndChunkedBodiesPreservePayloadAndNativeOwnership() throws Exception {
        property("reactor.http-client.max-response-bytes", "8192");
        byte[] payload = new byte[128];
        java.util.Arrays.fill(payload, (byte) 0xa5);
        server.createContext("/framed-small", exchange -> respond(exchange, 200, payload));
        server.createContext("/framed-empty", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.createContext("/framed-head", exchange -> {
            exchange.getResponseHeaders().set("Content-Length", "4096");
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.createContext("/framed-chunked", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                for (int i = 0; i < payload.length; i += 16) {
                    output.write(payload, i, 16);
                    output.flush();
                }
            }
            exchange.close();
        });
        open();
        for (int attempt = 0; attempt < 4; attempt++) {
            for (String path : List.of("/framed-small", "/framed-chunked")) {
                assertArrayEquals(payload, get(path, 2000, 0).execute(byte[].class)
                        .toCompletableFuture().get(3, TimeUnit.SECONDS));
            }
            assertEquals(0, get("/framed-empty", 2000, 0).execute(byte[].class)
                    .toCompletableFuture().get(3, TimeUnit.SECONDS).length);
            assertEquals(0, client.request("HEAD", "/framed-head", null, null, 2000, 0, false)
                    .execute(byte[].class).toCompletableFuture().get(3, TimeUnit.SECONDS).length);
            for (String path : List.of("/framed-small", "/framed-empty", "/framed-chunked")) {
                try (var response = get(path, 2000, 0).executeNativeResponse()
                        .toCompletableFuture().get(3, TimeUnit.SECONDS)) {
                    assertTrue(response.ownsNativeResponse());
                    assertEquals(0, response.getBody().length);
                }
            }
        }
    }

    @Test
    void nativeBodyTransferDoesNotMaterializePayloadAndCanBeAbandoned() throws Exception {
        byte[] payload = new byte[48 * 1024];
        property("reactor.http-client.max-response-bytes", Integer.toString(payload.length));
        java.util.Arrays.fill(payload, (byte) 0xa5);
        server.createContext("/owned-body", exchange -> respond(exchange, 206, payload));
        open();
        for (int i = 0; i < 16; i++) {
            var response = get("/owned-body", 2000, 0).executeNativeResponse()
                    .toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertTrue(response.getNativeId() > 0);
            assertTrue(response.ownsNativeResponse());
            assertEquals(0, response.getBody().length, "The payload must remain native");
            response.close();
            response.close();
            assertFalse(response.ownsNativeResponse());
        }
        assertArrayEquals(payload, get("/owned-body", 2000, 0).execute(byte[].class)
                .toCompletableFuture().get(3, TimeUnit.SECONDS));
    }

    @Test
    void defaultRequestHeadersAreSharedWithoutCachingCallsOrContext() {
        try (var transport = new NativeHttpTransport()) {
            var first = transport.prepare("GET", "http://localhost/one", 1000, "/one",
                    "application/json", null, null, List.of());
            var second = transport.prepare("GET", "http://localhost/two", 2000, "/two",
                    "application/json", null, List.of(), List.of());
            assertNotSame(first, second);
            assertSame(first.headers, second.headers);
            assertArrayEquals(new String[]{"Accept", "application/json"}, first.headers);
            assertEquals("http://localhost/two", second.uri);
            assertEquals(2000, second.timeoutMs);
            assertEquals("/two", second.path());

            var supplied = new java.util.ArrayList<>(List.of("X-Caller", "one"));
            var custom = transport.prepare("GET", first.uri, 1000, "/one",
                    "application/json", null, supplied, List.of());
            supplied.set(1, "changed");
            assertNotSame(first.headers, custom.headers);
            assertArrayEquals(new String[]{"Accept", "application/json", "X-Caller", "one"}, custom.headers);

            AtomicInteger contexts = new AtomicInteger();
            OutboundHeaderProvider provider = target -> target.accept("X-Context", "" + contexts.incrementAndGet());
            var contextual = transport.prepare("GET", first.uri, 1000, "/one",
                    "application/json", null, null, List.of(provider));
            var next = transport.prepare("GET", first.uri, 1000, "/one",
                    "application/json", null, null, List.of(provider));
            assertArrayEquals(new String[]{"Accept", "application/json", "X-Context", "1"}, contextual.headers);
            assertArrayEquals(new String[]{"Accept", "application/json", "X-Context", "2"}, next.headers);
            assertArrayEquals(new String[]{"Accept", "application/json"}, first.headers);

            assertThrows(IllegalArgumentException.class, () -> transport.prepare("CONNECT", first.uri,
                    1000, "/one", "application/json", null, null, List.of()));
            assertThrows(IllegalArgumentException.class, () -> transport.prepare("GET\r\n", first.uri,
                    1000, "/one", "application/json", null, null, List.of()));
            assertThrows(HttpClientException.class, () -> transport.prepare("GET", "a".repeat(9000),
                    1000, "/one", "application/json", null, null, List.of()));
        }
    }

    @Test
    void fixedRequestHeadersDoNotBypassHeaderLimitsOrValidation() {
        property("reactor.http-client.max-headers", "1");
        try (var transport = new NativeHttpTransport()) {
            assertArrayEquals(new String[]{"Accept", "application/json"}, transport.prepare("GET",
                    "http://localhost/one", 1000, "/one", "application/json", null, null, List.of()).headers);
            assertThrows(HttpClientException.class, () -> transport.prepare("POST", "http://localhost/one",
                    1000, "/one", "application/json", "application/json", null, List.of()));
            assertThrows(HttpClientException.class, () -> transport.prepare("GET", "http://localhost/one",
                    1000, "/one", "application/json", null, List.of("X-Caller", "one"), List.of()));
            assertThrows(IllegalArgumentException.class, () -> transport.prepare("GET", "http://localhost/one",
                    1000, "/one", "application/json\r\nInjected: yes", null, null, List.of()));
        }
    }

    @Test
    void preparedMetadataIsSharedButCallsBodiesAndMutationsAreIndependent() throws Exception {
        property("reactor.http-client.native.prepared-requests-enabled", "true");
        var calls = new AtomicInteger();
        server.createContext("/base/prepared", exchange -> respond(exchange, 200,
                calls.incrementAndGet() + ":" + exchange.getRequestURI().getRawQuery()));
        openWithoutHeaderProviders();
        property("test.native.base-url", System.getProperty("test.native.base-url") + "/base");
        var owner = runtime.client("test.native.base-url");
        var plan = owner.prepare("GET", "/prepared", null, null, 2000, 0, true);
        var first = plan.request();
        var second = plan.request();
        assertNotSame(first, second);
        assertNotNull(first.nativeMetadata());
        assertSame(first.nativeMetadata(), second.nativeMetadata());
        assertEquals(NativeOutboundHttp.supportsPreparedRequests(), first.nativeMetadata().preparedId > 0);
        var breaker = new CircuitBreakerState(64, 16, 50, 1000, 1, true);
        assertEquals("1:null", HttpCircuitBreakerInvocation.execute(first, String.class, breaker,
                breaker.acquirePermission()).toCompletableFuture().get(3, TimeUnit.SECONDS));
        assertEquals("2:null", second.execute(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS));
        try (var owned = plan.request().executeNativeResponse().toCompletableFuture().get(3, TimeUnit.SECONDS)) {
            assertTrue(owned.ownsNativeResponse());
            assertEquals(0, owned.getBody().length, "Prepared requests must preserve native body ownership");
        }
        var mutated = plan.request().query("name", "İzmir").header("X-Per-Call", "one");
        assertNull(mutated.nativeMetadata());
        assertEquals("4:name=%C4%B0zmir", mutated.execute(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS));
        assertSame(first.nativeMetadata(), plan.request().nativeMetadata());
        assertThrows(IllegalArgumentException.class, () -> owner.prepare("GET", "/prepared", null, "bad\r\nvalue", 2000, 0, true));
        assertThrows(HttpClientException.class, () -> owner.prepare("GET", "/" + "a".repeat(9000), null, null, 2000, 0, true));
    }

    @Test
    void nativePreparationDefaultsOffAndIsFixedForTheRuntimeLifetime() throws Exception {
        server.createContext("/prepared-off", exchange -> respond(exchange, 200, "unchanged"));
        openWithoutHeaderProviders();
        property("reactor.http-client.native.prepared-requests-enabled", "true");
        var plan = client.prepare("GET", "/prepared-off", null, null, 2000, 0, true);
        assertEquals(0, plan.request().nativeMetadata().preparedId);
        assertEquals("unchanged", plan.request().execute(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS));
        property("reactor.http-client.native.prepared-requests-enabled", "false");
        var next = openWithoutHeaderProviders();
        assertEquals(0, next.client("test.native.base-url")
                .prepare("GET", "/prepared-off", null, null, 2000, 0, true).request().nativeMetadata().preparedId);
    }

    @Test
    void preparedAndDynamicRequestsPreserveEncodedTargetHostAndLargeBody() throws Exception {
        property("reactor.http-client.native.prepared-requests-enabled", "true");
        property("reactor.http-client.max-response-bytes", "49152");
        byte[] body = new byte[49152];
        java.util.Arrays.fill(body, (byte) 0xa5);
        String path = "/wire/%C4%B0zmir%2Fitem?key=%252F&key=+&empty=";
        var calls = new AtomicInteger();
        server.createContext("/wire/", exchange -> {
            assertEquals(path, exchange.getRequestURI().toASCIIString());
            assertEquals("127.0.0.1:" + server.getAddress().getPort(), exchange.getRequestHeaders().getFirst("Host"));
            calls.incrementAndGet();
            respond(exchange, 200, body);
        });
        openWithoutHeaderProviders();
        var plan = client.prepare("GET", path, null, null, 2000, 0, true);
        assertEquals(NativeOutboundHttp.supportsPreparedRequests(), plan.request().nativeMetadata().preparedId > 0);
        assertArrayEquals(body, plan.request().execute(byte[].class).toCompletableFuture().get(3, TimeUnit.SECONDS));
        assertArrayEquals(body, get(path, 2000, 0).execute(byte[].class).toCompletableFuture().get(3, TimeUnit.SECONDS));
        try (var owned = plan.request().executeNativeResponse().toCompletableFuture().get(3, TimeUnit.SECONDS)) {
            assertTrue(owned.ownsNativeResponse());
            assertEquals(0, owned.getBody().length);
        }
        assertEquals(3, calls.get());
    }

    private ReactorHttpClientRuntime openWithoutHeaderProviders() {
        ClassLoader previousLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(new ClassLoader(previousLoader) {
            @Override
            public java.util.Enumeration<java.net.URL> getResources(String name) throws IOException {
                return name.equals("META-INF/services/" + OutboundHeaderProvider.class.getName())
                        ? java.util.Collections.emptyEnumeration() : super.getResources(name);
            }
        });
        try { return open(); } finally { Thread.currentThread().setContextClassLoader(previousLoader); }
    }

    @Test
    void nativePreparedRequestsAreBoundedDeduplicatedAndRejectForeignIds() {
        open();
        if (!NativeOutboundHttp.supportsPreparedRequests()) {
            assertFalse(Boolean.getBoolean("reactor.http-client.prepared-required"));
            return;
        }
        long handle = NativeOutboundHttp.create(1, 1, 1, 1, 1, 1024, 8192, 16, 8192,
                1048576, 1000, 1000);
        try {
            String origin = System.getProperty("test.native.base-url");
            NativeOutboundHttp.register(handle, origin);
            String[] headers = {"Accept", "application/json"};
            int first = NativeOutboundHttp.prepare(handle, "GET", origin + "/bounded/0", headers);
            assertEquals(1, first);
            assertEquals(first, NativeOutboundHttp.prepare(handle, "GET", origin + "/bounded/0", headers));
            assertThrows(RuntimeException.class, () -> NativeOutboundHttp.sendPrepared(handle, 4096,
                    Integer.MIN_VALUE, new byte[0], 1000, 0, false));
            assertThrows(RuntimeException.class, () -> NativeOutboundHttp.sendPrepared(handle, 4096,
                    65, new byte[0], 1000, 0, false));
            assertThrows(RuntimeException.class, () -> NativeOutboundHttp.prepare(handle, "GET",
                    "http://unregistered.invalid/path", headers));
            assertThrows(RuntimeException.class, () -> NativeOutboundHttp.prepare(handle, "GET",
                    origin + "/bounded/invalid", new String[]{"Content-Length", "5"}));
            for (int index = 1; index < 64; index++) {
                assertEquals(index + 1, NativeOutboundHttp.prepare(handle, "GET", origin + "/bounded/" + index, headers));
            }
            assertEquals(0, NativeOutboundHttp.prepare(handle, "GET", origin + "/bounded/full", headers),
                    "A full optimization cache must fall back without increasing its bound");
        } finally {
            NativeOutboundHttp.stop(handle);
            NativeOutboundHttp.destroy(handle);
        }
    }

    @Test
    void preparedMethodsNeverFreezeContextualHeaderProviders() throws Exception {
        property("test.native.header-provider", "true");
        NativeHeaderProvider.BUILDS.set(0);
        server.createContext("/prepared-provider", exchange -> {
            assertNotNull(exchange.getRequestHeaders().getFirst("traceparent"));
            respond(exchange, 200, "context");
        });
        open();
        var plan = client.prepare("GET", "/prepared-provider", null, null, 2000, 0, true);
        assertEquals(0, NativeHeaderProvider.BUILDS.get(), "Preparation must not invoke a contextual provider");
        for (int i = 0; i < 3; i++) {
            var call = plan.request();
            assertNull(call.nativeMetadata());
            assertEquals("context", call.execute(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS));
        }
        assertEquals(3, NativeHeaderProvider.BUILDS.get());
    }

    @Test
    void idleCompletionWorkerParksWithoutJniPollingAndWakesForEveryBurstAndClose() throws Exception {
        server.createContext("/idle", exchange -> respond(exchange, 200, "awake"));
        open();
        Thread parked = null;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (parked == null && System.nanoTime() < deadline) {
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.getName().startsWith("reactor-http-native-completion-")
                        && LockSupport.getBlocker(thread) instanceof NativeHttpTransport) parked = thread;
            }
            if (parked == null) Thread.sleep(1);
        }
        assertNotNull(parked, "An idle runtime must park, not poll JNI every 50ms");
        for (int i = 0; i < 100; i++) {
            assertEquals("awake", get("/idle", 2000, 0).execute(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS));
        }
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!(LockSupport.getBlocker(parked) instanceof NativeHttpTransport) && System.nanoTime() < deadline) Thread.sleep(1);
        assertInstanceOf(NativeHttpTransport.class, LockSupport.getBlocker(parked));
        runtime.close();
        parked.join(3000);
        assertFalse(parked.isAlive(), "Close must wake a parked completion worker");
    }

    @Test
    void shortActivityGapsDoNotForceOneJavaParkPerReply() throws Exception {
        server.createContext("/short-gap", exchange -> respond(exchange, 200, "awake"));
        open();
        try (var transport = new NativeHttpTransport()) {
            transport.start();
            transport.register(java.net.URI.create(System.getProperty("test.native.base-url")));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (transport.idleParkCount() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
            assertTrue(transport.idleParkCount() > 0, "Startup must park without an initial polling cycle");
            long before = transport.idleParkCount();
            var breaker = new CircuitBreakerState(64, 16, 50, 1000, 1, true);
            for (int i = 0; i < 30; i++) {
                assertEquals("awake", transport.executeProtectedBody(get("/short-gap", 2000, 0),
                        bytes -> new String(bytes, StandardCharsets.UTF_8), breaker, breaker.acquirePermission())
                        .get(3, TimeUnit.SECONDS));
                Thread.sleep(2);
            }
            assertTrue(transport.idleParkCount() - before < 15,
                    "Short gaps should not repeatedly switch from native waiting to Java park/unpark");
            long during = transport.idleParkCount();
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (transport.idleParkCount() == during && System.nanoTime() < deadline) Thread.sleep(1);
            assertTrue(transport.idleParkCount() > during, "A genuinely idle client must eventually park");
        }
    }

    @Test
    void unusedHeaderFieldsStillRejectMalformedFrameLengths() {
        byte[] frameBytes = java.nio.ByteBuffer.allocate(12).putInt(4).putInt(123).putInt(456).array();
        byte[] unchanged = frameBytes.clone();
        var valid = new NativeHttpTransport.CompletionMetadata();
        valid.reset(frameBytes);
        NativeHttpTransport.skipHeaderField(valid);
        assertEquals(456, valid.getInt());
        assertArrayEquals(unchanged, frameBytes);
        for (int invalid : new int[]{-1, 1, Integer.MAX_VALUE}) {
            var frame = new NativeHttpTransport.CompletionMetadata();
            frame.reset(java.nio.ByteBuffer.allocate(4).putInt(invalid).array());
            assertThrows(IllegalStateException.class, () -> NativeHttpTransport.skipHeaderField(frame));
        }
        var truncated = new NativeHttpTransport.CompletionMetadata();
        truncated.reset(new byte[3]);
        assertThrows(java.nio.BufferUnderflowException.class,
                () -> NativeHttpTransport.skipHeaderField(truncated));
    }

    @Test
    void completionMetadataCursorPreservesBigEndianValuesAndClearsBetweenFrames() {
        var cursor = new NativeHttpTransport.CompletionMetadata();
        for (long id : new long[]{0, -1, Long.MIN_VALUE, Long.MAX_VALUE, 0x12345678abcdef01L}) {
            byte[] frame = java.nio.ByteBuffer.allocate(12).putLong(id).putInt(Integer.MIN_VALUE).array();
            cursor.reset(frame);
            assertEquals(id, cursor.getLong());
            assertEquals(Integer.MIN_VALUE, cursor.getInt());
            assertFalse(cursor.hasRemaining());
            assertThrows(java.nio.BufferUnderflowException.class, cursor::getInt);
            cursor.reset(frame);
            cursor.clear();
            assertEquals(0, cursor.remaining(), "Idle workers must release the previous frame");
            assertThrows(java.nio.BufferUnderflowException.class, cursor::getInt);
        }
        cursor.reset(new byte[7]);
        assertThrows(java.nio.BufferUnderflowException.class, cursor::getLong);
        cursor.clear();
        assertThrows(IllegalStateException.class, () -> cursor.skip(-1));
        assertThrows(IllegalStateException.class, () -> cursor.skip(1));
    }

    @Test
    void responseHeadersRemainImmutableAndIndependentOfStatusBodyAndJniFrame() {
        var cursor = new NativeHttpTransport.CompletionMetadata();
        byte[] headers = headerFrame("x-empty", "", "x-latin", "\u00e9\u00ff", "set-cookie", "first", "set-cookie", "second");
        byte[] firstFrame = java.nio.ByteBuffer.allocate(headers.length + 12)
                .putInt(200).put(headers).putInt(4).putInt(123).array();
        cursor.reset(firstFrame);
        assertEquals(200, cursor.getInt());
        var first = cursor.readHeaders(4, true);
        assertEquals(List.of("first", "second"), first.allValues("set-cookie"));
        assertEquals("\u00e9\u00ff", first.firstValue("x-latin").orElseThrow());
        assertEquals("", first.firstValue("x-empty").orElseThrow());
        assertEquals(4, cursor.getInt());
        assertEquals(123, cursor.getInt());
        assertFalse(cursor.hasRemaining());
        java.util.Arrays.fill(firstFrame, (byte) 0);
        cursor.clear();
        cursor.reset(java.nio.ByteBuffer.allocate(headers.length + 8).putInt(201).put(headers).putInt(0).array());
        assertEquals(201, cursor.getInt());
        var second = cursor.readHeaders(4, true);
        assertEquals(first, second);
        assertNotSame(first, second, "Completion workers must not retain response header graphs");
        assertEquals(0, cursor.getInt());
        assertFalse(cursor.hasRemaining());
        assertThrows(UnsupportedOperationException.class, () -> first.allValues("set-cookie").add("third"));
        assertThrows(UnsupportedOperationException.class, () -> first.map().clear());
    }

    @Test
    void smallHeaderFramesPreserveJdkNormalizationDuplicatesAndFrameOwnership() {
        var cursor = new NativeHttpTransport.CompletionMetadata();
        for (String[] fields : List.of(new String[]{}, new String[]{"x", ""},
                new String[]{"Content-Type", " application/json "},
                new String[]{"x-latin", "\u00e9\u00ff", "Content-Length", "128"},
                new String[]{"set-cookie", "first", "set-cookie", "second"},
                new String[]{"x", "same", "x", "same"})) {
            var reference = new HashMap<String, List<String>>();
            for (int i = 0; i < fields.length; i += 2) {
                reference.computeIfAbsent(fields[i], key -> new ArrayList<>()).add(fields[i + 1]);
            }
            var expected = java.net.http.HttpHeaders.of(reference, (name, value) -> true);
            byte[] frame = headerFrame(fields);
            cursor.reset(frame);
            var actual = cursor.readHeaders(2, true);
            assertEquals(expected, actual);
            assertFalse(cursor.hasRemaining());
            java.util.Arrays.fill(frame, (byte) 0);
            cursor.clear();
            assertEquals(expected, actual, "Returned headers must not depend on the JNI frame");
            assertThrows(UnsupportedOperationException.class, () -> actual.map().clear());
        }
        cursor.reset(headerFrame("X-Name", "first", "x-name", "second"));
        assertThrows(IllegalArgumentException.class, () -> cursor.readHeaders(2, true),
                "Case-colliding names must retain the existing HttpHeaders.of contract");
        byte[] twoHeaders = headerFrame("x", "first", "y", "second");
        cursor.reset(java.util.Arrays.copyOf(twoHeaders, twoHeaders.length - 1));
        assertThrows(IllegalStateException.class, () -> cursor.readHeaders(2, true));
    }

    @Test
    void standardAndSameLengthHeaderValuesRemainIndependent() {
        var cursor = new NativeHttpTransport.CompletionMetadata();
        for (String value : List.of("application/json", "application/octet-stream",
                "application/json; charset=utf-8", "text/plain; charset=utf-8")) {
            cursor.reset(headerFrame("content-type", value, "content-length", "128"));
            var headers = cursor.readHeaders(2, true);
            assertTrue(headers.map().containsKey("content-type"));
            assertEquals(value, headers.firstValue("content-type").orElseThrow());
            assertEquals("128", headers.firstValue("content-length").orElseThrow());
            String changed = value.substring(0, value.length() - 1) + "X";
            cursor.reset(headerFrame("content-type", changed, "x-user-value", "\u00e9"));
            var next = cursor.readHeaders(2, true);
            assertEquals(changed, next.firstValue("content-type").orElseThrow());
            assertEquals("\u00e9", next.firstValue("x-user-value").orElseThrow());
            assertEquals(value, headers.firstValue("content-type").orElseThrow());
        }
        cursor.reset(headerFrame("Content-Type", "application/json", "content-typeX", "custom"));
        var mixed = cursor.readHeaders(2, true);
        assertTrue(mixed.map().containsKey("Content-Type"));
        assertEquals("custom", mixed.firstValue("content-typeX").orElseThrow());
        cursor.clear();
        assertEquals(0, cursor.remaining());
    }

    @Test
    void headerFramesAboveTheInitialMapCapacityPreserveEveryValue() {
        var fields = new String[64];
        var reference = new HashMap<String, List<String>>();
        for (int i = 0; i < 32; i++) {
            String name = "x-header-" + (i % 20);
            String value = "value-" + i;
            fields[i * 2] = name;
            fields[i * 2 + 1] = value;
            reference.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
        }
        var cursor = new NativeHttpTransport.CompletionMetadata();
        byte[] frame = headerFrame(fields);
        cursor.reset(frame);
        var actual = cursor.readHeaders(32, true);
        assertEquals(java.net.http.HttpHeaders.of(reference, (name, value) -> true), actual);
        assertFalse(cursor.hasRemaining());
        java.util.Arrays.fill(frame, (byte) 0);
        cursor.clear();
        assertEquals(List.of("value-0", "value-20"), actual.allValues("x-header-0"));
        assertEquals("value-19", actual.firstValue("x-header-19").orElseThrow());
    }

    @Test
    void changingHeadersAndDuplicateOrderRemainIndependentOfPreviousResponses() {
        var cursor = new NativeHttpTransport.CompletionMetadata();
        cursor.reset(headerFrame("x-name", "first", "set-cookie", "one", "set-cookie", "two"));
        var first = cursor.readHeaders(3, true);
        cursor.clear();
        cursor.reset(headerFrame("x-name", "other", "set-cookie", "one", "set-cookie", "two"));
        var changed = cursor.readHeaders(3, true);
        assertNotSame(first, changed);
        assertEquals("other", changed.firstValue("x-name").orElseThrow());
        cursor.reset(headerFrame("x-name", "other", "set-cookie", "two", "set-cookie", "one"));
        var orderOnly = cursor.readHeaders(3, true);
        assertNotSame(changed, orderOnly);
        assertEquals(List.of("two", "one"), orderOnly.allValues("set-cookie"));
        cursor.reset(headerFrame("x-next", "other", "set-cookie", "two", "set-cookie", "one"));
        var reordered = cursor.readHeaders(3, true);
        assertNotSame(orderOnly, reordered);
        assertEquals(List.of("two", "one"), reordered.allValues("set-cookie"));
        assertEquals(List.of("one", "two"), first.allValues("set-cookie"));
        assertEquals("first", first.firstValue("x-name").orElseThrow());
    }

    @Test
    void parsingDoesNotRetainSmallOrLargeResponseHeaderGraphs() {
        var cursor = new NativeHttpTransport.CompletionMetadata();
        for (int size : new int[]{1023, 1024, 1025}) {
            byte[] frame = headerFrame("x", "a".repeat(size - 13));
            assertEquals(size, frame.length);
            cursor.reset(frame);
            var first = cursor.readHeaders(1, true);
            cursor.clear();
            cursor.reset(frame.clone());
            var second = cursor.readHeaders(1, true);
            assertEquals(first, second);
            assertNotSame(first, second);
        }
        byte[] small = headerFrame("x", "small");
        cursor.reset(small);
        var original = cursor.readHeaders(1, true);
        cursor.reset(headerFrame("x", "b".repeat(1012)));
        cursor.readHeaders(1, true);
        cursor.reset(small);
        var afterLarge = cursor.readHeaders(1, true);
        assertNotSame(original, afterLarge);
        cursor.clear();
        cursor.reset(small);
        assertNotSame(afterLarge, cursor.readHeaders(1, true));
        cursor.reset(headerFrame());
        var empty = cursor.readHeaders(0, true);
        cursor.reset(headerFrame());
        assertEquals(empty, cursor.readHeaders(0, true));
        assertTrue(empty.map().isEmpty());
    }

    @Test
    void idleCompletionWorkerProducesIndependentResponseHeaders() throws Exception {
        open();
        try (var rawServer = new java.net.ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            byte[] wire = ("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n"
                    + "Connection: close\r\nX-Stable: same\r\n\r\nawake").getBytes(StandardCharsets.US_ASCII);
            var serving = new java.util.concurrent.FutureTask<Void>(() -> {
                for (int i = 0; i < 2; i++) {
                    try (var socket = rawServer.accept()) {
                        socket.setSoTimeout(3000);
                        var input = new java.io.BufferedReader(new java.io.InputStreamReader(
                                socket.getInputStream(), StandardCharsets.US_ASCII));
                        boolean ended = false;
                        for (int line = 0; line < 32; line++) {
                            String value = input.readLine();
                            if (value == null) throw new IOException("Unexpected request EOF");
                            if (value.isEmpty()) { ended = true; break; }
                        }
                        if (!ended) throw new IOException("Request header limit exceeded");
                        socket.getOutputStream().write(wire);
                        socket.getOutputStream().flush();
                    }
                }
                return null;
            });
            Thread producer = Thread.ofPlatform().name("native-idle-header-fixture").start(serving);
            try (var transport = new NativeHttpTransport()) {
                String host = rawServer.getInetAddress().getHostAddress();
                property("test.raw.base-url", "http://" + (host.contains(":") ? "[" + host + "]" : host)
                        + ":" + rawServer.getLocalPort());
                var origin = java.net.URI.create(System.getProperty("test.raw.base-url"));
                var owner = runtime.client("test.raw.base-url");
                transport.start();
                transport.register(origin);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (transport.idleParkCount() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
                assertTrue(transport.idleParkCount() > 0);
                long parked = transport.idleParkCount();
                var first = transport.execute(owner.request("GET", "/idle", null, null, 2000, 0, true),
                        bytes -> bytes, true).get(3, TimeUnit.SECONDS);
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (transport.idleParkCount() == parked && System.nanoTime() < deadline) Thread.sleep(1);
                assertTrue(transport.idleParkCount() > parked, "The worker must genuinely reach idle parking");
                var second = transport.execute(owner.request("GET", "/idle", null, null, 2000, 0, true),
                        bytes -> bytes, true).get(3, TimeUnit.SECONDS);
                assertEquals(first.headers(), second.headers());
                assertNotSame(first.headers(), second.headers(), "A worker must not retain a previous response header graph");
                assertArrayEquals("awake".getBytes(StandardCharsets.US_ASCII), second.body());
                serving.get(3, TimeUnit.SECONDS);
            } finally {
                rawServer.close();
                producer.join(3000);
                assertFalse(producer.isAlive(), "The bounded socket fixture must terminate");
            }
        }
    }

    @Test
    void headerParsingAndSkippingEnforceLimitsTruncationAndBodySuffixValidation() {
        var cursor = new NativeHttpTransport.CompletionMetadata();
        byte[] headers = headerFrame("x", "value");
        cursor.reset(headers);
        cursor.readHeaders(1, true);
        cursor.reset(headers);
        assertThrows(IllegalStateException.class, () -> cursor.readHeaders(0, true));
        cursor.reset(java.util.Arrays.copyOf(headers, headers.length - 1));
        assertThrows(IllegalStateException.class, () -> cursor.readHeaders(1, true));
        for (byte[] invalid : List.of(new byte[3], java.nio.ByteBuffer.allocate(4).putInt(-1).array(),
                java.nio.ByteBuffer.allocate(8).putInt(1).putInt(-1).array())) {
            cursor.reset(invalid);
            assertThrows(RuntimeException.class, () -> cursor.readHeaders(1, true));
            cursor.reset(invalid);
            assertThrows(RuntimeException.class, () -> cursor.readHeaders(1, false));
        }
        cursor.reset(headers);
        assertNull(cursor.readHeaders(1, false));
        assertFalse(cursor.hasRemaining());
        cursor.reset(headers);
        cursor.readHeaders(1, true);
        assertThrows(java.nio.BufferUnderflowException.class, cursor::getInt,
                "Valid headers must not hide a missing body length");
        cursor.reset(java.nio.ByteBuffer.allocate(headers.length + 5).put(headers).putInt(0).put((byte) 1).array());
        cursor.readHeaders(1, true);
        assertEquals(0, cursor.getInt());
        assertTrue(cursor.hasRemaining(), "The caller must still reject trailing bytes after the body length");
    }

    private static byte[] headerFrame(String... fields) {
        assertEquals(0, fields.length % 2);
        var encoded = new ArrayList<byte[]>(fields.length);
        int length = Integer.BYTES;
        for (String field : fields) {
            byte[] bytes = field.getBytes(StandardCharsets.ISO_8859_1);
            encoded.add(bytes);
            length += Integer.BYTES + bytes.length;
        }
        var frame = java.nio.ByteBuffer.allocate(length).putInt(fields.length / 2);
        for (byte[] bytes : encoded) frame.putInt(bytes.length).put(bytes);
        return frame.array();
    }

    @Test
    void protectedBodySkipsHeaderObjectsWithoutChangingResponseHeaderApi() {
        server.createContext("/header-projection", exchange -> {
            exchange.getResponseHeaders().add("X-Projection", "one");
            exchange.getResponseHeaders().add("X-Projection", "two");
            respond(exchange, 200, "kept");
        });
        open();
        var breaker = new CircuitBreakerState(64, 16, 50, 1000, 1, true);
        assertEquals("kept", HttpCircuitBreakerInvocation.execute(get("/header-projection", 2000, 0),
                String.class, breaker, breaker.acquirePermission()).toCompletableFuture().join());
        var response = HttpCircuitBreakerInvocation.executeResponse(get("/header-projection", 2000, 0),
                String.class, breaker, breaker.acquirePermission()).toCompletableFuture().join();
        assertEquals(200, response.status());
        assertEquals("kept", response.body());
        assertEquals(Set.of("one", "two"), Set.copyOf(response.headers().allValues("X-Projection")));
    }

    @Test
    void nativeProtectedBodyCompletesWithTheOwnedDecoderValue() throws Exception {
        byte[] expected = {0, (byte) 0xff, (byte) 0xc3, (byte) 0xb6};
        server.createContext("/owned-body", exchange -> respond(exchange, 200, expected));
        open();
        var seen = new AtomicReference<byte[]>();
        var breaker = new CircuitBreakerState(64, 16, 50, 1000, 1, true);
        try (var transport = new NativeHttpTransport()) {
            transport.start();
            transport.register(java.net.URI.create(System.getProperty("test.native.base-url")));
            byte[] body = transport.executeProtectedBody(get("/owned-body", 2000, 0), bytes -> {
                seen.set(bytes);
                return bytes;
            }, breaker, breaker.acquirePermission()).get(3, TimeUnit.SECONDS);
            assertSame(seen.get(), body, "The body-only future must carry the decoder value itself");
            assertArrayEquals(expected, body);
            assertEquals(CircuitBreakerState.Phase.CLOSED, breaker.phase());
        }
    }

    @Test
    void nativeProtectedBodyListsAndHttpFailuresKeepTheirOutcomeRules() {
        server.createContext("/body-list", exchange -> respond(exchange, 200, "[\"one\",\"two\"]"));
        server.createContext("/body-status", exchange -> respond(exchange, 503, "unavailable"));
        open();
        var listBreaker = new CircuitBreakerState(1, 1, 100, 1000, 1, true);
        assertEquals(List.of("one", "two"), HttpCircuitBreakerInvocation.executeList(
                get("/body-list", 2000, 0), String.class, listBreaker, listBreaker.acquirePermission()).toCompletableFuture().join());
        assertEquals(CircuitBreakerState.Phase.CLOSED, listBreaker.phase());
        for (boolean record : new boolean[]{false, true}) {
            var breaker = new CircuitBreakerState(1, 1, 100, 1000, 1, record);
            var failure = assertThrows(CompletionException.class, () -> HttpCircuitBreakerInvocation.execute(
                    get("/body-status", 2000, 0), String.class, breaker, breaker.acquirePermission()).toCompletableFuture().join());
            assertEquals(503, assertInstanceOf(HttpClientException.class, failure.getCause()).status());
            assertEquals(record ? CircuitBreakerState.Phase.OPEN : CircuitBreakerState.Phase.CLOSED, breaker.phase());
        }
    }

    @Test
    void nativeBreakerRecordsStatusAndListDecodeAtTheExistingCompletionBoundary() {
        server.createContext("/list", exchange -> respond(exchange, 503, "[\"ok\"]"));
        server.createContext("/invalid", exchange -> respond(exchange, 200, "not-json"));
        open();
        for (boolean record : new boolean[]{false, true}) {
            var breaker = new CircuitBreakerState(1, 1, 100, 1000, 1, record);
            var response = HttpCircuitBreakerInvocation.executeListResponse(get("/list", 2000, 0), String.class,
                    breaker, breaker.acquirePermission()).toCompletableFuture().join();
            assertEquals(503, response.status());
            assertEquals(List.of("ok"), response.body());
            assertEquals(record ? CircuitBreakerState.Phase.OPEN : CircuitBreakerState.Phase.CLOSED, breaker.phase());
        }
        var decodeFailure = new CircuitBreakerState(1, 1, 100, 1000, 1, false);
        assertThrows(CompletionException.class, () -> HttpCircuitBreakerInvocation.executeList(get("/invalid", 2000, 0),
                String.class, decodeFailure, decodeFailure.acquirePermission()).toCompletableFuture().join());
        assertEquals(CircuitBreakerState.Phase.OPEN, decodeFailure.phase());
    }

    @Test
    void nativeBreakerCancellationCountsOnceAndDoesNotReplayALateReply() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sendBlocker = new CountDownLatch(1);
        var callbackEntered = new CountDownLatch(1);
        var callbackRelease = new CountDownLatch(1);
        var lateReplyFinished = new CountDownLatch(1);
        server.createContext("/pending", exchange -> {
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Late reply was not released");
                respond(exchange, 200, "late");
            }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); lateReplyFinished.countDown(); }
        });
        server.createContext("/blocker", exchange -> {
            try {
                if (!sendBlocker.await(10, TimeUnit.SECONDS)) throw new AssertionError("Blocker response was not released");
                respond(exchange, 200, "held");
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.createContext("/ok", exchange -> respond(exchange, 200, "ok"));
        open();
        var breaker = new CircuitBreakerState(64, 2, 50, 1000, 1, true);
        try {
            // Hold this runtime's completion worker so native acknowledgement cannot
            // complete the dependent future before the explicit cancellation assertion.
            var blocker = get("/blocker", 5000, 0).execute(String.class).thenApply(value -> {
                callbackEntered.countDown();
                try {
                    if (!callbackRelease.await(10, TimeUnit.SECONDS)) throw new AssertionError("Callback was not released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return value;
            }).toCompletableFuture();
            sendBlocker.countDown();
            assertTrue(callbackEntered.await(4, TimeUnit.SECONDS));
            var root = HttpCircuitBreakerInvocation.execute(get("/pending", 5000, 0), String.class,
                    breaker, breaker.acquirePermission()).toCompletableFuture();
            var result = root.thenApply(value -> value);
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            assertTrue(result.cancel(false));
            assertTrue(result.isCancelled());
            assertEquals(CircuitBreakerState.Phase.CLOSED, breaker.phase(), "One cancellation, not two outcomes");
            callbackRelease.countDown();
            assertThrows(java.util.concurrent.CancellationException.class, () -> root.get(3, TimeUnit.SECONDS));
            assertEquals("held", blocker.get(3, TimeUnit.SECONDS));
            release.countDown();
            assertTrue(lateReplyFinished.await(3, TimeUnit.SECONDS));
            assertEquals("ok", get("/ok", 2000, 0).execute(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS));
            assertEquals(CircuitBreakerState.Phase.CLOSED, breaker.phase(), "Late native completion must not record again");
            breaker.recordSuccess(breaker.acquirePermission());
            assertEquals(CircuitBreakerState.Phase.OPEN, breaker.phase(), "Exactly one failure and one success");
        } finally {
            sendBlocker.countDown(); callbackRelease.countDown(); release.countDown();
        }
    }

    @Test
    void staleNativeHandleCannotRegisterStopCancelOrDestroyAReusedClientSlot() throws Exception {
        NativeOutboundHttp.loadAndProbe();
        server.createContext("/registry", exchange -> respond(exchange, 200, "alive"));
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        long old = NativeOutboundHttp.create(1, 2, 1, 1, 1, 256, 256, 16, 8192, 1048576, 1000, 1000);
        NativeOutboundHttp.destroy(old);
        long current = NativeOutboundHttp.create(1, 2, 1, 1, 1, 256, 256, 16, 8192, 1048576, 1000, 1000);
        try {
            assertNotEquals(old, current);
            assertThrows(IllegalStateException.class, () -> NativeOutboundHttp.register(old, url));
            NativeOutboundHttp.stop(old);
            assertFalse(NativeOutboundHttp.cancel(old, 1));
            NativeOutboundHttp.destroy(old);
            NativeOutboundHttp.register(current, url);
            NativeOutboundHttp.send(current, 1, "GET", url + "/registry", new String[0], new byte[0], 2000, 0);
            byte[] completion = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (completion == null && System.nanoTime() < deadline) completion = NativeOutboundHttp.poll(current, 100);
            assertNotNull(completion);
            var frame = java.nio.ByteBuffer.wrap(completion);
            assertEquals(1, frame.getLong());
            assertEquals(0, frame.getInt(), "No stale-handle operation may stop the new generation");
            assertEquals(200, frame.getInt());
        } finally { NativeOutboundHttp.destroy(current); }
    }

    @Test
    void splitCompletionKeepsOneOwnedBodyAndReusesOnlyTheMetadataHolder() throws Exception {
        NativeOutboundHttp.loadAndProbe();
        byte[] expected = new byte[4096];
        java.util.Arrays.fill(expected, (byte) 0xf7);
        expected[17] = 0;
        server.createContext("/split", exchange -> {
            exchange.getResponseHeaders().add("X-Split", "one");
            exchange.getResponseHeaders().add("X-Split", "two");
            respond(exchange, 200, expected);
        });
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        long handle = NativeOutboundHttp.create(1, 2, 1, 1, 1, 256, 8192, 16, 8192, 1048576, 1000, 1000);
        Object[] holder = new Object[1];
        byte[] first = null;
        try {
            NativeOutboundHttp.register(handle, url);
            assertThrows(IllegalStateException.class, () -> NativeOutboundHttp.pollBody(handle, new Object[2], 0));
            for (int i = 1; i <= 20; i++) {
                long id = ((long) i) << 12;
                NativeOutboundHttp.send(handle, id, "GET", url + "/split", new String[0], new byte[0], 2000, 0);
                byte[] body = null;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (body == null && System.nanoTime() < deadline) body = NativeOutboundHttp.pollBody(handle, holder, 100);
                assertNotNull(body);
                assertArrayEquals(expected, body);
                byte[] metadata = assertInstanceOf(byte[].class, holder[0]);
                assertTrue(metadata.length < 512, "Metadata must not contain the 4 KiB body");
                var frame = java.nio.ByteBuffer.wrap(metadata);
                assertEquals(id, frame.getLong());
                assertEquals(0, frame.getInt());
                assertEquals(200, frame.getInt());
                int headers = frame.getInt();
                for (int h = 0; h < headers * 2; h++) { int size = frame.getInt(); frame.position(frame.position() + size); }
                assertEquals(expected.length, frame.getInt());
                assertFalse(frame.hasRemaining());
                if (first == null) first = body;
                else assertNotSame(first, body, "Callers own their byte[]; no shared worker body may escape");
                holder[0] = null;
            }
            assertArrayEquals(expected, first);
            holder[0] = new byte[1];
            assertNull(NativeOutboundHttp.pollBody(handle, holder, 0));
            assertNull(holder[0], "Idle polling must not retain the previous metadata");
        } finally { NativeOutboundHttp.destroy(handle); }
    }

    @Test
    void ownedCompletionKeepsHeadersNativeAndLeavesDecodedResponseUnchanged() throws Exception {
        NativeOutboundHttp.loadAndProbe();
        byte[] expected = new byte[8192];
        property("reactor.http-client.max-response-bytes", Integer.toString(expected.length));
        java.util.Arrays.fill(expected, (byte) 0xa5);
        server.createContext("/compact-owned", exchange -> {
            exchange.getResponseHeaders().add("Set-Cookie", "a=1");
            exchange.getResponseHeaders().add("Set-Cookie", "b=2");
            exchange.getResponseHeaders().add("X-Large", "a".repeat(2048));
            respond(exchange, 206, expected);
        });
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        long handle = NativeOutboundHttp.create(1, 2, 1, 1, 1, 256, 8192, 16, 8192, 1048576, 1000, 1000);
        int nativeId = 0;
        try {
            NativeOutboundHttp.register(handle, url);
            NativeOutboundHttp.sendOwned(handle, 4096, "GET", url + "/compact-owned", new String[0], new byte[0], 2000, 0);
            Object[] holder = new Object[1];
            byte[] body = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (body == null && System.nanoTime() < deadline) body = NativeOutboundHttp.pollNativeBody(handle, holder, 100);
            assertNotNull(body);
            var metadata = java.nio.ByteBuffer.wrap(assertInstanceOf(byte[].class, holder[0]));
            nativeId = metadata.getInt();
            assertTrue(nativeId > 0);
            assertEquals(28, metadata.capacity(), "Forwarded headers must stay native");
            assertEquals(4096, metadata.getLong());
            assertEquals(0, metadata.getInt());
            assertEquals(206, metadata.getInt());
            assertEquals(0, metadata.getInt());
            assertEquals(expected.length, metadata.getInt());
            assertFalse(metadata.hasRemaining());
            assertEquals(0, body.length);
        } finally {
            if (nativeId > 0) com.reactor.rust.bridge.NativeBridge.discardNativeResponse(nativeId);
            NativeOutboundHttp.destroy(handle);
        }
        open();
        var decoded = get("/compact-owned", 2000, 0).executeResponse(byte[].class)
                .toCompletableFuture().get(3, TimeUnit.SECONDS);
        assertEquals(206, decoded.status());
        assertArrayEquals(expected, decoded.body());
        assertEquals("a".repeat(2048), decoded.headers().firstValue("x-large").orElseThrow());
        assertEquals(Set.of("a=1", "b=2"), Set.copyOf(decoded.headers().allValues("set-cookie")));
    }

    @Test
    void reusableCompletionPreservesEmptyIdentityWithoutSharingDecodedPayloads() throws Exception {
        NativeOutboundHttp.loadAndProbe();
        if (Boolean.getBoolean("reactor.http-client.reusable-empty-body-required")) {
            assertTrue(NativeOutboundHttp.supportsReusableEmptyBody());
        }
        String expectedCapability = System.getProperty("reactor.http-client.reusable-empty-body-expected");
        if (expectedCapability != null) {
            assertEquals(Boolean.parseBoolean(expectedCapability), NativeOutboundHttp.supportsReusableEmptyBody());
        }
        if (!NativeOutboundHttp.supportsReusableEmptyBody()) {
            assertThrows(UnsatisfiedLinkError.class, () ->
                    NativeOutboundHttp.pollNativeBodyReusable(0, new Object[1], new byte[0], 0));
            return;
        }
        byte[] expected = {0, (byte) 0xff, 31};
        byte[] empty = new byte[0];
        server.createContext("/reusable", exchange -> respond(exchange, 200, expected));
        server.createContext("/reusable-empty", exchange -> respond(exchange, 200, empty));
        server.createContext("/reusable-slow", exchange -> {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
            respond(exchange, 200, expected);
        });
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        long handle = NativeOutboundHttp.create(1, 2, 1, 1, 1, 256, 8192, 16, 8192, 1048576, 1000, 1000);
        Object[] holder = new Object[1];
        try {
            NativeOutboundHttp.register(handle, url);
            for (int scenario = 0; scenario < 4; scenario++) {
                long id = ((long) scenario + 1) << 12;
                boolean owned = scenario == 0;
                boolean failure = scenario == 3;
                String path = failure ? "/reusable-slow" : scenario == 1 ? "/reusable-empty" : "/reusable";
                if (owned) NativeOutboundHttp.sendOwned(handle, id, "GET", url + path,
                        new String[0], empty, 2000, 0);
                else NativeOutboundHttp.send(handle, id, "GET", url + path,
                        new String[0], empty, failure ? 20 : 2000, 0);
                // Invalid callers cannot dequeue a response or strand its native owner.
                assertThrows(IllegalStateException.class, () ->
                        NativeOutboundHttp.pollNativeBodyReusable(handle, holder, null, 0));
                assertThrows(IllegalStateException.class, () ->
                        NativeOutboundHttp.pollNativeBodyReusable(handle, holder, new byte[1], 0));
                byte[] body = null;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (body == null && System.nanoTime() < deadline) {
                    body = NativeOutboundHttp.pollNativeBodyReusable(handle, holder, empty, 100);
                }
                assertNotNull(body);
                var metadata = java.nio.ByteBuffer.wrap(assertInstanceOf(byte[].class, holder[0]));
                int nativeId = metadata.getInt();
                try {
                    assertEquals(id, metadata.getLong());
                    int error = metadata.getInt();
                    assertEquals(failure, error != 0);
                    if (owned) assertTrue(nativeId > 0);
                    else assertEquals(0, nativeId);
                    if (scenario == 2) {
                        assertNotSame(empty, body);
                        assertArrayEquals(expected, body);
                    } else {
                        assertSame(empty, body);
                    }
                } finally {
                    if (nativeId > 0) com.reactor.rust.bridge.NativeBridge.discardNativeResponse(nativeId);
                }
            }
            holder[0] = new byte[1];
            assertNull(NativeOutboundHttp.pollNativeBodyReusable(handle, holder, empty, 0));
            assertNull(holder[0]);
        } finally { NativeOutboundHttp.destroy(handle); }
    }

    @Test
    void responseHeadersPreserveSingletonAndGrowingDuplicateValuesWithoutExposingMutableLists() throws Exception {
        property("reactor.http-client.max-headers", "32");
        for (int count : List.of(0, 1, 16)) {
            String path = "/response-header-values-" + count;
            List<String> expected = new ArrayList<>();
            for (int index = 0; index < count; index++) expected.add("item=" + index);
            server.createContext(path, exchange -> {
                for (String value : expected) exchange.getResponseHeaders().add("Set-Cookie", value);
                exchange.getResponseHeaders().add("X-Single", "single");
                exchange.getResponseHeaders().add("X-Empty", "");
                respond(exchange, 200, "headers");
            });
        }
        open();
        for (int count : List.of(0, 1, 16)) {
            var request = get("/response-header-values-" + count, 2000, 0);
            var response = request.executeResponse(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertEquals("headers", response.body());
            assertEquals("single", response.headers().firstValue("X-SINGLE").orElseThrow());
            assertEquals("", response.headers().firstValue("x-empty").orElseThrow());
            List<String> values = response.headers().allValues("set-cookie");
            assertEquals(count, values.size());
            for (int index = 0; index < count; index++) assertTrue(values.contains("item=" + index));
            assertThrows(UnsupportedOperationException.class, () -> values.add("mutated"));
            assertThrows(UnsupportedOperationException.class, () -> response.headers().map().clear());
            assertEquals("headers", request.execute(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void resolvesLocalhostThroughTheBoundedNativeResolver() {
        property("test.native.base-url", "http://localhost:" + server.getAddress().getPort());
        property("reactor.http-client.connect-timeout-ms", "4000");
        server.createContext("/dns", exchange -> respond(exchange, 200, "resolved"));
        open();
        assertEquals("resolved", get("/dns", 5000, 0).execute(String.class).toCompletableFuture().join());
    }

    @Test
    void rawHtmlAndJsonAreNotReencodedAndErrorResponsesKeepTheirStatus() {
        String html = "<!doctype html><html lang=\"tr\"><body>\u0130stanbul</body></html>";
        String json = "{\"city\":\"\u0130stanbul\",\"count\":1}";
        server.createContext("/html", exchange -> respond(exchange, 200, html));
        server.createContext("/json", exchange -> respond(exchange, 404, json));
        open();
        assertEquals(html, get("/html", 2000, 0).execute(String.class).toCompletableFuture().join());
        var response = get("/json", 2000, 0).executeResponse(String.class).toCompletableFuture().join();
        assertEquals(404, response.status());
        assertEquals(json, response.body());
        var failure = assertThrows(CompletionException.class, () -> get("/json", 2000, 0).execute(String.class).toCompletableFuture().join());
        assertEquals(404, assertInstanceOf(HttpClientException.class, failure.getCause()).status());
    }

    @Test
    void boundsHeaderProvidersBeforeAnySocketSend() {
        property("test.native.header-provider", "true");
        property("test.native.header-count", "32");
        AtomicInteger received = new AtomicInteger();
        server.createContext("/unused", exchange -> { received.incrementAndGet(); respond(exchange, 200, "ok"); });
        open();
        var failure = assertThrows(CompletionException.class, () -> get("/unused", 2000, 0).execute(String.class).toCompletableFuture().join());
        assertEquals(413, assertInstanceOf(HttpClientException.class, failure.getCause()).status());
        assertEquals(0, received.get());
    }

    @Test
    void conservativeDefaultsAndExplicitBodyLimitsHaveDistinctAdmission() {
        for (String key : List.of("reactor.http-client.max-request-bytes", "reactor.http-client.max-response-bytes",
                "reactor.http-client.max-inflight", "reactor.http-client.threads")) {
            if (!previous.containsKey(key)) previous.put(key, System.getProperty(key));
            System.clearProperty(key);
        }
        var defaults = new NativeHttpTransport();
        assertEquals(16 * 1024, defaults.maxRequestBytes());
        assertEquals(64 * 1024, defaults.maxResponseBytes());
        property("reactor.http-client.max-request-bytes", "2048");
        property("reactor.http-client.max-response-bytes", "4096");
        var explicit = new NativeHttpTransport();
        assertEquals(2048, explicit.maxRequestBytes());
        assertEquals(4096, explicit.maxResponseBytes());
    }

    @Test
    void decoderHasNoInheritedThreadLocalsAndCloseFromCompletionWorkerIsSafe() throws Exception {
        InheritableThreadLocal<String> context = new InheritableThreadLocal<>();
        context.set("must-not-cross-transport-boundary");
        AtomicReference<String> inherited = new AtomicReference<>("not-called");
        AtomicReference<String> decoderThread = new AtomicReference<>();
        server.createContext("/decode", exchange -> respond(exchange, 200, "ok"));
        open();
        try (var transport = new NativeHttpTransport()) {
            transport.start();
            transport.register(java.net.URI.create(System.getProperty("test.native.base-url")));
            var decoded = transport.execute(get("/decode", 2000, 0), bytes -> {
                inherited.set(context.get());
                decoderThread.set(Thread.currentThread().getName());
                transport.close();
                return new String(bytes, StandardCharsets.UTF_8);
            }, false).get(3, TimeUnit.SECONDS);
            assertEquals("ok", decoded.body());
            assertNull(inherited.get());
            assertTrue(decoderThread.get().startsWith("reactor-http-native-completion-"));
        } finally { context.remove(); }
    }

    @Test
    void circuitWrapperPropagatesNativeCancellationAndBackoffCannotReplayCancelledCall() throws Exception {
        property("reactor.http-client.max-inflight", "1");
        property("reactor.http-client.retry-backoff-ms", "1000");
        AtomicInteger calls = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        server.createContext("/retry-cancel", exchange -> {
            calls.incrementAndGet(); respond(exchange, 503, "busy"); entered.countDown();
        });
        server.createContext("/ok", exchange -> respond(exchange, 200, "ok"));
        open();
        var breaker = new CircuitBreakerState(16, 2, 50, 1000, 1, true);
        var response = HttpCircuitBreakerInvocation.execute(get("/retry-cancel", 2000, 2), String.class,
                breaker, breaker.acquirePermission()).toCompletableFuture();
        assertTrue(entered.await(1, TimeUnit.SECONDS));
        assertTrue(response.cancel(true));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (true) {
            try { assertEquals("ok", get("/ok", 1000, 0).execute(String.class).toCompletableFuture().join()); break; }
            catch (CompletionException full) { if (System.nanoTime() > deadline) throw full; Thread.sleep(10); }
        }
        Thread.sleep(1100);
        assertEquals(1, calls.get());
    }

    @BeforeEach
    void setup() throws IOException {
        property("rust.lib.path", System.getProperty("reactor.http-client.native-test-library"));
        property("reactor.http-client.transport", "rust-native");
        property("reactor.http-client.threads", "1");
        property("reactor.http-client.native.completion-threads", "1");
        property("reactor.http-client.max-inflight", "4");
        property("reactor.http-client.max-request-bytes", "1024");
        property("reactor.http-client.max-response-bytes", "1024");
        property("reactor.http-client.retries", "1");
        property("reactor.http-client.retry-backoff-ms", "5");
        property("reactor.http-client.shutdown-timeout-ms", "500");
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        serverWorkers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16), task -> {
            Thread thread = new Thread(task, "native-test-http-server");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(serverWorkers);
        server.start();
        property("test.native.base-url", "http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void cleanup() throws InterruptedException {
        runtimes.forEach(ReactorHttpClientRuntime::close);
        server.stop(0);
        serverWorkers.shutdownNow();
        assertTrue(serverWorkers.awaitTermination(2, TimeUnit.SECONDS));
        previous.forEach((key, value) -> { if (value == null) System.clearProperty(key); else System.setProperty(key, value); });
    }

    private void property(String key, String value) {
        if (!previous.containsKey(key)) previous.put(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    private ReactorHttpClientRuntime open() {
        runtime = ReactorHttpClientRuntime.fromProperties();
        runtimes.add(runtime);
        client = runtime.client("test.native.base-url");
        return runtime;
    }

    private ReactorHttpClientRuntime.Request get(String path, long timeout, int retries) {
        return client.request("GET", path, null, null, timeout, retries, true);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().add("X-Native-Test", "present");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
        exchange.close();
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        respond(exchange, status, body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void rawUnicodeBodyEncodedUriAndResponseHeaders() throws Exception {
        String text = "\u0130stanbul \u00e7a\u011fr\u0131s\u0131 \uD83D\uDE80";
        AtomicReference<String> target = new AtomicReference<>();
        AtomicReference<String> header = new AtomicReference<>();
        AtomicReference<byte[]> received = new AtomicReference<>();
        server.createContext("/echo", exchange -> {
            target.set(exchange.getRequestURI().toASCIIString());
            header.set(exchange.getRequestHeaders().getFirst("X-Caller"));
            received.set(exchange.getRequestBody().readAllBytes());
            respond(exchange, 201, received.get());
        });
        open();
        var result = runtime.client("test.native.base-url")
                .request("POST", "/echo/{name}", "text/plain; charset=utf-8", "text/plain", 2000, 0, false)
                .path("name", "m\u00fc\u015fteri 1").query("city", "\u0130stanbul")
                .header("X-Caller", "caller").body(text).executeResponse(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS);
        assertEquals(201, result.status());
        assertEquals(text, result.body());
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), received.get());
        assertEquals("caller", header.get());
        assertEquals("present", result.headers().firstValue("X-Native-Test").orElseThrow());
        assertTrue(target.get().contains("m%C3%BC%C5%9Fteri%201"));
        assertTrue(target.get().contains("city=%C4%B0stanbul"));
    }

    @Test
    void byteArrayIsNotTextEncodedAndTypedListStillDecodes() {
        server.createContext("/binary", exchange -> respond(exchange, 200, exchange.getRequestBody().readAllBytes()));
        server.createContext("/list", exchange -> respond(exchange, 200, "[\"one\",\"two\"]"));
        open();
        byte[] raw = {0, 1, (byte) 0xff, (byte) 0xc3, (byte) 0xb6};
        assertArrayEquals(raw, runtime.client("test.native.base-url").request("POST", "/binary", null, null, 2000, 0, false)
                .body(raw).execute(byte[].class).toCompletableFuture().join());
        assertEquals(List.of("one", "two"), get("/list", 2000, 0).executeList(String.class).toCompletableFuture().join());
    }

    @Test
    void successfulResponsesNeverRetryWithConfiguredRetryBudget() {
        AtomicInteger calls = new AtomicInteger();
        for (int status : new int[]{200, 201, 202, 206, 299}) {
            server.createContext("/success-" + status, exchange -> {
                calls.incrementAndGet();
                respond(exchange, status, "ok");
            });
        }
        open();
        for (int status : new int[]{200, 201, 202, 206, 299}) {
            var response = get("/success-" + status, 2000, 2)
                    .executeResponse(String.class).toCompletableFuture().join();
            assertEquals(status, response.status());
            assertEquals("ok", response.body());
        }
        assertEquals(5, calls.get());
    }

    @Test
    void exposedErrorsStillRetryTransientStatusesBeforeReturningFinalResponse() {
        AtomicInteger transientCalls = new AtomicInteger();
        AtomicInteger rejectedCalls = new AtomicInteger();
        server.createContext("/exposed-transient", exchange -> {
            transientCalls.incrementAndGet();
            respond(exchange, 503, "busy");
        });
        server.createContext("/exposed-rejected", exchange -> {
            rejectedCalls.incrementAndGet();
            respond(exchange, 409, "conflict");
        });
        open();
        var transientResponse = get("/exposed-transient", 2000, 1)
                .executeResponse(String.class).toCompletableFuture().join();
        assertEquals(503, transientResponse.status());
        assertEquals("busy", transientResponse.body());
        assertEquals("present", transientResponse.headers().firstValue("X-Native-Test").orElseThrow());
        assertEquals(2, transientCalls.get());
        var rejectedResponse = get("/exposed-rejected", 2000, 2)
                .executeResponse(String.class).toCompletableFuture().join();
        assertEquals(409, rejectedResponse.status());
        assertEquals("conflict", rejectedResponse.body());
        assertEquals(1, rejectedCalls.get());
    }

    @Test
    void retriesReuseOnceOnlyCallerHeadersAndPostRequiresIdempotency() {
        property("test.native.header-provider", "true");
        NativeHeaderProvider.BUILDS.set(0);
        AtomicInteger gets = new AtomicInteger();
        AtomicInteger posts = new AtomicInteger();
        List<String> propagated = new java.util.concurrent.CopyOnWriteArrayList<>();
        server.createContext("/retry", exchange -> {
            propagated.add(exchange.getRequestHeaders().getFirst("traceparent"));
            int attempt = gets.incrementAndGet();
            respond(exchange, attempt == 1 ? 503 : 200, "ok");
        });
        server.createContext("/post", exchange -> { posts.incrementAndGet(); respond(exchange, 503, "busy"); });
        open();
        Thread caller = Thread.currentThread();
        assertEquals("ok", get("/retry", 2000, -1).execute(String.class).toCompletableFuture().join());
        assertEquals(2, gets.get());
        assertEquals(1, NativeHeaderProvider.BUILDS.get());
        assertSame(caller, NativeHeaderProvider.THREAD.get());
        assertEquals(2, propagated.size());
        assertNotNull(propagated.getFirst());
        assertEquals(propagated.getFirst(), propagated.getLast());
        assertThrows(CompletionException.class, () -> runtime.client("test.native.base-url")
                .request("POST", "/post", null, null, 2000, -1, false).body("write")
                .execute(String.class).toCompletableFuture().join());
        assertEquals(1, posts.get());
        assertThrows(CompletionException.class, () -> runtime.client("test.native.base-url")
                .request("POST", "/post", null, null, 2000, 1, false).body("write")
                .execute(String.class).toCompletableFuture().join());
        assertEquals(1, posts.get());
        assertThrows(CompletionException.class, () -> runtime.client("test.native.base-url")
                .request("POST", "/post", null, null, 2000, 1, true).body("write")
                .execute(String.class).toCompletableFuture().join());
        assertEquals(3, posts.get());
    }

    @Test
    void rejectsDeclaredAndChunkedOversizedBodiesAndRequestWithoutRetry() {
        property("reactor.http-client.max-response-bytes", "8");
        property("reactor.http-client.max-request-bytes", "8");
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/declared", exchange -> { calls.incrementAndGet(); respond(exchange, 200, "0123456789abcdef"); });
        server.createContext("/chunked", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) { output.write("0123456789abcdef".getBytes(StandardCharsets.US_ASCII)); }
        });
        open();
        for (String path : List.of("/declared", "/chunked")) {
            CompletionException error = assertThrows(CompletionException.class,
                    () -> get(path, 2000, 2).execute(byte[].class).toCompletableFuture().join());
            assertEquals(502, assertInstanceOf(HttpClientException.class, error.getCause()).status());
        }
        assertEquals(2, calls.get());
        CompletionException error = assertThrows(CompletionException.class, () -> runtime.client("test.native.base-url")
                .request("POST", "/declared", null, null, 2000, 0, false).body(new byte[9])
                .execute(byte[].class).toCompletableFuture().join());
        assertEquals(413, assertInstanceOf(HttpClientException.class, error.getCause()).status());
        assertEquals(2, calls.get());
    }

    @Test
    void enforcesInboundAndProviderHeaderLimits() {
        property("reactor.http-client.max-headers", "4");
        server.createContext("/headers", exchange -> {
            for (int i = 0; i < 8; i++) exchange.getResponseHeaders().add("X-Extra-" + i, "value");
            respond(exchange, 200, "ok");
        });
        open();
        var failure = assertThrows(CompletionException.class,
                () -> get("/headers", 2000, 0).execute(String.class).toCompletableFuture().join());
        assertEquals(502, assertInstanceOf(HttpClientException.class, failure.getCause()).status());
        assertThrows(CompletionException.class, () -> get("/headers", 2000, 0)
                .header("A", "1").header("B", "2").header("C", "3").header("D", "4")
                .execute(String.class).toCompletableFuture().join());
    }

    @Test
    void timeoutTerminatesRealIoWithoutImplicitRetry() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/slow", exchange -> {
            calls.incrementAndGet(); entered.countDown();
            try { release.await(2, TimeUnit.SECONDS); respond(exchange, 200, "late"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        open();
        var response = get("/slow", 250, 0).execute(String.class).toCompletableFuture();
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            var error = assertThrows(java.util.concurrent.ExecutionException.class, () -> response.get(2, TimeUnit.SECONDS));
            assertInstanceOf(java.net.http.HttpTimeoutException.class, error.getCause().getCause());
            assertEquals(1, calls.get());
        } finally { release.countDown(); }
    }

    @Test
    void cancellationWhileCompletionWorkerIsBusyStillDrainsAndCannotCancelReusedSlot() throws Exception {
        property("reactor.http-client.max-inflight", "2");
        CountDownLatch decoderEntered = new CountDownLatch(1);
        CountDownLatch decoderRelease = new CountDownLatch(1);
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch slowRelease = new CountDownLatch(1);
        AtomicInteger cancelledDecodes = new AtomicInteger();
        server.createContext("/ready", exchange -> respond(exchange, 200, "ready"));
        server.createContext("/cancel-busy", exchange -> {
            slowEntered.countDown();
            try { slowRelease.await(5, TimeUnit.SECONDS); respond(exchange, 200, "late"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        open();
        try (var transport = new NativeHttpTransport()) {
            transport.start();
            transport.register(java.net.URI.create(System.getProperty("test.native.base-url")));
            var first = transport.execute(get("/ready", 3000, 0), bytes -> {
                decoderEntered.countDown();
                try {
                    if (!decoderRelease.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("decoder release timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }, false);
            try {
                assertTrue(decoderEntered.await(2, TimeUnit.SECONDS));
                var second = transport.execute(get("/cancel-busy", 3000, 1), bytes -> {
                    cancelledDecodes.incrementAndGet();
                    return new String(bytes, StandardCharsets.UTF_8);
                }, false);
                var dependent = second.thenApply(response -> response.body());
                assertTrue(slowEntered.await(2, TimeUnit.SECONDS));
                assertTrue(dependent.cancel(false));
                assertTrue(transport.execute(get("/ready", 1000, 0), bytes -> "unexpected", false)
                        .isCompletedExceptionally(), "Cancellation must not release capacity before acknowledgement");
                decoderRelease.countDown();
                assertEquals("ready", first.get(2, TimeUnit.SECONDS).body());
                assertThrows(java.util.concurrent.CancellationException.class, () -> second.get(2, TimeUnit.SECONDS));
                slowRelease.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (true) {
                    try {
                        assertEquals("fresh", transport.execute(get("/ready", 1000, 0), bytes -> "fresh", false)
                                .get(2, TimeUnit.SECONDS).body());
                        break;
                    } catch (java.util.concurrent.ExecutionException busy) {
                        if (System.nanoTime() >= deadline) throw busy;
                        Thread.sleep(5);
                    }
                }
                assertEquals(0, cancelledDecodes.get());
            } finally { decoderRelease.countDown(); slowRelease.countDown(); }
        }
    }

    @Test
    void cancellationAbortsSocketAndReleasesCapacityOnlyAfterAcknowledgment() throws Exception {
        property("reactor.http-client.max-inflight", "1");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/slow", exchange -> {
            entered.countDown();
            try { release.await(2, TimeUnit.SECONDS); respond(exchange, 200, "late"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        server.createContext("/ok", exchange -> respond(exchange, 200, "ok"));
        open();
        var response = get("/slow", 2000, 0).execute(String.class).toCompletableFuture();
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertThrows(CompletionException.class, () -> get("/ok", 2000, 0).execute(String.class).toCompletableFuture().join());
            assertTrue(response.cancel(true));
            assertTrue(response.isCancelled());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (true) {
                try { assertEquals("ok", get("/ok", 1000, 0).execute(String.class).toCompletableFuture().join()); break; }
                catch (CompletionException full) { if (System.nanoTime() > deadline) throw full; Thread.sleep(10); }
            }
        } finally { release.countDown(); }
    }

    @Test
    void completionAndUserCodeNeverRunOnTokioIoAndRetainBulkhead() throws Exception {
        property("reactor.http-client.max-inflight", "1");
        CountDownLatch sendResponse = new CountDownLatch(1);
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch callbackRelease = new CountDownLatch(1);
        AtomicReference<String> callbackThread = new AtomicReference<>();
        server.createContext("/ok", exchange -> {
            try { sendResponse.await(2, TimeUnit.SECONDS); respond(exchange, 200, "ok"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        open();
        var response = get("/ok", 2000, 0).execute(String.class).toCompletableFuture().thenApply(value -> {
            callbackThread.set(Thread.currentThread().getName()); callbackEntered.countDown();
            try { callbackRelease.await(2, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            return value;
        });
        sendResponse.countDown();
        try {
            assertTrue(callbackEntered.await(2, TimeUnit.SECONDS));
            assertTrue(callbackThread.get().startsWith("reactor-http-native-completion-"));
            assertThrows(CompletionException.class, () -> get("/ok", 1000, 0).execute(String.class).toCompletableFuture().join());
        } finally { callbackRelease.countDown(); }
        assertEquals("ok", response.get(2, TimeUnit.SECONDS));
    }

    @Test
    void reusesConnectionAndBoundsOriginsAndConnectionsWithoutQueueing() throws Exception {
        property("reactor.http-client.native.max-connections", "1");
        property("reactor.http-client.native.max-origins", "1");
        Set<Integer> ports = ConcurrentHashMap.newKeySet();
        server.createContext("/ok", exchange -> { ports.add(exchange.getRemoteAddress().getPort()); respond(exchange, 200, "ok"); });
        open();
        for (int i = 0; i < 5; i++) assertEquals("ok", get("/ok", 2000, 0).execute(String.class).toCompletableFuture().join());
        assertEquals(1, ports.size());
        property("test.native.other", "http://127.0.0.1:1");
        assertThrows(IllegalStateException.class, () -> runtime.client("test.native.other"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/slow", exchange -> {
            entered.countDown();
            try { release.await(2, TimeUnit.SECONDS); respond(exchange, 200, "late"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        var first = get("/slow", 2000, 0).execute(String.class).toCompletableFuture();
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            var error = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> get("/ok", 1000, 0).execute(String.class).toCompletableFuture().get(500, TimeUnit.MILLISECONDS));
            assertEquals(503, assertInstanceOf(HttpClientException.class, error.getCause()).status());
        } finally { release.countDown(); }
        assertEquals("late", first.get(2, TimeUnit.SECONDS));
    }

    @Test
    void slotCollisionsAndPreparationFailuresNeverReleaseAnotherCall() throws Exception {
        property("reactor.http-client.max-inflight", "3");
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/held-slot", exchange -> {
            held.countDown();
            try { release.await(5, TimeUnit.SECONDS); respond(exchange, 200, "held"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        server.createContext("/reused-slot", exchange -> respond(exchange, 200,
                Integer.toString(requests.incrementAndGet())));
        open();
        var pending = get("/held-slot", 6000, 0).execute(String.class).toCompletableFuture();
        try {
            assertTrue(held.await(2, TimeUnit.SECONDS));
            for (int i = 1; i <= 24; i++) {
                var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> get("/reused-slot", 2000, 0).header("X-Invalid", "bad\r\nvalue")
                                .execute(String.class).toCompletableFuture().get(2, TimeUnit.SECONDS));
                assertInstanceOf(IllegalArgumentException.class, failure.getCause());
                assertEquals(Integer.toString(i), get("/reused-slot", 2000, 0).execute(String.class)
                        .toCompletableFuture().get(2, TimeUnit.SECONDS));
                assertFalse(pending.isDone(), "Reusing a collision slot must not complete the held call");
            }
        } finally { release.countDown(); }
        assertEquals("held", pending.get(2, TimeUnit.SECONDS));
        assertEquals(24, requests.get(), "Invalid preparation must not submit or retry a request");
    }

    @Test
    void byteBudgetRejectsConcurrentReservationBeforeBuildingRequest() throws Exception {
        property("reactor.http-client.native.byte-budget-bytes", "250000");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/slow", exchange -> {
            entered.countDown();
            try { release.await(2, TimeUnit.SECONDS); respond(exchange, 200, "ok"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        open();
        var first = get("/slow", 2000, 0).execute(String.class).toCompletableFuture();
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            var error = assertThrows(CompletionException.class,
                    () -> get("/slow", 1000, 0).execute(String.class).toCompletableFuture().join());
            assertEquals(503, assertInstanceOf(HttpClientException.class, error.getCause()).status());
        } finally { release.countDown(); }
        assertEquals("ok", first.get(2, TimeUnit.SECONDS));
    }

    @Test
    void serverDisconnectAfterReceivingPostIsNeverReplayed() {
        AtomicInteger received = new AtomicInteger();
        server.createContext("/disconnect", exchange -> {
            assertEquals("write", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            received.incrementAndGet(); exchange.close();
        });
        open();
        assertThrows(CompletionException.class, () -> runtime.client("test.native.base-url")
                .request("POST", "/disconnect", null, null, 2000, 0, false).body("write")
                .execute(String.class).toCompletableFuture().join());
        assertEquals(1, received.get());
    }

    @Test
    void slowClientDoesNotBlockOtherClientOnSharedIoExecutor() throws Exception {
        property("reactor.http-client.max-inflight", "2");
        property("reactor.http-client.native.max-connections", "2");
        property("reactor.http-client.native.max-origins", "1");
        property("reactor.http-client.native.byte-budget-bytes", "1048576");
        property("reactor.http-client.retries", "0");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean closingSlow = new AtomicBoolean();
        AtomicInteger slowCalls = new AtomicInteger();
        AtomicInteger fastCalls = new AtomicInteger();
        AtomicReference<Throwable> fixtureFailure = new AtomicReference<>();
        server.createContext("/fairness-slow", exchange -> {
            slowCalls.incrementAndGet();
            entered.countDown();
            try {
                if (!release.await(15, TimeUnit.SECONDS)) {
                    fixtureFailure.set(new AssertionError("Slow-origin latch watchdog expired"));
                } else {
                    respond(exchange, 200, "slow");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                fixtureFailure.set(interrupted);
            } catch (IOException disconnected) {
                if (!closingSlow.get()) fixtureFailure.set(disconnected);
            } finally {
                exchange.close();
                finished.countDown();
            }
        });
        HttpServer fastServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        fastServer.setExecutor(serverWorkers);
        fastServer.createContext("/fairness-fast", exchange ->
                respond(exchange, 200, "fast-" + fastCalls.incrementAndGet()));
        fastServer.start();
        property("test.native.fast-base-url", "http://127.0.0.1:" + fastServer.getAddress().getPort());
        try {
            var slowRuntime = open();
            var slowClient = client;
            var fastRuntime = ReactorHttpClientRuntime.fromProperties();
            runtimes.add(fastRuntime);
            var fastClient = fastRuntime.client("test.native.fast-base-url");
            assertEquals(1, NativeOutboundHttp.version());
            assertTrue(NativeOutboundHttp.supportsNativeResponses());
            assertEquals(29, com.reactor.rust.bridge.NativeBridge.nativeAbiVersion());
            var pending = slowClient.request("GET", "/fairness-slow", null, null, 20000, 0, true)
                    .execute(String.class).toCompletableFuture();
            assertTrue(entered.await(3, TimeUnit.SECONDS), "Slow origin did not receive its real HTTP request");
            // One aggregate watchdog proves progress while the slow socket remains held, not a latency SLA.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (int i = 1; i <= 4; i++) {
                long remaining = deadline - System.nanoTime();
                assertTrue(remaining > 0, "Fast-origin aggregate progress watchdog expired");
                var response = fastClient.request("GET", "/fairness-fast", null, null, 3000, 0, true)
                        .executeResponse(String.class).toCompletableFuture().get(remaining, TimeUnit.NANOSECONDS);
                assertEquals(200, response.status());
                assertEquals("fast-" + i, response.body());
                assertEquals("present", response.headers().firstValue("X-Native-Test").orElseThrow());
                assertFalse(pending.isDone(), "Slow response must remain pending during fast-origin progress");
                assertEquals(1L, release.getCount());
                assertNull(fixtureFailure.get());
            }
            closingSlow.set(true);
            slowRuntime.close();
            assertTrue(pending.isCompletedExceptionally(), "Closing slow client must terminate its pending request");
            assertThrows(CompletionException.class, () -> slowClient
                    .request("GET", "/fairness-slow", null, null, 1000, 0, true)
                    .execute(String.class).toCompletableFuture().join());
            var afterClose = fastClient.request("GET", "/fairness-fast", null, null, 3000, 0, true)
                    .executeResponse(String.class).toCompletableFuture().get(3, TimeUnit.SECONDS);
            assertEquals(200, afterClose.status());
            assertEquals("fast-5", afterClose.body());
            try (var owned = fastClient.request("GET", "/fairness-fast", null, null, 3000, 0, true)
                    .executeNativeResponse().toCompletableFuture().get(3, TimeUnit.SECONDS)) {
                assertTrue(owned.getNativeId() > 0);
                assertTrue(owned.ownsNativeResponse());
                assertEquals(0, owned.getBody().length);
            }
            assertEquals(1L, release.getCount(), "Fast client must survive close before slow-origin release");
            assertEquals(1, slowCalls.get(), "Neither close nor progress may replay the slow request");
            assertEquals(6, fastCalls.get());
            for (Class<?> type : List.of(NativeHttpTransport.class, NativeOutboundHttp.class, ReactorHttpClientRuntime.class)) {
                System.out.println("FAIRNESS_SOURCE " + type.getName() + "="
                        + type.getProtectionDomain().getCodeSource().getLocation());
            }
            System.out.println("FAIRNESS_PROOF outboundApi=1 configuredSharedIoWorkers=1 clients=2 "
                    + "slowCalls=1 fastDecodedCalls=5 fastOwnedCalls=1 closeSlowPreservesFast=true restAbi=29");
        } finally {
            release.countDown();
            fastServer.stop(0);
            if (entered.getCount() == 0) {
                assertTrue(finished.await(3, TimeUnit.SECONDS), "Slow fixture worker did not drain");
            }
            assertNull(fixtureFailure.get(), "Unexpected slow-origin fixture failure");
        }
    }

    @Test
    void concurrentEightClientLifecycleReusesEverySlotAfterLastClose() throws Exception {
        server.createContext("/lifecycle", exchange -> respond(exchange, 200, "alive"));
        var opened = new ConcurrentLinkedQueue<ReactorHttpClientRuntime>();
        var workers = new ThreadPoolExecutor(8, 8, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(8), new ThreadPoolExecutor.AbortPolicy());
        try {
            for (int round = 0; round < 3; round++) {
                CountDownLatch start = new CountDownLatch(1);
                var calls = new ArrayList<java.util.concurrent.Future<ReactorHttpClientRuntime>>();
                for (int i = 0; i < 8; i++) {
                    calls.add(workers.submit(() -> {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        var instance = ReactorHttpClientRuntime.fromProperties();
                        opened.add(instance);
                        var response = instance.client("test.native.base-url")
                                .request("GET", "/lifecycle", null, null, 3000, 0, true)
                                .executeResponse(String.class).toCompletableFuture().get(5, TimeUnit.SECONDS);
                        assertEquals(200, response.status());
                        assertEquals("alive", response.body());
                        return instance;
                    }));
                }
                start.countDown();
                var instances = new ArrayList<ReactorHttpClientRuntime>();
                for (var call : calls) instances.add(call.get(10, TimeUnit.SECONDS));
                var closing = new ArrayList<java.util.concurrent.Future<?>>();
                for (var instance : instances) {
                    closing.add(workers.submit(() -> { instance.close(); instance.close(); }));
                }
                for (var close : closing) close.get(10, TimeUnit.SECONDS);
                opened.clear();
            }
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
            opened.forEach(ReactorHttpClientRuntime::close);
        }
    }

    @Test
    void closeCancelsDrainsAndRejectsNewCalls() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/slow", exchange -> {
            entered.countDown();
            try { release.await(2, TimeUnit.SECONDS); respond(exchange, 200, "late"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        open();
        var client = runtime.client("test.native.base-url");
        var pending = get("/slow", 2000, 0).execute(String.class).toCompletableFuture();
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            runtime.close();
            assertTrue(pending.isDone());
            assertTrue(pending.isCompletedExceptionally());
            assertThrows(CompletionException.class, () -> client.request("GET", "/slow", null, null, 1000, 0, true)
                    .execute(String.class).toCompletableFuture().join());
            runtime.close();
        } finally { release.countDown(); }
    }
}
