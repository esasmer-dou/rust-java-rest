package com.reactor.rust.di;

import com.reactor.rust.annotations.Profile;
import com.reactor.rust.annotations.RequiresProperty;
import com.reactor.rust.config.ConfigurationBinder;
import com.reactor.rust.config.PropertyInjector;
import com.reactor.rust.di.annotation.*;
import com.reactor.rust.di.exception.BeanCreationException;
import com.reactor.rust.di.exception.CircularDependencyException;
import com.reactor.rust.di.exception.NoSuchBeanException;
import com.reactor.rust.logging.FrameworkLogger;
import com.reactor.rust.startup.StartupMode;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Zero-Overhead Dependency Injection Container
 *
 * <p>A lightweight, high-performance DI container inspired by Spring but designed for
 * ultra-low latency applications. All dependency resolution happens at startup,
 * leaving zero runtime overhead.</p>
 *
 * <h2>Features:</h2>
 * <ul>
 *   <li>Annotation-based configuration (@Component, @Service, @Repository, @Configuration)</li>
 *   <li>Field injection via @Autowired</li>
 *   <li>Lifecycle callbacks (@PostConstruct, @PreDestroy)</li>
 *   <li>@Bean methods in @Configuration classes</li>
 *   <li>Primary bean selection with @Primary</li>
 *   <li>Qualifier-based disambiguation with @Qualifier</li>
 *   <li>Zero runtime reflection - all resolved at startup</li>
 * </ul>
 *
 * <h2>Usage:</h2>
 * <pre>{@code
 * // Initialize container
 * BeanContainer container = BeanContainer.create();
 * container.scan("com.myapp");
 * container.start();
 *
 * // Get beans (zero-overhead lookup)
 * UserService userService = container.getBean(UserService.class);
 *
 * // Or register manually
 * container.registerBean(UserService.class, new UserServiceImpl());
 * }</pre>
 *
 * <h2>Performance:</h2>
 * <ul>
 *   <li>Bean lookup: O(1) ConcurrentHashMap lookup</li>
 *   <li>Memory: ~50-100 bytes per bean overhead</li>
 *   <li>Startup: O(n) where n = number of beans</li>
 * </ul>
 *
 * @author Mustafa
 * @since 1.0.0
 */
public final class BeanContainer {

    // ========================================
    // Singleton Instance
    // ========================================

    private static volatile BeanContainer active;

    private static final class CompatibilityHolder {
        private static final BeanContainer INSTANCE = new BeanContainer();
    }

    /**
     * Get the global singleton container instance.
     */
    public static BeanContainer getInstance() {
        BeanContainer current = active;
        return current != null ? current : CompatibilityHolder.INSTANCE;
    }

    /**
     * Create a new container instance (for testing or isolated contexts).
     */
    public static BeanContainer create() {
        return new BeanContainer();
    }

    /** Publishes the application-owned container for compatibility integrations. */
    public static void activate(BeanContainer container) {
        active = Objects.requireNonNull(container, "container");
    }

    public static void deactivate(BeanContainer container) {
        if (active == container) {
            active = null;
        }
    }

    // ========================================
    // Internal State
    // ========================================

    // Bean storage - optimized for fast lookup
    private final Map<Class<?>, Object> beansByType = new ConcurrentHashMap<>(64);
    private final Map<String, Object> beansByName = new ConcurrentHashMap<>(64);
    private final Map<Class<?>, String> beanNames = new ConcurrentHashMap<>(64);
    private final Set<Class<?>> primaryBeans = ConcurrentHashMap.newKeySet();
    private final Set<Class<?>> reflectionFreeGeneratedTypes = ConcurrentHashMap.newKeySet();
    private final List<Runnable> preDestroyCallbacks = new ArrayList<>();
    private final Set<Object> processedConfigurations = Collections.newSetFromMap(new IdentityHashMap<>());

    // State tracking
    private volatile boolean initialized = false;
    private volatile boolean scanning = false;
    private boolean compatibilitySurfaceRegistered = false;

    private BeanContainer() {}

    // ========================================
    // Bean Registration (Manual)
    // ========================================

