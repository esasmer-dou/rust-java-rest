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
import java.util.ServiceLoader;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;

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
        TraceExporter found = null;
        int count = 0;
        for (TraceExporter candidate : ServiceLoader.load(TraceExporter.class, loader)) {
            found = candidate;
            count++;
        }
        if (count > 1) {
            throw new IllegalStateException("Multiple TraceExporter implementations found: " + count);
        }
        return found == null ? new MetricsExporter() : found;
    }

    private static final class TracingGuard implements RequestGuard {
        private static final String[] REQUIRED_HEADERS = new String[] {"traceparent"};
        private final String name;
        private final double sampleRatio;
        private final TraceExporter exporter;
        private final boolean metricsOnlyExporter;

        private TracingGuard(String name, double sampleRatio, TraceExporter exporter) {
            this.name = name;
            this.sampleRatio = sampleRatio;
            this.exporter = exporter;
            this.metricsOnlyExporter = exporter instanceof MetricsExporter;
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
            TraceContext.TraceSlot slot = TraceContext.slot();
            ThreadLocalRandom random = ThreadLocalRandom.current();
            if (!W3cTraceparent.parseInto(request.header("traceparent"), slot)) {
                long hi;
                long lo;
                do {
                    hi = random.nextLong();
                    lo = random.nextLong();
                } while ((hi | lo) == 0L);
                slot.traceHi = hi;
                slot.traceLo = lo;
                slot.hasParent = false;
                slot.parentSpanId = 0L;
                slot.sampled = sampleRatio > 0.0d && random.nextDouble() < sampleRatio;
            }
            long span;
            do {
                span = random.nextLong();
            } while (span == 0L);
            slot.spanId = span;
            slot.hasRawIds = true;
            slot.materialized = null;
            slot.startedNanos = slot.sampled ? System.nanoTime() : 0L;
            slot.active = true;
        }

        @Override
        public void after() {
            after(null);
        }

        @Override
        public void after(Throwable failure) {
            TraceContext.TraceSlot slot = TraceContext.slotOrNull();
            if (slot == null || !slot.active) {
                return;
            }
            if (!slot.sampled) {
                slot.clear();
                return;
            }
            long startedNanos = slot.startedNanos;
            if (metricsOnlyExporter) {
                slot.clear();
                Metrics.getInstance().recordTraceHandlerSpan(
                        Math.max(0L, System.nanoTime() - startedNanos), failure == null);
                return;
            }
            TraceContext context = slot.materialize();
            String parentSpanId = slot.materializeParentSpanId();
            slot.clear();
            export(context, startedNanos, parentSpanId, failure);
        }

        @Override
        public <T> java.util.concurrent.CompletionStage<T> afterAsync(
                java.util.concurrent.CompletionStage<T> stage) {
            TraceContext.TraceSlot slot = TraceContext.slotOrNull();
            if (slot == null || !slot.active) {
                return stage;
            }
            if (!slot.sampled) {
                slot.clear();
                return stage;
            }
            final long start = slot.startedNanos;
            if (metricsOnlyExporter) {
                slot.clear();
                return stage.whenComplete(new MetricsAsyncFinisher(start));
            }
            final TraceContext context = slot.materialize();
            final String parentId = slot.materializeParentSpanId();
            slot.clear();
            return stage.whenComplete(new ExportAsyncFinisher(this, context, start, parentId));
        }

        private static final class MetricsAsyncFinisher implements BiConsumer<Object, Throwable> {
            private final long start;

            MetricsAsyncFinisher(long start) {
                this.start = start;
            }

            @Override
            public void accept(Object ignored, Throwable failure) {
                Metrics.getInstance().recordTraceHandlerSpan(
                        Math.max(0L, System.nanoTime() - start), unwrap(failure) == null);
            }
        }

        private static final class ExportAsyncFinisher implements BiConsumer<Object, Throwable> {
            private final TracingGuard guard;
            private final TraceContext context;
            private final long start;
            private final String parentId;

            ExportAsyncFinisher(TracingGuard guard, TraceContext context, long start, String parentId) {
                this.guard = guard;
                this.context = context;
                this.start = start;
                this.parentId = parentId;
            }

            @Override
            public void accept(Object ignored, Throwable failure) {
                guard.export(context, start, parentId, unwrap(failure));
            }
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

    private static final class MetricsExporter implements TraceExporter {
        @Override
        public void export(TraceSpan span) {
            Metrics.getInstance().recordTraceHandlerSpan(span.durationNanos(), span.success());
        }
    }
}
