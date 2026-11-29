package com.reactor.rust.bridge;

import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.http.RawResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in EmaTech gate, not a native-feature or HTTP load test. Run in a fresh JVM
 * with p05.postMatrix=true and absolute p05.live.classes, p05.test.classes,
 * p05.frozen.rest.jar and rust.lib.path paths. Select this class explicitly.
 * The live directory must contain only LIVE_FAMILIES (including nested classes).
 * NativeBridge, NativeLibraryLoader and NativeProvenance are compile-only live
 * dependencies; runtime must resolve those families from the frozen REST jar.
 */
@EnabledIfSystemProperty(named = "p05.postMatrix", matches = "true")
@Execution(ExecutionMode.SAME_THREAD)
class P05PostMatrixCorrectnessTest {
    private static final String FROZEN_SHA256 =
            "1e26bdcd3731a29eda2d83bdcc8da4f1e63817e2109e0051a9fc0a85b862bbef";
    private static final List<String> LIVE_FAMILIES = List.of(
            "com.reactor.rust.bridge.CompiledRouteInvoker",
            "com.reactor.rust.bridge.HandlerRegistry",
            "com.reactor.rust.bridge.RouteScanner",
            "com.reactor.rust.bridge.RouteExecutionPlan",
            "com.reactor.rust.bridge.MethodMetadata",
            "com.reactor.rust.bridge.ParameterResolver",
            "com.reactor.rust.bridge.RequestBodyBinding",
            "com.reactor.rust.annotations.RequestBody",
            "com.reactor.rust.json.DslJsonService");
    private HandlerRegistry registry;

    public static final class Endpoint {
        int rawCalls;
        int directCalls;

        public RawResponse raw() {
            rawCalls++;
            return RawResponse.json(new byte[]{'{', '}'});
        }

        public int direct(ByteBuffer out, int offset) {
            directCalls++;
            out.put(offset, (byte) '{');
            out.put(offset + 1, (byte) '}');
            return 2;
        }
    }

    private static final class ZeroInvoker implements GeneratedRouteInvoker {
        int calls;

        @Override
        public int arity() { return 0; }

        @Override
        public Object invoke0(Object bean) {
            calls++;
            return ((Endpoint) bean).raw();
        }
    }

