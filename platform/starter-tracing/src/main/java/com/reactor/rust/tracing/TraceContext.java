package com.reactor.rust.tracing;

import java.util.Objects;
import java.util.Optional;

/** W3C trace context available while Java business code is being invoked. */
public record TraceContext(String traceId, String spanId, boolean sampled) {
    private static final ThreadLocal<TraceContext> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<byte[]> TRACEPARENT_SCRATCH =
            ThreadLocal.withInitial(() -> new byte[W3cTraceparent.LENGTH]);

    public TraceContext {
        Objects.requireNonNull(traceId, "traceId");
        Objects.requireNonNull(spanId, "spanId");
    }

    public static Optional<TraceContext> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    public static TraceContext currentOrNull() {
        return CURRENT.get();
    }

    public String traceparent() {
        if (traceId.length() == 32 && spanId.length() == 16) {
            byte[] buf = TRACEPARENT_SCRATCH.get();
            try {
                W3cTraceparent.write(this, buf, 0);
                return new String(buf, 0, W3cTraceparent.LENGTH, java.nio.charset.StandardCharsets.US_ASCII);
            } catch (IllegalArgumentException ignored) {
                // Fall back for custom non-hex test IDs.
            }
        }
        StringBuilder out = new StringBuilder(traceId.length() + spanId.length() + 7);
        out.append("00-").append(traceId).append('-').append(spanId).append(sampled ? "-01" : "-00");
        return out.toString();
    }

    public static Runnable wrap(Runnable task) {
        Objects.requireNonNull(task, "task");
        TraceContext captured = CURRENT.get();
        if (captured == null) return task;
        return () -> {
            TraceContext previous = CURRENT.get();
            CURRENT.set(captured);
            try {
                task.run();
            } finally {
                restore(previous);
            }
        };
    }

    static void set(TraceContext context) {
        CURRENT.set(context);
    }

    static void clear() {
        CURRENT.set(null);
    }

    private static void restore(TraceContext previous) {
        CURRENT.set(previous);
    }
}
