package com.reactor.rust.bridge;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cached metadata for handler methods.
 * Pre-computed at startup to avoid runtime reflection overhead.
 * Startup analysis is cached so request handling does not repeat annotation lookup.
 */
public final class MethodMetadata {

    private static final ConcurrentHashMap<Method, MethodMetadata> CACHE =
        new ConcurrentHashMap<>(256);

    // Pre-computed method properties
    public final boolean usesAnnotatedParams;
    public final boolean returnsResponseEntity;
    public final boolean isAsync;
    public final int customResponseStatus;
    public final Class<?> requestType;
    public final Class<?> responseType;
    public final boolean needsPathParams;
    public final boolean needsQueryParams;
    public final boolean needsHeaders;
    public final boolean needsBody;
    public final boolean scopedNativeDecode;
    public final boolean needsCookies;
    public final String[] pathParamNames;
    public final String[] queryParamNames;
    public final String[] headerNames;

    // Pre-computed parameter info for annotation-based resolution
    public final ParamInfo[] paramInfos;

    /**
     * Parameter information - pre-computed at startup.
     */
    public static final class ParamInfo {
        public final int index;
        public final Class<?> type;
        public final ParamType paramType;
        public final String name;
        public final boolean required;
        public final String defaultValue;
        public final boolean validate;
        public final int maxRetainedBytes;
        public final boolean scopedNativeDecode;

        public ParamInfo(int index, Class<?> type, ParamType paramType,
                        String name, boolean required, String defaultValue, boolean validate) {
            this(index, type, paramType, name, required, defaultValue, validate, 0);
        }

        public ParamInfo(int index, Class<?> type, ParamType paramType,
                        String name, boolean required, String defaultValue, boolean validate,
                        int maxRetainedBytes) {
            this(index, type, paramType, name, required, defaultValue, validate, maxRetainedBytes, false);
        }

        public ParamInfo(int index, Class<?> type, ParamType paramType,
                        String name, boolean required, String defaultValue, boolean validate,
                        int maxRetainedBytes, boolean scopedNativeDecode) {
            this.index = index;
            this.type = type;
            this.paramType = paramType;
            this.name = name;
            this.required = required;
            this.defaultValue = defaultValue;
            this.validate = validate;
            this.maxRetainedBytes = maxRetainedBytes;
            this.scopedNativeDecode = scopedNativeDecode;
        }
    }

    /**
     * Parameter type enumeration.
     */
    public enum ParamType {
        PATH_VARIABLE,
        REQUEST_PARAM,
        HEADER_PARAM,
        REQUEST_BODY,
        COOKIE_VALUE,
        LEGACY_BUFFER,
        LEGACY_INT,
        UNKNOWN
    }

    private MethodMetadata(Method method, Class<?> requestType, Class<?> responseType) {
        this.requestType = requestType;
        this.responseType = responseType;

        // Analyze parameters once at startup
        Parameter[] params = method.getParameters();
        this.paramInfos = new ParamInfo[params.length];
        boolean hasAnnotations = false;
        boolean pathParams = false;
        boolean queryParams = false;
        boolean headers = false;
        boolean body = false;
        boolean cookies = false;

        for (int i = 0; i < params.length; i++) {
            Parameter param = params[i];
            ParamInfo info = analyzeParameter(param, i);
            this.paramInfos[i] = info;
            if (info.paramType != ParamType.UNKNOWN &&
                info.paramType != ParamType.LEGACY_BUFFER &&
                info.paramType != ParamType.LEGACY_INT) {
                hasAnnotations = true;
            }

            switch (info.paramType) {
                case PATH_VARIABLE -> pathParams = true;
                case REQUEST_PARAM -> queryParams = true;
                case HEADER_PARAM -> headers = true;
                case REQUEST_BODY -> body = true;
                case COOKIE_VALUE -> {
                    headers = true;
                    cookies = true;
                }
                default -> {
                }
            }
        }

        this.usesAnnotatedParams = hasAnnotations;
        this.needsPathParams = pathParams;
        this.needsQueryParams = queryParams;
        this.needsHeaders = headers;
        this.needsBody = body;
        this.needsCookies = cookies;
        this.pathParamNames = collectNames(this.paramInfos, ParamType.PATH_VARIABLE);
        this.queryParamNames = collectNames(this.paramInfos, ParamType.REQUEST_PARAM);
        this.headerNames = collectHeaderNames(this.paramInfos);

        // Check return type once
        this.returnsResponseEntity = com.reactor.rust.http.ResponseEntity.class
            .isAssignableFrom(method.getReturnType());
        this.isAsync = java.util.concurrent.CompletionStage.class
            .isAssignableFrom(method.getReturnType());
        int bodyCount = 0;
        boolean scopedDecode = false;
        for (ParamInfo info : this.paramInfos) {
            if (info.paramType == ParamType.REQUEST_BODY) bodyCount++;
            scopedDecode |= info.scopedNativeDecode;
        }
        if (scopedDecode && (!this.isAsync || bodyCount != 1)) {
            throw new IllegalArgumentException("scopedNativeDecode requires a CompletionStage route with exactly one DTO body");
        }
        this.scopedNativeDecode = scopedDecode;

        // Check for @ResponseStatus annotation
        com.reactor.rust.annotations.ResponseStatus responseStatus =
            method.getAnnotation(com.reactor.rust.annotations.ResponseStatus.class);
        this.customResponseStatus = responseStatus != null ? responseStatus.value() : 200;
    }