    @BeforeAll
    static void verifyIsolatedOrigins() throws Exception {
        assertEquals("Linux", System.getProperty("os.name"), "EmaTech-only execution");
        Path live = requiredPath("p05.live.classes");
        Path tests = requiredPath("p05.test.classes");
        Path frozen = requiredPath("p05.frozen.rest.jar");
        assertNotEquals(live, tests);
        try (InputStream input = Files.newInputStream(frozen)) {
            assertEquals(FROZEN_SHA256, sha256(input), "Unexpected frozen REST artifact");
        }
        try (var files = Files.walk(live)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String relative = live.relativize(file).toString().replace('\\', '/');
                assertTrue(LIVE_FAMILIES.stream().anyMatch(name -> {
                    String root = name.replace('.', '/');
                    return relative.equals(root + ".class")
                            || relative.startsWith(root + "$")
                            && relative.endsWith(".class");
                }), "Unexpected runtime overlay file: " + relative);
            }
        }
        for (String family : LIVE_FAMILIES) {
            assertTrue(Files.isRegularFile(live.resolve(family.replace('.', '/') + ".class")));
            assertOrigin(family, live);
        }
        for (String family : List.of("bridge.NativeBridge", "bridge.NativeLibraryLoader",
                "bridge.NativeProvenance", "bridge.GeneratedRouteInvoker", "bridge.GeneratedRouteInvokers",
                "bridge.GeneratedRouteMetadata", "bridge.RouteDef", "bridge.RoutePlanRegistry",
                "http.RawResponse", "exception.ExceptionHandlerRegistry")) {
            assertOrigin("com.reactor.rust." + family, frozen);
        }
        assertOrigin(P05PostMatrixCorrectnessTest.class.getName(), tests);
        assertOrigin("com.reactor.rust.bridge.BodylessRawResponseTest", tests);
        Path nativeLibrary = requiredPath("rust.lib.path");
        try (JarFile jar = new JarFile(frozen.toFile());
                InputStream packaged = jar.getInputStream(jar.getJarEntry("native/linux-x64/librust_hyper.so"));
                InputStream selected = Files.newInputStream(nativeLibrary)) {
            String expected = sha256(packaged);
            assertEquals(expected, sha256(selected), "Only the frozen native binary is allowed");
            System.out.println("P05_NATIVE " + nativeLibrary + " sha256=" + expected);
        }
        System.out.println("P05_FROZEN " + frozen + " sha256=" + FROZEN_SHA256);
    }

    @BeforeEach
    void prepare() {
        GeneratedRouteInvokers.releaseStartupMetadata();
        MethodMetadata.clearCache();
        RoutePlanRegistry.getInstance().clear();
        registry = HandlerRegistry.create(ExceptionHandlerRegistry.create());
        HandlerRegistry.activate(registry);
    }

    @AfterEach
    void cleanup() {
        HandlerRegistry.deactivate(registry);
        GeneratedRouteInvokers.releaseStartupMetadata();
        MethodMetadata.clearCache();
        RoutePlanRegistry.getInstance().clear();
    }

    @Test
    void registeredInvoke0RunsOncePerOrdinaryAndDirectRequest() throws Exception {
        Endpoint endpoint = new Endpoint();
        ZeroInvoker invoker = registerRaw();
        Method method = Endpoint.class.getMethod("raw");
        assertSame(invoker, GeneratedRouteInvokers.find(method));
        int id = registry.registerHandler(endpoint, method, Void.class, RawResponse.class);
        assertTrue(registry.usesGeneratedInvoker(id));
        registry.freeze();
        int expected = 0;
        for (boolean direct : new boolean[]{false, true}) {
            for (int request = 0; request < 2; request++) {
                ByteBuffer out = ByteBuffer.allocateDirect(256);
                int offset = 7;
                int written = direct
                        ? registry.invokeBufferedDirect(id, out, offset, null, 0, "", "", "")
                        : registry.invokeBuffered(id, out, offset, null, "", "", "");
                assertTrue(written > 18);
                assertEquals(200, out.getShort(offset + 8));
                int headers = out.getInt(offset + 10);
                assertEquals(2, out.getInt(offset + 14));
                assertEquals(18 + headers + 2, written);
                assertEquals((byte) '{', out.get(offset + 18 + headers));
                assertEquals((byte) '}', out.get(offset + 19 + headers));
                expected++;
                assertEquals(expected, invoker.calls, "Generated invoke0 must execute exactly once");
                assertEquals(expected, endpoint.rawCalls, "Java business must execute on every request");
            }
        }
    }

    @Test
    void actualScannerKeepsRawOrdinaryAndRecognizesDirectBodylessOutput() throws Throwable {
        Endpoint endpoint = new Endpoint();
        registerRaw();
        GeneratedRouteInvokers.register(Endpoint.class, "direct", new Class<?>[]{ByteBuffer.class, int.class},
                new GeneratedRouteInvoker() {
                    public int arity() { return 2; }
                    public Object invoke2(Object bean, Object out, Object offset) {
                        return ((Endpoint) bean).direct((ByteBuffer) out, (Integer) offset);
                    }
                }, new GeneratedRouteMetadata("GET", "/p05/direct", Void.class, Void.class, 0, 0));
        List<RouteDef> routes = new ArrayList<>();
        // Stop before scanHandlers publishes routes or probes native capabilities.
        Method scan = RouteScanner.class.getDeclaredMethod("scanHandler", Object.class, List.class, List.class);
        scan.setAccessible(true);
        try {
            scan.invoke(null, endpoint, routes, List.of());
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
        assertEquals(2, routes.size());
        RouteDef raw = routes.stream().filter(route -> route.path.equals("/p05/raw")).findFirst().orElseThrow();
        RouteDef direct = routes.stream().filter(route -> route.path.equals("/p05/direct")).findFirst().orElseThrow();
        assertTrue(raw.bodyless);
        assertFalse(raw.directBodylessOutput);
        assertTrue(registry.usesGeneratedInvoker(raw.handlerId));
        assertTrue(direct.bodyless);
        assertTrue(direct.directBodylessOutput);
        List<RouteExecutionPlan> plans = RoutePlanRegistry.getInstance().plans();
        assertEquals(2, plans.size());
        RouteExecutionPlan rawPlan = plans.stream().filter(plan -> plan.path.equals(raw.path)).findFirst().orElseThrow();
        RouteExecutionPlan directPlan = plans.stream().filter(plan -> plan.path.equals(direct.path)).findFirst().orElseThrow();
        assertEquals(RouteExecutionPlan.Strategy.EXACT_BODYLESS, rawPlan.strategy);
        assertFalse(rawPlan.directBodylessOutput);
        assertTrue(rawPlan.compiledInvoker);
        assertTrue(rawPlan.exactInvoker);
        assertEquals(RouteExecutionPlan.Strategy.DIRECT_BODYLESS_OUTPUT, directPlan.strategy);
        assertTrue(directPlan.directBodylessOutput);
        assertFalse(directPlan.compiledInvoker);
        assertEquals(0, endpoint.rawCalls);
        assertEquals(0, endpoint.directCalls);
    }

    @Test
    void guardedEligibleHeaderlessEntryRunsNeitherGuardNorHandler() throws Exception {
        Endpoint endpoint = new Endpoint();
        Method method = Endpoint.class.getMethod("direct", ByteBuffer.class, int.class);
        int control = registry.registerHandler(endpoint, method, Void.class, Void.class);
        int guarded = registry.registerHandler(endpoint, method, Void.class, Void.class);
        int[] guards = new int[2];
        registry.attachGuard(guarded, new RequestGuard() {
            public void before(RequestGuardContext context) { guards[0]++; }
            public void after(Throwable failure) { guards[1]++; }
        });
        registry.freeze();
        ByteBuffer out = ByteBuffer.allocateDirect(1024);
        assertFalse(registry.isGuarded(control));
        assertEquals(2, registry.invokeBufferedBodylessOutput(control, out, 7));
        assertEquals((byte) '{', out.get(7));
        assertEquals((byte) '}', out.get(8));
        assertEquals(1, endpoint.directCalls, "Positive control proves genuine headerless eligibility");
        assertTrue(registry.isGuarded(guarded));
        assertTrue(registry.invokeBufferedBodylessOutput(guarded, out, 7) > 18);
        assertEquals(500, out.getShort(15));
        assertEquals(1, endpoint.directCalls, "Rejected request must not execute the handler");
        assertArrayEquals(new int[]{0, 0}, guards, "Neither guard entry nor cleanup may execute");
    }

    private static ZeroInvoker registerRaw() {
        ZeroInvoker invoker = new ZeroInvoker();
        GeneratedRouteInvokers.register(Endpoint.class, "raw", new Class<?>[0], invoker,
                new GeneratedRouteMetadata("GET", "/p05/raw", Void.class, RawResponse.class, 0, 0));
        return invoker;
    }

    private static Path requiredPath(String property) throws Exception {
        String value = System.getProperty(property);
        assertNotNull(value, "Required isolated-gate property: " + property);
        Path path = Path.of(value);
        assertTrue(path.isAbsolute(), property + " must be absolute");
        return path.toRealPath();
    }

    private static void assertOrigin(String name, Path expected) throws Exception {
        Class<?> type = Class.forName(name, false, P05PostMatrixCorrectnessTest.class.getClassLoader());
        var source = type.getProtectionDomain().getCodeSource();
        assertNotNull(source, "Missing code source for " + name);
        Path actual = Path.of(source.getLocation().toURI()).toRealPath();
        assertEquals(expected, actual, "Wrong class origin: " + name);
        System.out.println("P05_ORIGIN " + name + " source=" + actual
                + " resource=" + type.getResource('/' + name.replace('.', '/') + ".class"));
    }

    private static String sha256(InputStream input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
        return HexFormat.of().formatHex(digest.digest());
    }
}
