package com.reactor.rust.bridge;

import com.reactor.rust.json.DirectJsonWriterRegistry;
import com.reactor.rust.json.DslJsonService;
import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.logging.FrameworkLogger;
import com.reactor.rust.metrics.Metrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Route optimizer visibility and production gate.
 *
 * <p>The registry is populated at startup by {@link RouteScanner}. It avoids
 * hot-path lookups and only exposes diagnostics/reporting for route execution
 * decisions.</p>
 */
public final class RoutePlanRegistry {

    private static final RoutePlanRegistry INSTANCE = new RoutePlanRegistry();

    private final List<RouteExecutionPlan> buildingPlans = new ArrayList<>();
    private volatile List<RouteExecutionPlan> plans = buildingPlans;
    private volatile boolean runtimeMetricsEnabled;

    private RoutePlanRegistry() {
    }

    public static RoutePlanRegistry getInstance() {
        return INSTANCE;
    }

    public synchronized void clear() {
        buildingPlans.clear();
        plans = buildingPlans;
        runtimeMetricsEnabled = false;
    }

    public void configureFromProperties() {
        runtimeMetricsEnabled = PropertiesLoader.getBoolean(
                "reactor.optimizer.runtime-metrics-enabled",
                false
        );
    }

    public boolean runtimeMetricsEnabled() {
        return runtimeMetricsEnabled;
    }

    public synchronized void add(RouteExecutionPlan plan) {
        if (plan != null) {
            buildingPlans.add(plan);
        }
    }

    /** Publishes one immutable route plan after startup discovery is complete. */
    public synchronized void freeze() {
        plans = List.copyOf(buildingPlans);
        buildingPlans.clear();
    }

    public List<RouteExecutionPlan> plans() {
        return plans;
    }

    /** Releases startup-only route diagnostics when no runtime consumer can observe them. */
    public synchronized void releaseRuntimeDetailsIfConfigured() {
        String configured = PropertiesLoader.get("reactor.optimizer.retain-route-plans", "auto")
                .trim()
                .toLowerCase(Locale.ROOT);
        boolean retain = switch (configured) {
            case "auto" -> Metrics.getInstance().collectionEnabled() || runtimeMetricsEnabled;
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(
                    "reactor.optimizer.retain-route-plans must be auto, true, or false");
        };
        if (!retain) {
            plans = List.of();
        }
    }