    /**
     * Register a bean instance with automatic name generation.
     *
     * @param type Bean type
     * @param instance Bean instance
     * @return this container for chaining
     */
    public <T> BeanContainer registerBean(Class<T> type, T instance) {
        return registerBean(type, instance, generateBeanName(type), false);
    }

    /**
     * Register a bean instance with custom name.
     *
     * @param type Bean type
     * @param instance Bean instance
     * @param name Bean name
     * @return this container for chaining
     */
    public <T> BeanContainer registerBean(Class<T> type, T instance, String name) {
        return registerBean(type, instance, name, false);
    }

    /**
     * Register a bean with primary flag.
     */
    public <T> BeanContainer registerBean(Class<T> type, T instance, String name, boolean primary) {
        Objects.requireNonNull(type, "Bean type cannot be null");
        Objects.requireNonNull(instance, "Bean instance cannot be null");
        Objects.requireNonNull(name, "Bean name cannot be null");

        compatibilitySurfaceRegistered = true;
        beansByType.put(type, instance);
        beansByName.put(name, instance);
        beanNames.put(type, name);

        if (primary) {
            primaryBeans.add(type);
        }

        // Register all interfaces and superclasses
        registerTypeHierarchy(type, instance);

        return this;
    }

    /**
     * Registers a build-time constructed component without constructor reflection.
     */
    public <T> BeanContainer registerGeneratedBean(
            Class<T> type,
            T instance,
            String name,
            boolean primary) {
        return registerGeneratedBean(type, instance, name, primary, new Class<?>[0]);
    }

    /** Registers a generated bean without reflective hierarchy discovery. */
    public <T> BeanContainer registerGeneratedBean(
            Class<T> type,
            T instance,
            String name,
            boolean primary,
            Class<?>... exposedTypes) {
        Objects.requireNonNull(type, "Bean type cannot be null");
        Objects.requireNonNull(instance, "Bean instance cannot be null");
        Objects.requireNonNull(name, "Bean name cannot be null");
        beansByType.put(type, instance);
        beansByName.put(name, instance);
        beanNames.put(type, name);
        if (primary) {
            primaryBeans.add(type);
        }
        if (exposedTypes != null) {
            for (Class<?> exposedType : exposedTypes) {
                if (exposedType != null && exposedType != Object.class) {
                    beansByType.putIfAbsent(exposedType, instance);
                }
            }
        }
        return this;
    }

    /** Prevents the compatibility reflection path from invoking generated {@code @Bean} methods twice. */
    public void markGeneratedConfiguration(Object configuration) {
        processedConfigurations.add(Objects.requireNonNull(configuration, "configuration"));
    }

    /** Marks a generated constructor-injection type with no compatibility reflection surface. */
    public void markGeneratedReflectionFree(Class<?> type) {
        reflectionFreeGeneratedTypes.add(Objects.requireNonNull(type, "type"));
    }

    /** Rejects generated beans that still require reflective field/property injection in AOT mode. */
    public void requireCompatibilitySurface(Class<?> type) {
        Objects.requireNonNull(type, "type");
        if (StartupMode.isAot()) {
            throw new BeanCreationException(
                    "AOT bean " + type.getName()
                            + " still requires reflective field/property injection. "
                            + "Use constructor injection and @ConfigurationProperties records, or select compatibility mode.");
        }
    }

    /** Registers a build-time generated destruction callback without method reflection. */
    public void registerGeneratedPreDestroy(Runnable callback) {
        preDestroyCallbacks.add(Objects.requireNonNull(callback, "callback"));
    }

    /**
     * Internal method to register bean with wildcard class type.
     * Used by component scanning and @Bean processing.
     */
    @SuppressWarnings("unchecked")
    private BeanContainer registerBeanInternal(Class<?> type, Object instance, String name, boolean primary) {
        Objects.requireNonNull(type, "Bean type cannot be null");
        Objects.requireNonNull(instance, "Bean instance cannot be null");
        Objects.requireNonNull(name, "Bean name cannot be null");

        compatibilitySurfaceRegistered = true;
        beansByType.put(type, instance);
        beansByName.put(name, instance);
        beanNames.put(type, name);

        if (primary) {
            primaryBeans.add(type);
        }

        // Register all interfaces and superclasses
        registerTypeHierarchy(type, instance);

        return this;
    }

