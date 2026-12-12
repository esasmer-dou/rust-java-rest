package com.reactor.rust.bridge;

import com.reactor.rust.exception.BadRequestException;
import com.reactor.rust.exception.ValidationException;
import com.reactor.rust.util.RequestValueMap;
import com.reactor.rust.util.UrlCodec;
import com.reactor.rust.validation.DTOValidator;
import com.reactor.rust.validation.ValidationResult;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * Startup-compiled invocation plan for annotated handlers.
 *
 * <p>This is not bytecode generation. It removes per-request parameter-type
 * branching by compiling each annotated parameter into a resolver once at startup.
 * Real annotation-processor generated invokers can later replace this SPI without
 * changing handler APIs.</p>
 */
final class CompiledRouteInvoker {

    private final MethodHandle handle;
    private final MethodHandle exactHandle;
    private final Object bean;
    private final GeneratedRouteInvoker generatedInvoker;
    private final ArgumentResolver[] resolvers;

    private CompiledRouteInvoker(
            MethodHandle handle,
            Object bean,
            GeneratedRouteInvoker generatedInvoker,
            ArgumentResolver[] resolvers) {
        this.handle = handle;
        this.exactHandle = generatedInvoker == null ? adaptExactHandle(handle, resolvers.length) : null;
        this.bean = bean;
        this.generatedInvoker = generatedInvoker;
        this.resolvers = resolvers;
    }

    static CompiledRouteInvoker compile(
            MethodHandle handle,
            MethodMetadata metadata,
            Object bean,
            GeneratedRouteInvoker generatedInvoker) {
        MethodMetadata.ParamInfo[] infos = metadata.paramInfos;
        ArgumentResolver[] resolvers = new ArgumentResolver[infos.length];
        for (int i = 0; i < infos.length; i++) {
            resolvers[i] = resolverFor(infos[i], metadata.isAsync);
        }
        if (generatedInvoker != null && generatedInvoker.arity() != resolvers.length) {
            throw new IllegalStateException("Generated route invoker arity mismatch");
        }
        return new CompiledRouteInvoker(handle, bean, generatedInvoker, resolvers);
    }

    int arity() {
        return resolvers.length;
    }

    boolean usesExactAdapter() {
        return generatedInvoker != null || exactHandle != null;
    }

    boolean usesGeneratedInvoker() {
        return generatedInvoker != null;
    }

    boolean acceptsSingleRawValue() {
        return resolvers.length == 1 && resolvers[0] instanceof SingleValueResolver;
    }

    Object invokeSingleRawValue(String value) throws Throwable {
        if (!acceptsSingleRawValue()) {
            throw new IllegalStateException("Single raw value fast path is not supported for this route");
        }
        SingleValueResolver resolver = (SingleValueResolver) resolvers[0];
        return invokeResolved(resolver.value(value));
    }

    Object invokeInt(int value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeInt(bean, value) : invokeResolved(value);
    }

    Object invokeLong(long value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeLong(bean, value) : invokeResolved(value);
    }

    Object invokeBoolean(boolean value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeBoolean(bean, value) : invokeResolved(value);
    }

    Object invokeDouble(double value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeDouble(bean, value) : invokeResolved(value);
    }

    Object invokeShort(short value) throws Throwable {
        return generatedInvoker != null ? generatedInvoker.invokeShort(bean, value) : invokeResolved(value);
    }

    Object invoke(byte[] body, RequestValueMap params, RequestValueMap headers) throws Throwable {
        return invoke(body, params, params, headers);
    }

    Object invoke(byte[] body, RequestValueMap params, RequestValueMap queryParams,
            RequestValueMap headers) throws Throwable {
        return switch (resolvers.length) {
            case 0 -> invokeNoArgs();
            case 1 -> invoke1(body, params, queryParams, headers);
            case 2 -> invoke2(body, params, queryParams, headers);
            case 3 -> invoke3(body, params, queryParams, headers);
            case 4 -> invoke4(body, params, queryParams, headers);
            case 5 -> invoke5(body, params, queryParams, headers);
            case 6 -> invoke6(body, params, queryParams, headers);
            case 7 -> invoke7(body, params, queryParams, headers);
            case 8 -> invoke8(body, params, queryParams, headers);
            default -> throw new IllegalStateException("Unsupported annotated parameter count: " + resolvers.length);
        };
    }

