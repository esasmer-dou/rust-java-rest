package com.reactor.rust.json;

import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Exact-class registry for generated/manual direct JSON writers.
 *
 * <p>This deliberately avoids assignable/reflection matching. A writer must be
 * explicitly registered for the DTO class so hot-path lookup is predictable and
 * cacheable. Manual writers and providers must be registered before route
 * compilation; published route descriptors are immutable.</p>
 */
public final class DirectJsonWriterRegistry {

    private static final Object MISS = new Object();
    private static final CopyOnWriteArrayList<DirectJsonWriterProvider> PROVIDERS = new CopyOnWriteArrayList<>();
    private static final ConcurrentMap<Class<?>, DirectJsonWriter<?>> WRITERS = new ConcurrentHashMap<>();
    private static volatile ClassValue<Object> RESOLVED_CACHE = newResolvedCache();

    static {
        ClassLoader classLoader = DirectJsonWriterRegistry.class.getClassLoader();
        if (classLoader == null) {
            classLoader = ClassLoader.getSystemClassLoader();
        }
        for (DirectJsonWriterProvider provider : ServiceLoader.load(DirectJsonWriterProvider.class, classLoader)) {
            PROVIDERS.add(provider);
        }
    }

    private DirectJsonWriterRegistry() {
    }

    private static ClassValue<Object> newResolvedCache() {
        return new ClassValue<>() {
            @Override
            protected Object computeValue(Class<?> type) {
                DirectJsonWriter<?> explicit = WRITERS.get(type);
                if (explicit != null) {
                    return explicit;
                }
                for (DirectJsonWriterProvider provider : PROVIDERS) {
                    DirectJsonWriter<?> writer = provider.findWriter(type);
                    if (writer != null) {
                        return writer;
                    }
                }
                return MISS;
            }
        };
    }

    public static <T> void register(Class<T> type, DirectJsonWriter<? super T> writer) {
        if (type == null || writer == null) {
            throw new IllegalArgumentException("type and writer are required");
        }
        WRITERS.put(type, writer);
        RESOLVED_CACHE.remove(type);
    }

    public static void registerProvider(DirectJsonWriterProvider provider) {
        if (provider == null) {
            throw new IllegalArgumentException("provider is required");
        }
        PROVIDERS.add(provider);
        RESOLVED_CACHE = newResolvedCache();
    }

    public static int providerCount() {
        return PROVIDERS.size();
    }

    @SuppressWarnings("unchecked")
    public static <T> DirectJsonWriter<T> findWriter(Class<T> type) {
        if (type == null) {
            return null;
        }
        Object resolved = RESOLVED_CACHE.get(type);
        return resolved == MISS ? null : (DirectJsonWriter<T>) resolved;
    }

    static void clearForTests() {
        WRITERS.clear();
        PROVIDERS.clear();
        RESOLVED_CACHE = newResolvedCache();
    }
}