    public void publishStartupMetrics() {
        Metrics metrics = Metrics.getInstance();
        if (!metrics.collectionEnabled()) {
            return;
        }
        metrics.setGauge("reactor.route.plan.total", plans.size());

        long optimized = 0;
        long legacy = 0;
        long productionOptimized = 0;
        long productionLegacy = 0;
        long benchmarkOptimized = 0;
        long benchmarkLegacy = 0;
        long compiled = 0;
        long exact = 0;
        long generatedRouteMetadata = 0;
        long generatedResponseWriter = 0;
        long heavyJsonObjectGraph = 0;
        long benchmarkOnly = 0;
        long benchmarkHeavyJsonObjectGraph = 0;
        EnumMap<RouteExecutionPlan.Strategy, Integer> byStrategy =
                new EnumMap<>(RouteExecutionPlan.Strategy.class);
        Map<String, Integer> byWorkload = new HashMap<>();
        for (RouteExecutionPlan plan : plans) {
            if (plan.optimized()) {
                optimized++;
            } else {
                legacy++;
            }
            if (plan.productionRoute() && plan.optimized()) {
                productionOptimized++;
            } else if (plan.productionRoute()) {
                productionLegacy++;
            } else if (plan.optimized()) {
                benchmarkOptimized++;
            } else {
                benchmarkLegacy++;
            }
            if (plan.compiledInvoker) {
                compiled++;
            }
            if (plan.exactInvoker) {
                exact++;
            }
            if (plan.generatedRouteMetadata) {
                generatedRouteMetadata++;
            }
            if (plan.generatedResponseWriter) {
                generatedResponseWriter++;
            }
            if (plan.benchmarkOnly) {
                benchmarkOnly++;
            }
            if (plan.heavyJsonObjectGraph() && plan.productionRoute()) {
                heavyJsonObjectGraph++;
            }
            if (plan.heavyJsonObjectGraph() && plan.benchmarkOnly) {
                benchmarkHeavyJsonObjectGraph++;
            }
            Integer stratCount = byStrategy.get(plan.strategy);
            byStrategy.put(plan.strategy, stratCount == null ? 1 : stratCount + 1);
            Integer workCount = byWorkload.get(plan.workload);
            byWorkload.put(plan.workload, workCount == null ? 1 : workCount + 1);
        }

        metrics.setGauge("reactor.route.plan.optimized", optimized);
        metrics.setGauge("reactor.route.plan.legacy", legacy);
        metrics.setGauge("reactor.route.plan.production", plans.size() - benchmarkOnly);
        metrics.setGauge("reactor.route.plan.production_optimized", productionOptimized);
        metrics.setGauge("reactor.route.plan.production_legacy", productionLegacy);
        metrics.setGauge("reactor.route.plan.benchmark_optimized", benchmarkOptimized);
        metrics.setGauge("reactor.route.plan.benchmark_legacy", benchmarkLegacy);
        metrics.setGauge("reactor.route.plan.compiled_invoker", compiled);
        metrics.setGauge("reactor.route.plan.exact_invoker", exact);
        metrics.setGauge("reactor.route.plan.generated_route_metadata", generatedRouteMetadata);
        metrics.setGauge("reactor.route.plan.generated_response_writer", generatedResponseWriter);
        metrics.setGauge("reactor.route.plan.heavy_json_object_graph", heavyJsonObjectGraph);
        metrics.setGauge("reactor.route.plan.benchmark_only", benchmarkOnly);
        metrics.setGauge("reactor.route.plan.benchmark_heavy_json_object_graph", benchmarkHeavyJsonObjectGraph);
        for (java.util.Map.Entry<RouteExecutionPlan.Strategy, Integer> entry : byStrategy.entrySet()) {
            metrics.setGauge(
                    "reactor.route.plan.strategy." + entry.getKey().name().toLowerCase(Locale.ROOT),
                    entry.getValue()
            );
        }
        for (Map.Entry<String, Integer> entry : byWorkload.entrySet()) {
            metrics.setGauge(
                    "reactor.route.plan.workload." + entry.getKey().toLowerCase(Locale.ROOT),
                    entry.getValue()
            );
        }
    }

    private static final class SummaryCounts {
        long optimized;
        long legacy;
        long productionOptimized;
        long productionLegacy;
        long benchmarkOptimized;
        long benchmarkLegacy;
        long compiled;
        long exact;
        long generatedRouteMetadata;
        long generatedResponseWriter;
        long benchmarkOnly;
        long heavyJsonObjectGraph;
        long benchmarkHeavyJsonObjectGraph;

        static SummaryCounts compute(List<RouteExecutionPlan> plans) {
            SummaryCounts c = new SummaryCounts();
            for (int i = 0; i < plans.size(); i++) {
                RouteExecutionPlan plan = plans.get(i);
                boolean opt = plan.optimized();
                if (opt) c.optimized++;
                boolean prod = plan.productionRoute();
                if (prod) {
                    if (opt) c.productionOptimized++; else c.productionLegacy++;
                    if (plan.heavyJsonObjectGraph()) c.heavyJsonObjectGraph++;
                }
                if (plan.benchmarkOnly) {
                    c.benchmarkOnly++;
                    if (opt) c.benchmarkOptimized++; else c.benchmarkLegacy++;
                    if (plan.heavyJsonObjectGraph()) c.benchmarkHeavyJsonObjectGraph++;
                }
                if (plan.compiledInvoker) c.compiled++;
                if (plan.exactInvoker) c.exact++;
                if (plan.generatedRouteMetadata) c.generatedRouteMetadata++;
                if (plan.isGeneratedResponseWriterBound()) c.generatedResponseWriter++;
            }
            c.legacy = plans.size() - c.optimized;
            return c;
        }
    }

