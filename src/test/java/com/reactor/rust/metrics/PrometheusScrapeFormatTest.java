package com.reactor.rust.metrics;

import com.reactor.rust.bridge.HandlerRegistry;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrometheusScrapeFormatTest {

    @Test
    void javaAndAsyncPoolMetricsFollowStrictOpenMetricsFormat() {
        Metrics metrics = Metrics.getInstance();
        metrics.configureCollection(true);
        metrics.reset();
        metrics.recordRequest("GET", "/orders", 200, 3L);
        metrics.connectionStarted();
        metrics.setGauge("custom.pool.depth", 7L);

        String combined = metrics.toPrometheusFormat()
                + HandlerRegistry.getInstance().asyncFramePoolMetricsPrometheus();

        assertFalse(combined.contains("# TYPE gauge gauge"), "invalid generic gauge TYPE line");
        Map<String, String> declaredTypes = new HashMap<>();
        int sampleCount = 0;

        for (String rawLine : combined.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("# TYPE ")) {
                String[] parts = line.substring("# TYPE ".length()).split("\\s+");
                assertTrue(parts.length == 2, "Invalid # TYPE directive: " + line);
                assertTrue(
                        parts[1].equals("counter")
                                || parts[1].equals("gauge")
                                || parts[1].equals("histogram")
                                || parts[1].equals("summary"),
                        "Invalid metric type: " + line);
                declaredTypes.put(parts[0], parts[1]);
                continue;
            }
            if (line.startsWith("#")) {
                continue;
            }
            int sep = line.lastIndexOf(' ');
            assertTrue(sep > 0 && sep < line.length() - 1, "Invalid metric sample: " + line);
            String token = line.substring(0, sep).trim();
            String valueToken = line.substring(sep + 1).trim();
            int brace = token.indexOf('{');
            String name = brace >= 0 ? token.substring(0, brace) : token;
            String family = name;
            if (name.endsWith("_bucket")) {
                family = name.substring(0, name.length() - "_bucket".length());
            } else if (name.endsWith("_sum")) {
                family = name.substring(0, name.length() - "_sum".length());
            } else if (name.endsWith("_count")) {
                family = name.substring(0, name.length() - "_count".length());
            }
            assertTrue(
                    declaredTypes.containsKey(name) || declaredTypes.containsKey(family),
                    "Missing # TYPE declaration for metric: " + name + " (line: " + line + ")");
            Double.parseDouble(valueToken);
            sampleCount++;
        }

        assertTrue(sampleCount > 10, "Expected populated Prometheus metrics");
        assertTrue(declaredTypes.containsKey("http_requests_total"));
        assertTrue(declaredTypes.containsKey("http_connections_active"));
        assertTrue(declaredTypes.containsKey("reactor_java_async_frame_pool_capacity"));
        assertTrue(declaredTypes.containsKey("jvm_buffer_pool_used_bytes"));
    }
}
