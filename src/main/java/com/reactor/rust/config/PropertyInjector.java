package com.reactor.rust.config;

import com.reactor.rust.annotations.RustProperty;
import com.reactor.rust.logging.FrameworkLogger;

import java.lang.reflect.Field;

/**
 * Injects configuration values into fields annotated with {@link RustProperty}.
 */
public final class PropertyInjector {

    private PropertyInjector() {}

    public static void inject(Object bean) {
        if (bean == null) {
            return;
        }
        Class<?> clazz = bean.getClass();
        while (clazz != null && clazz != Object.class) {
            injectFields(bean, clazz);
            clazz = clazz.getSuperclass();
        }
    }

    private static void injectFields(Object bean, Class<?> clazz) {
        Field[] fields;
        try {
            fields = clazz.getDeclaredFields();
        } catch (NoClassDefFoundError e) {
            FrameworkLogger.warn("[PropertyInjector] Skipping optional dependency fields for "
                    + clazz.getName() + ": " + e.getMessage());
            return;
        }
        for (Field field : fields) {
            RustProperty annotation = field.getAnnotation(RustProperty.class);
            if (annotation == null) {
                continue;
            }
            String key = annotation.value();
            String defaultValue = annotation.defaultValue();
            Object value = resolveValue(key, defaultValue, field.getType());
            if (value != null) {
                try {
                    field.setAccessible(true);
                    field.set(bean, value);
                    if (FrameworkLogger.isDebugEnabled()) {
                        FrameworkLogger.debug("[PropertyInjector] Injected " + key + " = " + value
                                + " into " + clazz.getSimpleName());
                    }
                } catch (IllegalAccessException e) {
                    FrameworkLogger.warn("[PropertyInjector] Failed to inject " + key + ": " + e.getMessage());
                }
            }
        }
    }

    private static Object resolveValue(String key, String defaultValue, Class<?> targetType) {
        String stringValue = PropertiesLoader.get(key, defaultValue);
        if (stringValue == null || stringValue.isEmpty()) {
            return null;
        }
        return convertType(key, stringValue, targetType);
    }

    private static Object convertType(String key, String value, Class<?> targetType) {
        if (targetType == String.class) {
            return value;
        }
        String normalized = value.trim();
        if (targetType == int.class || targetType == Integer.class) {
            try { return Integer.parseInt(normalized); } catch (NumberFormatException e) { throw invalidValue(key, normalized, targetType); }
        }
        if (targetType == long.class || targetType == Long.class) {
            try { return Long.parseLong(normalized); } catch (NumberFormatException e) { throw invalidValue(key, normalized, targetType); }
        }
        if (targetType == double.class || targetType == Double.class) {
            try { return Double.parseDouble(normalized); } catch (NumberFormatException e) { throw invalidValue(key, normalized, targetType); }
        }
        if (targetType == float.class || targetType == Float.class) {
            try { return Float.parseFloat(normalized); } catch (NumberFormatException e) { throw invalidValue(key, normalized, targetType); }
        }
        if (targetType == boolean.class || targetType == Boolean.class) {
            return switch (normalized.toLowerCase(java.util.Locale.ROOT)) {
                case "true", "1", "yes", "on" -> true;
                case "false", "0", "no", "off" -> false;
                default -> throw invalidValue(key, value, targetType);
            };
        }
        if (targetType == short.class || targetType == Short.class) {
            try { return Short.parseShort(normalized); } catch (NumberFormatException e) { throw invalidValue(key, normalized, targetType); }
        }
        if (targetType == byte.class || targetType == Byte.class) {
            try { return Byte.parseByte(normalized); } catch (NumberFormatException e) { throw invalidValue(key, normalized, targetType); }
        }
        if (targetType == char.class || targetType == Character.class) {
            return value.charAt(0);
        }
        if (targetType.isEnum()) {
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object[] enumConstants = targetType.getEnumConstants();
            String upperValue = normalized.toUpperCase(java.util.Locale.ROOT);
            for (Object constant : enumConstants) {
                if (((Enum) constant).name().equals(upperValue)) {
                    return constant;
                }
            }
            throw invalidValue(key, value, targetType);
        }
        throw new IllegalArgumentException(
                "Unsupported @RustProperty type " + targetType.getName() + " for '" + key + "'"
        );
    }

    private static IllegalArgumentException invalidValue(String key, String value, Class<?> targetType) {
        return new IllegalArgumentException(
                "Property '" + key + "' value '" + value + "' is not a valid " + targetType.getSimpleName()
        );
    }
}
