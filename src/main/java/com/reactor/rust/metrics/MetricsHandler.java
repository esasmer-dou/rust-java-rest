package com.reactor.rust.metrics;

import com.reactor.rust.di.annotation.Component;
import com.reactor.rust.annotations.GetMapping;
import com.reactor.rust.bridge.NativeBridge;
import com.reactor.rust.bridge.GeneratedRouteContributor;
import com.reactor.rust.bridge.GeneratedRouteInvoker;
import com.reactor.rust.bridge.GeneratedRouteInvokers;
import com.reactor.rust.bridge.HandlerRegistry;
import com.reactor.rust.bridge.RoutePlanRegistry;
import com.reactor.rust.config.RuntimeFootprintGate;
import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.http.RawResponse;
import com.reactor.rust.startup.StartupTimeline;

import java.lang.reflect.Method;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadMXBean;

/**
 * Built-in handler for exposing metrics in Prometheus format.
 * Endpoint: GET /metrics
 */
@Component
public class MetricsHandler implements GeneratedRouteContributor {

    private static final int METRICS = 0;
    private static final int METRICS_SUMMARY = 1;
    private static final int MEMORY_DIAGNOSTICS = 2;
    private static final int NATIVE_TRIM = 3;
    private static final int ROUTE_DIAGNOSTICS = 4;
    private static final int STARTUP_DIAGNOSTICS = 5;
    private static final int METRICS_RESET = 6;
    private static final int GLOWROOT_DIAGNOSTICS = 7;

    public MetricsHandler() {
        Metrics.getInstance().configureCollection(true);
    }

    @Override
    public void registerGeneratedRouteInvokers() {
        register("getMetrics", METRICS);
        register("getMetricsSummary", METRICS_SUMMARY);
        register("getMemoryDiagnostics", MEMORY_DIAGNOSTICS);
        register("trimNativeMemory", NATIVE_TRIM);
        register("getRoutePlans", ROUTE_DIAGNOSTICS);
        register("getStartupDiagnostics", STARTUP_DIAGNOSTICS);
        register("resetMetrics", METRICS_RESET);
        register("getGlowrootDiagnostics", GLOWROOT_DIAGNOSTICS);
    }

    /**
     * Get metrics in Prometheus format.
     */
    @GetMapping(value = "/metrics", requestType = Void.class, responseType = RawResponse.class)
    public RawResponse getMetrics() {
        String nativeMetrics = NativeBridge.nativeMetricsPrometheus();
        if (nativeMetrics == null) {
            nativeMetrics = "";
        }
        String javaMetrics = Metrics.getInstance().toPrometheusFormat()
                + HandlerRegistry.getInstance().asyncFramePoolMetricsPrometheus();
        return RawResponse.text(
                nativeMetrics + "\n" + javaMetrics,
                "text/plain; version=0.0.4; charset=utf-8"
        );
    }

    /**
     * Get metrics summary (JSON format).
     */
    @GetMapping(value = "/metrics/summary", requestType = Void.class, responseType = MetricsSummary.class)
    public MetricsSummary getMetricsSummary() {
        Metrics metrics = Metrics.getInstance();
        Runtime runtime = Runtime.getRuntime();

        return new MetricsSummary(
            System.currentTimeMillis() - getStartTime(),
            runtime.totalMemory() - runtime.freeMemory(),
            runtime.maxMemory(),
            metrics.getCounter("http_requests_total"),
            metrics.getGauge("http_connections_active")
        );
    }

    private long getStartTime() {
        // Access the private startTime field via reflection or use a different approach
        return System.currentTimeMillis() - (Metrics.getInstance().getGauge("jvm_uptime_ms"));
    }

