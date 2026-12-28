package com.reactor.rust.otlp;

import com.reactor.rust.tracing.TraceSpan;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class OtlpStarterTest {

    @Test
    void configSerializesCleanlyWithoutNative() {
        RustOtlpExporter.Config cfg = RustOtlpExporter.Config.defaults("http://otel:4318", "billing-api");
        assertTrue(cfg.toJson().contains("\"service_name\":\"billing-api\""));
        assertTrue(cfg.toJson().contains("\"endpoint\":\"http://otel:4318\""));
    }

    @Test
    void fullJniExportsSpansAndMetricsToLocalOtlpCollector() throws Exception {
        String libPath = System.getProperty("rust.otlp.lib.path");
        assumeTrue(libPath != null && Files.isRegularFile(Path.of(libPath)),
                "Skipping native JNI test without -Drust.otlp.lib.path");

        List<String> receivedPaths = new CopyOnWriteArrayList<>();
        List<String> receivedBodies = new CopyOnWriteArrayList<>();
        HttpServer collector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        collector.createContext("/", exchange -> {
            receivedPaths.add(exchange.getRequestURI().getPath());
            receivedBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] ok = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, ok.length);
            exchange.getResponseBody().write(ok);
            exchange.close();
        });
        collector.start();
        try {
            int port = collector.getAddress().getPort();
            RustOtlpExporter.Config cfg = RustOtlpExporter.Config.defaults("http://127.0.0.1:" + port, "checkout-api");
            try (RustOtlpExporter exporter = RustOtlpExporter.open(cfg)) {
                for (int i = 0; i < 10; i++) {
                    exporter.export(new TraceSpan(
                            "GET /orders/" + i,
                            "0123456789abcdef0123456789abcdef",
                            String.format("%016x", i + 1),
                            1_500_000L, true, true, null, null));
                }
                exporter.recordCounter("orders.created", 10.0, Map.of("region", "eu-west"));
                assertTrue(exporter.flush(3_000L));

                String prom = exporter.metricsPrometheus();
                assertTrue(prom.contains("reactor_otlp_exported_spans_total 10"));
                assertTrue(prom.contains("reactor_otlp_exported_metrics_total 1"));
            }
            assertTrue(receivedPaths.contains("/v1/traces"));
            assertTrue(receivedPaths.contains("/v1/metrics"));
            assertTrue(receivedBodies.stream().anyMatch(b -> b.contains("checkout-api") && b.contains("GET /orders/0")));
        } finally {
            collector.stop(0);
        }
    }
}
