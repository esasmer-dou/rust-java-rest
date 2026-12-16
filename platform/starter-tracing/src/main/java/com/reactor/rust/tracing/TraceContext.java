package com.reactor.rust.tracing;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;

/** W3C trace context available while Java business code is being invoked. */
public record TraceContext(String traceId, String spanId, boolean sampled) {
    private static final ThreadLocal<TraceSlot> SLOT = new ThreadLocal<>();

    public TraceContext {
        Objects.requireNonNull(traceId, "traceId");
        Objects.requireNonNull(spanId, "spanId");
    }

    public static Optional<TraceContext> current() {
        return Optional.ofNullable(currentOrNull());
    }

    public static TraceContext currentOrNull() {
        TraceSlot slot = SLOT.get();
        if (slot == null || !slot.active) {
            return null;
        }
        return slot.materialize();
    }

    static boolean isActive() {
        TraceSlot slot = SLOT.get();
        return slot != null && slot.active;
    }

    static String currentTraceparentOrNull() {
        TraceSlot slot = SLOT.get();
        if (slot == null || !slot.active) {
            return null;
        }
        if (slot.hasRawIds) {
            W3cTraceparent.writeRaw(slot.traceHi, slot.traceLo, slot.spanId, slot.sampled, slot.traceparentBuf, 0);
            return new String(slot.traceparentBuf, 0, W3cTraceparent.LENGTH, StandardCharsets.US_ASCII);
        }
        TraceContext ctx = slot.materialized;
        return ctx == null ? null : ctx.traceparent();
    }

    public String traceparent() {
        if (traceId.length() == 32 && spanId.length() == 16) {
            TraceSlot slot = SLOT.get();
            byte[] buf = slot != null ? slot.traceparentBuf : new byte[W3cTraceparent.LENGTH];
            try {
                W3cTraceparent.write(this, buf, 0);
                return new String(buf, 0, W3cTraceparent.LENGTH, StandardCharsets.US_ASCII);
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
        TraceContext captured = currentOrNull();
        if (captured == null) return task;
        return () -> {
            TraceSlot slot = slot();
            boolean prevActive = slot.active;
            boolean prevRaw = slot.hasRawIds;
            long prevHi = slot.traceHi;
            long prevLo = slot.traceLo;
            long prevSpan = slot.spanId;
            boolean prevSampled = slot.sampled;
            boolean prevHasParent = slot.hasParent;
            long prevParentSpan = slot.parentSpanId;
            long prevStarted = slot.startedNanos;
            TraceContext prevMaterialized = slot.materialized;

            slot.setMaterialized(captured);
            try {
                task.run();
            } finally {
                slot.active = prevActive;
                slot.hasRawIds = prevRaw;
                slot.traceHi = prevHi;
                slot.traceLo = prevLo;
                slot.spanId = prevSpan;
                slot.sampled = prevSampled;
                slot.hasParent = prevHasParent;
                slot.parentSpanId = prevParentSpan;
                slot.startedNanos = prevStarted;
                slot.materialized = prevMaterialized;
            }
        };
    }

    static TraceSlot slot() {
        TraceSlot slot = SLOT.get();
        if (slot == null) {
            slot = new TraceSlot();
            SLOT.set(slot);
        }
        return slot;
    }

    static TraceSlot slotOrNull() {
        return SLOT.get();
    }

    static void set(TraceContext context) {
        if (context == null) {
            clear();
            return;
        }
        slot().setMaterialized(context);
    }

    static void clear() {
        TraceSlot slot = SLOT.get();
        if (slot != null) {
            slot.clear();
        }
    }

    static final class TraceSlot {
        boolean active;
        boolean hasRawIds;
        long traceHi;
        long traceLo;
        long spanId;
        boolean sampled;
        boolean hasParent;
        long parentSpanId;
        long startedNanos;
        TraceContext materialized;
        final byte[] traceparentBuf = new byte[W3cTraceparent.LENGTH];

        void setMaterialized(TraceContext context) {
            this.active = true;
            this.hasRawIds = false;
            this.sampled = context.sampled();
            this.hasParent = false;
            this.parentSpanId = 0L;
            this.startedNanos = 0L;
            this.materialized = context;
        }

        void clear() {
            this.active = false;
            this.hasRawIds = false;
            this.sampled = false;
            this.hasParent = false;
            this.parentSpanId = 0L;
            this.startedNanos = 0L;
            this.materialized = null;
        }

        TraceContext materialize() {
            TraceContext ctx = materialized;
            if (ctx != null) {
                return ctx;
            }
            W3cTraceparent.writeHexLong(traceparentBuf, 0, traceHi);
            W3cTraceparent.writeHexLong(traceparentBuf, 16, traceLo);
            String traceId = new String(traceparentBuf, 0, 32, StandardCharsets.US_ASCII);
            W3cTraceparent.writeHexLong(traceparentBuf, 0, spanId);
            String span = new String(traceparentBuf, 0, 16, StandardCharsets.US_ASCII);
            ctx = new TraceContext(traceId, span, sampled);
            materialized = ctx;
            return ctx;
        }

        String materializeParentSpanId() {
            if (!hasParent) {
                return null;
            }
            W3cTraceparent.writeHexLong(traceparentBuf, 0, parentSpanId);
            return new String(traceparentBuf, 0, 16, StandardCharsets.US_ASCII);
        }
    }
}
