package com.reactor.rust.tracing;

import com.reactor.rust.annotations.DirectPathBoolean;
import com.reactor.rust.annotations.DirectPathDouble;
import com.reactor.rust.annotations.DirectPathInt;
import com.reactor.rust.annotations.DirectPathLong;
import com.reactor.rust.annotations.DirectPathShort;
import com.reactor.rust.annotations.DirectQueryBoolean;
import com.reactor.rust.annotations.DirectQueryDouble;
import com.reactor.rust.annotations.DirectQueryInt;
import com.reactor.rust.annotations.DirectQueryLong;
import com.reactor.rust.annotations.DirectQueryShort;
import com.reactor.rust.annotations.NativeStaticFileRoute;
import com.reactor.rust.annotations.NativeStaticRoute;
import com.reactor.rust.bridge.GeneratedPrimitiveBindings;
import com.reactor.rust.bridge.RequestGuard;
import com.reactor.rust.bridge.RequestGuardFactory;
import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.metrics.Metrics;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.ThreadLocalRandom;

/** Adds W3C propagation only to selected Java routes; disabled routes retain their original hot path. */
public final class TracingRequestGuardFactory implements RequestGuardFactory {
    private final boolean enabled;
    private final boolean annotatedOnly;
    private final double sampleRatio;
    private final TraceExporter exporter;

    public TracingRequestGuardFactory() {
        this.enabled = PropertiesLoader.getBoolean("reactor.tracing.enabled", false);
        this.annotatedOnly = enabled && PropertiesLoader.getBoolean("reactor.tracing.annotated-only", false);
        this.sampleRatio = enabled ? sampleRatio() : 0.0d;
        this.exporter = enabled ? loadExporter() : null;
    }

    @Override
    public int order() {
        return 0;
    }

    @Override
    public RequestGuard create(Class<?> owner, Method method) {
        if (!enabled) return null;
        Traced annotation = method.getAnnotation(Traced.class);
        if (annotation == null) annotation = owner.getAnnotation(Traced.class);
        if (annotatedOnly && annotation == null) return null;
        if (annotation == null && specialized(method)) return null;
        String name = annotation != null && !annotation.value().isBlank()
                ? annotation.value().trim()
                : owner.getSimpleName() + '.' + method.getName();
        return new TracingGuard(name, sampleRatio, exporter);
    }

    private static boolean specialized(Method method) {
        if (GeneratedPrimitiveBindings.find(method) != null
                || method.isAnnotationPresent(NativeStaticRoute.class)
                || method.isAnnotationPresent(NativeStaticFileRoute.class)
                || method.isAnnotationPresent(DirectQueryInt.class)
                || method.isAnnotationPresent(DirectQueryLong.class)
                || method.isAnnotationPresent(DirectQueryBoolean.class)
                || method.isAnnotationPresent(DirectQueryDouble.class)
                || method.isAnnotationPresent(DirectQueryShort.class)
                || method.isAnnotationPresent(DirectPathInt.class)
                || method.isAnnotationPresent(DirectPathLong.class)
                || method.isAnnotationPresent(DirectPathBoolean.class)
                || method.isAnnotationPresent(DirectPathDouble.class)
                || method.isAnnotationPresent(DirectPathShort.class)) return true;
        Class<?>[] parameters = method.getParameterTypes();
        return parameters.length >= 2
                && parameters[0] == ByteBuffer.class
                && parameters[1] == int.class
                && parameters.length <= 3;
    }

    private static double sampleRatio() {
        double configured = PropertiesLoader.getDouble("reactor.tracing.sample-ratio", 0.01d);
        if (!Double.isFinite(configured) || configured < 0.0d || configured > 1.0d) {
            throw new IllegalArgumentException("reactor.tracing.sample-ratio must be between 0.0 and 1.0");
        }
        return configured;
    }

