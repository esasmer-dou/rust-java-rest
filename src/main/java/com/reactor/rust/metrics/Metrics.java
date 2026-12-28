package com.reactor.rust.metrics;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Simple metrics registry with Prometheus-compatible output.
 * Thread-safe, low-overhead metrics collection.
 */
public final class Metrics {

    private static final String HTTP_REQUESTS_TOTAL = "http_requests_total";
    private static final String HTTP_USER_REQUESTS_TOTAL = "http_user_requests_total";
    private static final String HTTP_CONNECTIONS_TOTAL = "http_connections_total";
    private static final String HTTP_CONNECTIONS_ACTIVE = "http_connections_active";
    private static final String HTTP_REQUEST_DURATION_MS = "http_request_duration_ms";
    private static final String TRACE_HANDLER_DURATION_MS = "reactor_trace_handler_duration_ms";

    private static final int IDX_REQUESTS_TOTAL = 0;
    private static final int IDX_USER_REQUESTS_TOTAL = 1;
    private static final int IDX_CONNECTIONS_TOTAL = 2;
    private static final int IDX_GET = 3;
    private static final int IDX_POST = 4;
    private static final int IDX_PUT = 5;
    private static final int IDX_PATCH = 6;
    private static final int IDX_DELETE = 7;
    private static final int IDX_HEAD = 8;
    private static final int IDX_OPTIONS = 9;
    private static final int IDX_1XX = 10;
    private static final int IDX_2XX = 11;
    private static final int IDX_3XX = 12;
    private static final int IDX_4XX = 13;
    private static final int IDX_5XX = 14;
    private static final int IDX_HTTP_CLIENT_FIRST = 15;
    private static final int IDX_TRACE_SPANS_TOTAL = 20;
    private static final int IDX_TRACE_FAILURES_TOTAL = 21;

    private static final String[] KNOWN_COUNTER_NAMES = {
        HTTP_REQUESTS_TOTAL,
        HTTP_USER_REQUESTS_TOTAL,
        HTTP_CONNECTIONS_TOTAL,
        "http_requests_get_total",
        "http_requests_post_total",
        "http_requests_put_total",
        "http_requests_patch_total",
        "http_requests_delete_total",
        "http_requests_head_total",
        "http_requests_options_total",
        "http_responses_1xx_total",
        "http_responses_2xx_total",
        "http_responses_3xx_total",
        "http_responses_4xx_total",
        "http_responses_5xx_total",
        "reactor_http_client_requests_total",
        "reactor_http_client_rejected_total",
        "reactor_http_client_retries_total",
        "reactor_http_client_failures_total",
        "reactor_http_client_cancelled_total",
        "reactor_trace_handler_spans_total",
        "reactor_trace_handler_failures_total"
    };

    // Default histogram buckets (milliseconds for timing)
    private static final double[] DEFAULT_BUCKETS = {
        1, 5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000
    };

    // Initialized after static constants because Registry reads KNOWN_COUNTER_NAMES and DEFAULT_BUCKETS.
    private static final Metrics INSTANCE = new Metrics();

    // Registry is lazily initialized on first active record so services that disable metrics
    // at startup never allocate Registry/ConcurrentHashMap/Histogram or load Histogram.
    private volatile boolean enabled = true;
    private volatile Registry registry;

    // Start time for uptime calculation
    private final long startTime = System.currentTimeMillis();

    private Metrics() {}

    public static Metrics getInstance() {
        return INSTANCE;
    }

    /** Enables or disables Java-side metric collection. Intended for startup configuration. */
    public synchronized void configureCollection(boolean enabled) {
        this.enabled = enabled;
        if (!enabled) {
            registry = null;
        }
    }

    public boolean collectionEnabled() {
        return enabled;
    }

