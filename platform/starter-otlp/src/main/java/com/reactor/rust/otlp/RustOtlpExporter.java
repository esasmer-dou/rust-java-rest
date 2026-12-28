package com.reactor.rust.otlp;

import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.tracing.TraceExporter;
import com.reactor.rust.tracing.TraceSpan;
import com.reactor.rust.util.BoundedDirectBufferPool;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pure-Rust-backed OpenTelemetry OTLP/HTTP trace & metric exporter implementing {@link TraceExporter}.
 *
 * <p>Spans are packed directly into a reusable off-heap {@link ByteBuffer} with zero per-span JNI
 * String copies or JSON parsing and submitted to Rust in batches of 64 spans. HTTP/1.1 Keep-Alive
 * transport, JSON formatting, and periodic flushing run strictly on the native Tokio thread.</p>
 */
public final class RustOtlpExporter implements TraceExporter, AutoCloseable {
    private static final int BATCH_FLUSH_SPANS = 64;
    private static final int STAGE_BUF_BYTES = 32_768;
    private static final int STAGE_FLUSH_THRESHOLD = STAGE_BUF_BYTES - 1_024;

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
    private final ReentrantLock stageLock = new ReentrantLock();
    private final ByteBuffer stageBuf = ByteBuffer.allocateDirect(STAGE_BUF_BYTES).order(ByteOrder.BIG_ENDIAN);
    private int stagedCount = 0;

    private RustOtlpExporter(long handle) {
        this.handle = handle;
        resetStageHeader();
    }

    private void resetStageHeader() {
        stageBuf.clear();
        stageBuf.putInt(NativeOtlpBridge.PACKED_OTLP_MAGIC);
        stageBuf.putInt(0);
        stagedCount = 0;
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
        String traceId = span.traceId() == null ? "" : span.traceId();
        String spanId = span.spanId() == null ? "" : span.spanId();
        String parentSpanId = span.parentSpanId() == null ? "" : span.parentSpanId();
        String name = span.name() == null ? "" : span.name();
        String errType = span.errorType() == null ? "" : span.errorType();
        int estBytes = 36 + (traceId.length() + spanId.length() + parentSpanId.length()
                + name.length() + errType.length()) * 3;

        stageLock.lock();
        try {
            if (closed.get()) return;
            if (stagedCount > 0 && stageBuf.position() + estBytes > STAGE_BUF_BYTES) {
                flushStagedLocked();
            }
            if (estBytes > STAGE_BUF_BYTES - 16) {
                // Rare huge span fallback: direct single-span JNI path.
                String attrs = errType.isEmpty() ? "" : "{\"error.type\":\"" + escape(errType) + "\"}";
                NativeOtlpBridge.nativeRecordSpan(
                        handle, traceId, spanId, parentSpanId, name, 2, startNanos, endNanos, statusCode, attrs);
                return;
            }
            BoundedDirectBufferPool.putU16Utf8(stageBuf, traceId);
            BoundedDirectBufferPool.putU16Utf8(stageBuf, spanId);
            BoundedDirectBufferPool.putU16Utf8(stageBuf, parentSpanId);
            BoundedDirectBufferPool.putU16Utf8(stageBuf, name);
            stageBuf.putInt(2); // SPAN_KIND_SERVER
            stageBuf.putLong(startNanos);
            stageBuf.putLong(endNanos);
            stageBuf.putInt(statusCode);
            BoundedDirectBufferPool.putU16Utf8(stageBuf, errType);
            stagedCount++;
            if (stagedCount >= BATCH_FLUSH_SPANS || stageBuf.position() >= STAGE_FLUSH_THRESHOLD) {
                flushStagedLocked();
            }
        } finally {
            stageLock.unlock();
        }
    }

    private void flushStagedLocked() {
        if (stagedCount == 0) return;
        int len = stageBuf.position();
        stageBuf.putInt(4, stagedCount);
        NativeOtlpBridge.nativeRecordSpanBatch(handle, stageBuf, len);
        resetStageHeader();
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
        if (closed.get()) return false;
        stageLock.lock();
        try {
            flushStagedLocked();
        } finally {
            stageLock.unlock();
        }
        return NativeOtlpBridge.nativeFlush(handle, timeoutMs) == 0;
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
            stageLock.lock();
            try {
                flushStagedLocked();
            } finally {
                stageLock.unlock();
            }
            NativeOtlpBridge.nativeShutdown(handle);
        }
    }
}