    /**
     * Register a lazy bean supplier.
     */
    public <T> BeanContainer registerLazy(Class<T> type, Supplier<T> supplier, String name) {
        return registerGeneratedFactory(type, supplier, name, false);
    }

    /**
     * Registers a build-time generated factory and its generated type aliases.
     * The factory is resolved once during startup without constructor reflection.
     */
    public <T> BeanContainer registerGeneratedFactory(
            Class<T> type,
            Supplier<T> supplier,
            String name,
            boolean primary,
            Class<?>... exposedTypes) {
        return registerGeneratedFactory(type, supplier, name, primary, true, exposedTypes);
    }

    /**
     * Registers generated infrastructure that is created only when another generated bean
     * requests it. Unlike application components, this definition is not eagerly resolved by
     * {@link #start()}.
     */
    public <T> BeanContainer registerGeneratedOnDemandFactory(
            Class<T> type,
            Supplier<T> supplier,
            String name,
            boolean primary,
            Class<?>... exposedTypes) {
        return registerGeneratedFactory(type, supplier, name, primary, false, exposedTypes);
    }

    private <T> BeanContainer registerGeneratedFactory(
            Class<T> type,
            Supplier<T> supplier,
            String name,
            boolean primary,
            boolean eager,
            Class<?>... exposedTypes) {
        Objects.requireNonNull(type, "Bean type cannot be null");
        Objects.requireNonNull(supplier, "Supplier cannot be null");
        Objects.requireNonNull(name, "Bean name cannot be null");
        Class<?>[] aliases = exposedTypes == null ? new Class<?>[0] : exposedTypes.clone();
        LazyBean<T> definition = new LazyBean<>(type, supplier, name, primary, eager, aliases);
        LazyBean<?> previousName = lazySuppliersByName.get(name);
        if (previousName != null) {
            throw new BeanCreationException("Generated bean name already registered: " + name);
        }
        if (lazySuppliers.containsKey(type)) {
            throw new BeanCreationException("Generated bean type already registered: " + type.getName());
        }
        for (Class<?> exposedType : aliases) {
            if (exposedType != null && exposedType != Object.class) {
                validateLazyAlias(exposedType, definition);
            }
        }
        lazySuppliersByName.put(name, definition);
        registerLazyConcreteType(type, definition);
        beanNames.put(type, name);
        for (Class<?> exposedType : aliases) {
            if (exposedType != null && exposedType != Object.class) {
                registerLazyAlias(exposedType, definition);
            }
        }
        return this;
    }

    private final Map<Class<?>, LazyBean<?>> lazySuppliers = new ConcurrentHashMap<>();
    private final Map<String, LazyBean<?>> lazySuppliersByName = new ConcurrentHashMap<>();
    private final Set<Class<?>> ambiguousGeneratedAliases = ConcurrentHashMap.newKeySet();

    // ========================================
    // Bean Lookup (Zero-Overhead)
    // ========================================

    /**
     * Get a bean by type. O(1) lookup.
     *
     * @param type Bean type
     * @return Bean instance
     * @throws NoSuchBeanException if bean not found
     */
    @SuppressWarnings("unchecked")
    public <T> T getBean(Class<T> type) {
        Objects.requireNonNull(type, "Bean type cannot be null");

        if (ambiguousGeneratedAliases.contains(type)) {
            throw new BeanCreationException(
                    "Multiple generated beans expose " + type.getName() + "; declare one @Primary or use @Qualifier");
        }

        LazyBean<?> supplier = lazySuppliers.get(type);
        Object bean = supplier == null ? beansByType.get(type) : resolveLazy(supplier);
        if (bean == null) {
            bean = beansByType.get(type);
        }

        if (bean == null) {
            throw new NoSuchBeanException("No bean of type '" + type.getName() + "' found");
        }

        return (T) bean;
    }