    /**
     * Single diagnostic report for RSS/smaps, JVM heap, direct buffers, native pool and JNI metrics.
     */
    @GetMapping(value = "/diagnostics/memory", requestType = Void.class, responseType = RawResponse.class)
    public RawResponse getMemoryDiagnostics() {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        MemoryUsage nonHeap = ManagementFactory.getMemoryMXBean().getNonHeapMemoryUsage();
        ClassLoadingMXBean classLoading = ManagementFactory.getClassLoadingMXBean();
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        Runtime runtime = Runtime.getRuntime();
        String nativeDiagnostics = NativeBridge.nativeMemoryDiagnosticsJson();
        if (nativeDiagnostics == null || nativeDiagnostics.isBlank()) {
            nativeDiagnostics = "{}";
        }
        String nativeMetrics = NativeBridge.nativeMetricsPrometheus();
        if (nativeMetrics == null) {
            nativeMetrics = "";
        }
        String nativeDubboMetrics = invokeOptionalStaticString(
                "com.reactor.rust.dubbo.NativeDubboBridge",
                "metricsJson",
                "{}"
        );
        if (nativeDubboMetrics == null || nativeDubboMetrics.isBlank()) {
            nativeDubboMetrics = "{}";
        }
        String nativeRedisMetrics = invokeOptionalStaticString(
                "com.reactor.rust.cache.internal.nativebridge.NativeRedisBridge",
                "metricsJson",
                "{}"
        );
        if (nativeRedisMetrics == null || nativeRedisMetrics.isBlank()) {
            nativeRedisMetrics = "{}";
        }

        StringBuilder json = new StringBuilder(12288);
        boolean first;
        json.append('{');
        json.append("\"jvm\":{")
                .append("\"heap_used_bytes\":").append(heap.getUsed()).append(',')
                .append("\"heap_committed_bytes\":").append(heap.getCommitted()).append(',')
                .append("\"heap_max_bytes\":").append(heap.getMax()).append(',')
                .append("\"non_heap_used_bytes\":").append(nonHeap.getUsed()).append(',')
                .append("\"non_heap_committed_bytes\":").append(nonHeap.getCommitted()).append(',')
                .append("\"runtime_total_bytes\":").append(runtime.totalMemory()).append(',')
                .append("\"runtime_free_bytes\":").append(runtime.freeMemory()).append(',')
                .append("\"available_processors\":").append(runtime.availableProcessors()).append(',')
                .append("\"loaded_class_count\":").append(classLoading.getLoadedClassCount()).append(',')
                .append("\"total_loaded_class_count\":").append(classLoading.getTotalLoadedClassCount()).append(',')
                .append("\"unloaded_class_count\":").append(classLoading.getUnloadedClassCount()).append(',')
                .append("\"thread_count\":").append(threads.getThreadCount()).append(',')
                .append("\"daemon_thread_count\":").append(threads.getDaemonThreadCount()).append(',')
                .append("\"peak_thread_count\":").append(threads.getPeakThreadCount())
                .append("},");
        json.append("\"memory_pools\":[");
        first = true;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (!first) {
                json.append(',');
            }
            first = false;
            MemoryUsage usage = pool.getUsage();
            json.append('{')
                    .append("\"name\":").append(jsonString(pool.getName())).append(',')
                    .append("\"type\":").append(jsonString(pool.getType().name())).append(',')
                    .append("\"used_bytes\":").append(usage == null ? -1 : usage.getUsed()).append(',')
                    .append("\"committed_bytes\":").append(usage == null ? -1 : usage.getCommitted()).append(',')
                    .append("\"max_bytes\":").append(usage == null ? -1 : usage.getMax())
                    .append('}');
        }
        json.append("],");
        json.append("\"buffer_pools\":[");
        first = true;
        for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append('{')
                    .append("\"name\":").append(jsonString(pool.getName())).append(',')
                    .append("\"count\":").append(pool.getCount()).append(',')
                    .append("\"memory_used_bytes\":").append(pool.getMemoryUsed()).append(',')
                    .append("\"total_capacity_bytes\":").append(pool.getTotalCapacity())
                    .append('}');
        }
        json.append("],");
        json.append("\"gc\":[");
        first = true;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append('{')
                    .append("\"name\":").append(jsonString(gc.getName())).append(',')
                    .append("\"collection_count\":").append(gc.getCollectionCount()).append(',')
                    .append("\"collection_time_ms\":").append(gc.getCollectionTime())
                    .append('}');
        }
        json.append("],");
        json.append("\"runtime_gate\":").append(RuntimeFootprintGate.lastReportJson()).append(',');
        json.append("\"native\":").append(nativeDiagnostics).append(',');
        json.append("\"native_dubbo\":").append(nativeDubboMetrics).append(',');
        json.append("\"native_redis\":").append(nativeRedisMetrics).append(',');
        json.append("\"java_async_frame_pool\":")
                .append(HandlerRegistry.getInstance().asyncFramePoolDiagnosticsJson()).append(',');
        json.append("\"native_metrics_prometheus\":").append(jsonString(nativeMetrics));
        json.append('}');

        return RawResponse.text(json.toString(), "application/json; charset=utf-8");
    }

    @GetMapping(value = "/diagnostics/native/trim", requestType = Void.class, responseType = RawResponse.class)
    public RawResponse trimNativeMemory() {
        NativeBridge.releaseNativeMemory();
        String nativeDiagnostics = NativeBridge.nativeMemoryDiagnosticsJson();
        if (nativeDiagnostics == null || nativeDiagnostics.isBlank()) {
            nativeDiagnostics = "{}";
        }
        return RawResponse.text(nativeDiagnostics, "application/json; charset=utf-8");
    }

    /**
     * Shows which routes are running through optimized/direct paths versus legacy paths.
     */
    @GetMapping(value = "/diagnostics/routes", requestType = Void.class, responseType = RawResponse.class)
    public RawResponse getRoutePlans() {
        return RawResponse.text(RoutePlanRegistry.getInstance().toJson(), "application/json; charset=utf-8");
    }

    @GetMapping(value = "/diagnostics/startup", requestType = Void.class, responseType = RawResponse.class)
    public RawResponse getStartupDiagnostics() {
        return RawResponse.text(StartupTimeline.toJson(), "application/json; charset=utf-8");
    }

    @GetMapping(value = "/diagnostics/glowroot", requestType = Void.class, responseType = RawResponse.class)
    public RawResponse getGlowrootDiagnostics() {
        if (!PropertiesLoader.getBoolean("reactor.glowroot.enabled", false)) {
            return RawResponse.text("{\"enabled\":false}", "application/json; charset=utf-8");
        }
        String diagnostics = NativeBridge.glowrootDiagnosticsJson();
        if (diagnostics == null || diagnostics.isBlank()) {
            diagnostics = "{\"enabled\":true,\"configured\":false}";
        }
        return RawResponse.text(diagnostics, "application/json; charset=utf-8");
    }

    /**
     * Reset all metrics (use with caution!).
     */
    @GetMapping(value = "/metrics/reset", requestType = Void.class, responseType = String.class)
    public String resetMetrics() {
        NativeBridge.nativeResetMetrics();
        invokeOptionalStaticVoid("com.reactor.rust.dubbo.NativeDubboBridge", "resetMetrics");
        HandlerRegistry.getInstance().resetAsyncFramePoolMetrics();
        Metrics.getInstance().reset();
        return "{\"status\":\"reset\"}";
    }

    /**
     * Metrics summary record.
     */
    public record MetricsSummary(
        long uptimeMs,
        long usedMemoryBytes,
        long maxMemoryBytes,
        long totalRequests,
        long activeConnections
    ) {}

    private static String jsonString(String value) {
        StringBuilder escaped = new StringBuilder(value.length() + 16);
        escaped.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) ch));
                    } else {
                        escaped.append(ch);
                    }
                }
            }
        }
        escaped.append('"');
        return escaped.toString();
    }

    private static String invokeOptionalStaticString(String className, String methodName, String fallback) {
        try {
            Class<?> bridgeClass = Class.forName(className);
            Method method = bridgeClass.getMethod(methodName);
            Object result = method.invoke(null);
            return result instanceof String value ? value : fallback;
        } catch (ReflectiveOperationException | LinkageError e) {
            return fallback;
        }
    }

    private static void invokeOptionalStaticVoid(String className, String methodName) {
        try {
            Class<?> bridgeClass = Class.forName(className);
            Method method = bridgeClass.getMethod(methodName);
            method.invoke(null);
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // Dubbo adapter is optional; core REST metrics must work without it.
        }
    }

    private static void register(String methodName, int route) {
        GeneratedRouteInvokers.register(
                MetricsHandler.class,
                methodName,
                new Class<?>[0],
                new MetricsRouteInvoker(route));
    }

    private static final class MetricsRouteInvoker implements GeneratedRouteInvoker {

        private final int route;

        private MetricsRouteInvoker(int route) {
            this.route = route;
        }

        @Override
        public int arity() {
            return 0;
        }

        @Override
        public Object invoke0(Object bean) {
            MetricsHandler handler = (MetricsHandler) bean;
            return switch (route) {
                case METRICS -> handler.getMetrics();
                case METRICS_SUMMARY -> handler.getMetricsSummary();
                case MEMORY_DIAGNOSTICS -> handler.getMemoryDiagnostics();
                case NATIVE_TRIM -> handler.trimNativeMemory();
                case ROUTE_DIAGNOSTICS -> handler.getRoutePlans();
                case STARTUP_DIAGNOSTICS -> handler.getStartupDiagnostics();
                case METRICS_RESET -> handler.resetMetrics();
                case GLOWROOT_DIAGNOSTICS -> handler.getGlowrootDiagnostics();
                default -> throw new IllegalStateException("Unknown built-in metrics route: " + route);
            };
        }
    }
}
