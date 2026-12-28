package com.reactor.rust.validation;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Registry populated by the generated application descriptor during startup. */
public final class GeneratedValidators {

    private static final GeneratedValidator NO_OP = new GeneratedValidator() {
        @Override
        public ValidationResult validate(Object value) {
            return ValidationResult.success();
        }
    };
    private static final Entry NO_OP_ENTRY = new Entry(NO_OP, Map.of());
    private static final Entry MISSING = new Entry(null, Map.of());
    private static final ConcurrentHashMap<Class<?>, Entry> REGISTERED = new ConcurrentHashMap<>();
    private static final ClassValue<Entry> CACHE = new ClassValue<>() {
        @Override
        protected Entry computeValue(Class<?> type) {
            return REGISTERED.getOrDefault(type, MISSING);
        }
    };

    private GeneratedValidators() {}

    public static void register(
            Class<?> type,
            GeneratedValidator validator,
            Map<String, String> defaultValues) {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(validator, "validator");
        Entry entry = new Entry(validator, defaultValues == null ? Map.of() : Map.copyOf(defaultValues));
        REGISTERED.put(type, entry);
        CACHE.remove(type);
    }

    public static void registerNoOp(Class<?> type) {
        Objects.requireNonNull(type, "type");
        REGISTERED.put(type, NO_OP_ENTRY);
        CACHE.remove(type);
    }

    public static GeneratedValidator findValidator(Class<?> type) {
        return CACHE.get(type).validator();
    }

    static ValidationResult validateOrNull(Object value) {
        Entry entry = CACHE.get(value.getClass());
        return entry.validator() == null ? null : entry.validator().validate(value);
    }

    static boolean isRegistered(Class<?> type) {
        return CACHE.get(type).validator() != null;
    }

    static boolean hasDefaultValue(Class<?> type, String fieldName) {
        return CACHE.get(type).defaultValues().containsKey(fieldName);
    }

    static String defaultValue(Class<?> type, String fieldName) {
        return CACHE.get(type).defaultValues().get(fieldName);
    }

    private static final class Entry {
        private final GeneratedValidator validator;
        private final Map<String, String> defaultValues;

        private Entry(GeneratedValidator validator, Map<String, String> defaultValues) {
            this.validator = validator;
            this.defaultValues = defaultValues;
        }

        GeneratedValidator validator() { return validator; }
        Map<String, String> defaultValues() { return defaultValues; }
    }
}