    // Keep the array-body dispatch entry compact for OpenJ9 inlining, mirroring invokeDirect1..8.
    private Object invoke1(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(resolvers[0].resolve(body, params, queryParams, headers));
    }

    private Object invoke2(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers));
    }

    private Object invoke3(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers));
    }

    private Object invoke4(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers));
    }

    private Object invoke5(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers),
                resolvers[4].resolve(body, params, queryParams, headers));
    }

    private Object invoke6(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers),
                resolvers[4].resolve(body, params, queryParams, headers),
                resolvers[5].resolve(body, params, queryParams, headers));
    }

    private Object invoke7(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers),
                resolvers[4].resolve(body, params, queryParams, headers),
                resolvers[5].resolve(body, params, queryParams, headers),
                resolvers[6].resolve(body, params, queryParams, headers));
    }

    private Object invoke8(byte[] body, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolve(body, params, queryParams, headers),
                resolvers[1].resolve(body, params, queryParams, headers),
                resolvers[2].resolve(body, params, queryParams, headers),
                resolvers[3].resolve(body, params, queryParams, headers),
                resolvers[4].resolve(body, params, queryParams, headers),
                resolvers[5].resolve(body, params, queryParams, headers),
                resolvers[6].resolve(body, params, queryParams, headers),
                resolvers[7].resolve(body, params, queryParams, headers));
    }

    Object invokeDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) throws Throwable {
        return invokeDirect(body, bodyLen, params, params, headers);
    }

    Object invokeDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap queryParams,
            RequestValueMap headers) throws Throwable {
        return switch (resolvers.length) {
            case 0 -> invokeNoArgs();
            case 1 -> invokeDirect1(body, bodyLen, params, queryParams, headers);
            case 2 -> invokeDirect2(body, bodyLen, params, queryParams, headers);
            case 3 -> invokeDirect3(body, bodyLen, params, queryParams, headers);
            case 4 -> invokeDirect4(body, bodyLen, params, queryParams, headers);
            case 5 -> invokeDirect5(body, bodyLen, params, queryParams, headers);
            case 6 -> invokeDirect6(body, bodyLen, params, queryParams, headers);
            case 7 -> invokeDirect7(body, bodyLen, params, queryParams, headers);
            case 8 -> invokeDirect8(body, bodyLen, params, queryParams, headers);
            default -> throw new IllegalStateException("Unsupported annotated parameter count: " + resolvers.length);
        };
    }

    // Keep the direct entry small without retained strategies or request argument arrays.
    private Object invokeDirect1(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect2(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect3(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect4(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect5(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[4].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect6(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[4].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[5].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect7(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[4].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[5].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[6].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    private Object invokeDirect8(ByteBuffer body, int bodyLen, RequestValueMap params,
            RequestValueMap queryParams, RequestValueMap headers) throws Throwable {
        return invokeResolved(
                resolvers[0].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[1].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[2].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[3].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[4].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[5].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[6].resolveDirect(body, bodyLen, params, queryParams, headers),
                resolvers[7].resolveDirect(body, bodyLen, params, queryParams, headers));
    }

    Object invokeNoArgs() throws Throwable {
        if (resolvers.length != 0) {
            throw new IllegalStateException("No-argument invocation requires a zero-argument route");
        }
        if (generatedInvoker != null) {
            return generatedInvoker.invoke0(bean);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact();
        }
        return handle.invoke();
    }

    private Object invokeResolved(Object arg0) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke1(bean, arg0);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0);
        }
        return handle.invoke(arg0);
    }

    private Object invokeResolved(Object arg0, Object arg1) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke2(bean, arg0, arg1);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1);
        }
        return handle.invoke(arg0, arg1);
    }

    private Object invokeResolved(Object arg0, Object arg1, Object arg2) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke3(bean, arg0, arg1, arg2);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2);
        }
        return handle.invoke(arg0, arg1, arg2);
    }

    private Object invokeResolved(Object arg0, Object arg1, Object arg2, Object arg3) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke4(bean, arg0, arg1, arg2, arg3);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3);
        }
        return handle.invoke(arg0, arg1, arg2, arg3);
    }

    private Object invokeResolved(Object arg0, Object arg1, Object arg2, Object arg3, Object arg4) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke5(bean, arg0, arg1, arg2, arg3, arg4);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3, arg4);
        }
        return handle.invoke(arg0, arg1, arg2, arg3, arg4);
    }

    private Object invokeResolved(
            Object arg0,
            Object arg1,
            Object arg2,
            Object arg3,
            Object arg4,
            Object arg5
    ) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke6(bean, arg0, arg1, arg2, arg3, arg4, arg5);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3, arg4, arg5);
        }
        return handle.invoke(arg0, arg1, arg2, arg3, arg4, arg5);
    }

    private Object invokeResolved(
            Object arg0,
            Object arg1,
            Object arg2,
            Object arg3,
            Object arg4,
            Object arg5,
            Object arg6
    ) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke7(bean, arg0, arg1, arg2, arg3, arg4, arg5, arg6);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3, arg4, arg5, arg6);
        }
        return handle.invoke(arg0, arg1, arg2, arg3, arg4, arg5, arg6);
    }

    private Object invokeResolved(
            Object arg0,
            Object arg1,
            Object arg2,
            Object arg3,
            Object arg4,
            Object arg5,
            Object arg6,
            Object arg7
    ) throws Throwable {
        if (generatedInvoker != null) {
            return generatedInvoker.invoke8(bean, arg0, arg1, arg2, arg3, arg4, arg5, arg6, arg7);
        }
        if (exactHandle != null) {
            return (Object) exactHandle.invokeExact(arg0, arg1, arg2, arg3, arg4, arg5, arg6, arg7);
        }
        return handle.invoke(arg0, arg1, arg2, arg3, arg4, arg5, arg6, arg7);
    }

    private static MethodHandle adaptExactHandle(MethodHandle handle, int arity) {
        try {
            Class<?>[] params = new Class<?>[arity];
            for (int i = 0; i < arity; i++) {
                params[i] = Object.class;
            }
            return handle.asType(MethodType.methodType(Object.class, params));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static ArgumentResolver resolverFor(MethodMetadata.ParamInfo info, boolean asynchronous) {
        return switch (info.paramType) {
            case PATH_VARIABLE ->
                    new ParamResolver(info.name, converterFor(info.type), info.defaultValue, info.required, false);
            case REQUEST_PARAM ->
                    new ParamResolver(info.name, converterFor(info.type), info.defaultValue, info.required, true);
            case HEADER_PARAM ->
                    new HeaderResolver(
                            info.name.toLowerCase(Locale.ROOT),
                            converterFor(info.type),
                            info.defaultValue,
                            info.required
                    );
            case COOKIE_VALUE ->
                    new CookieResolver(info.name, converterFor(info.type), info.defaultValue, info.required);
            case REQUEST_BODY -> info.validate
                    ? new ValidatingBodyResolver(new BodyResolver(
                            info.type, info.required, info.maxRetainedBytes, !asynchronous))
                    : new BodyResolver(info.type, info.required, info.maxRetainedBytes, !asynchronous);
            case LEGACY_BUFFER -> NullResolver.INSTANCE;
            case LEGACY_INT -> ZeroIntResolver.INSTANCE;
            default -> NullResolver.INSTANCE;
        };
    }

    private interface ArgumentResolver {
        Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers);

        Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers);

        default Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return resolve(body, params, headers);
        }

        default Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return resolveDirect(body, bodyLen, params, headers);
        }
    }

    private interface SingleValueResolver {
        Object value(String rawValue);
    }

    private interface ValueConverter {
        Object convert(String value);
    }

    private record ParamResolver(
            String name, ValueConverter converter, String defaultValue, boolean required, boolean query)
            implements ArgumentResolver, SingleValueResolver {
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return value(query ? queryParams : params);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return value(query ? queryParams : params);
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return value(params);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return value(params);
        }

        private Object value(RequestValueMap params) {
            String value = params.get(name);
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Parameter '" + name + "' is required");
            }
            return converter.convert(value);
        }

        @Override
        public Object value(String rawValue) {
            String value = rawValue;
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Parameter '" + name + "' is required");
            }
            return converter.convert(value);
        }
    }

    private record HeaderResolver(String name, ValueConverter converter, String defaultValue, boolean required)
            implements ArgumentResolver, SingleValueResolver {
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return value(headers);
        }

        private Object value(RequestValueMap headers) {
            String value = headers.get(name);
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Header '" + name + "' is required");
            }
            return converter.convert(value);
        }

        @Override
        public Object value(String rawValue) {
            String value = rawValue;
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Header '" + name + "' is required");
            }
            return converter.convert(value);
        }
    }

    private record CookieResolver(String name, ValueConverter converter, String defaultValue, boolean required)
            implements ArgumentResolver, SingleValueResolver {
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return value(headers);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return value(headers);
        }

        private Object value(RequestValueMap headers) {
            String value = findCookieValue(headers.get("cookie"), name);
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Cookie '" + name + "' is required");
            }
            return converter.convert(value);
        }

        @Override
        public Object value(String rawValue) {
            String value = findCookieValue(rawValue, name);
            if (value == null && defaultValue != null) {
                value = defaultValue;
            }
            if (value == null && required) {
                throw new BadRequestException("Cookie '" + name + "' is required");
            }
            return converter.convert(value);
        }
    }

    private record BodyResolver(
            Class<?> targetType, boolean required, int maxRetainedBytes, boolean allowBorrow)
            implements ArgumentResolver {
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return RequestBodyBinding.resolve(body, targetType, required, maxRetainedBytes);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return RequestBodyBinding.resolveDirect(
                    body, bodyLen, targetType, required, maxRetainedBytes, allowBorrow);
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return RequestBodyBinding.resolve(body, targetType, required, maxRetainedBytes);
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return RequestBodyBinding.resolveDirect(
                    body, bodyLen, targetType, required, maxRetainedBytes, allowBorrow);
        }
    }

    private record ValidatingBodyResolver(BodyResolver delegate) implements ArgumentResolver {
        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return validate(delegate.resolve(body, params, queryParams, headers));
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return validate(delegate.resolveDirect(body, bodyLen, params, queryParams, headers));
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return validate(delegate.resolve(body, params, headers));
        }

        @Override
        public Object resolveDirect(
                ByteBuffer body,
                int bodyLen,
                RequestValueMap params,
                RequestValueMap headers) {
            return validate(delegate.resolveDirect(body, bodyLen, params, headers));
        }

        private static Object validate(Object value) {
            if (value == null) {
                return null;
            }
            ValidationResult result = DTOValidator.getInstance().validate(value);
            if (result.hasErrors()) {
                throw new ValidationException(result);
            }
            return value;
        }
    }

    private enum NullResolver implements ArgumentResolver {
        INSTANCE;

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return null;
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return null;
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return null;
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return null;
        }
    }

    private enum ZeroIntResolver implements ArgumentResolver {
        INSTANCE;

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap queryParams,
                RequestValueMap headers) {
            return 0;
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params,
                RequestValueMap queryParams, RequestValueMap headers) {
            return 0;
        }

        @Override
        public Object resolve(byte[] body, RequestValueMap params, RequestValueMap headers) {
            return 0;
        }

        @Override
        public Object resolveDirect(ByteBuffer body, int bodyLen, RequestValueMap params, RequestValueMap headers) {
            return 0;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ValueConverter converterFor(Class<?> targetType) {
        if (targetType == String.class) {
            return StringConverter.INSTANCE;
        }
        if (targetType == int.class || targetType == Integer.class) {
            return IntConverter.INSTANCE;
        }
        if (targetType == long.class || targetType == Long.class) {
            return LongConverter.INSTANCE;
        }
        if (targetType == short.class || targetType == Short.class) {
            return ShortConverter.INSTANCE;
        }
        if (targetType == double.class || targetType == Double.class) {
            return DoubleConverter.INSTANCE;
        }
        if (targetType == boolean.class || targetType == Boolean.class) {
            return BooleanConverter.INSTANCE;
        }
        if (targetType.isEnum()) {
            return new EnumConverter((Class<? extends Enum>) targetType);
        }

        return StringConverter.INSTANCE;
    }

    private enum StringConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            return value;
        }
    }

    private enum IntConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) return null;
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                throw invalidNumber("integer", e);
            }
        }
    }

    private enum LongConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) return null;
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                throw invalidNumber("long", e);
            }
        }
    }

    private enum ShortConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) return null;
            try {
                return Short.parseShort(value);
            } catch (NumberFormatException e) {
                throw invalidNumber("short", e);
            }
        }
    }

    private enum DoubleConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) return null;
            try {
                return Double.parseDouble(value);
            } catch (NumberFormatException e) {
                throw invalidNumber("double", e);
            }
        }
    }

    private enum BooleanConverter implements ValueConverter {
        INSTANCE;

        @Override
        public Object convert(String value) {
            if (value == null) {
                return null;
            }
            if ("true".equalsIgnoreCase(value)) {
                return true;
            }
            if ("false".equalsIgnoreCase(value)) {
                return false;
            }
            throw new BadRequestException("Invalid boolean parameter");
        }
    }

    private static final class EnumConverter implements ValueConverter {
        private final Class<? extends Enum> enumType;
        private final Enum<?>[] constants;
        private final String[] names;

        private EnumConverter(Class<? extends Enum> enumType) {
            this.enumType = enumType;
            this.constants = enumType.getEnumConstants();
            this.names = new String[constants.length];
            for (int i = 0; i < constants.length; i++) {
                names[i] = constants[i].name();
            }
        }

        @Override
        public Object convert(String value) {
            if (value == null) {
                return null;
            }
            for (int i = 0; i < names.length; i++) {
                if (names[i].equalsIgnoreCase(value)) {
                    return constants[i];
                }
            }
            throw new BadRequestException("Invalid " + enumType.getSimpleName() + " parameter");
        }
    }

    private static BadRequestException invalidNumber(String type, NumberFormatException e) {
        return new BadRequestException("Invalid " + type + " parameter", e);
    }

    private static String findCookieValue(String cookieHeader, String name) {
        if (cookieHeader == null || cookieHeader.isEmpty() || name == null || name.isEmpty()) {
            return null;
        }

        int start = 0;
        int len = cookieHeader.length();
        while (start < len) {
            while (start < len && (cookieHeader.charAt(start) == ' ' || cookieHeader.charAt(start) == '\t'
                    || cookieHeader.charAt(start) == ';')) {
                start++;
            }
            if (start >= len) {
                break;
            }
            int end = cookieHeader.indexOf(';', start);
            if (end < 0) {
                end = len;
            }
            int eqIdx = cookieHeader.indexOf('=', start);
            if (eqIdx > start && eqIdx < end) {
                int nameEnd = eqIdx;
                while (nameEnd > start && cookieHeader.charAt(nameEnd - 1) <= ' ') {
                    nameEnd--;
                }
                if (cookieNameMatches(cookieHeader, start, nameEnd, name)) {
                    int valStart = eqIdx + 1;
                    int valEnd = end;
                    while (valStart < valEnd && cookieHeader.charAt(valStart) <= ' ') {
                        valStart++;
                    }
                    while (valEnd > valStart && cookieHeader.charAt(valEnd - 1) <= ' ') {
                        valEnd--;
                    }
                    return UrlCodec.decodeComponent(cookieHeader.substring(valStart, valEnd), false);
                }
            }
            start = end + 1;
        }
        return null;
    }

    private static boolean cookieNameMatches(String header, int start, int end, String target) {
        int nameLen = end - start;
        boolean hasPercent = false;
        for (int i = start; i < end; i++) {
            if (header.charAt(i) == '%') {
                hasPercent = true;
                break;
            }
        }
        if (!hasPercent) {
            return nameLen == target.length() && header.regionMatches(start, target, 0, nameLen);
        }
        return target.equals(UrlCodec.decodeComponent(header.substring(start, end), false));
    }
}