    private static TraceExporter loadExporter() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) loader = TracingRequestGuardFactory.class.getClassLoader();
        List<TraceExporter> exporters = ServiceLoader.load(TraceExporter.class, loader).stream()
                .map(ServiceLoader.Provider::get)
                .toList();
        if (exporters.size() > 1) {
            throw new IllegalStateException("Multiple TraceExporter implementations found: " + exporters.size());
        }
        return exporters.isEmpty() ? new MetricsExporter() : exporters.get(0);
    }

    private static final class TracingGuard implements RequestGuard {
        private static final String[] REQUIRED_HEADERS = new String[] {"traceparent"};
        private static final ThreadLocal<ActiveSlot> ACTIVE = ThreadLocal.withInitial(ActiveSlot::new);
        private final String name;
        private final double sampleRatio;
        private final TraceExporter exporter;

        private TracingGuard(String name, double sampleRatio, TraceExporter exporter) {
            this.name = name;
            this.sampleRatio = sampleRatio;
            this.exporter = exporter;
        }

        @Override
        public boolean acceptsScopedContext() {
            return true;
        }

        @Override
        public boolean requiresAllMetadata() {
            return false;
        }

        @Override
        public String[] requiredHeaderNames() {
            return REQUIRED_HEADERS;
        }

        @Override
        public void before(com.reactor.rust.bridge.RequestGuardContext request) {
            TraceContext parent = W3cTraceparent.parse(request.header("traceparent"));
            boolean sampled = parent == null
                    ? ThreadLocalRandom.current().nextDouble() < sampleRatio
                    : parent.sampled();
            TraceContext context = new TraceContext(
                    parent == null ? Hex.traceId() : parent.traceId(),
                    Hex.spanId(),
                    sampled);
            TraceContext.set(context);
            if (sampled) {
                ActiveSlot slot = ACTIVE.get();
                slot.context = context;
                slot.startedNanos = System.nanoTime();
                slot.parentSpanId = parent == null ? null : parent.spanId();
            }
        }

        @Override
        public void after() {
            after(null);
        }

        @Override
        public void after(Throwable failure) {
            ActiveSlot slot = ACTIVE.get();
            TraceContext context = slot.context;
            long startedNanos = 0L;
            String parentSpanId = null;
            if (context != null) {
                startedNanos = slot.startedNanos;
                parentSpanId = slot.parentSpanId;
                slot.context = null;
                slot.parentSpanId = null;
            }
            TraceContext.clear();
            if (context != null && context.sampled()) {
                export(context, startedNanos, parentSpanId, failure);
            }
        }

        @Override
        public <T> java.util.concurrent.CompletionStage<T> afterAsync(
                java.util.concurrent.CompletionStage<T> stage) {
            ActiveSlot slot = ACTIVE.get();
            TraceContext context = slot.context;
            long startedNanos = 0L;
            String parentSpanId = null;
            if (context != null) {
                startedNanos = slot.startedNanos;
                parentSpanId = slot.parentSpanId;
                slot.context = null;
                slot.parentSpanId = null;
            }
            TraceContext.clear();
            if (context == null || !context.sampled()) return stage;
            final long start = startedNanos;
            final String parentId = parentSpanId;
            return stage.whenComplete((ignored, failure) -> export(context, start, parentId, unwrap(failure)));
        }

        private void export(TraceContext context, long startedNanos, String parentSpanId, Throwable failure) {
            exporter.export(new TraceSpan(
                    name,
                    context.traceId(),
                    context.spanId(),
                    Math.max(0L, System.nanoTime() - startedNanos),
                    true,
                    failure == null,
                    failure == null ? "" : failure.getClass().getName(),
                    parentSpanId));
        }

        private static Throwable unwrap(Throwable failure) {
            if (failure instanceof java.util.concurrent.CompletionException completion
                    && completion.getCause() != null) return completion.getCause();
            return failure;
        }
    }

    private static final class ActiveSlot {
        TraceContext context;
        long startedNanos;
        String parentSpanId;
    }

    private static final class Hex {
        private static final byte[] DIGITS = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        private static final ThreadLocal<byte[]> SCRATCH = ThreadLocal.withInitial(() -> new byte[32]);

        private static String traceId() {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            long high;
            long low;
            do {
                high = random.nextLong();
                low = random.nextLong();
            } while (high == 0L && low == 0L);
            byte[] output = SCRATCH.get();
            write(output, 0, high);
            write(output, 16, low);
            return new String(output, 0, 32, StandardCharsets.US_ASCII);
        }

        private static String spanId() {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            long value;
            do value = random.nextLong(); while (value == 0L);
            byte[] output = SCRATCH.get();
            write(output, 0, value);
            return new String(output, 0, 16, StandardCharsets.US_ASCII);
        }

        private static void write(byte[] output, int offset, long value) {
            for (int index = 15; index >= 0; index--) {
                output[offset + index] = DIGITS[(int) (value & 0xfL)];
                value >>>= 4;
            }
        }
    }

    private static final class MetricsExporter implements TraceExporter {
        @Override
        public void export(TraceSpan span) {
            Metrics metrics = Metrics.getInstance();
            metrics.increment("reactor_trace_handler_spans_total");
            if (!span.success()) metrics.increment("reactor_trace_handler_failures_total");
            metrics.record("reactor_trace_handler_duration_ms", span.durationNanos() / 1_000_000.0d);
        }
    }
}