    private static ParamInfo analyzeParameter(Parameter param, int index) {
        Class<?> type = param.getType();

        // Check @PathVariable
        com.reactor.rust.annotations.PathVariable pathVariable =
            param.getAnnotation(com.reactor.rust.annotations.PathVariable.class);
        if (pathVariable != null) {
            return new ParamInfo(index, type, ParamType.PATH_VARIABLE,
                pathVariable.value(), true, null, false);
        }

        // Check @RequestParam
        com.reactor.rust.annotations.RequestParam requestParam =
            param.getAnnotation(com.reactor.rust.annotations.RequestParam.class);
        if (requestParam != null) {
            return new ParamInfo(index, type, ParamType.REQUEST_PARAM,
                requestParam.value(), requestParam.required(),
                requestParam.defaultValue().isEmpty() ? null : requestParam.defaultValue(), false);
        }

        // Check @HeaderParam
        com.reactor.rust.annotations.HeaderParam headerParam =
            param.getAnnotation(com.reactor.rust.annotations.HeaderParam.class);
        if (headerParam != null) {
            return new ParamInfo(index, type, ParamType.HEADER_PARAM,
                headerParam.value().toLowerCase(Locale.ROOT), headerParam.required(),
                headerParam.defaultValue().isEmpty() ? null : headerParam.defaultValue(), false);
        }

        // Check @RequestBody
        com.reactor.rust.annotations.RequestBody requestBody =
            param.getAnnotation(com.reactor.rust.annotations.RequestBody.class);
        if (requestBody != null) {
            RequestBodyBinding.validateOptions(type, requestBody.maxRetainedBytes());
            if (requestBody.scopedNativeDecode()) RequestBodyBinding.validateScopedDto(type);
            return new ParamInfo(index, type, ParamType.REQUEST_BODY,
                null, requestBody.required(), null,
                param.isAnnotationPresent(com.reactor.rust.annotations.Valid.class),
                requestBody.maxRetainedBytes(), requestBody.scopedNativeDecode());
        }

        // Check @CookieValue
        com.reactor.rust.annotations.CookieValue cookieValue =
            param.getAnnotation(com.reactor.rust.annotations.CookieValue.class);
        if (cookieValue != null) {
            return new ParamInfo(index, type, ParamType.COOKIE_VALUE,
                cookieValue.value(), cookieValue.required(),
                cookieValue.defaultValue().isEmpty() ? null : cookieValue.defaultValue(), false);
        }

        // Legacy types
        if (type == java.nio.ByteBuffer.class) {
            return new ParamInfo(index, type, ParamType.LEGACY_BUFFER, null, false, null, false);
        }
        if (type == int.class || type == Integer.class) {
            return new ParamInfo(index, type, ParamType.LEGACY_INT, null, false, null, false);
        }

        return new ParamInfo(index, type, ParamType.UNKNOWN, null, false, null, false);
    }

    private static String[] collectNames(ParamInfo[] infos, ParamType type) {
        ArrayList<String> names = new ArrayList<>(infos.length);
        for (ParamInfo info : infos) {
            if (info.paramType == type && info.name != null && !info.name.isEmpty()) {
                addUnique(names, info.name);
            }
        }
        return names.toArray(new String[0]);
    }

    private static String[] collectHeaderNames(ParamInfo[] infos) {
        ArrayList<String> names = new ArrayList<>(infos.length);
        for (ParamInfo info : infos) {
            if (info.paramType == ParamType.HEADER_PARAM && info.name != null && !info.name.isEmpty()) {
                addUnique(names, info.name.toLowerCase(Locale.ROOT));
            } else if (info.paramType == ParamType.COOKIE_VALUE) {
                addUnique(names, "cookie");
            }
        }
        return names.toArray(new String[0]);
    }

    private static void addUnique(ArrayList<String> names, String name) {
        for (String existing : names) {
            if (existing.equals(name)) {
                return;
            }
        }
        names.add(name);
    }

    /**
     * Get or create cached metadata for a method.
     * Thread-safe via ConcurrentHashMap.
     */
    public static MethodMetadata getOrCreate(Method method, Class<?> requestType, Class<?> responseType) {
        MethodMetadata existing = CACHE.get(method);
        if (existing != null) {
            return existing;
        }
        MethodMetadata created = new MethodMetadata(method, requestType, responseType);
        MethodMetadata raced = CACHE.putIfAbsent(method, created);
        return raced != null ? raced : created;
    }

    /**
     * Get cached metadata if exists.
     */
    public static MethodMetadata get(Method method) {
        return CACHE.get(method);
    }

    /**
     * Clear the cache (for testing).
     */
    public static void clearCache() {
        CACHE.clear();
    }

    /**
     * Get cache size (for debugging).
     */
    public static int getCacheSize() {
        return CACHE.size();
    }
}