    public void logSummary() {
        boolean reportEnabled = PropertiesLoader.getBoolean("reactor.optimizer.report.enabled", true);
        if (!reportEnabled || !FrameworkLogger.isInfoEnabled()) {
            return;
        }

        SummaryCounts c = SummaryCounts.compute(plans);
        FrameworkLogger.info("[reactor-route-plan] routes=" + plans.size()
                + " optimized=" + c.optimized
                + " legacy=" + c.legacy
                + " productionOptimized=" + c.productionOptimized
                + " productionLegacy=" + c.productionLegacy
                + " benchmarkOptimized=" + c.benchmarkOptimized
                + " benchmarkLegacy=" + c.benchmarkLegacy
                + " compiledInvoker=" + c.compiled
                + " exactInvoker=" + c.exact
                + " generatedRouteMetadata=" + c.generatedRouteMetadata
                + " generatedResponseWriter=" + c.generatedResponseWriter
                + " heavyJsonObjectGraph=" + c.heavyJsonObjectGraph
                + " benchmarkOnly=" + c.benchmarkOnly
                + " benchmarkHeavyJsonObjectGraph=" + c.benchmarkHeavyJsonObjectGraph
                + " runtimeMetrics=" + runtimeMetricsEnabled);

        boolean verbose = PropertiesLoader.getBoolean("reactor.optimizer.report.verbose", true);
        if (!verbose) {
            return;
        }
        HandlerRegistry handlers = HandlerRegistry.getInstance();
        for (RouteExecutionPlan plan : plans) {
            FrameworkLogger.info(plan.toLogLine(handlers.getInvocationCount(plan.handlerId)));
        }
    }

    public void validateProductionGate() {
        String mode = PropertiesLoader.get("reactor.optimizer.mode", "observe");
        boolean strict = "strict".equalsIgnoreCase(mode);
        boolean failOnFallback = PropertiesLoader.getBoolean("reactor.optimizer.fail-on-fallback", false);
        boolean failOnLegacy = PropertiesLoader.getBoolean("reactor.optimizer.fail-on-legacy", false);
        boolean failOnImplicitRaw = PropertiesLoader.getBoolean(
                "reactor.optimizer.fail-on-implicit-raw-request-data",
                false
        );
        boolean failOnHeavyJsonObjectGraph = PropertiesLoader.getBoolean(
                "reactor.optimizer.fail-on-heavy-json-object-graph",
                false
        );
        boolean failOnBenchmarkOnly = PropertiesLoader.getBoolean(
                "reactor.optimizer.fail-on-benchmark-only-routes",
                false
        );
        boolean failOnReflectionRouteMetadata = PropertiesLoader.getBoolean(
                "reactor.optimizer.fail-on-reflection-route-metadata",
                false
        );
        Set<String> requiredRoutes = parseRequiredRoutes(
                PropertiesLoader.get("reactor.optimizer.required-fast-routes", "")
        );

        if (!strict
                && !failOnFallback
                && !failOnLegacy
                && !failOnImplicitRaw
                && !failOnHeavyJsonObjectGraph
                && !failOnBenchmarkOnly
                && !failOnReflectionRouteMetadata
                && requiredRoutes.isEmpty()) {
            return;
        }

        List<String> violations = new ArrayList<>();
        for (RouteExecutionPlan plan : plans) {
            String routeKey = normalizeRouteKey(plan.routeKey());
            boolean required = requiredRoutes.contains(routeKey);
            boolean productionGateRoute = plan.productionRoute() || required;

            if (failOnBenchmarkOnly && plan.benchmarkOnly) {
                violations.add(plan.routeKey()
                        + " is marked benchmark-only and must not be present in this production gate");
            }
            if (productionGateRoute && (strict || failOnFallback || required) && !plan.optimized()) {
                violations.add(plan.routeKey() + " is not optimized; strategy=" + plan.strategy
                        + " reason=" + plan.reason);
            }
            if (productionGateRoute && failOnLegacy && plan.legacyV4) {
                violations.add(plan.routeKey() + " uses legacy V4 handler signature");
            }
            if (productionGateRoute && failOnImplicitRaw && plan.implicitRawMetadata()) {
                violations.add(plan.routeKey()
                        + " uses Direct V5 without @RawRequestData; raw path/query/header strings stay enabled");
            }
            if (productionGateRoute && failOnHeavyJsonObjectGraph && plan.heavyJsonObjectGraph()) {
                violations.add(plan.routeKey()
                        + " is marked HEAVY_JSON but still uses object-graph or legacy serialization path; "
                        + "strategy=" + plan.strategy + " reason=" + plan.reason
                        + ". Use direct buffer writer, JsonProducerResponse, RawResponse, or native static response.");
            }
            if (productionGateRoute && failOnReflectionRouteMetadata && !plan.generatedRouteMetadata) {
                violations.add(plan.routeKey()
                        + " does not have build-time route metadata and requires reflection at startup");
            }
        }

        if (!violations.isEmpty()) {
            throw new IllegalStateException(
                    "Route optimizer production gate failed: " + String.join("; ", violations)
            );
        }
    }

