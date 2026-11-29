package com.reactor.rust.bridge;

import com.reactor.rust.annotations.RequestParam;
import com.reactor.rust.exception.BadRequestException;
import com.reactor.rust.util.RequestValueMap;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class CompiledRouteInvokerArityTest {
    static final class Endpoint {
        final IllegalStateException failure = new IllegalStateException("business failure");
        boolean fail;

        String values(Object... values) {
            if (fail) throw failure;
            return Arrays.toString(values);
        }

        public String r0() { return values(); }
        public String r1(@RequestParam("a") int a) { return values(a); }
        public String r2(@RequestParam("a") int a, @RequestParam("b") int b) { return values(a, b); }
        public String r3(@RequestParam("a") int a, @RequestParam("b") int b, @RequestParam("c") int c) {
            return values(a, b, c);
        }
        public String r4(@RequestParam("a") int a, @RequestParam("b") int b, @RequestParam("c") int c,
                @RequestParam("d") int d) { return values(a, b, c, d); }
        public String r5(@RequestParam("a") int a, @RequestParam("b") int b, @RequestParam("c") int c,
                @RequestParam("d") int d, @RequestParam("e") int e) { return values(a, b, c, d, e); }
        public String r6(@RequestParam("a") int a, @RequestParam("b") int b, @RequestParam("c") int c,
                @RequestParam("d") int d, @RequestParam("e") int e, @RequestParam("f") int f) {
            return values(a, b, c, d, e, f);
        }
        public String r7(@RequestParam("a") int a, @RequestParam("b") int b, @RequestParam("c") int c,
                @RequestParam("d") int d, @RequestParam("e") int e, @RequestParam("f") int f,
                @RequestParam("g") int g) { return values(a, b, c, d, e, f, g); }
        public String r8(@RequestParam("a") int a, @RequestParam("b") int b, @RequestParam("c") int c,
                @RequestParam("d") int d, @RequestParam("e") int e, @RequestParam("f") int f,
                @RequestParam("g") int g, @RequestParam("h") int h) { return values(a, b, c, d, e, f, g, h); }
    }

    private static GeneratedRouteInvoker generated(int arity) {
        return new GeneratedRouteInvoker() {
            @Override public int arity() { return arity; }
            @Override public Object invoke0(Object bean) { return ((Endpoint) bean).r0(); }
            @Override public Object invoke1(Object bean, Object a) { return ((Endpoint) bean).r1((Integer) a); }
            @Override public Object invoke2(Object bean, Object a, Object b) {
                return ((Endpoint) bean).r2((Integer) a, (Integer) b);
            }
            @Override public Object invoke3(Object bean, Object a, Object b, Object c) {
                return ((Endpoint) bean).r3((Integer) a, (Integer) b, (Integer) c);
            }
            @Override public Object invoke4(Object bean, Object a, Object b, Object c, Object d) {
                return ((Endpoint) bean).r4((Integer) a, (Integer) b, (Integer) c, (Integer) d);
            }
            @Override public Object invoke5(Object bean, Object a, Object b, Object c, Object d, Object e) {
                return ((Endpoint) bean).r5((Integer) a, (Integer) b, (Integer) c, (Integer) d, (Integer) e);
            }
            @Override public Object invoke6(Object bean, Object a, Object b, Object c, Object d, Object e, Object f) {
                return ((Endpoint) bean).r6((Integer) a, (Integer) b, (Integer) c, (Integer) d, (Integer) e, (Integer) f);
            }
            @Override public Object invoke7(Object bean, Object a, Object b, Object c, Object d, Object e, Object f,
                    Object g) {
                return ((Endpoint) bean).r7((Integer) a, (Integer) b, (Integer) c, (Integer) d, (Integer) e,
                        (Integer) f, (Integer) g);
            }
            @Override public Object invoke8(Object bean, Object a, Object b, Object c, Object d, Object e, Object f,
                    Object g, Object h) {
                return ((Endpoint) bean).r8((Integer) a, (Integer) b, (Integer) c, (Integer) d, (Integer) e,
                        (Integer) f, (Integer) g, (Integer) h);
            }
        };
    }

    private static CompiledRouteInvoker plan(Endpoint endpoint, int arity, boolean generated) throws Exception {
        var types = new Class<?>[arity];
        Arrays.fill(types, int.class);
        Method method = Endpoint.class.getMethod("r" + arity, types);
        return CompiledRouteInvoker.compile(generated ? null
                        : MethodHandles.lookup().unreflect(method).bindTo(endpoint),
                MethodMetadata.getOrCreate(method, Void.class, String.class), endpoint,
                generated ? generated(arity) : null);
    }

    private static RequestValueMap query() {
        var values = new RequestValueMap();
        for (int i = 0; i < 8; i++) values.put(Character.toString('a' + i), Integer.toString(i + 1));
        return values;
    }

    @Test
    void noArgumentEntryPreservesGeneratedAndExactInvocation() throws Throwable {
        for (boolean generated : new boolean[]{false, true}) {
            var endpoint = new Endpoint();
            var plan = plan(endpoint, 0, generated);
            assertEquals("[]", plan.invokeNoArgs());
            endpoint.fail = true;
            assertSame(endpoint.failure, assertThrows(IllegalStateException.class, plan::invokeNoArgs));
        }
    }

    @Test
    void noArgumentEntryRejectsRoutesThatNeedArguments() throws Exception {
        for (boolean generated : new boolean[]{false, true}) {
            for (int arity = 1; arity <= 8; arity++) {
                var plan = plan(new Endpoint(), arity, generated);
                var error = assertThrows(IllegalStateException.class, plan::invokeNoArgs);
                assertTrue(error.getMessage().contains("zero-argument route"));
            }
        }
    }

    @Test
    void allAritiesKeepArgumentOrderForArrayAndDirectBodies() throws Throwable {
        var path = new RequestValueMap();
        path.put("a", "99");
        var headers = new RequestValueMap();
        headers.put("a", "88");
        var query = query();
        for (boolean generated : new boolean[]{false, true}) {
            for (int arity = 0; arity <= 8; arity++) {
                var plan = plan(new Endpoint(), arity, generated);
                Object[] expected = new Object[arity];
                for (int i = 0; i < arity; i++) expected[i] = i + 1;
                assertEquals(Arrays.toString(expected), plan.invoke(null, path, query, headers));
                assertEquals(Arrays.toString(expected), plan.invokeDirect(null, 0, path, query, headers));
                assertEquals(Arrays.toString(expected), plan.invoke(null, query, headers));
                assertEquals(Arrays.toString(expected), plan.invokeDirect(null, 0, query, headers));
                assertTrue(plan.usesExactAdapter());
            }
        }
    }

    @Test
    void splitPathsPropagateTheOriginalBusinessException() throws Throwable {
        for (boolean generated : new boolean[]{false, true}) {
            for (int arity = 0; arity <= 8; arity++) {
                var endpoint = new Endpoint();
                endpoint.fail = true;
                var plan = plan(endpoint, arity, generated);
                var query = query();
                assertSame(endpoint.failure, assertThrows(IllegalStateException.class,
                        () -> plan.invoke(null, query, query)));
                assertSame(endpoint.failure, assertThrows(IllegalStateException.class,
                        () -> plan.invokeDirect(null, 0, query, query)));
            }
        }
    }

    @Test
    void bothArgumentPathsRejectMissingRequiredValues() throws Exception {
        for (boolean generated : new boolean[]{false, true}) {
            for (int arity = 1; arity <= 8; arity++) {
                var plan = plan(new Endpoint(), arity, generated);
                var empty = new RequestValueMap();
                assertThrows(BadRequestException.class, () -> plan.invoke(null, empty, empty));
                assertThrows(BadRequestException.class, () -> plan.invokeDirect(null, 0, empty, empty));
            }
        }
    }
}
