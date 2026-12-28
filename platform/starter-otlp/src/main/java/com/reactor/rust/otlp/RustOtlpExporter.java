package com.reactor.rust.otlp;

import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.tracing.TraceExporter;
import com.reactor.rust.tracing.TraceSpan;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Rust-backed OpenTelemetry OTLP/HTTP trace & metric exporter implementing {@link TraceExporter}.
 *
 * <p>Span recording is non-blocking (bounded drop-oldest ring buffer in Rust); JSON batching,
 * HTTP/TLS transport, and periodic flushing happen strictly on the native Tokio thread.</p>
 */
public final class RustOtlpExporter implements TraceExporter, AutoCloseable {

    public record Config(
            String endpoint,
            String serviceName,
            String serviceVersion,
            String environment,
            Map<String, String> headers,
            long exportIntervalMs,
            long exportTimeoutMs,
            int maxBatchSize,
            int maxBufferedSpans,
            int maxBufferedMetrics,
            String tlsCaPem) {

        public Config {
            Objects.requireNonNull(endpoint, "endpoint");
            Objects.requireNonNull(serviceName, "serviceName");
            headers = headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        }

        public static Config defaults(String endpoint, String serviceName) {
            return new Config(endpoint, serviceName, "1.0.0", "production",
                    Collections.emptyMap(), 5_000L, 3_000L, 256, 8_192, 4_096, null);
        }

        public static Config fromProperties() {
            return new Config(
                    PropertiesLoader.get("reactor.otlp.endpoint", "http://127.0.0.1:4318"),
                    PropertiesLoader.get("reactor.otlp.service-name",
                            PropertiesLoader.get("reactor.application.name", "reactor-service")),
                    PropertiesLoader.get("reactor.otlp.service-version", "1.0.0"),
                    PropertiesLoader.get("reactor.otlp.environment", "production"),
                    Collections.emptyMap(),
                    PropertiesLoader.getInt("reactor.otlp.export-interval-ms", 5_000),
                    PropertiesLoader.getInt("reactor.otlp.export-timeout-ms", 3_000),
                    PropertiesLoader.getInt("reactor.otlp.max-batch-size", 256),
                    PropertiesLoader.getInt("reactor.otlp.max-buffered-spans", 8_192),
                    PropertiesLoader.getInt("reactor.otlp.max-buffered-metrics", 4_096),
                    PropertiesLoader.get("reactor.otlp.tls.ca-pem", null));
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(256);
            sb.append("{\"endpoint\":\"").append(escape(endpoint)).append('"')
              .append(",\"service_name\":\"").append(escape(serviceName)).append('"')
              .append(",\"service_version\":\"").append(escape(serviceVersion == null ? "1.0.0" : serviceVersion)).append('"')
              .append(",\"environment\":\"").append(escape(environment == null ? "production" : environment)).append('"')
              .append(",\"headers\":").append(mapToJson(headers))
              .append(",\"export_interval_ms\":").append(exportIntervalMs)
              .append(",\"export_timeout_ms\":").append(exportTimeoutMs)
              .append(",\"max_batch_size\":").append(maxBatchSize)
              .append(",\"max_buffered_spans\":").append(maxBufferedSpans)
              .append(",\"max_buffered_metrics\":").append(maxBufferedMetrics);
            if (tlsCaPem != null && !tlsCaPem.isBlank()) {
                sb.append(",\"tls_ca_pem\":\"").append(escape(tlsCaPem)).append('"');
            }
            return sb.append('}').toString();
        }
    }

    private final long handle;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private RustOtlpExporter(long handle) {
        this.handle = handle;
    }

    public static RustOtlpExporter open(Config config) {
        Objects.requireNonNull(config, "config");
        NativeOtlpBridge.ensureLoaded();
        long handle = NativeOtlpBridge.nativeCreateExporter(config.toJson());
        if (handle <= 0) throw new IllegalStateException("Failed to start Rust OTLP exporter");
        return new RustOtlpExporter(handle);
    }

    public static RustOtlpExporter fromProperties() {
        return open(Config.fromProperties());
    }

    @Override
    public void export(TraceSpan span) {
        if (span == null || !span.sampled() || closed.get()) return;
        long endNanos = System.currentTimeMillis() * 1_000_000L;
        long startNanos = Math.max(0L, endNanos - Math.max(0L, span.durationNanos()));
        int statusCode = span.success() ? 1 : 2;
        String attrs = span.errorType() != null && !span.errorType().isBlank()
                ? "{\"error.type\":\"" + escape(span.errorType()) + "\"}"
                : "";
        NativeOtlpBridge.nativeRecordSpan(
                handle, span.traceId(), span.spanId(),
                span.parentSpanId() == null ? "" : span.parentSpanId(),
                span.name(), 2, startNanos, endNanos, statusCode, attrs);
    }

    public void recordCounter(String name, double value, Map<String, String> attrs) {
        if (!closed.get()) {
            NativeOtlpBridge.nativeRecordMetric(handle, name, false, value, mapToJson(attrs));
        }
    }

    public void recordGauge(String name, double value, Map<String, String> attrs) {
        if (!closed.get()) {
            NativeOtlpBridge.nativeRecordMetric(handle, name, true, value, mapToJson(attrs));
        }
    }

    public boolean flush(long timeoutMs) {
        return !closed.get() && NativeOtlpBridge.nativeFlush(handle, timeoutMs) == 0;
    }

    public String metricsPrometheus() {
        return closed.get() ? "" : NativeOtlpBridge.nativeMetricsPrometheus(handle);
    }

    private static String mapToJson(Map<String, String> map) {
        if (map == null || map.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder(map.size() * 32 + 2);
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(escape(e.getKey())).append("\":\"")
              .append(escape(e.getValue() == null ? "" : e.getValue())).append('"');
        }
        return sb.append('}').toString();
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            NativeOtlpBridge.nativeShutdown(handle);
        }
    }
}