    public String toJson() {
        HandlerRegistry handlers = HandlerRegistry.getInstance();
        StringBuilder json = new StringBuilder(512 + plans.size() * 256);
        SummaryCounts c = SummaryCounts.compute(plans);
        json.append('{');
        json.append("\"runtime_metrics_enabled\":").append(runtimeMetricsEnabled).append(',');
        json.append("\"direct_json_writer_enabled\":").append(DslJsonService.directWriterEnabled()).append(',');
        json.append("\"direct_json_writer_providers\":").append(DirectJsonWriterRegistry.providerCount()).append(',');
        json.append("\"total\":").append(plans.size()).append(',');
        json.append("\"production_routes\":").append(plans.size() - c.benchmarkOnly).append(',');
        json.append("\"benchmark_only\":").append(c.benchmarkOnly).append(',');
        json.append("\"optimized\":").append(c.optimized).append(',');
        json.append("\"legacy\":").append(c.legacy).append(',');
        json.append("\"production_optimized\":").append(c.productionOptimized).append(',');
        json.append("\"production_legacy\":").append(c.productionLegacy).append(',');
        json.append("\"benchmark_optimized\":").append(c.benchmarkOptimized).append(',');
        json.append("\"benchmark_legacy\":").append(c.benchmarkLegacy).append(',');
        json.append("\"compiled_invoker\":").append(c.compiled).append(',');
        json.append("\"exact_invoker\":").append(c.exact).append(',');
        json.append("\"generated_route_metadata\":").append(c.generatedRouteMetadata).append(',');
        json.append("\"generated_response_writer\":").append(c.generatedResponseWriter).append(',');
        json.append("\"heavy_json_object_graph\":").append(c.heavyJsonObjectGraph).append(',');
        json.append("\"benchmark_heavy_json_object_graph\":").append(c.benchmarkHeavyJsonObjectGraph).append(',');
        json.append("\"routes\":[");
        for (int i = 0; i < plans.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            RouteExecutionPlan plan = plans.get(i);
            json.append(plan.toJson(handlers.getInvocationCount(plan.handlerId)));
        }
        json.append("]}");
        return json.toString();
    }

    private static Set<String> parseRequiredRoutes(String value) {
        if (value == null || value.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> routes = new HashSet<>();
        int start = 0;
        int len = value.length();
        while (start <= len) {
            int comma = value.indexOf(',', start);
            int end = comma < 0 ? len : comma;
            String route = value.substring(start, end).trim();
            if (!route.isEmpty()) {
                routes.add(normalizeRouteKey(route));
            }
            if (comma < 0) break;
            start = comma + 1;
        }
        return routes;
    }

    private static String normalizeRouteKey(String route) {
        String trimmed = route.trim();
        StringBuilder sb = new StringBuilder(trimmed.length());
        boolean prevSpace = false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= ' ' || Character.isWhitespace(c)) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.append(Character.toUpperCase(c));
                prevSpace = false;
            }
        }
        return sb.toString();
    }

}
