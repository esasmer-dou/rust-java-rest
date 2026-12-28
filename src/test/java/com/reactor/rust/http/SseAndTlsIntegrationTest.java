package com.reactor.rust.http;

import com.reactor.rust.annotations.GetMapping;
import com.reactor.rust.annotations.RestController;
import com.reactor.rust.app.RestApplication;
import com.reactor.rust.bridge.NativeBridge;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * End-to-end JNI verification of P3C SSE/chunked streaming and P3B TLS validation
 * when a matching `librust_hyper` native library is supplied via `-Drust.lib.path`.
 */
class SseAndTlsIntegrationTest {

    @RestController
    public static final class StreamTestController {
        @GetMapping("/sse/ticks")
        public SseEmitter ticks() {
            SseEmitter emitter = SseEmitter.open();
            Thread.ofVirtual().start(() -> {
                try (emitter) {
                    emitter.sendEvent("1", "tick", "{\"n\":1}");
                    emitter.sendEvent("2", "tick", "{\"n\":2}");
                    emitter.sendEvent("3", "done", "{\"n\":3}");
                }
            });
            return emitter;
        }

        @GetMapping("/ping")
        public RawResponse ping() {
            return RawResponse.json("{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    @Test
    void streamsSseEventsOverRealRustHttpServer() throws Exception {
        String libPath = System.getProperty("rust.lib.path");
        assumeTrue(libPath != null && Files.isRegularFile(Path.of(libPath)),
                "Skipping native SSE test without -Drust.lib.path");

        // Ensure TLS is cleared (plain HTTP path untouched) and allow inline test controller scanning
        System.setProperty("reactor.startup.mode", "reflection");
        assertEquals(0, NativeBridge.configureServerTls("", "", "", false));

        try (RestApplication.RunningApplication app = RestApplication.builder()
                .portProperty("reactor.test.sse.port", 0)
                .disableRouteIndexValidationIfNotExplicit(true)
                .handlerInstances(new StreamTestController())
                .startAsync()) {
            int port = app.port();
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

            HttpResponse<String> ping = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ping")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ping.statusCode());
            assertEquals("{\"ok\":true}", ping.body());

            HttpResponse<String> sse = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/sse/ticks")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, sse.statusCode());
            assertTrue(sse.headers().firstValue("content-type").orElse("").startsWith("text/event-stream"));
            assertTrue(sse.body().contains("event: tick\ndata: {\"n\":1}\n\n"));
            assertTrue(sse.body().contains("event: done\ndata: {\"n\":3}\n\n"));
        }
    }
}