    /**
     * Get a bean by name. O(1) lookup.
     *
     * @param name Bean name
     * @return Bean instance
     * @throws NoSuchBeanException if bean not found
     */
    @SuppressWarnings("unchecked")
    public <T> T getBean(String name) {
        Objects.requireNonNull(name, "Bean name cannot be null");

        Object bean = beansByName.get(name);
        if (bean == null) {
            LazyBean<?> definition = lazySuppliersByName.get(name);
            if (definition != null) bean = resolveLazy(definition);
        }
        if (bean == null) {
            throw new NoSuchBeanException("No bean with name '" + name + "' found");
        }
        return (T) bean;
    }

    /**
     * Get a bean by type and name (for qualified injection).
     */
    @SuppressWarnings("unchecked")
    public <T> T getBean(Class<T> type, String name) {
        Object bean = getBean(name);
        if (!type.isInstance(bean)) {
            throw new NoSuchBeanException(
                    "Bean '" + name + "' is not assignable to " + type.getName());
        }
        return (T) bean;
    }

    /**
     * Check if a bean exists.
     */
    public boolean hasBean(Class<?> type) {
        return beansByType.containsKey(type)
                || lazySuppliers.containsKey(type)
                || ambiguousGeneratedAliases.contains(type);
    }

    /**
     * Check if a bean exists by name.
     */
    public boolean hasBean(String name) {
        return beansByName.containsKey(name) || lazySuppliersByName.containsKey(name);
    }

