package com.reactor.rust.http.client;

import com.reactor.rust.bridge.HandlerRegistry;
import com.reactor.rust.bridge.NativeBridge;
import com.reactor.rust.bridge.RouteDef;
import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.http.RawResponse;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The native response must survive the actual async handler and REST wire, not just handle disposal. */
class NativeHttpRestTransferTest {
    @Test
    @EnabledIfSystemProperty(named = "reactor.http-client.native-test-library", matches = ".+")
    void ownedOutboundResponsesReachRestWithoutAJavaPayloadArray() throws Exception {
        Path output = Path.of("target", "outbound-rest-transfer-child.log").toAbsolutePath();
        Files.createDirectories(output.getParent());
        var process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=1", "-Xms16m", "-Xmx128m", "-Xss512k",
                "-Drust.lib.path=" + System.getProperty("reactor.http-client.native-test-library"),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                Child.class.getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            if (!process.waitFor(45, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                fail("Native REST transfer child timed out; inspect " + output);
            }
            String log = Files.readString(output);
            assertEquals(0, process.exitValue(), log);
            assertTrue(log.contains("REST_TRANSFER_PROOF cases=23 javaPayloadBytes=0 admission503=1 recovered=true"), log);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    public static final class Child {
        public static void main(String[] args) throws Exception {
            System.setProperty("reactor.startup.mode", "compatibility");
            System.setProperty("reactor.codegen.route-invoker.required", "false");
            System.setProperty("reactor.rust.jni.workers", "1");
            System.setProperty("reactor.rust.runtime.worker-threads", "1");
            System.setProperty("reactor.rust.async.response-timeout-ms", "3000");
            System.setProperty("reactor.rust.http.max-connections", "16");
            System.setProperty("reactor.rust.http.max-response-body-bytes", "65536");
            System.setProperty("reactor.rust.http.max-inflight-response-bytes", "262144");
            System.setProperty("reactor.http-client.transport", "rust-native");
            System.setProperty("reactor.http-client.threads", "1");
            System.setProperty("reactor.http-client.max-inflight", "2");
            System.setProperty("reactor.http-client.max-request-bytes", "1024");
            System.setProperty("reactor.http-client.max-response-bytes", "65536");
            System.setProperty("reactor.http-client.native.byte-budget-bytes", "524288");

            byte[] small = new byte[128];
            byte[] large = new byte[48 * 1024];
            Arrays.fill(small, (byte) 0x3c);
            Arrays.fill(large, (byte) 0xa5);
            String wideHeader = "x".repeat(2048);
            AtomicInteger upstreamCalls = new AtomicInteger();
            AtomicBoolean holdNext = new AtomicBoolean();
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            var workers = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(8), runnable -> {
                        Thread thread = new Thread(runnable, "rest-transfer-upstream");
                        thread.setDaemon(true);
                        return thread;
                    }, new ThreadPoolExecutor.AbortPolicy());
            var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
            upstream.setExecutor(workers);
            upstream.createContext("/", exchange -> {
                upstreamCalls.incrementAndGet();
                if (holdNext.getAndSet(false)) {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new java.io.IOException("Held upstream timed out");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new java.io.IOException(interrupted);
                    }
                }
                int status = Integer.parseInt(exchange.getRequestURI().getPath().substring(1));
                byte[] body = status == 204 ? new byte[0] : status == 206 ? large : small;
                exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                exchange.getResponseHeaders().set("X-Wide", wideHeader);
                exchange.getResponseHeaders().add("Set-Cookie", "first=1");
                exchange.getResponseHeaders().add("Set-Cookie", "second=2");
                exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
                exchange.close();
            });
            upstream.start();
            System.setProperty("test.native.upstream", "http://127.0.0.1:" + upstream.getAddress().getPort());

            var errors = ExceptionHandlerRegistry.create();
            var registry = HandlerRegistry.create(errors);
            HandlerRegistry.activate(registry);
            ExceptionHandlerRegistry.activate(errors);
            boolean started = false;
            try (var runtime = ReactorHttpClientRuntime.fromProperties()) {
                var endpoint = new Endpoint(runtime);
                int id = registry.registerHandler(endpoint, Endpoint.class.getMethod("proxy"),
                        Void.class, RawResponse.class);
                NativeBridge.configureRuntimeFromProperties();
                NativeBridge.passNativeBridgeClass(NativeBridge.class);
                NativeBridge.registerRoutes(List.of(new RouteDef("GET", "/proxy", id,
                        Void.class.getName(), RawResponse.class.getName(),
                        true, false, false, false, true, 0L, 65536L)));
                int port = NativeBridge.startHttpServerAndGetPort(0);
                started = true;
                try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
                    int[] statuses = {200, 204, 206, 409, 503};
                    for (int index = 0; index < 21; index++) {
                        int status = index < statuses.length ? statuses[index] : 206;
                        endpoint.status = status;
                        var response = client.send(HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + port + "/proxy"))
                                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                        assertEquals(status, response.statusCode(), "Status must remain native");
                        assertArrayEquals(status == 204 ? new byte[0] : status == 206 ? large : small,
                                response.body());
                        assertEquals(wideHeader, response.headers().firstValue("X-Wide").orElseThrow());
                        assertEquals(List.of("first=1", "second=2"), response.headers().allValues("Set-Cookie"));
                        assertEquals("application/octet-stream",
                                response.headers().firstValue("Content-Type").orElseThrow());
                    }
                    // One reservation fits this byte budget; rejection must not call the upstream or leak it.
                    endpoint.status = 206;
                    holdNext.set(true);
                    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/proxy"))
                            .timeout(Duration.ofSeconds(5)).GET().build();
                    var held = client.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
                    try {
                        assertTrue(entered.await(3, TimeUnit.SECONDS), "First call did not reach upstream");
                        var rejected = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                        assertEquals(503, rejected.statusCode(), "Native admission must map to 503, not 500");
                        assertEquals(22, upstreamCalls.get(), "Rejected request must not be sent or retried");
                    } finally {
                        release.countDown();
                    }
                    var accepted = held.get(5, TimeUnit.SECONDS);
                    assertEquals(206, accepted.statusCode());
                    assertArrayEquals(large, accepted.body());
                    var recovered = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                    assertEquals(206, recovered.statusCode(), "Completed call must release admission and byte reservation");
                    assertArrayEquals(large, recovered.body());
                }
                assertEquals(23, upstreamCalls.get(), "No retry or handler replay is allowed");
                assertEquals(23, endpoint.nativeResponses.get());
                String diagnostics = NativeBridge.nativeMemoryDiagnosticsJson();
                assertTrue(diagnostics.contains("\"async\":{\"pending\":0,"), diagnostics);
                System.out.println("REST_TRANSFER_PROOF cases=23 javaPayloadBytes=0 admission503=1 recovered=true");
            } finally {
                release.countDown();
                if (started) NativeBridge.stopHttpServer();
                registry.releaseRetainedBuffers();
                HandlerRegistry.deactivate(registry);
                ExceptionHandlerRegistry.deactivate(errors);
                upstream.stop(0);
                workers.shutdownNow();
            }
        }
    }

    public static final class Endpoint {
        private final ReactorHttpClientRuntime.Client client;
        private final AtomicInteger nativeResponses = new AtomicInteger();
        private volatile int status;

        Endpoint(ReactorHttpClientRuntime runtime) {
            client = runtime.client("test.native.upstream");
        }

        public CompletionStage<RawResponse> proxy() {
            return client.request("GET", "/" + status, null, null, 2000, 0, true)
                    .executeNativeResponse().thenApply(response -> {
                        assertTrue(response.getNativeId() > 0);
                        assertTrue(response.ownsNativeResponse());
                        assertEquals(0, response.getBody().length, "Payload must stay native in the Java handler");
                        nativeResponses.incrementAndGet();
                        return response;
                    });
        }
    }
}