    private Registry activeRegistry() {
        if (!enabled) {
            return null;
        }
        Registry current = registry;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (!enabled) {
                return null;
            }
            current = registry;
            if (current == null) {
                current = new Registry();
                registry = current;
            }
            return current;
        }
    }

    // ==================== COUNTERS ====================

    /**
     * Increment a counter by 1.
     */
    public void increment(String name) {
        increment(name, 1);
    }

    /**
     * Increment a counter by value.
     */
    public void increment(String name, long value) {
        Registry current = activeRegistry();
        if (current != null) {
            current.addCounter(name, value);
        }
    }

    /**
     * Get counter value.
     */
    public long getCounter(String name) {
        Registry current = registry;
        return current != null ? current.getCounter(name) : 0;
    }

    // ==================== GAUGES ====================

    /**
     * Set a gauge value.
     */
    public void setGauge(String name, long value) {
        Registry current = activeRegistry();
        if (current != null) {
            current.setGauge(name, value);
        }
    }

    /**
     * Get gauge value.
     */
    public long getGauge(String name) {
        Registry current = registry;
        return current != null ? current.getGauge(name) : 0;
    }

    // ==================== HISTOGRAMS ====================

    /**
     * Record a value in a histogram.
     * Uses default buckets: 1, 5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000
     */
    public void record(String name, double value) {
        Registry current = activeRegistry();
        if (current != null) {
            current.histogram(name).record(value);
        }
    }

    /**
     * Record a timing value in milliseconds.
     */
    public void recordTiming(String name, long millis) {
        Registry current = activeRegistry();
        if (current != null) {
            current.histogram(name).recordLong(millis);
        }
    }

    // ==================== HTTP METRICS ====================

    /**
     * Record an HTTP request with zero String allocations, zero ConcurrentHashMap lookups,
     * and minimal JIT IR footprint for standard HTTP methods and status families.
     */
    public void recordRequest(String method, String path, int status, long durationMs) {
        Registry current = activeRegistry();
        if (current == null) {
            return;
        }
        current.recordRequest(method, path, status, durationMs);
    }

    /**
     * Records one traced handler span directly against pre-indexed tracing counters and histogram
     * without ConcurrentHashMap lookups.
     */
    public void recordTraceHandlerSpan(long durationNanos, boolean success) {
        Registry current = activeRegistry();
        if (current == null) {
            return;
        }
        current.knownCounters[IDX_TRACE_SPANS_TOTAL].incrementAndGet();
        if (!success) {
            current.knownCounters[IDX_TRACE_FAILURES_TOTAL].incrementAndGet();
        }
        current.traceHandlerDurationMs.record(durationNanos / 1_000_000.0d);
    }

    private static boolean isUserTrafficPath(String path) {
        if (path == null) {
            return true;
        }
        return !("/health".equals(path)
                || "/metrics".equals(path)
                || path.startsWith("/metrics/")
                || path.startsWith("/diagnostics/"));
    }

    /**
     * Increment active connections.
     */
    public void connectionStarted() {
        Registry current = activeRegistry();
        if (current == null) {
            return;
        }
        current.knownCounters[IDX_CONNECTIONS_TOTAL].incrementAndGet();
        current.connectionsActiveTracked = true;
        current.httpConnectionsActive.incrementAndGet();
    }

    /**
     * Decrement active connections.
     */
    public void connectionEnded() {
        Registry current = activeRegistry();
        if (current == null) {
            return;
        }
        current.connectionsActiveTracked = true;
        AtomicLong active = current.httpConnectionsActive;
        for (;;) {
            long prev = active.get();
            long next = prev > 0 ? prev - 1 : 0;
            if (active.compareAndSet(prev, next)) {
                return;
            }
        }
    }

    // ==================== PROMETHEUS OUTPUT ====================

    /**
     * Generate Prometheus-compatible metrics output.
     */
    public String toPrometheusFormat() {
        StringBuilder sb = new StringBuilder();
        Registry current = registry;

        // JVM uptime
        long uptimeMs = System.currentTimeMillis() - startTime;
        sb.append("# HELP jvm_uptime_ms JVM uptime in milliseconds\n");
        sb.append("# TYPE jvm_uptime_ms gauge\n");
        sb.append("jvm_uptime_ms ").append(uptimeMs).append("\n\n");

        // Memory info
        Runtime runtime = Runtime.getRuntime();
        long usedMemory = runtime.totalMemory() - runtime.freeMemory();

        sb.append("# HELP jvm_memory_used_bytes Used memory in bytes\n");
        sb.append("# TYPE jvm_memory_used_bytes gauge\n");
        sb.append("jvm_memory_used_bytes ").append(usedMemory).append("\n\n");

        sb.append("# HELP jvm_memory_max_bytes Max memory in bytes\n");
        sb.append("# TYPE jvm_memory_max_bytes gauge\n");
        sb.append("jvm_memory_max_bytes ").append(runtime.maxMemory()).append("\n\n");

        // JVM GC & buffer pool metrics (scrape-only; isolated helper keeps JMX unloaded until scraped)
        JvmManagementMetrics.append(sb);

        // Counters (individual # TYPE lines for strict OpenMetrics / Prometheus 0.0.4 compliance)
        if (current != null) {
            for (int i = 0; i < KNOWN_COUNTER_NAMES.length; i++) {
                long value = current.knownCounters[i].get();
                if (value != 0) {
                    String name = KNOWN_COUNTER_NAMES[i];
                    sb.append("# TYPE ").append(name).append(" counter\n");
                    sb.append(name).append(' ').append(value).append('\n');
                }
            }
            for (Map.Entry<String, AtomicLong> entry : current.counters.entrySet()) {
                String name = entry.getKey().replace(".", "_");
                sb.append("# TYPE ").append(name).append(" counter\n");
                sb.append(name).append(' ').append(entry.getValue().get()).append('\n');
            }
        }
        sb.append('\n');

        // Gauges (individual # TYPE lines)
        boolean hasKnownGauge = current != null && current.connectionsActiveTracked;
        boolean hasCustomGauges = current != null && !current.gauges.isEmpty();
        if (hasKnownGauge || hasCustomGauges) {
            if (hasKnownGauge) {
                sb.append("# TYPE ").append(HTTP_CONNECTIONS_ACTIVE).append(" gauge\n");
                sb.append(HTTP_CONNECTIONS_ACTIVE).append(' ').append(current.httpConnectionsActive.get()).append('\n');
            }
            for (Map.Entry<String, AtomicLong> entry : current.gauges.entrySet()) {
                String name = entry.getKey().replace(".", "_");
                sb.append("# TYPE ").append(name).append(" gauge\n");
                sb.append(name).append(' ').append(entry.getValue().get()).append('\n');
            }
            sb.append('\n');
        }

        // Histograms
        if (current != null) {
            if (current.httpRequestDurationMs.hasSamples()) {
                sb.append(current.httpRequestDurationMs.toPrometheusFormat());
            }
            if (current.traceHandlerDurationMs.hasSamples()) {
                sb.append(current.traceHandlerDurationMs.toPrometheusFormat());
            }
            for (Map.Entry<String, Histogram> entry : current.histograms.entrySet()) {
                sb.append(entry.getValue().toPrometheusFormat());
            }
        }

        return sb.toString();
    }

    /**
     * Reset all metrics.
     */
    public synchronized void reset() {
        registry = null;
    }

    private static final class JvmManagementMetrics {
        static void append(StringBuilder sb) {
            var collectors = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans();
            if (!collectors.isEmpty()) {
                sb.append("# HELP jvm_gc_collection_count_total Total JVM garbage collections\n");
                sb.append("# TYPE jvm_gc_collection_count_total counter\n");
                for (java.lang.management.GarbageCollectorMXBean gc : collectors) {
                    long count = gc.getCollectionCount();
                    if (count >= 0) {
                        sb.append("jvm_gc_collection_count_total{gc=\"")
                                .append(escapeLabel(gc.getName())).append("\"} ")
                                .append(count).append('\n');
                    }
                }
                sb.append("# HELP jvm_gc_collection_time_ms_total Total JVM garbage collection pause time in milliseconds\n");
                sb.append("# TYPE jvm_gc_collection_time_ms_total counter\n");
                for (java.lang.management.GarbageCollectorMXBean gc : collectors) {
                    long timeMs = gc.getCollectionTime();
                    if (timeMs >= 0) {
                        sb.append("jvm_gc_collection_time_ms_total{gc=\"")
                                .append(escapeLabel(gc.getName())).append("\"} ")
                                .append(timeMs).append('\n');
                    }
                }
                sb.append('\n');
            }
            var bufferPools = java.lang.management.ManagementFactory.getPlatformMXBeans(
                    java.lang.management.BufferPoolMXBean.class);
            if (!bufferPools.isEmpty()) {
                sb.append("# HELP jvm_buffer_pool_used_bytes Estimated memory used by JVM buffer pools\n");
                sb.append("# TYPE jvm_buffer_pool_used_bytes gauge\n");
                for (java.lang.management.BufferPoolMXBean pool : bufferPools) {
                    sb.append("jvm_buffer_pool_used_bytes{pool=\"")
                            .append(escapeLabel(pool.getName())).append("\"} ")
                            .append(pool.getMemoryUsed()).append('\n');
                }
                sb.append("# HELP jvm_buffer_pool_capacity_bytes Total capacity of JVM buffer pools\n");
                sb.append("# TYPE jvm_buffer_pool_capacity_bytes gauge\n");
                for (java.lang.management.BufferPoolMXBean pool : bufferPools) {
                    sb.append("jvm_buffer_pool_capacity_bytes{pool=\"")
                            .append(escapeLabel(pool.getName())).append("\"} ")
                            .append(pool.getTotalCapacity()).append('\n');
                }
                sb.append('\n');
            }
        }
    }

    private static String escapeLabel(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\\') sb.append("\\\\");
            else if (ch == '"') sb.append("\\\"");
            else if (ch == '\n') sb.append("\\n");
            else sb.append(ch);
        }
        return sb.toString();
    }

    private static int knownCounterIndex(String name) {
        if (name == null) {
            return -1;
        }
        if (name.startsWith("http_")) {
            for (int i = 0; i < IDX_HTTP_CLIENT_FIRST; i++) {
                if (KNOWN_COUNTER_NAMES[i].equals(name)) {
                    return i;
                }
            }
            return -1;
        }
        if (name.startsWith("reactor_http_client_")) {
            for (int i = IDX_HTTP_CLIENT_FIRST; i < IDX_TRACE_SPANS_TOTAL; i++) {
                if (KNOWN_COUNTER_NAMES[i].equals(name)) {
                    return i;
                }
            }
            return -1;
        }
        if (name.startsWith("reactor_trace_handler_")) {
            for (int i = IDX_TRACE_SPANS_TOTAL; i < KNOWN_COUNTER_NAMES.length; i++) {
                if (KNOWN_COUNTER_NAMES[i].equals(name)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int httpMethodIndex(String method) {
        if (method == null) {
            return -1;
        }
        return switch (method) {
            case "GET" -> IDX_GET;
            case "POST" -> IDX_POST;
            case "PUT" -> IDX_PUT;
            case "PATCH" -> IDX_PATCH;
            case "DELETE" -> IDX_DELETE;
            case "HEAD" -> IDX_HEAD;
            case "OPTIONS" -> IDX_OPTIONS;
            default -> -1;
        };
    }

    private static int httpStatusIndex(int status) {
        int family = status / 100;
        return (family >= 1 && family <= 5) ? (IDX_1XX + family - 1) : -1;
    }

    private static final class Registry {
        private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();
        private final Map<String, AtomicLong> gauges = new ConcurrentHashMap<>();
        private final Map<String, Histogram> histograms = new ConcurrentHashMap<>();

        // Pre-allocated fixed slots eliminate lazy volatile checks, CHM lookups, and Striped64 JIT bloat.
        private final AtomicLong[] knownCounters = new AtomicLong[KNOWN_COUNTER_NAMES.length];
        private final AtomicLong httpConnectionsActive = new AtomicLong();
        private volatile boolean connectionsActiveTracked;
        private final Histogram httpRequestDurationMs = new Histogram(HTTP_REQUEST_DURATION_MS, DEFAULT_BUCKETS);
        private final Histogram traceHandlerDurationMs = new Histogram(TRACE_HANDLER_DURATION_MS, DEFAULT_BUCKETS);

        private Registry() {
            for (int i = 0; i < knownCounters.length; i++) {
                knownCounters[i] = new AtomicLong();
            }
        }

        private void recordRequest(String method, String path, int status, long durationMs) {
            knownCounters[IDX_REQUESTS_TOTAL].incrementAndGet();
            if (isUserTrafficPath(path)) {
                knownCounters[IDX_USER_REQUESTS_TOTAL].incrementAndGet();
            }
            int methodIdx = httpMethodIndex(method);
            if (methodIdx >= 0) {
                knownCounters[methodIdx].incrementAndGet();
            } else {
                incrementCustomMethod(method);
            }
            int statusIdx = httpStatusIndex(status);
            if (statusIdx >= 0) {
                knownCounters[statusIdx].incrementAndGet();
            } else {
                incrementCustomStatus(status);
            }
            httpRequestDurationMs.recordLong(durationMs);
        }

        private void incrementCustomMethod(String method) {
            String normalized = method == null ? "unknown" : method.toLowerCase(Locale.ROOT);
            customCounter("http_requests_" + normalized + "_total").incrementAndGet();
        }

        private void incrementCustomStatus(int status) {
            customCounter("http_responses_" + (status / 100) + "xx_total").incrementAndGet();
        }

        private AtomicLong customCounter(String name) {
            AtomicLong existing = counters.get(name);
            if (existing != null) {
                return existing;
            }
            AtomicLong created = new AtomicLong();
            AtomicLong raced = counters.putIfAbsent(name, created);
            return raced != null ? raced : created;
        }

        private void addCounter(String name, long value) {
            int knownIdx = knownCounterIndex(name);
            if (knownIdx >= 0) {
                knownCounters[knownIdx].addAndGet(value);
            } else {
                customCounter(name).addAndGet(value);
            }
        }

        private long getCounter(String name) {
            int knownIdx = knownCounterIndex(name);
            if (knownIdx >= 0) {
                return knownCounters[knownIdx].get();
            }
            AtomicLong counter = counters.get(name);
            return counter != null ? counter.get() : 0;
        }

        private void setGauge(String name, long value) {
            if (HTTP_CONNECTIONS_ACTIVE.equals(name)) {
                connectionsActiveTracked = true;
                httpConnectionsActive.set(value);
                return;
            }
            AtomicLong existing = gauges.get(name);
            if (existing == null) {
                AtomicLong created = new AtomicLong(value);
                existing = gauges.putIfAbsent(name, created);
                if (existing == null) {
                    return;
                }
            }
            existing.set(value);
        }

        private long getGauge(String name) {
            if (HTTP_CONNECTIONS_ACTIVE.equals(name)) {
                return httpConnectionsActive.get();
            }
            AtomicLong gauge = gauges.get(name);
            return gauge != null ? gauge.get() : 0;
        }

        private Histogram histogram(String name) {
            if (HTTP_REQUEST_DURATION_MS.equals(name)) {
                return httpRequestDurationMs;
            }
            if (TRACE_HANDLER_DURATION_MS.equals(name)) {
                return traceHandlerDurationMs;
            }
            Histogram existing = histograms.get(name);
            if (existing != null) {
                return existing;
            }
            Histogram created = new Histogram(name, DEFAULT_BUCKETS);
            Histogram raced = histograms.putIfAbsent(name, created);
            return raced != null ? raced : created;
        }
    }

    // ==================== HISTOGRAM CLASS ====================

    private static final class Histogram {
        private final String name;
        private final double[] buckets;
        private final AtomicLong[] bucketCounts;
        private final AtomicLong wholeSum = new AtomicLong();
        private final AtomicLong fractionalSumBits = new AtomicLong();

        Histogram(String name, double[] buckets) {
            this.name = name;
            this.buckets = buckets.clone();
            this.bucketCounts = new AtomicLong[buckets.length + 1]; // +1 for +Inf bucket
            for (int i = 0; i < bucketCounts.length; i++) {
                bucketCounts[i] = new AtomicLong();
            }
        }

        void recordLong(long value) {
            wholeSum.addAndGet(value);
            bucketCounts[findBucketIndex(value)].incrementAndGet();
        }

        void record(double value) {
            long asLong = (long) value;
            if (asLong == value && value > Long.MIN_VALUE && value < Long.MAX_VALUE) {
                wholeSum.addAndGet(asLong);
            } else {
                addFractional(value);
            }
            bucketCounts[findBucketIndex(value)].incrementAndGet();
        }

        private int findBucketIndex(double value) {
            double[] bounds = buckets;
            for (int i = 0; i < bounds.length; i++) {
                if (value <= bounds[i]) {
                    return i;
                }
            }
            return bounds.length;
        }

        private void addFractional(double value) {
            for (;;) {
                long currentBits = fractionalSumBits.get();
                long nextBits = Double.doubleToRawLongBits(Double.longBitsToDouble(currentBits) + value);
                if (fractionalSumBits.compareAndSet(currentBits, nextBits)) {
                    return;
                }
            }
        }

        boolean hasSamples() {
            for (AtomicLong bucket : bucketCounts) {
                if (bucket.get() != 0) {
                    return true;
                }
            }
            return false;
        }

        String toPrometheusFormat() {
            StringBuilder sb = new StringBuilder();

            sb.append("# HELP ").append(name).append(" Histogram\n");
            sb.append("# TYPE ").append(name).append(" histogram\n");

            long cumulative = 0;
            for (int i = 0; i < buckets.length; i++) {
                cumulative += bucketCounts[i].get();
                sb.append(name).append("_bucket{le=\"").append(buckets[i]).append("\"} ")
                  .append(cumulative).append('\n');
            }

            // +Inf bucket equals total sample count
            cumulative += bucketCounts[buckets.length].get();
            sb.append(name).append("_bucket{le=\"+Inf\"} ").append(cumulative).append('\n');

            double totalSum = wholeSum.get() + Double.longBitsToDouble(fractionalSumBits.get());
            sb.append(name).append("_sum ").append(totalSum).append('\n');
            sb.append(name).append("_count ").append(cumulative).append("\n\n");

            return sb.toString();
        }
    }
}