    /**
     * Get all beans of a type.
     */
    @SuppressWarnings("unchecked")
    public <T> List<T> getBeansOfType(Class<T> type) {
        List<T> result = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Map.Entry<Class<?>, Object> entry : beansByType.entrySet()) {
            if (type.isAssignableFrom(entry.getKey()) && seen.add(entry.getValue())) {
                result.add((T) entry.getValue());
            }
        }
        return result;
    }

    /**
     * Get all bean names.
     */
    public Set<String> getBeanNames() {
        return Collections.unmodifiableSet(beansByName.keySet());
    }

    /**
     * Get bean name for a type.
     */
    public String getBeanName(Class<?> type) {
        return beanNames.get(type);
    }

    // ========================================
    // Component Scanning
    // ========================================

    /**
     * Scan packages for @Component, @Service, @Repository, @Configuration classes.
     *
     * @param basePackages Packages to scan
     * @return this container for chaining
     */
    public BeanContainer scan(String... basePackages) {
        if (scanning) {
            throw new IllegalStateException("Container is already scanning");
        }
        scanning = true;

        try {
            BeanScanner scanner = new BeanScanner(this);

            for (String pkg : basePackages) {
                scanner.scanPackage(pkg);
            }

            // Process @Configuration classes
            for (Object configBean : uniqueBeans()) {
                if (configBean.getClass().isAnnotationPresent(Configuration.class)
                        && processedConfigurations.add(configBean)) {
                    processConfiguration(configBean);
                }
            }

        } finally {
            scanning = false;
        }

        return this;
    }

    /**
     * Start the container - resolves all dependencies.
     */
    public void start() {
        if (initialized) {
            return;
        }

        if (StartupMode.isAot() && !compatibilitySurfaceRegistered) {
            startGeneratedGraph();
            return;
        }

        // Resolve all lazy suppliers first
        Set<LazyBean<?>> generatedDefinitions = Collections.newSetFromMap(new IdentityHashMap<>());
        generatedDefinitions.addAll(lazySuppliers.values());
        for (LazyBean<?> definition : generatedDefinitions) {
            if (definition.type.isAnnotationPresent(Configuration.class)) {
                resolveLazy(definition);
            }
        }

        for (Object configBean : uniqueBeans()) {
            if (configBean.getClass().isAnnotationPresent(Configuration.class)
                    && processedConfigurations.add(configBean)) {
                processConfiguration(configBean);
            }
        }
        for (LazyBean<?> definition : generatedDefinitions) {
            if (definition.eager) resolveLazy(definition);
        }

        // Inject @RustProperty values into all beans (Constraint #8)
        injectProperties();

        // Inject dependencies into all beans
        injectAll();

        // Call @PostConstruct on all beans
        invokePostConstruct();

        initialized = true;

        FrameworkLogger.info("[BeanContainer] Started with " + beansByType.size() + " beans");
    }

    /** Resolves the build-time graph without loading compatibility reflection metadata. */
    private void startGeneratedGraph() {
        Set<LazyBean<?>> generatedDefinitions = Collections.newSetFromMap(new IdentityHashMap<>());
        generatedDefinitions.addAll(lazySuppliers.values());
        for (LazyBean<?> definition : generatedDefinitions) {
            if (definition.eager) {
                resolveLazy(definition);
            }
        }

        // These sets only protect compatibility passes, which strict AOT never executes.
        processedConfigurations.clear();
        reflectionFreeGeneratedTypes.clear();
        initialized = true;
        FrameworkLogger.info("[BeanContainer] Started generated graph with " + beansByType.size() + " beans");
    }

    /**
     * Inject @RustProperty values into all beans.
     */
    private void injectProperties() {
        for (Object bean : uniqueBeans()) {
            if (!reflectionFreeGeneratedTypes.contains(bean.getClass())) {
                PropertyInjector.inject(bean);
            }
        }
    }

    /**
     * Shutdown the container - call @PreDestroy callbacks.
     */
    public void shutdown() {
        for (Runnable callback : preDestroyCallbacks) {
            try {
                callback.run();
            } catch (Exception e) {
                FrameworkLogger.warn("[BeanContainer] Error during shutdown: " + e.getMessage());
            }
        }
        preDestroyCallbacks.clear();
        beansByType.clear();
        beansByName.clear();
        beanNames.clear();
        primaryBeans.clear();
        lazySuppliers.clear();
        lazySuppliersByName.clear();
        ambiguousGeneratedAliases.clear();
        processedConfigurations.clear();
        reflectionFreeGeneratedTypes.clear();
        compatibilitySurfaceRegistered = false;
        initialized = false;

        FrameworkLogger.info("[BeanContainer] Shutdown complete");
    }

    // ========================================
    // Internal Methods
    // ========================================

    /**
     * Register type hierarchy for interface-based lookup.
     */
    private void registerTypeHierarchy(Class<?> type, Object instance) {
        Class<?> current = type;
        while (current != null && current != Object.class) {
            // Register interfaces
            for (Class<?> iface : current.getInterfaces()) {
                if (!beansByType.containsKey(iface)) {
                    beansByType.put(iface, instance);
                }
            }
            current = current.getSuperclass();
        }
    }

    private void registerLazyConcreteType(Class<?> type, LazyBean<?> definition) {
        LazyBean<?> previous = lazySuppliers.putIfAbsent(type, definition);
        if (previous != null && previous != definition) {
            throw new BeanCreationException("Generated bean type already registered: " + type.getName());
        }
    }

    private void registerLazyAlias(Class<?> type, LazyBean<?> definition) {
        if (ambiguousGeneratedAliases.contains(type)) {
            if (definition.primary) {
                lazySuppliers.put(type, definition);
                ambiguousGeneratedAliases.remove(type);
            }
            return;
        }
        LazyBean<?> previous = lazySuppliers.putIfAbsent(type, definition);
        if (previous == null || previous == definition) return;
        if (previous.primary && definition.primary) {
            throw new BeanCreationException("Multiple @Primary generated beans expose: " + type.getName());
        }
        if (definition.primary) {
            lazySuppliers.replace(type, previous, definition);
        } else if (!previous.primary) {
            lazySuppliers.remove(type, previous);
            ambiguousGeneratedAliases.add(type);
        }
    }

    private void validateLazyAlias(Class<?> type, LazyBean<?> definition) {
        LazyBean<?> previous = lazySuppliers.get(type);
        if (previous != null && previous != definition && previous.primary && definition.primary) {
            throw new BeanCreationException("Multiple @Primary generated beans expose: " + type.getName());
        }
    }

    private Object resolveLazy(LazyBean<?> definition) {
        Object instance = definition.resolve();
        if (!beansByType.containsKey(definition.type)) {
            synchronized (definition) {
                if (!beansByType.containsKey(definition.type)) {
                    beansByType.put(definition.type, instance);
                    beansByName.put(definition.name, instance);
                    beanNames.put(definition.type, definition.name);
                    if (definition.primary) {
                        primaryBeans.add(definition.type);
                    }
                    for (Class<?> exposedType : definition.exposedTypes) {
                        if (exposedType != null && exposedType != Object.class
                                && lazySuppliers.get(exposedType) == definition
                                && !ambiguousGeneratedAliases.contains(exposedType)) {
                            beansByType.putIfAbsent(exposedType, instance);
                        }
                    }
                    java.util.Iterator<java.util.Map.Entry<Class<?>, LazyBean<?>>> it =
                            lazySuppliers.entrySet().iterator();
                    while (it.hasNext()) {
                        if (it.next().getValue() == definition) {
                            it.remove();
                        }
                    }
                    lazySuppliersByName.remove(definition.name, definition);
                }
            }
        }
        return instance;
    }

    private static final class LazyBean<T> {
        private final Class<T> type;
        private final Supplier<T> supplier;
        private final String name;
        private final boolean primary;
        private final boolean eager;
        private final Class<?>[] exposedTypes;
        private T instance;
        private boolean creating;

        private LazyBean(
                Class<T> type,
                Supplier<T> supplier,
                String name,
                boolean primary,
                boolean eager,
                Class<?>[] exposedTypes) {
            this.type = type;
            this.supplier = supplier;
            this.name = name;
            this.primary = primary;
            this.eager = eager;
            this.exposedTypes = exposedTypes;
        }

        private synchronized T resolve() {
            if (instance != null) {
                return instance;
            }
            if (creating) {
                throw new CircularDependencyException(
                        "Circular generated constructor dependency detected for: " + type.getName());
            }
            creating = true;
            try {
                instance = Objects.requireNonNull(
                        supplier.get(),
                        "Generated bean factory returned null for " + type.getName());
                return instance;
            } finally {
                creating = false;
            }
        }
    }

    /**
     * Generate bean name from class.
     */
    private String generateBeanName(Class<?> type) {
        String simpleName = type.getSimpleName();
        return Character.toLowerCase(simpleName.charAt(0)) + simpleName.substring(1);
    }

    /**
     * Process @Configuration class and register @Bean methods.
     */
    private void processConfiguration(Object configBean) {
        Class<?> configClass = configBean.getClass();

        for (Method method : configClass.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Bean.class) && matchesConditions(method)) {
                try {
                    method.setAccessible(true);

                    Bean beanAnnotation = method.getAnnotation(Bean.class);
                    String beanName = beanAnnotation.value().isEmpty()
                            ? method.getName()
                            : beanAnnotation.value();

                    Object beanInstance = method.invoke(configBean, resolveMethodArguments(method));

                    if (beanInstance != null) {
                        Class<?> returnType = method.getReturnType();
                        boolean isPrimary = returnType.isAnnotationPresent(Primary.class);

                        registerBeanInternal(returnType, beanInstance, beanName, isPrimary);

                        if (FrameworkLogger.isDebugEnabled()) {
                            FrameworkLogger.debug("[BeanContainer] @Bean registered: " + beanName
                                    + " -> " + returnType.getSimpleName());
                        }
                    }

                } catch (Exception e) {
                    throw new BeanCreationException("Failed to create @Bean: " + method.getName(), e);
                }
            }
        }
    }

    private Object[] resolveMethodArguments(Method method) {
        Parameter[] parameters = method.getParameters();
        if (parameters.length == 0) {
            return new Object[0];
        }
        Object[] arguments = new Object[parameters.length];
        for (int index = 0; index < parameters.length; index++) {
            arguments[index] = resolveParameter(parameters[index]);
        }
        return arguments;
    }

    private Object resolveParameter(Parameter parameter) {
        Qualifier qualifier = parameter.getAnnotation(Qualifier.class);
        if (parameter.getType() == Optional.class) {
            Type genericType = parameter.getParameterizedType();
            if (!(genericType instanceof ParameterizedType parameterized)
                    || parameterized.getActualTypeArguments().length != 1
                    || !(parameterized.getActualTypeArguments()[0] instanceof Class<?> dependencyType)) {
                throw new BeanCreationException(
                        "Optional injection requires one concrete bean type: " + parameter);
            }
            boolean present = qualifier == null
                    ? hasBean(dependencyType)
                    : hasBean(qualifier.value());
            if (!present) {
                return Optional.empty();
            }
            Object dependency = qualifier == null
                    ? getBean(dependencyType)
                    : getBean(dependencyType, qualifier.value());
            return Optional.of(dependency);
        }
        return qualifier == null
                ? getBean(parameter.getType())
                : getBean(parameter.getType(), qualifier.value());
    }

    private static boolean matchesConditions(AnnotatedElement element) {
        for (RequiresProperty condition : element.getAnnotationsByType(RequiresProperty.class)) {
            if (!ConfigurationBinder.matches(
                    condition.name(), condition.value(), condition.matchIfMissing())) {
                return false;
            }
        }
        Profile profile = element.getAnnotation(Profile.class);
        return profile == null || ConfigurationBinder.profileMatches(profile.value());
    }

    /**
     * Inject dependencies into all registered beans.
     */
    private void injectAll() {
        Set<Object> injected = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Object> beingInjected = Collections.newSetFromMap(new IdentityHashMap<>());

        for (Object bean : uniqueBeans()) {
            if (reflectionFreeGeneratedTypes.contains(bean.getClass())) {
                injected.add(bean);
            } else {
                injectDependencies(bean, injected, beingInjected);
            }
        }
    }

    /**
     * Inject @Autowired fields into a bean.
     */
    void injectDependencies(Object bean, Set<Object> injected, Set<Object> beingInjected) {
        if (injected.contains(bean)) {
            return;
        }

        if (beingInjected.contains(bean)) {
            throw new CircularDependencyException("Circular dependency detected for: " + bean.getClass().getName());
        }

        beingInjected.add(bean);

        try {
            Class<?> clazz = bean.getClass();

            while (clazz != null && clazz != Object.class) {
                Field[] fields;
                try {
                    fields = clazz.getDeclaredFields();
                } catch (NoClassDefFoundError e) {
                    FrameworkLogger.warn("[BeanContainer] Skipping optional dependency fields for "
                            + clazz.getName() + ": " + e.getMessage());
                    break;
                }
                for (Field field : fields) {
                    if (field.isAnnotationPresent(Autowired.class)) {
                        injectField(bean, field);
                    }
                }
                clazz = clazz.getSuperclass();
            }

            injected.add(bean);

        } finally {
            beingInjected.remove(bean);
        }
    }

    /**
     * Inject a single @Autowired field.
     */
    private void injectField(Object bean, Field field) {
        try {
            Class<?> fieldType = field.getType();
            Object dependency;

            // Check for @Qualifier
            Qualifier qualifier = field.getAnnotation(Qualifier.class);
            if (qualifier != null) {
                dependency = getBean(fieldType, qualifier.value());
            } else {
                // Check for primary or single candidate
                dependency = resolveDependency(fieldType);
            }

            if (dependency == null) {
                Autowired autowired = field.getAnnotation(Autowired.class);
                if (autowired.required()) {
                    throw new NoSuchBeanException("Required bean not found for field: " + field.getName());
                }
                return;
            }

            field.setAccessible(true);
            field.set(bean, dependency);

        } catch (NoSuchBeanException e) {
            throw e;
        } catch (Exception e) {
            throw new BeanCreationException("Failed to inject field: " + field.getName(), e);
        }
    }

    /**
     * Resolve a dependency by type.
     */
    private Object resolveDependency(Class<?> type) {
        // Check primary beans first
        for (Class<?> primaryType : primaryBeans) {
            if (type.isAssignableFrom(primaryType)) {
                return beansByType.get(primaryType);
            }
        }

        // Direct lookup
        return beansByType.get(type);
    }

    /**
     * Call @PostConstruct methods on all beans.
     */
    private void invokePostConstruct() {
        for (Object bean : uniqueBeans()) {
            if (!reflectionFreeGeneratedTypes.contains(bean.getClass())) {
                invokePostConstruct(bean);
            }
        }
    }

    private Set<Object> uniqueBeans() {
        Set<Object> unique = Collections.newSetFromMap(new IdentityHashMap<>());
        unique.addAll(beansByType.values());
        return unique;
    }

    /**
     * Call @PostConstruct methods on a bean.
     */
    private void invokePostConstruct(Object bean) {
        Class<?> clazz = bean.getClass();

        while (clazz != null && clazz != Object.class) {
            for (Method method : clazz.getDeclaredMethods()) {
                if (method.isAnnotationPresent(PostConstruct.class)) {
                    try {
                        method.setAccessible(true);
                        method.invoke(bean);
                    } catch (Exception e) {
                        throw new BeanCreationException("@PostConstruct failed: " + method.getName(), e);
                    }
                }
            }
            clazz = clazz.getSuperclass();
        }

        // Register @PreDestroy callbacks
        registerPreDestroyCallbacks(bean);
    }

    /**
     * Register @PreDestroy callbacks for a bean.
     */
    private void registerPreDestroyCallbacks(Object bean) {
        Class<?> clazz = bean.getClass();

        while (clazz != null && clazz != Object.class) {
            for (Method method : clazz.getDeclaredMethods()) {
                if (method.isAnnotationPresent(PreDestroy.class)) {
                    preDestroyCallbacks.add(() -> {
                        try {
                            method.setAccessible(true);
                            method.invoke(bean);
                        } catch (Exception e) {
                            FrameworkLogger.warn("[BeanContainer] @PreDestroy failed: " + e.getMessage());
                        }
                    });
                }
            }
            clazz = clazz.getSuperclass();
        }
    }

    /**
     * Create and register a bean from a class.
     */
    public void registerBeanClass(Class<?> beanClass) {
        try {
            if (!matchesConditions(beanClass)) {
                return;
            }
            // Check for stereotype annotation
            Component component = findComponentAnnotation(beanClass);
            if (component == null) {
                return;
            }

            String beanName = component.value().isEmpty()
                    ? generateBeanName(beanClass)
                    : component.value();

            boolean isPrimary = beanClass.isAnnotationPresent(Primary.class);

            // Create instance
            Object instance = createInstance(beanClass);

            // Register bean
            registerBeanInternal(beanClass, instance, beanName, isPrimary);

            if (FrameworkLogger.isDebugEnabled()) {
                FrameworkLogger.debug("[BeanContainer] @Component registered: " + beanName
                        + " -> " + beanClass.getSimpleName());
            }

        } catch (Exception e) {
            throw new BeanCreationException("Failed to create bean: " + beanClass.getName(), e);
        }
    }

    /**
     * Find @Component annotation (including meta-annotations like @Service).
     */
    private Component findComponentAnnotation(Class<?> clazz) {
        // Direct annotation
        Component component = clazz.getAnnotation(Component.class);
        if (component != null) {
            return component;
        }

        // Meta-annotations (@Service, @Repository, @Configuration)
        for (Annotation annotation : clazz.getAnnotations()) {
            Component metaComponent = annotation.annotationType().getAnnotation(Component.class);
            if (metaComponent != null) {
                return metaComponent;
            }
        }

        return null;
    }

    /**
     * Create an instance using default constructor or @Autowired constructor.
     */
    private Object createInstance(Class<?> clazz) throws Exception {
        // Look for @Autowired constructor
        Constructor<?>[] constructors = clazz.getDeclaredConstructors();
        Constructor<?> selectedConstructor = null;

        for (Constructor<?> constructor : constructors) {
            if (constructor.isAnnotationPresent(Autowired.class)) {
                selectedConstructor = constructor;
                break;
            }
        }

        // Fall back to default constructor
        if (selectedConstructor == null) {
            try {
                selectedConstructor = clazz.getDeclaredConstructor();
            } catch (NoSuchMethodException e) {
                throw new BeanCreationException("No default constructor found for: " + clazz.getName());
            }
        }

        selectedConstructor.setAccessible(true);

        // Resolve constructor parameters
        Parameter[] parameters = selectedConstructor.getParameters();
        if (parameters.length == 0) {
            return selectedConstructor.newInstance();
        }

        Object[] args = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            args[i] = resolveParameter(parameters[i]);
        }

        return selectedConstructor.newInstance(args);
    }

    /**
     * Check if container is initialized.
     */
    public boolean isInitialized() {
        return initialized;
    }
}
