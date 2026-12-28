package com.reactor.rust.bridge;

import com.reactor.rust.annotations.ResponseStatus;
import com.reactor.rust.annotations.ContentType;
import com.reactor.rust.annotations.DirectPathBoolean;
import com.reactor.rust.annotations.DirectPathDouble;
import com.reactor.rust.annotations.DirectPathInt;
import com.reactor.rust.annotations.DirectPathLong;
import com.reactor.rust.annotations.DirectPathShort;
import com.reactor.rust.annotations.DirectQueryBoolean;
import com.reactor.rust.annotations.DirectQueryDouble;
import com.reactor.rust.annotations.DirectQueryInt;
import com.reactor.rust.annotations.DirectQueryLong;
import com.reactor.rust.annotations.DirectQueryShort;
import com.reactor.rust.async.AsyncHandlerExecutor;
import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.exception.BadRequestException;
import com.reactor.rust.exception.HttpErrorMapper;
import com.reactor.rust.exception.ExceptionHandlerRegistry;
import com.reactor.rust.http.DirectJsonResponse;
import com.reactor.rust.http.FileResponse;
import com.reactor.rust.http.SseEmitter;
import com.reactor.rust.http.JsonProducerResponse;
import com.reactor.rust.http.MediaType;
import com.reactor.rust.http.RawResponse;
import com.reactor.rust.http.ResponseEntity;
import com.reactor.rust.json.DslJsonService;
import com.reactor.rust.json.DirectJsonWriter;
import com.reactor.rust.json.DirectJsonWriterRegistry;
import com.reactor.rust.json.DirectJsonWriters;
import com.reactor.rust.json.JsonBodyProducer;
import com.reactor.rust.json.JsonBufferWriter;
import com.reactor.rust.json.ManagedJsonBodyProducer;
import com.reactor.rust.logging.FrameworkLogger;
import com.reactor.rust.util.RequestValueMap;
import com.reactor.rust.util.UrlCodec;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Optimized handler registry with:
 * - MethodMetadata cache (zero runtime annotation lookup)
 * - RequestValueMap for parameter resolution (O(1) lookup)
 * - Bounded, request-owned async response buffer pool
 * - Exact MethodHandle invocation for common signatures
 */
public class HandlerRegistry {

    private static volatile HandlerRegistry active;
    private volatile boolean bufferedResultRetryEnabled;
    private static final int BUFFERED_RESULT_RETRY_FLAG = 1 << 30;
    private static final ThreadLocal<BufferedResultRetry> BUFFERED_RESULT_RETRY = new ThreadLocal<>();

    private static final class BufferedResultRetry {
        HandlerRegistry registry;
        HandlerDescriptor descriptor;
        Object result;
        int kind;

        void clear() {
            registry = null;
            descriptor = null;
            result = null;
        }
    }

    boolean enableBufferedResultRetry(int protocol) {
        if (protocol != 1) {
            return false;
        }
        bufferedResultRetryEnabled = true;
        return true;
    }

    // Only an insufficient-buffer response allocates a slot. It holds the existing
    // result, not another body copy, until the same attached JNI worker resumes it.
    private int retainBufferedResult(
            int written, HandlerDescriptor descriptor, Object result, int kind) {
        if (written >= 0 || !bufferedResultRetryEnabled || written <= -BUFFERED_RESULT_RETRY_FLAG
                || result instanceof Integer
                || result instanceof Optional<?> optional && optional.orElse(null) instanceof Integer) {
            if (written < 0 && closeManagedBody(result) && !bufferedResultRetryEnabled) {
                throw new IllegalStateException("Owned JSON body overflow requires native buffered-result retry protocol 1");
            }
            return written;
        }
        BufferedResultRetry retry = BUFFERED_RESULT_RETRY.get();
        if (retry == null) {
            retry = new BufferedResultRetry();
            BUFFERED_RESULT_RETRY.set(retry);
        }
        if (retry.result != null && retry.result != result) closeManagedBody(retry.result);
        retry.registry = this;
        retry.descriptor = descriptor;
        retry.result = result;
        retry.kind = kind;
        return -(-written | BUFFERED_RESULT_RETRY_FLAG);
    }

    int retryBufferedResult(int handlerId, ByteBuffer out, int offset) {
        BufferedResultRetry retry = BUFFERED_RESULT_RETRY.get();
        if (retry == null) {
            throw new IllegalStateException("No pending buffered response");
        }
        HandlerRegistry registry = retry.registry;
        HandlerDescriptor descriptor = retry.descriptor;
        Object result = retry.result;
        int kind = retry.kind;
        retry.clear();
        if (out == null) {
            closeManagedBody(result);
            return 0; // Native abort: release every application object reference.
        }
        if (registry != this || kind != 2 && descriptor != descriptor(handlerId)) {
            closeManagedBody(result);
            throw new IllegalStateException("Buffered response does not belong to this handler");
        }
        try {
            return switch (kind) {
                case 0 -> processDirectResult(descriptor, result, out, offset);
                case 1 -> writeAnnotatedResult(descriptor, result, out, offset);
                case 2 -> writeExceptionHandlerResult(result, out, offset);
                default -> throw new IllegalStateException("Unknown buffered response kind");
            };
        } catch (RuntimeException | Error failure) {
            closeManagedBody(result);
            throw failure;
        }
    }

    private static boolean closeManagedBody(Object result) {
        if (result instanceof Optional<?> optional) result = optional.orElse(null);
        if (result instanceof ResponseEntity<?> entity) result = entity.getBody();
        if (result instanceof JsonProducerResponse response) result = response.producer();
        if (result instanceof RawResponse response) {
            boolean owned = response.ownsNativeResponse();
            response.close();
            return owned;
        }
        if (result instanceof ManagedJsonBodyProducer producer) { producer.close(); return true; }
        return false;
    }

    private ByteBuffer acquireAsyncFrame(Object result) {
        if (result instanceof Optional<?> optional) result = optional.orElse(null);
        if (result instanceof ResponseEntity<?> entity) result = entity.getBody();
        if (result instanceof JsonProducerResponse response) result = response.producer();
        if (result instanceof RawResponse raw) {
            // The body and cached headers already have an exact size; do not serialize to size them.
            long required = (long) RESPONSE_FRAME_HEADER_SIZE + raw.encodedHeadersLength() + raw.getBody().length;
            if (required > MAX_ASYNC_RESPONSE_FRAME_BYTES) {
                throw new IllegalStateException("async response frame too large: " + required);
            }
            return asyncFramePool.acquire(Math.max(initialAsyncFrameBytes, (int) required), true);
        }
        return asyncFramePool.acquire(initialAsyncFrameBytes,
                result instanceof JsonBodyProducer producer && producer.requiresDirectBuffer());
    }

    private static final class CompatibilityHolder {
        private static final HandlerRegistry INSTANCE =
                new HandlerRegistry(ExceptionHandlerRegistry.getInstance());
    }

    private static final int MAX_ASYNC_RESPONSE_FRAME_BYTES = 8 * 1024 * 1024 + 64 * 1024;
    private static final int MAX_BINARY_REQUEST_ENVELOPE_BYTES = 8 * 1024;

    private static final ThreadLocal<BinaryRequestScratch> BINARY_REQUEST_SCRATCH = new ThreadLocal<>() {
        @Override
        protected BinaryRequestScratch initialValue() {
            return new BinaryRequestScratch();
        }
    };

    private static final class BinaryRequestScratch {
        final byte[] buf = new byte[MAX_BINARY_REQUEST_ENVELOPE_BYTES];
        final int[] valOff = new int[MAX_EXACT_ANNOTATED_PARAMS];
        final int[] valLen = new int[MAX_EXACT_ANNOTATED_PARAMS];
        final BinaryArguments binaryArgs = new BinaryArguments(buf, valOff, valLen);
        final RequestGuardContext guardContext = new RequestGuardContext();
        boolean inUse;

        static BinaryRequestScratch borrow() {
            BinaryRequestScratch scratch = BINARY_REQUEST_SCRATCH.get();
            if (scratch.inUse) {
                scratch = new BinaryRequestScratch();
            }
            scratch.inUse = true;
            return scratch;
        }

        void releaseUnguarded() {
            binaryArgs.clear();
            inUse = false;
        }

        void releaseGuarded() {
            guardContext.clearBinary();
            binaryArgs.clear();
            inUse = false;
        }

        void release() {
            releaseGuarded();
        }
    }

    private static final DirectJsonWriter<Object> BUILTIN_STRING_WRITER = new DirectJsonWriter<>() {
        @Override
        public int write(Object value, ByteBuffer out, int offset) {
            return JsonBufferWriter.reusableStaged(out, offset).string((String) value).result();
        }

        @Override
        public int writeFramed(Object value, JsonBufferWriter json, ByteBuffer out, int offset) {
            return json.string((String) value).result();
        }
    };

    private static final ThreadLocal<RequestMaps> REQUEST_MAP_POOL = new ThreadLocal<>() {
        @Override
        protected RequestMaps initialValue() {
            return new RequestMaps();
        }
    };

    private static final class RequestMaps {
        final RequestValueMap params = new RequestValueMap();
        final RequestValueMap headers = new RequestValueMap();
        RequestValueMap query;
        boolean inUse;

        static RequestMaps borrow() {
            RequestMaps maps = REQUEST_MAP_POOL.get();
            // Validation/deserialization can dispatch another route on this same thread.
            // Nested maps are not retained, so the pool cannot grow with recursion depth.
            if (maps.inUse) maps = new RequestMaps();
            maps.inUse = true;
            return maps;
        }

        RequestValueMap queryFor(MethodMetadata metadata) {
            if (!metadata.needsPathParams || !metadata.needsQueryParams) return params;
            if (query == null) query = new RequestValueMap();
            return query;
        }

        void release() {
            params.clear();
            if (query != null) query.clear();
            headers.clear();
            inUse = false;
        }
    }

    // Lazy logger - only logs when DEBUG is true
    private static final boolean DEBUG = Boolean.getBoolean("handler.debug") || FrameworkLogger.isDebugEnabled();
    private static final byte[] RESPONSE_FRAME_MAGIC =
            new byte[] {'R', 'J', 'R', 'S', 'P', 'V', '1', '!'};
    private static final byte[] FILE_RESPONSE_FRAME_MAGIC =
            new byte[] {'R', 'J', 'F', 'I', 'L', 'E', '1', '!'};
    private static final byte[] STATIC_RESPONSE_FRAME_MAGIC =
            new byte[] {'R', 'J', 'S', 'T', 'A', 'T', '1', '!'};
    private static final byte[] STREAM_RESPONSE_FRAME_MAGIC =
            new byte[] {'R', 'J', 'S', 'T', 'R', 'M', '1', '!'};
    private static final int RESPONSE_FRAME_HEADER_SIZE = 18;
    private static final int MAX_FILE_RESPONSE_PATH_BYTES = 4096;
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final int MAX_EXACT_ANNOTATED_PARAMS = 8;
    private static final Object SINGLE_VALUE_FAST_PATH_MISS = new Object();
    private static final byte[] DEFAULT_JSON_CONTENT_TYPE_HEADER =
            ("Content-Type: " + MediaType.APPLICATION_JSON_UTF8 + "\n").getBytes(StandardCharsets.UTF_8);
    private static final byte[] PROBLEM_JSON_CONTENT_TYPE_HEADER =
            ("Content-Type: " + MediaType.APPLICATION_PROBLEM_JSON_UTF8 + "\n")
                    .getBytes(StandardCharsets.UTF_8);
    private static final byte[] OPTIONAL_NOT_FOUND_BODY =
            "{\"type\":\"about:blank\",\"title\":\"Not Found\",\"status\":404}"
                    .getBytes(StandardCharsets.UTF_8);
    private static final boolean DIRECT_JSON_WRITER_ENABLED = PropertiesLoader.getBoolean(
            "reactor.rust.json.direct-writer-enabled",
            true);

    public static HandlerRegistry getInstance() {
        HandlerRegistry current = active;
        return current != null ? current : CompatibilityHolder.INSTANCE;
    }

    public static HandlerRegistry create(ExceptionHandlerRegistry exceptionHandlers) {
        return new HandlerRegistry(exceptionHandlers);
    }

    public static void activate(HandlerRegistry registry) {
        active = java.util.Objects.requireNonNull(registry, "registry");
    }

    public static void deactivate(HandlerRegistry registry) {
        if (active == registry) {
            active = null;
        }
    }

    private final ArrayList<HandlerDescriptor> buildingHandlers = new ArrayList<>();
    private final ArrayList<Object> buildingHandlerBeans = new ArrayList<>();
    private volatile HandlerDescriptor[] frozenHandlers;
    private volatile List<Object> frozenHandlerBeans;
    private final AtomicInteger idGenerator = new AtomicInteger(1);
    private final ExceptionHandlerRegistry exceptionHandlers;
    private final int initialAsyncFrameBytes;
    private final AsyncFrameBufferPool asyncFramePool;
    private volatile AsyncHandlerExecutor asyncExecutor;

    enum ResponseKind {
        RAW,
        RESPONSE_ENTITY,
        DIRECT_JSON,
        JSON_PRODUCER_RESPONSE,
        JSON_BODY_PRODUCER,
        FILE,
        STREAM,
        OPTIONAL,
        INTEGER,
        VOID,
        OBJECT,
        OBJECT_OR_PRODUCER,
        DYNAMIC
    }

    public static class HandlerDescriptor {
        public final Object bean;
        public final Method method;
        public final Class<?> requestType;
        public final Class<?> responseType;
        public final MethodHandle handle;
        public final boolean usesAnnotatedParams;
        public final boolean usesDirectBodyBuffer;
        public final boolean usesDirectQueryInt;
        public final boolean usesDirectQueryLong;
        public final boolean usesDirectQueryBoolean;
        public final boolean usesDirectQueryDouble;
        public final boolean usesDirectQueryShort;
        public final boolean usesDirectScalarInt;
        public final boolean usesDirectBodylessOutput;
        public final boolean returnsResponseEntity;
        public final boolean isAsync;
        public final GeneratedPrimitiveBinding generatedPrimitiveBinding;
        public final int customResponseStatus;
        public final byte[] defaultContentTypeHeader;
        final byte[] defaultFramePrefix;
        public final DirectJsonWriter<Object> directResponseWriter;
        final com.dslplatform.json.JsonWriter.WriteObject<Object> dslResponseWriter;
        final Class<?> directWriterExpectedType;
        final boolean directWriterMatchesContainer;
        final ResponseKind responseKind;
        private final boolean directResponseWriterApplicable;
        private RequestGuard guard;
        private final AtomicLong invocationCount = new AtomicLong();

        // Cached metadata for fast parameter resolution
        public final MethodMetadata metadata;
        public final CompiledRouteInvoker compiledInvoker;
        final MethodHandle exactDirectQueryIntHandle;
        final MethodHandle exactDirectQueryLongHandle;
        final MethodHandle exactDirectQueryBooleanHandle;
        final MethodHandle exactDirectQueryDoubleHandle;
        final MethodHandle exactDirectQueryShortHandle;
        final MethodHandle exactDirectBodylessIntHandle;
        final MethodHandle exactScalarIntHandle;

        public HandlerDescriptor(Object bean,
                Method method,
                Class<?> requestType,
                Class<?> responseType,
                MethodHandle handle,
                boolean usesAnnotatedParams,
                boolean usesDirectBodyBuffer,
                boolean usesDirectQueryInt,
                boolean usesDirectQueryLong,
                boolean usesDirectQueryBoolean,
                boolean usesDirectQueryDouble,
                boolean usesDirectQueryShort,
                boolean usesDirectScalarInt,
                boolean usesDirectBodylessOutput,
                boolean returnsResponseEntity,
                boolean isAsync,
                int customResponseStatus,
                byte[] defaultContentTypeHeader) {
            this(bean, method, requestType, responseType, handle, usesAnnotatedParams, usesDirectBodyBuffer,
                    usesDirectQueryInt, usesDirectQueryLong, usesDirectQueryBoolean,
                    usesDirectQueryDouble, usesDirectQueryShort, usesDirectScalarInt,
                    usesDirectBodylessOutput, returnsResponseEntity, isAsync,
                    customResponseStatus, defaultContentTypeHeader,
                    MethodMetadata.getOrCreate(method, requestType, responseType));
        }

        private HandlerDescriptor(Object bean,
                Method method,
                Class<?> requestType,
                Class<?> responseType,
                MethodHandle handle,
                boolean usesAnnotatedParams,
                boolean usesDirectBodyBuffer,
                boolean usesDirectQueryInt,
                boolean usesDirectQueryLong,
                boolean usesDirectQueryBoolean,
                boolean usesDirectQueryDouble,
                boolean usesDirectQueryShort,
                boolean usesDirectScalarInt,
                boolean usesDirectBodylessOutput,
                boolean returnsResponseEntity,
                boolean isAsync,
                int customResponseStatus,
                byte[] defaultContentTypeHeader,
                MethodMetadata metadata) {
            this.bean = bean;
            this.method = method;
            this.requestType = requestType;
            this.responseType = responseType;
            this.handle = handle;
            this.usesAnnotatedParams = usesAnnotatedParams;
            this.usesDirectBodyBuffer = usesDirectBodyBuffer;
            this.usesDirectQueryInt = usesDirectQueryInt;
            this.usesDirectQueryLong = usesDirectQueryLong;
            this.usesDirectQueryBoolean = usesDirectQueryBoolean;
            this.usesDirectQueryDouble = usesDirectQueryDouble;
            this.usesDirectQueryShort = usesDirectQueryShort;
            this.usesDirectScalarInt = usesDirectScalarInt;
            this.usesDirectBodylessOutput = usesDirectBodylessOutput;
            this.returnsResponseEntity = returnsResponseEntity;
            this.isAsync = isAsync;
            this.generatedPrimitiveBinding = GeneratedPrimitiveBindings.find(method);
            this.customResponseStatus = customResponseStatus;
            this.defaultContentTypeHeader =
                    defaultContentTypeHeader != null ? defaultContentTypeHeader : DEFAULT_JSON_CONTENT_TYPE_HEADER;
            this.defaultFramePrefix = JsonBufferWriter.encodeImmutableFramePrefix(
                    customResponseStatus, this.defaultContentTypeHeader);
            this.directResponseWriterApplicable = isDirectResponseWriterApplicable(method, responseType);
            DirectWriterBinding directBinding = resolveDirectResponseWriter(method, responseType, directResponseWriterApplicable);
            this.directResponseWriter = directBinding != null ? directBinding.writer() : null;
            this.directWriterExpectedType = directBinding != null ? directBinding.expectedType() : responseType;
            this.directWriterMatchesContainer = directBinding != null && directBinding.container();
            this.dslResponseWriter = (this.directResponseWriterApplicable
                    && this.directResponseWriter == null
                    && responseType != null
                    && responseType != Object.class
                    && responseType != Void.class
                    && !responseType.isInterface())
                    ? DslJsonService.findWriter(responseType)
                    : null;
            this.responseKind = resolveResponseKind(method, isAsync);
            this.metadata = metadata;
            this.compiledInvoker = CompiledRouteInvoker.compile(
                    handle,
                    metadata,
                    bean,
                    GeneratedRouteInvokers.find(method));
            boolean returnsPrimitiveInt = method != null && method.getReturnType() == int.class && !isAsync;
            this.exactDirectQueryIntHandle = returnsPrimitiveInt && usesDirectQueryInt
                    && !usesDirectScalarInt && this.generatedPrimitiveBinding == null
                    ? adaptExactDirectHandle(handle, MethodType.methodType(int.class, ByteBuffer.class, int.class, int.class))
                    : null;
            this.exactDirectQueryLongHandle = returnsPrimitiveInt && usesDirectQueryLong
                    && this.generatedPrimitiveBinding == null
                    ? adaptExactDirectHandle(handle, MethodType.methodType(int.class, ByteBuffer.class, int.class, long.class))
                    : null;
            this.exactDirectQueryBooleanHandle = returnsPrimitiveInt && usesDirectQueryBoolean
                    && this.generatedPrimitiveBinding == null
                    ? adaptExactDirectHandle(handle, MethodType.methodType(int.class, ByteBuffer.class, int.class, boolean.class))
                    : null;
            this.exactDirectQueryDoubleHandle = returnsPrimitiveInt && usesDirectQueryDouble
                    && this.generatedPrimitiveBinding == null
                    ? adaptExactDirectHandle(handle, MethodType.methodType(int.class, ByteBuffer.class, int.class, double.class))
                    : null;
            this.exactDirectQueryShortHandle = returnsPrimitiveInt && usesDirectQueryShort
                    && this.generatedPrimitiveBinding == null
                    ? adaptExactDirectHandle(handle, MethodType.methodType(int.class, ByteBuffer.class, int.class, short.class))
                    : null;
            this.exactDirectBodylessIntHandle = returnsPrimitiveInt && usesDirectBodylessOutput
                    ? adaptExactDirectHandle(handle, MethodType.methodType(int.class, ByteBuffer.class, int.class))
                    : null;
            this.exactScalarIntHandle = usesDirectScalarInt
                    ? adaptExactDirectHandle(handle, MethodType.methodType(Object.class, int.class))
                    : null;
        }

        private static MethodHandle adaptExactDirectHandle(MethodHandle handle, MethodType targetType) {
            if (handle == null) {
                return null;
            }
            try {
                return handle.asType(targetType);
            } catch (RuntimeException ex) {
                return null;
            }
        }

        void recordInvocation() {
            if (RoutePlanRegistry.getInstance().runtimeMetricsEnabled()) {
                invocationCount.incrementAndGet();
            }
        }

        long invocationCount() {
            return invocationCount.get();
        }

        private static ResponseKind resolveResponseKind(Method method, boolean isAsync) {
            if (method == null) {
                return ResponseKind.DYNAMIC;
            }
            if (!isAsync) {
                return classifyDeclaredType(method.getReturnType());
            }
            Type genericReturn = method.getGenericReturnType();
            if (genericReturn instanceof ParameterizedType pt) {
                Type[] args = pt.getActualTypeArguments();
                if (args.length == 1) {
                    Type inner = args[0];
                    if (inner instanceof Class<?> raw) {
                        return classifyDeclaredType(raw);
                    }
                    if (inner instanceof ParameterizedType innerPt && innerPt.getRawType() instanceof Class<?> raw) {
                        return classifyDeclaredType(raw);
                    }
                }
            }
            return ResponseKind.DYNAMIC;
        }

        private static ResponseKind classifyDeclaredType(Class<?> declared) {
            if (declared == null || declared == Object.class || declared == Number.class || declared.isInterface()) {
                if (declared != null) {
                    if (JsonBodyProducer.class.isAssignableFrom(declared)) {
                        return ResponseKind.JSON_BODY_PRODUCER;
                    }
                    if (java.util.Collection.class.isAssignableFrom(declared)
                            || java.util.Map.class.isAssignableFrom(declared)) {
                        return ResponseKind.OBJECT;
                    }
                }
                return ResponseKind.DYNAMIC;
            }
            if (declared == void.class || declared == Void.class) {
                return ResponseKind.VOID;
            }
            if (declared == RawResponse.class) {
                return ResponseKind.RAW;
            }
            if (ResponseEntity.class.isAssignableFrom(declared)) {
                return ResponseKind.RESPONSE_ENTITY;
            }
            if (declared == DirectJsonResponse.class) {
                return ResponseKind.DIRECT_JSON;
            }
            if (declared == JsonProducerResponse.class) {
                return ResponseKind.JSON_PRODUCER_RESPONSE;
            }
            if (declared == FileResponse.class) {
                return ResponseKind.FILE;
            }
            if (declared == SseEmitter.class) {
                return ResponseKind.STREAM;
            }
            if (declared == Optional.class) {
                return ResponseKind.OPTIONAL;
            }
            if (declared == int.class || declared == Integer.class) {
                return ResponseKind.INTEGER;
            }
            if (FileResponse.class.isAssignableFrom(declared)
                    || SseEmitter.class.isAssignableFrom(declared)
                    || RawResponse.class.isAssignableFrom(declared)
                    || DirectJsonResponse.class.isAssignableFrom(declared)
                    || JsonProducerResponse.class.isAssignableFrom(declared)) {
                return ResponseKind.DYNAMIC;
            }
            if (JsonBodyProducer.class.isAssignableFrom(declared)) {
                return ResponseKind.JSON_BODY_PRODUCER;
            }
            if (declared.isPrimitive() || Modifier.isFinal(declared.getModifiers())) {
                return ResponseKind.OBJECT;
            }
            return ResponseKind.OBJECT_OR_PRODUCER;
        }

        private static boolean isDirectResponseWriterApplicable(Method method, Class<?> responseType) {
            if (responseType == null || responseType == Void.class || responseType == Object.class
                    || responseType == ResponseEntity.class
                    || FileResponse.class.isAssignableFrom(responseType)
                    || SseEmitter.class.isAssignableFrom(responseType)
                    || RawResponse.class.isAssignableFrom(responseType)
                    || DirectJsonResponse.class.isAssignableFrom(responseType)
                    || JsonProducerResponse.class.isAssignableFrom(responseType)
                    || JsonBodyProducer.class.isAssignableFrom(responseType)) {
                return false;
            }
            Class<?> declaredReturnType = method.getReturnType();
            if (declaredReturnType.isPrimitive()
                    || FileResponse.class.isAssignableFrom(declaredReturnType)
                    || SseEmitter.class.isAssignableFrom(declaredReturnType)
                    || RawResponse.class.isAssignableFrom(declaredReturnType)
                    || DirectJsonResponse.class.isAssignableFrom(declaredReturnType)
                    || JsonProducerResponse.class.isAssignableFrom(declaredReturnType)
                    || JsonBodyProducer.class.isAssignableFrom(declaredReturnType)) {
                return false;
            }
            return true;
        }

        private static final class DirectWriterBinding {
            private final DirectJsonWriter<Object> writer;
            private final Class<?> expectedType;
            private final boolean container;

            private DirectWriterBinding(DirectJsonWriter<Object> writer, Class<?> expectedType, boolean container) {
                this.writer = writer;
                this.expectedType = expectedType;
                this.container = container;
            }

            DirectJsonWriter<Object> writer() { return writer; }
            Class<?> expectedType() { return expectedType; }
            boolean container() { return container; }
        }

        @SuppressWarnings("unchecked")
        private static DirectWriterBinding resolveDirectResponseWriter(
                Method method,
                Class<?> responseType,
                boolean applicable) {
            if (!applicable || !DIRECT_JSON_WRITER_ENABLED) {
                return null;
            }
            DirectJsonWriter<Object> exact =
                    (DirectJsonWriter<Object>) DirectJsonWriterRegistry.findWriter(responseType);
            if (exact != null) {
                return new DirectWriterBinding(exact, responseType, false);
            }
            if (responseType != null && responseType.isArray() && !responseType.getComponentType().isPrimitive()) {
                Class<?> elemType = responseType.getComponentType();
                DirectJsonWriter<Object> elemWriter =
                        (DirectJsonWriter<Object>) DirectJsonWriterRegistry.findWriter(elemType);
                DirectJsonWriter<Object> arrWriter = DirectJsonWriters.arrayWriter(elemWriter, elemType);
                if (arrWriter != null) {
                    return new DirectWriterBinding(arrWriter, responseType, false);
                }
            }
            if (method == null) {
                return null;
            }
            Type payloadType = unwrapPayloadGenericType(method.getGenericReturnType());
            if (payloadType instanceof ParameterizedType pt
                    && pt.getRawType() instanceof Class<?> raw
                    && (raw == List.class || java.util.Collection.class.isAssignableFrom(raw))
                    && pt.getActualTypeArguments().length == 1
                    && pt.getActualTypeArguments()[0] instanceof Class<?> elemType) {
                DirectJsonWriter<Object> elemWriter =
                        (DirectJsonWriter<Object>) DirectJsonWriterRegistry.findWriter(elemType);
                DirectJsonWriter<Object> colWriter = DirectJsonWriters.collectionWriter(elemWriter, elemType);
                if (colWriter != null) {
                    return new DirectWriterBinding(colWriter, raw, true);
                }
            } else if (payloadType instanceof Class<?> payloadClass
                    && payloadClass.isArray()
                    && !payloadClass.getComponentType().isPrimitive()) {
                Class<?> elemType = payloadClass.getComponentType();
                DirectJsonWriter<Object> elemWriter =
                        (DirectJsonWriter<Object>) DirectJsonWriterRegistry.findWriter(elemType);
                DirectJsonWriter<Object> arrWriter = DirectJsonWriters.arrayWriter(elemWriter, elemType);
                if (arrWriter != null) {
                    return new DirectWriterBinding(arrWriter, payloadClass, false);
                }
            }
            return null;
        }

        private static Type unwrapPayloadGenericType(Type type) {
            Type current = type;
            for (int depth = 0; depth < 3 && current instanceof ParameterizedType pt; depth++) {
                if (!(pt.getRawType() instanceof Class<?> raw) || pt.getActualTypeArguments().length != 1) {
                    break;
                }
                if (CompletionStage.class.isAssignableFrom(raw)
                        || ResponseEntity.class.isAssignableFrom(raw)
                        || raw == Optional.class) {
                    current = pt.getActualTypeArguments()[0];
                    continue;
                }
                break;
            }
            return current;
        }

        boolean matchesDirectWriter(Object body) {
            if (directResponseWriter == null || body == null) {
                return false;
            }
            return directWriterMatchesContainer
                    ? directWriterExpectedType.isInstance(body)
                    : directWriterExpectedType == body.getClass();
        }

        private boolean hasBoundDirectResponseWriter() {
            return directResponseWriter != null;
        }

        private String directResponseWriterState() {
            if (!directResponseWriterApplicable) {
                return "not_applicable";
            }
            if (!DIRECT_JSON_WRITER_ENABLED) {
                return "disabled";
            }
            if (directResponseWriter == null) {
                return "miss";
            }
            return "bound";
        }
    }

    public static final class AsyncResponseFrame {
        private final ByteBuffer buffer;
        private final int length;
        private final int nativeId;
        private final int nativeStatus;

        private AsyncResponseFrame(ByteBuffer buffer, int length) {
            this.buffer = buffer;
            this.length = length;
            this.nativeId = 0;
            this.nativeStatus = 0;
        }

        private AsyncResponseFrame(int nativeId, int status) {
            this.buffer = null;
            this.length = RESPONSE_FRAME_HEADER_SIZE;
            this.nativeId = nativeId;
            this.nativeStatus = status;
        }

        int nativeId() { return nativeId; }
        int nativeStatus() { return nativeStatus; }
        boolean isDirect() { return buffer != null && buffer.isDirect(); }
        ByteBuffer rawBuffer() { return buffer; }
        boolean hasHeapArray() {
            return buffer != null && !buffer.isDirect() && buffer.hasArray() && buffer.arrayOffset() == 0;
        }
        byte[] rawHeapArray() { return buffer.array(); }

        public ByteBuffer buffer() {
            if (buffer == null) return ByteBuffer.wrap(toByteArray());
            ByteBuffer duplicate = buffer.duplicate();
            duplicate.position(0);
            duplicate.limit(length);
            return duplicate;
        }

        public int length() {
            return length;
        }

        public byte[] toByteArray() {
            if (buffer == null) {
                ByteBuffer encoded = ByteBuffer.allocate(RESPONSE_FRAME_HEADER_SIZE);
                encoded.put(STATIC_RESPONSE_FRAME_MAGIC).putShort((short) nativeStatus)
                        .putInt(0).putInt(nativeId);
                return encoded.array();
            }
            byte[] response = new byte[length];
            buffer.get(0, response, 0, length);
            return response;
        }
    }

    void releaseAsyncResponseFrame(AsyncResponseFrame frame) {
        if (frame != null) {
            asyncFramePool.release(frame.buffer);
        }
    }

    public String asyncFramePoolDiagnosticsJson() {
        AsyncFrameBufferPool.Snapshot snapshot = asyncFramePool.snapshot();
        return "{\"capacity\":" + snapshot.capacity()
                + ",\"size\":" + snapshot.size()
                + ",\"initial_buffer_bytes\":" + snapshot.initialBufferBytes()
                + ",\"retain_max_bytes\":" + snapshot.retainMaxBytes()
                + ",\"direct\":" + snapshot.direct()
                + ",\"hit\":" + snapshot.hits()
                + ",\"miss\":" + snapshot.misses()
                + ",\"returned\":" + snapshot.returned()
                + ",\"dropped\":" + snapshot.dropped()
                + '}';
    }

    public String asyncFramePoolMetricsPrometheus() {
        AsyncFrameBufferPool.Snapshot snapshot = asyncFramePool.snapshot();
        return "# TYPE reactor_java_async_frame_pool_capacity gauge\n"
                + "reactor_java_async_frame_pool_capacity " + snapshot.capacity() + '\n'
                + "# TYPE reactor_java_async_frame_pool_size gauge\n"
                + "reactor_java_async_frame_pool_size " + snapshot.size() + '\n'
                + "# TYPE reactor_java_async_frame_pool_retain_max_bytes gauge\n"
                + "reactor_java_async_frame_pool_retain_max_bytes " + snapshot.retainMaxBytes() + '\n'
                + "# TYPE reactor_java_async_frame_pool_hit_total counter\n"
                + "reactor_java_async_frame_pool_hit_total " + snapshot.hits() + '\n'
                + "# TYPE reactor_java_async_frame_pool_miss_total counter\n"
                + "reactor_java_async_frame_pool_miss_total " + snapshot.misses() + '\n'
                + "# TYPE reactor_java_async_frame_pool_return_total counter\n"
                + "reactor_java_async_frame_pool_return_total " + snapshot.returned() + '\n'
                + "# TYPE reactor_java_async_frame_pool_drop_total counter\n"
                + "reactor_java_async_frame_pool_drop_total " + snapshot.dropped() + '\n';
    }

    public void resetAsyncFramePoolMetrics() {
        asyncFramePool.resetMetrics();
    }

    public void releaseRetainedBuffers() {
        asyncFramePool.clear();
        AsyncHandlerExecutor executor = asyncExecutor;
        if (executor != null) {
            executor.shutdown();
            asyncExecutor = null;
        }
    }

    private AsyncHandlerExecutor asyncExecutor() {
        AsyncHandlerExecutor current = asyncExecutor;
        if (current != null) return current;
        synchronized (this) {
            current = asyncExecutor;
            if (current == null) {
                current = AsyncHandlerExecutor.create();
                asyncExecutor = current;
            }
            return current;
        }
    }

    private HandlerRegistry(ExceptionHandlerRegistry exceptionHandlers) {
        this.exceptionHandlers = java.util.Objects.requireNonNull(exceptionHandlers, "exceptionHandlers");
        this.initialAsyncFrameBytes = Math.max(
                1024,
                PropertiesLoader.getInt("reactor.rust.async.frame-initial-bytes", 16 * 1024));
        int retainMaxBytes = Math.max(
                initialAsyncFrameBytes,
                PropertiesLoader.getInt("reactor.rust.async.frame-retain-max-bytes", 256 * 1024));
        int poolCapacity = Math.max(
                0,
                PropertiesLoader.getInt("reactor.rust.async.frame-pool-capacity", 8));
        boolean direct = PropertiesLoader.getBoolean("reactor.rust.async.direct-buffer.enabled", false);
        this.asyncFramePool = new AsyncFrameBufferPool(
                poolCapacity,
                initialAsyncFrameBytes,
                retainMaxBytes,
                MAX_ASYNC_RESPONSE_FRAME_BYTES,
                direct);
        buildingHandlers.add(null); // Handler ids start at one; index zero is intentionally empty.
    }

    public synchronized List<Object> getHandlers() {
        List<Object> frozen = frozenHandlerBeans;
        return frozen != null ? frozen : List.copyOf(buildingHandlerBeans);
    }

    public synchronized List<HandlerDescriptor> descriptorsSnapshot() {
        HandlerDescriptor[] frozen = frozenHandlers;
        if (frozen != null) {
            return List.copyOf(java.util.Arrays.asList(frozen).subList(1, frozen.length));
        }
        return List.copyOf(buildingHandlers.subList(1, buildingHandlers.size()));
    }

    /** Publishes an allocation-free handler-id lookup table before native traffic starts. */
    public synchronized void freeze() {
        if (frozenHandlers != null) return;
        frozenHandlers = buildingHandlers.toArray(HandlerDescriptor[]::new);
        frozenHandlerBeans = List.copyOf(buildingHandlerBeans);
        buildingHandlers.clear();
        buildingHandlers.trimToSize();
        buildingHandlerBeans.clear();
        buildingHandlerBeans.trimToSize();
    }

    private HandlerDescriptor descriptor(int handlerId) {
        HandlerDescriptor[] frozen = frozenHandlers;
        if (frozen != null) {
            return handlerId > 0 && handlerId < frozen.length ? frozen[handlerId] : null;
        }
        synchronized (this) {
            return handlerId > 0 && handlerId < buildingHandlers.size()
                    ? buildingHandlers.get(handlerId)
                    : null;
        }
    }

    private void requireMutable() {
        if (frozenHandlers != null) {
            throw new IllegalStateException("Handler registry is frozen");
        }
    }

    public synchronized void registerBean(Object bean) {
        requireMutable();
        if (!buildingHandlerBeans.contains(bean)) {
            if (bean instanceof GeneratedRouteContributor contributor) {
                contributor.registerGeneratedRouteInvokers();
            }
            buildingHandlerBeans.add(bean);
            if (DEBUG) {
                FrameworkLogger.debug("[HandlerRegistry] bean registered = " + bean.getClass().getName());
            }
        }
    }

    public boolean isBodyless(int handlerId) {
        HandlerDescriptor desc = descriptor(handlerId);
        if (desc == null) return false;
        return (desc.requestType == Void.class) || (desc.method.getParameterCount() == 0);
    }

    public long getInvocationCount(int handlerId) {
        HandlerDescriptor desc = descriptor(handlerId);
        return desc != null ? desc.invocationCount() : 0L;
    }

    public boolean usesExactInvoker(int handlerId) {
        HandlerDescriptor desc = descriptor(handlerId);
        return desc != null && desc.compiledInvoker.usesExactAdapter();
    }

    public boolean usesGeneratedInvoker(int handlerId) {
        HandlerDescriptor desc = descriptor(handlerId);
        return desc != null && desc.compiledInvoker.usesGeneratedInvoker();
    }

    public boolean usesGeneratedResponseWriter(int handlerId) {
        HandlerDescriptor desc = descriptor(handlerId);
        return desc != null && desc.hasBoundDirectResponseWriter();
    }

    public String generatedResponseWriterState(int handlerId) {
        HandlerDescriptor desc = descriptor(handlerId);
        return desc == null ? "unknown" : desc.directResponseWriterState();
    }

    boolean usesGeneratedResponseWriter(int handlerId, Method method) {
        HandlerDescriptor desc = descriptor(handlerId);
        return desc != null && desc.method.equals(method) && desc.hasBoundDirectResponseWriter();
    }

    public synchronized void attachGuard(int handlerId, RequestGuard guard) {
        requireMutable();
        HandlerDescriptor descriptor = descriptor(handlerId);
        if (descriptor == null) throw new IllegalArgumentException("Unknown handlerId: " + handlerId);
        descriptor.guard = java.util.Objects.requireNonNull(guard, "guard");
    }

    public boolean isGuarded(int handlerId) {
        HandlerDescriptor descriptor = descriptor(handlerId);
        return descriptor != null && descriptor.guard != null;
    }

    private static final ThreadLocal<RequestGuardContext> SCOPED_TEXT_GUARD_CONTEXT =
            ThreadLocal.withInitial(RequestGuardContext::new);

    boolean usesScopedDtoDecode(int handlerId) {
        HandlerDescriptor descriptor = descriptor(handlerId);
        return descriptor != null && descriptor.metadata.scopedNativeDecode;
    }

    boolean allowsScopedDtoDecode(int handlerId) {
        HandlerDescriptor descriptor = descriptor(handlerId);
        if (descriptor == null || !descriptor.metadata.scopedNativeDecode) {
            return false;
        }
        RequestGuard guard = descriptor.guard;
        return guard == null || (guard.acceptsScopedContext() && !guard.requiresAllMetadata());
    }

    private static void enterGuard(
            HandlerDescriptor descriptor,
            String pathParams,
            String queryString,
            String headers,
            byte[] body) {
        if (descriptor.guard != null) {
            descriptor.guard.before(new RequestGuardContext(pathParams, queryString, headers, body));
        }
    }

    private static void exitGuard(HandlerDescriptor descriptor, Throwable failure) {
        if (descriptor.guard != null) descriptor.guard.after(failure);
    }

    private static <T> CompletionStage<T> exitGuardAsync(
            HandlerDescriptor descriptor,
            CompletionStage<T> stage) {
        return descriptor.guard == null ? stage : descriptor.guard.afterAsync(stage);
    }

    public synchronized int registerHandler(Object bean,
            Method method,
            Class<?> requestType,
            Class<?> responseType) {

        try {
            requireMutable();

            // Check if method returns ResponseEntity
            boolean returnsResponseEntity = ParameterResolver.returnsResponseEntity(method);

            // Legacy V4 handlers receive the raw JNI arguments directly.
            boolean legacyV4 = isLegacyV4(method);
            boolean directV5 = isDirectV5(method);
            boolean directScalarInt = isDirectScalarInt(method);
            GeneratedPrimitiveBinding generatedBinding = GeneratedPrimitiveBindings.find(method);
            boolean directQueryInt = (isDirectInt(method) || directScalarInt)
                    && (method.isAnnotationPresent(DirectQueryInt.class)
                    || method.isAnnotationPresent(DirectPathInt.class));
            directQueryInt |= generatedBinding != null
                    && generatedBinding.kind() == GeneratedPrimitiveBinding.Kind.INT;
            boolean directQueryLong = isDirectLong(method)
                    && (method.isAnnotationPresent(DirectQueryLong.class)
                    || method.isAnnotationPresent(DirectPathLong.class));
            directQueryLong |= generatedBinding != null
                    && generatedBinding.kind() == GeneratedPrimitiveBinding.Kind.LONG;
            boolean directQueryBoolean = isDirectBoolean(method)
                    && (method.isAnnotationPresent(DirectQueryBoolean.class)
                    || method.isAnnotationPresent(DirectPathBoolean.class));
            directQueryBoolean |= generatedBinding != null
                    && generatedBinding.kind() == GeneratedPrimitiveBinding.Kind.BOOLEAN;
            boolean directQueryDouble = isDirectDouble(method)
                    && (method.isAnnotationPresent(DirectQueryDouble.class)
                    || method.isAnnotationPresent(DirectPathDouble.class));
            directQueryDouble |= generatedBinding != null
                    && generatedBinding.kind() == GeneratedPrimitiveBinding.Kind.DOUBLE;
            boolean directQueryShort = isDirectShort(method)
                    && (method.isAnnotationPresent(DirectQueryShort.class)
                    || method.isAnnotationPresent(DirectPathShort.class));
            directQueryShort |= generatedBinding != null
                    && generatedBinding.kind() == GeneratedPrimitiveBinding.Kind.SHORT;
            boolean directBodylessOutput = isDirectBodylessOutput(method);

            // Modern handlers may be no-arg, annotated, or return ResponseEntity.
            boolean usesAnnotatedParams = !legacyV4
                    && !directV5
                    && !directQueryInt
                    && !directQueryLong
                    && !directQueryBoolean
                    && !directQueryDouble
                    && !directQueryShort
                    && !directScalarInt
                    && !directBodylessOutput
                    && (ParameterResolver.isAnnotatedMethod(method)
                    || method.getParameterCount() == 0
                    || returnsResponseEntity);
            if (usesAnnotatedParams && method.getParameterCount() > MAX_EXACT_ANNOTATED_PARAMS) {
                throw new IllegalArgumentException(
                        "Annotated handler " + method
                                + " has " + method.getParameterCount()
                                + " parameters; max supported for exact MethodHandle invocation is "
                                + MAX_EXACT_ANNOTATED_PARAMS
                                + ". Use a request DTO instead of many scalar parameters."
                );
            }
            GeneratedRouteInvoker generatedInvoker = GeneratedRouteInvokers.find(method);
            if ((usesAnnotatedParams && PropertiesLoader.getBoolean("reactor.codegen.route-invoker.required", false)
                    || method.isAnnotationPresent(com.reactor.rust.annotations.KeyAdmission.class))
                    && generatedInvoker == null) {
                throw new IllegalStateException(
                        "Generated route invoker is required but missing for " + method);
            }

            // Check if method returns CompletableFuture (async)
            boolean isAsync = CompletionStage.class.isAssignableFrom(method.getReturnType());
            boolean borrowsOutputBuffer = legacyV4
                    || directV5
                    || isDirectInt(method)
                    || isDirectLong(method)
                    || isDirectBoolean(method)
                    || isDirectDouble(method)
                    || isDirectShort(method)
                    || directBodylessOutput;
            if (isAsync && borrowsOutputBuffer) {
                throw new IllegalArgumentException(
                        "Async handler " + method
                                + " cannot receive a framework-owned ByteBuffer. "
                                + "Return CompletionStage<JsonBodyProducer>, CompletionStage<RawResponse>, "
                                + "or CompletionStage<ResponseEntity<?>> instead."
                );
            }

            // Check for @ResponseStatus annotation
            int customResponseStatus = 200;
            ResponseStatus responseStatus = method.getAnnotation(ResponseStatus.class);
            if (responseStatus != null) {
                customResponseStatus = responseStatus.value();
            }
            byte[] defaultContentTypeHeader = defaultContentTypeHeader(method);

            // Generated annotated routes never invoke a bound MethodHandle.
            MethodHandle mh = usesAnnotatedParams && generatedInvoker != null ? null
                    : MethodHandles.privateLookupIn(method.getDeclaringClass(), MethodHandles.lookup())
                            .unreflect(method).bindTo(bean);
            int id = idGenerator.getAndIncrement();
            HandlerDescriptor descriptor = new HandlerDescriptor(
                bean, method, requestType, responseType, mh,
                usesAnnotatedParams, directV5, directQueryInt, directQueryLong, directQueryBoolean,
                directQueryDouble, directQueryShort, directScalarInt, directBodylessOutput,
                returnsResponseEntity, isAsync, customResponseStatus,
                defaultContentTypeHeader
            );
            if (id != buildingHandlers.size()) {
                throw new IllegalStateException("Handler id sequence is not contiguous: " + id);
            }
            buildingHandlers.add(descriptor);

            if (DEBUG) {
                FrameworkLogger.debug("[HandlerRegistry] Handler registered: id=" + id
                        + " bean=" + bean.getClass().getName()
                        + " method=" + method.getName()
                        + " reqType=" + requestType.getName()
                        + " respType=" + responseType.getName()
                        + " annotatedParams=" + usesAnnotatedParams
                        + " directBodyBuffer=" + directV5
                        + " directQueryInt=" + directQueryInt
                        + " directQueryLong=" + directQueryLong
                        + " directQueryBoolean=" + directQueryBoolean
                        + " directQueryDouble=" + directQueryDouble
                        + " directQueryShort=" + directQueryShort
                        + " directScalarInt=" + directScalarInt
                        + " directBodylessOutput=" + directBodylessOutput
                        + " returnsResponseEntity=" + returnsResponseEntity
                    + " isAsync=" + isAsync
                    + " defaultContentType=" + new String(defaultContentTypeHeader, StandardCharsets.UTF_8).trim());
            }

            return id;

        } catch (IllegalAccessException e) {
            throw new RuntimeException("Failed to create MethodHandle for handler", e);
        }
    }

    private static byte[] defaultContentTypeHeader(Method method) {
        ContentType contentType = method.getAnnotation(ContentType.class);
        String value = contentType != null && contentType.value() != null && !contentType.value().isBlank()
                ? contentType.value()
                : MediaType.APPLICATION_JSON_UTF8;
        return ("Content-Type: " + normalizeTextualContentType(value) + "\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static boolean isLegacyV4(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        return parameterTypes.length == 6
                && parameterTypes[0] == ByteBuffer.class
                && parameterTypes[1] == int.class
                && parameterTypes[2] == byte[].class
                && parameterTypes[3] == String.class
                && parameterTypes[4] == String.class
                && parameterTypes[5] == String.class;
    }

    private static boolean isDirectV5(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        return parameterTypes.length == 7
                && parameterTypes[0] == ByteBuffer.class
                && parameterTypes[1] == int.class
                && parameterTypes[2] == ByteBuffer.class
                && parameterTypes[3] == int.class
                && parameterTypes[4] == String.class
                && parameterTypes[5] == String.class
                && parameterTypes[6] == String.class;
    }

    private static boolean isDirectInt(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        return parameterTypes.length == 3
                && parameterTypes[0] == ByteBuffer.class
                && parameterTypes[1] == int.class
                && parameterTypes[2] == int.class;
    }

    private static boolean isDirectScalarInt(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        return parameterTypes.length == 1
                && parameterTypes[0] == int.class
                && returnsDirectScalarIntResult(method);
    }

    private static boolean returnsDirectScalarIntResult(Method method) {
        Class<?> returnType = method.getReturnType();
        if (JsonProducerResponse.class.isAssignableFrom(returnType)
                || JsonBodyProducer.class.isAssignableFrom(returnType)
                || RawResponse.class.isAssignableFrom(returnType)) {
            return true;
        }
        if (!CompletionStage.class.isAssignableFrom(returnType)) {
            return false;
        }
        Type genericReturnType = method.getGenericReturnType();
        if (!(genericReturnType instanceof ParameterizedType parameterizedType)) {
            return false;
        }
        for (Type argument : parameterizedType.getActualTypeArguments()) {
            if (argument instanceof Class<?> clazz
                    && (JsonProducerResponse.class.isAssignableFrom(clazz)
                    || JsonBodyProducer.class.isAssignableFrom(clazz))) {
                return true;
            }
            if (argument instanceof ParameterizedType nested
                    && nested.getRawType() instanceof Class<?> raw
                    && (JsonProducerResponse.class.isAssignableFrom(raw)
                    || JsonBodyProducer.class.isAssignableFrom(raw))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDirectLong(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        return parameterTypes.length == 3
                && parameterTypes[0] == ByteBuffer.class
                && parameterTypes[1] == int.class
                && parameterTypes[2] == long.class;
    }

    private static boolean isDirectBoolean(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        return parameterTypes.length == 3
                && parameterTypes[0] == ByteBuffer.class
                && parameterTypes[1] == int.class
                && parameterTypes[2] == boolean.class;
    }

    private static boolean isDirectDouble(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        return parameterTypes.length == 3
                && parameterTypes[0] == ByteBuffer.class
                && parameterTypes[1] == int.class
                && parameterTypes[2] == double.class;
    }

    private static boolean isDirectShort(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        return parameterTypes.length == 3
                && parameterTypes[0] == ByteBuffer.class
                && parameterTypes[1] == int.class
                && parameterTypes[2] == short.class;
    }

    private static boolean isDirectBodylessOutput(Method method) {
        Class<?>[] parameterTypes = method.getParameterTypes();
        return parameterTypes.length == 2
                && parameterTypes[0] == ByteBuffer.class
                && parameterTypes[1] == int.class;
    }

    /**
     * Single invoke method - supports both V4 signature and annotated parameters.
     */
    public int invokeBuffered(
            int handlerId,
            ByteBuffer out,
            int offset,
            byte[] inBytes,
            String pathParams,
            String queryString,
            String headers
    ) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return writeError(out, offset, "Unknown handlerId");
        }
        desc.recordInvocation();

        RequestGuard guard = desc.guard;
        if (guard == null) {
            try {
                return invokeBufferedCore(desc, out, offset, inBytes, pathParams, queryString, headers);
            } catch (Throwable failure) {
                return writeError(out, offset, failure);
            }
        }
        return invokeBufferedGuarded(
                desc, guard, out, offset, inBytes, pathParams, queryString, headers);
    }

    private int invokeBufferedCore(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset,
            byte[] inBytes,
            String pathParams,
            String queryString,
            String headers
    ) throws Throwable {
        if (desc.usesAnnotatedParams) {
            if (desc.compiledInvoker.arity() == 0 && !desc.metadata.needsBody) {
                return invokeAnnotatedNoArgs(desc, out, offset);
            }
            return invokeAnnotatedFast(desc, out, offset, inBytes, pathParams, queryString, headers);
        }
        if (desc.usesDirectBodyBuffer) {
            return invokeV5Direct(desc, out, offset, null, 0, pathParams, queryString, headers);
        }
        if (desc.usesDirectBodylessOutput) {
            return invokeBodylessOutput(desc, out, offset);
        }
        return invokeV4(desc, out, offset, inBytes, pathParams, queryString, headers);
    }

    private int invokeBufferedGuarded(
            HandlerDescriptor desc,
            RequestGuard guard,
            ByteBuffer out,
            int offset,
            byte[] inBytes,
            String pathParams,
            String queryString,
            String headers
    ) {
        RequestGuardContext scoped = null;
        try {
            RequestGuardContext ctx;
            if (guard.acceptsScopedContext()) {
                scoped = SCOPED_TEXT_GUARD_CONTEXT.get();
                scoped.resetText(pathParams, queryString, headers, inBytes);
                ctx = scoped;
            } else {
                ctx = new RequestGuardContext(pathParams, queryString, headers, inBytes);
            }
            guard.before(ctx);
            Throwable guardFailure = null;
            try {
                return invokeBufferedCore(desc, out, offset, inBytes, pathParams, queryString, headers);
            } catch (Throwable failure) {
                guardFailure = failure;
                throw failure;
            } finally {
                guard.after(guardFailure);
            }
        } catch (Throwable failure) {
            return writeError(out, offset, failure);
        } finally {
            if (scoped != null) {
                scoped.clearText();
            }
        }
    }

    /**
     * Direct-buffer request body entry point from JNI.
     * The input buffer is valid only for this synchronous invocation.
     */
    public int invokeBufferedDirect(
            int handlerId,
            ByteBuffer out,
            int offset,
            ByteBuffer inBuffer,
            int inLength,
            String pathParams,
            String queryString,
            String headers
    ) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return writeError(out, offset, "Unknown handlerId");
        }
        desc.recordInvocation();

        RequestGuard guard = desc.guard;
        if (guard == null) {
            try {
                return invokeBufferedDirectCore(
                        desc, out, offset, inBuffer, inLength, pathParams, queryString, headers);
            } catch (Throwable failure) {
                return writeError(out, offset, failure);
            }
        }
        return invokeBufferedDirectGuarded(
                desc, guard, out, offset, inBuffer, inLength, pathParams, queryString, headers);
    }

    /**
     * Binary request envelope entry point from JNI.
     * The input buffer is a worker-owned direct slab valid only for this synchronous call.
     */
    public int invokeBufferedBinary(
            int handlerId,
            ByteBuffer out,
            int offset,
            ByteBuffer inBuffer,
            int inLength
    ) {
        HandlerDescriptor desc = descriptor(handlerId);
        if (desc == null) {
            return writeError(out, offset, "Unknown handlerId");
        }
        if (inBuffer == null || inLength < 10 || inLength > MAX_BINARY_REQUEST_ENVELOPE_BYTES
                || inLength > inBuffer.capacity()) {
            return writeError(out, offset, new BadRequestException("Invalid binary request envelope"));
        }
        desc.recordInvocation();

        if (desc.usesAnnotatedParams && !desc.usesDirectBodyBuffer) {
            boolean noArgs = desc.compiledInvoker.arity() == 0 && !desc.metadata.needsBody;
            if (desc.guard == null) {
                try {
                    if (noArgs) {
                        return invokeAnnotatedNoArgs(desc, out, offset);
                    }
                    if (desc.compiledInvoker.supportsBinaryFastPath()) {
                        if (desc.compiledInvoker.isSingleBodyOnly()
                                && (inBuffer.getLong(0) >>> 16) == 0L) {
                            int bodyLen = inBuffer.getInt(6);
                            if (bodyLen >= 0 && bodyLen == inLength - 10) {
                                Object result = desc.compiledInvoker.invokeSingleBinaryBody(inBuffer, 10, bodyLen);
                                return writeAnnotatedResult(desc, result, out, offset);
                            }
                        }
                        return invokeAnnotatedBinaryFast(desc, out, offset, inBuffer, inLength);
                    }
                } catch (Throwable failure) {
                    return writeError(out, offset, failure);
                }
            } else if (noArgs || desc.compiledInvoker.supportsBinaryFastPath()) {
                return invokeAnnotatedBinaryGuardedFast(desc, desc.guard, noArgs, out, offset, inBuffer, inLength);
            }
        }
        return invokeBufferedBinaryFallback(desc, out, offset, inBuffer, inLength);
    }

    private static int binaryMetadataLength(ByteBuffer inBuffer, int inLength) {
        if (inLength < 10) {
            return inLength;
        }
        int bodyLen = inBuffer.getInt(6);
        if (bodyLen <= 0 || bodyLen > inLength - 10) {
            return inLength;
        }
        return inLength - bodyLen;
    }

    private int invokeAnnotatedBinaryFast(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset,
            ByteBuffer inBuffer,
            int inLength
    ) throws Throwable {
        BinaryRequestScratch scratch = BinaryRequestScratch.borrow();
        try {
            int metaLen = binaryMetadataLength(inBuffer, inLength);
            inBuffer.get(0, scratch.buf, 0, metaLen);
            Object result = desc.compiledInvoker.invokeBinary(
                    scratch.buf, inLength, inBuffer, scratch.valOff, scratch.valLen, null, scratch.binaryArgs);
            return writeAnnotatedResult(desc, result, out, offset);
        } finally {
            scratch.releaseUnguarded();
        }
    }

    private int invokeAnnotatedBinaryGuardedFast(
            HandlerDescriptor desc,
            RequestGuard guard,
            boolean noArgs,
            ByteBuffer out,
            int offset,
            ByteBuffer inBuffer,
            int inLength
    ) {
        BinaryRequestScratch scratch = BinaryRequestScratch.borrow();
        try {
            RequestGuardContext ctx;
            if (guard.acceptsScopedContext()) {
                int metaLen = binaryMetadataLength(inBuffer, inLength);
                inBuffer.get(0, scratch.buf, 0, metaLen);
                scratch.guardContext.resetBinary(scratch.buf, metaLen, inBuffer, inLength);
                ctx = scratch.guardContext;
            } else {
                inBuffer.get(0, scratch.buf, 0, inLength);
                ctx = RequestGuardContext.fromBinaryCopy(scratch.buf, inLength);
            }
            guard.before(ctx);
            Throwable guardFailure = null;
            try {
                if (noArgs) {
                    return invokeAnnotatedNoArgs(desc, out, offset);
                }
                Object result = desc.compiledInvoker.invokeBinary(
                        scratch.buf, inLength, inBuffer, scratch.valOff, scratch.valLen, null, scratch.binaryArgs);
                return writeAnnotatedResult(desc, result, out, offset);
            } catch (Throwable failure) {
                guardFailure = failure;
                throw failure;
            } finally {
                guard.after(guardFailure);
            }
        } catch (Throwable failure) {
            return writeError(out, offset, failure);
        } finally {
            scratch.releaseGuarded();
        }
    }

    private int invokeBufferedBinaryFallback(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset,
            ByteBuffer inBuffer,
            int inLength
    ) {
        String pathParams;
        String queryString;
        String headers;
        int bodyOff;
        int bodyLen;
        byte[] bodyBytes = null;
        BinaryRequestScratch scratch = BinaryRequestScratch.borrow();
        try {
            byte[] buf = scratch.buf;
            inBuffer.get(0, buf, 0, inLength);
            int pathCount = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
            int queryCount = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
            int headerCount = ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF);
            bodyLen = ((buf[6] & 0xFF) << 24) | ((buf[7] & 0xFF) << 16)
                    | ((buf[8] & 0xFF) << 8) | (buf[9] & 0xFF);
            int[] cursorBox = new int[] {10};
            pathParams = decodeBinaryPairsAsQuery(buf, cursorBox, inLength, pathCount, false);
            queryString = decodeBinaryPairsAsQuery(buf, cursorBox, inLength, queryCount, true);
            headers = decodeBinaryHeaders(buf, cursorBox, inLength, headerCount);
            bodyOff = cursorBox[0];
            if (bodyLen < 0 || inLength - bodyOff < bodyLen) {
                return writeError(out, offset, new BadRequestException("Invalid binary request body bounds"));
            }
            if (!desc.usesDirectBodyBuffer) {
                bodyBytes = bodyLen == 0
                        ? EMPTY_BYTES
                        : java.util.Arrays.copyOfRange(buf, bodyOff, bodyOff + bodyLen);
            }
        } catch (Throwable failure) {
            return writeError(out, offset, failure);
        } finally {
            scratch.release();
        }

        RequestGuard guard = desc.guard;
        if (desc.usesDirectBodyBuffer) {
            ByteBuffer bodyView = bodyLen == 0 ? null : inBuffer.slice(bodyOff, bodyLen);
            if (guard == null) {
                try {
                    return invokeBufferedDirectCore(
                            desc, out, offset, bodyView, bodyLen, pathParams, queryString, headers);
                } catch (Throwable failure) {
                    return writeError(out, offset, failure);
                }
            }
            return invokeBufferedDirectGuarded(
                    desc, guard, out, offset, bodyView, bodyLen, pathParams, queryString, headers);
        }
        if (guard == null) {
            try {
                return invokeBufferedCore(desc, out, offset, bodyBytes, pathParams, queryString, headers);
            } catch (Throwable failure) {
                return writeError(out, offset, failure);
            }
        }
        return invokeBufferedGuarded(desc, guard, out, offset, bodyBytes, pathParams, queryString, headers);
    }

    static String decodeBinaryPairsAsQuery(
            byte[] buf, int[] cursorBox, int limit, int count, boolean escapePlus) {
        if (count == 0) {
            return "";
        }
        int cursor = cursorBox[0];
        StringBuilder sb = new StringBuilder(count * 24);
        for (int i = 0; i < count; i++) {
            if (limit - cursor < 2) {
                throw new BadRequestException("Truncated binary request key length");
            }
            int kLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2;
            if (limit - cursor < kLen + 2) {
                throw new BadRequestException("Truncated binary request key");
            }
            String key = new String(buf, cursor, kLen, StandardCharsets.UTF_8);
            cursor += kLen;
            int vLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2;
            if (limit - cursor < vLen) {
                throw new BadRequestException("Truncated binary request value");
            }
            String val = new String(buf, cursor, vLen, StandardCharsets.UTF_8);
            cursor += vLen;
            if (i > 0) {
                sb.append('&');
            }
            appendEscapedParam(sb, key, escapePlus);
            sb.append('=');
            appendEscapedParam(sb, val, escapePlus);
        }
        cursorBox[0] = cursor;
        return sb.toString();
    }

    private static void appendEscapedParam(StringBuilder sb, String s, boolean escapePlus) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') sb.append("%25");
            else if (c == '&') sb.append("%26");
            else if (c == '=') sb.append("%3D");
            else if (escapePlus && c == '+') sb.append("%2B");
            else sb.append(c);
        }
    }

    private static String decodeBinaryHeaders(byte[] buf, int[] cursorBox, int limit, int count) {
        if (count == 0) {
            return "";
        }
        int cursor = cursorBox[0];
        StringBuilder sb = new StringBuilder(count * 32);
        for (int i = 0; i < count; i++) {
            if (limit - cursor < 2) {
                throw new BadRequestException("Truncated binary request header name length");
            }
            int kLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2;
            if (limit - cursor < kLen + 2) {
                throw new BadRequestException("Truncated binary request header name");
            }
            String key = new String(buf, cursor, kLen, StandardCharsets.UTF_8);
            cursor += kLen;
            int vLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2;
            if (limit - cursor < vLen) {
                throw new BadRequestException("Truncated binary request header value");
            }
            String val = new String(buf, cursor, vLen, StandardCharsets.UTF_8);
            cursor += vLen;
            sb.append(key).append(": ").append(val).append('\n');
        }
        cursorBox[0] = cursor;
        return sb.toString();
    }

    private int invokeBufferedDirectCore(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset,
            ByteBuffer inBuffer,
            int inLength,
            String pathParams,
            String queryString,
            String headers
    ) throws Throwable {
        if (desc.usesAnnotatedParams) {
            if (desc.compiledInvoker.arity() == 0 && !desc.metadata.needsBody) {
                return invokeAnnotatedNoArgs(desc, out, offset);
            }
            return invokeAnnotatedFastDirect(
                    desc, out, offset, inBuffer, inLength, pathParams, queryString, headers);
        }
        if (desc.usesDirectBodyBuffer) {
            return invokeV5Direct(desc, out, offset, inBuffer, inLength, pathParams, queryString, headers);
        }
        if (desc.usesDirectBodylessOutput) {
            return invokeBodylessOutput(desc, out, offset);
        }
        return invokeV4(desc, out, offset, toByteArray(inBuffer, inLength), pathParams, queryString, headers);
    }

    private int invokeBufferedDirectGuarded(
            HandlerDescriptor desc,
            RequestGuard guard,
            ByteBuffer out,
            int offset,
            ByteBuffer inBuffer,
            int inLength,
            String pathParams,
            String queryString,
            String headers
    ) {
        RequestGuardContext scoped = null;
        try {
            RequestGuardContext ctx;
            if (guard.acceptsScopedContext()) {
                scoped = SCOPED_TEXT_GUARD_CONTEXT.get();
                scoped.resetText(pathParams, queryString, headers, null);
                ctx = scoped;
            } else {
                ctx = new RequestGuardContext(pathParams, queryString, headers, null);
            }
            guard.before(ctx);
            Throwable guardFailure = null;
            try {
                return invokeBufferedDirectCore(
                        desc, out, offset, inBuffer, inLength, pathParams, queryString, headers);
            } catch (Throwable failure) {
                guardFailure = failure;
                throw failure;
            } finally {
                guard.after(guardFailure);
            }
        } catch (Throwable failure) {
            return writeError(out, offset, failure);
        } finally {
            if (scoped != null) {
                scoped.clearText();
            }
        }
    }

    public int invokeBufferedQueryInt(
            int handlerId,
            ByteBuffer out,
            int offset,
            int queryInt
    ) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return writeError(out, offset, "Unknown handlerId");
        }
        if (!desc.usesDirectQueryInt) {
            return writeError(out, offset, "Handler does not support direct query int");
        }
        desc.recordInvocation();

        try {
            if (desc.exactDirectQueryIntHandle != null) {
                return (int) desc.exactDirectQueryIntHandle.invokeExact(out, offset, queryInt);
            }
            if (desc.generatedPrimitiveBinding != null) {
                Object result = desc.compiledInvoker.invokeInt(queryInt);
                return writeAnnotatedResult(desc, result, out, offset);
            }
            Object result;
            if (desc.usesDirectScalarInt) {
                result = desc.exactScalarIntHandle != null
                        ? (Object) desc.exactScalarIntHandle.invokeExact(queryInt)
                        : desc.handle.invoke(queryInt);
            } else {
                result = desc.handle.invoke(out, offset, queryInt);
            }
            return processDirectResult(desc, result, out, offset);
        } catch (Throwable e) {
            return writeError(out, offset, e);
        }
    }

    public int invokeBufferedQueryLong(
            int handlerId,
            ByteBuffer out,
            int offset,
            long queryLong
    ) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return writeError(out, offset, "Unknown handlerId");
        }
        if (!desc.usesDirectQueryLong) {
            return writeError(out, offset, "Handler does not support direct query long");
        }
        desc.recordInvocation();

        try {
            if (desc.exactDirectQueryLongHandle != null) {
                return (int) desc.exactDirectQueryLongHandle.invokeExact(out, offset, queryLong);
            }
            if (desc.generatedPrimitiveBinding != null) {
                Object result = desc.compiledInvoker.invokeLong(queryLong);
                return writeAnnotatedResult(desc, result, out, offset);
            }
            return processDirectResult(desc, desc.handle.invoke(out, offset, queryLong), out, offset);
        } catch (Throwable e) {
            return writeError(out, offset, e);
        }
    }

    public int invokeBufferedQueryBoolean(
            int handlerId,
            ByteBuffer out,
            int offset,
            boolean queryBoolean
    ) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return writeError(out, offset, "Unknown handlerId");
        }
        if (!desc.usesDirectQueryBoolean) {
            return writeError(out, offset, "Handler does not support direct query boolean");
        }
        desc.recordInvocation();

        try {
            if (desc.exactDirectQueryBooleanHandle != null) {
                return (int) desc.exactDirectQueryBooleanHandle.invokeExact(out, offset, queryBoolean);
            }
            if (desc.generatedPrimitiveBinding != null) {
                Object result = desc.compiledInvoker.invokeBoolean(queryBoolean);
                return writeAnnotatedResult(desc, result, out, offset);
            }
            return processDirectResult(desc, desc.handle.invoke(out, offset, queryBoolean), out, offset);
        } catch (Throwable e) {
            return writeError(out, offset, e);
        }
    }

    public int invokeBufferedQueryDouble(
            int handlerId,
            ByteBuffer out,
            int offset,
            double queryDouble
    ) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return writeError(out, offset, "Unknown handlerId");
        }
        if (!desc.usesDirectQueryDouble) {
            return writeError(out, offset, "Handler does not support direct query double");
        }
        desc.recordInvocation();

        try {
            if (desc.exactDirectQueryDoubleHandle != null) {
                return (int) desc.exactDirectQueryDoubleHandle.invokeExact(out, offset, queryDouble);
            }
            if (desc.generatedPrimitiveBinding != null) {
                Object result = desc.compiledInvoker.invokeDouble(queryDouble);
                return writeAnnotatedResult(desc, result, out, offset);
            }
            return processDirectResult(desc, desc.handle.invoke(out, offset, queryDouble), out, offset);
        } catch (Throwable e) {
            return writeError(out, offset, e);
        }
    }

    public int invokeBufferedQueryShort(
            int handlerId,
            ByteBuffer out,
            int offset,
            short queryShort
    ) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return writeError(out, offset, "Unknown handlerId");
        }
        if (!desc.usesDirectQueryShort) {
            return writeError(out, offset, "Handler does not support direct query short");
        }
        desc.recordInvocation();

        try {
            if (desc.exactDirectQueryShortHandle != null) {
                return (int) desc.exactDirectQueryShortHandle.invokeExact(out, offset, queryShort);
            }
            if (desc.generatedPrimitiveBinding != null) {
                Object result = desc.compiledInvoker.invokeShort(queryShort);
                return writeAnnotatedResult(desc, result, out, offset);
            }
            return processDirectResult(desc, desc.handle.invoke(out, offset, queryShort), out, offset);
        } catch (Throwable e) {
            return writeError(out, offset, e);
        }
    }

    public int invokeBufferedBodylessOutput(
            int handlerId,
            ByteBuffer out,
            int offset
    ) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return writeError(out, offset, "Unknown handlerId");
        }
        if (desc.guard != null) {
            return writeError(out, offset, "Guarded handler requires request metadata");
        }
        if (!desc.usesDirectBodylessOutput) {
            return writeError(out, offset, "Handler does not support direct bodyless output");
        }
        desc.recordInvocation();

        try {
            return invokeBodylessOutput(desc, out, offset);
        } catch (Throwable e) {
            return writeError(out, offset, e);
        }
    }

    /**
     * Invoke V4 signature handler (legacy).
     */
    private int invokeV4(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset,
            byte[] inBytes,
            String pathParams,
            String queryString,
            String headers
    ) throws Throwable {

        Object result = desc.handle.invoke(out, offset, inBytes, pathParams, queryString, headers);

        return processDirectResult(desc, result, out, offset);
    }

    /**
     * Direct body-buffer handler. Input is read-only and borrowed; output is
     * writable and borrowed. Neither buffer may escape synchronous dispatch.
     * Async output-buffer handlers are rejected at registration.
     */
    private int invokeV5Direct(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset,
            ByteBuffer inBuffer,
            int inLength,
            String pathParams,
            String queryString,
            String headers
    ) throws Throwable {
        Object result = desc.handle.invoke(
                out,
                offset,
                duplicateBody(inBuffer, inLength),
                safeBodyLength(inBuffer, inLength),
                pathParams,
                queryString,
                headers
        );

        return processDirectResult(desc, result, out, offset);
    }

    private int invokeBodylessOutput(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset
    ) throws Throwable {
        if (desc.exactDirectBodylessIntHandle != null) {
            return (int) desc.exactDirectBodylessIntHandle.invokeExact(out, offset);
        }
        Object result = desc.handle.invoke(out, offset);
        return processDirectResult(desc, result, out, offset);
    }

    private int processDirectResult(
            HandlerDescriptor desc,
            Object result,
            ByteBuffer out,
            int offset
    ) {
        try {
            return retainBufferedResult(processDirectResultOnce(desc, result, out, offset), desc, result, 0);
        } catch (RuntimeException | Error failure) {
            closeManagedBody(result);
            throw failure;
        }
    }

    private int processDirectResultOnce(
            HandlerDescriptor desc, Object result, ByteBuffer out, int offset) {
        if (result instanceof Optional<?> optional) {
            if (optional.isEmpty()) {
                return writeOptionalNotFound(out, offset);
            }
            result = optional.get();
        }
        if (result instanceof Integer) {
            return (Integer) result;
        }
        if (result instanceof FileResponse fileResponse) {
            return writeFileResponse(fileResponse, 200, EMPTY_BYTES, out, offset);
        }
        if (result instanceof SseEmitter sseEmitter) {
            return writeStreamResponse(sseEmitter, sseEmitter.statusCode(), EMPTY_BYTES, out, offset);
        }
        if (result instanceof RawResponse rawResponse) {
            return writeRawResponse(rawResponse, defaultRawResponseStatus(rawResponse), EMPTY_BYTES, out, offset);
        }
        if (result instanceof DirectJsonResponse<?> directJsonResponse) {
            return writeDirectJsonResponse(
                    directJsonResponse,
                    directJsonResponse.getStatusCode(),
                    EMPTY_BYTES,
                    out,
                    offset
            );
        }
        if (result instanceof JsonProducerResponse producerResponse) {
            return writeJsonProducerResponse(
                    producerResponse,
                    producerResponse.getStatusCode(),
                    EMPTY_BYTES,
                    out,
                    offset
            );
        }
        if (result instanceof JsonBodyProducer producer) {
            return writeJsonBodyProducer(producer, 200, EMPTY_BYTES, desc.defaultContentTypeHeader, out, offset);
        }
        if (result instanceof ResponseEntity<?> responseEntity) {
            return writeResponseEntity(
                    responseEntity, desc.defaultContentTypeHeader, desc.directResponseWriter,
                    desc.directWriterExpectedType, desc.directWriterMatchesContainer, out, offset);
        }
        if (desc.customResponseStatus != 200 && result != null) {
            return writeObjectFrame(
                    desc.customResponseStatus, result, desc.defaultContentTypeHeader,
                    desc.defaultFramePrefix, desc.directResponseWriter,
                    desc.directWriterExpectedType, desc.directWriterMatchesContainer, out, offset);
        }

        if (result == null) {
            return writeError(out, offset, "Unexpected null return");
        }

        return writeError(out, offset, "Unexpected return type: " + result.getClass().getName());
    }

    // Keep bodyless invocation independent of parameter binding and its cleanup graph.
    private int invokeAnnotatedNoArgs(HandlerDescriptor desc, ByteBuffer out, int offset) throws Throwable {
        Object result = desc.compiledInvoker.invokeNoArgs();
        return writeAnnotatedResult(desc, result, out, offset);
    }

    /** Fast annotated invocation using RequestValueMap for O(1) parameter lookup. */
    private int invokeAnnotatedFast(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset,
            byte[] inBytes,
            String pathParams,
            String queryString,
            String headers
    ) throws Throwable {

        Object singleValueResult = tryInvokeSingleRawValue(desc, pathParams, queryString, headers);
        if (singleValueResult != SINGLE_VALUE_FAST_PATH_MISS) {
            return writeAnnotatedResult(desc, singleValueResult, out, offset);
        }

        RequestMaps maps = RequestMaps.borrow();
        RequestValueMap paramMap = maps.params;
        RequestValueMap queryMap = maps.queryFor(desc.metadata);
        RequestValueMap headerMap = maps.headers;

        try {
            // Parse only what the method actually consumes.
            if (desc.metadata.needsPathParams) {
                parseParamsFast(paramMap, pathParams, false, desc.metadata.pathParamNames);
            }
            if (desc.metadata.needsQueryParams) {
                parseParamsFast(queryMap, queryString, true, desc.metadata.queryParamNames);
            }
            if (desc.metadata.needsHeaders) {
                parseHeadersFast(headerMap, headers, desc.metadata.headerNames);
            }

            Object result = invokeAnnotatedHandle(desc, inBytes, paramMap, queryMap, headerMap);
            return writeAnnotatedResult(desc, result, out, offset);

        } finally {
            maps.release();
        }
    }

    private int invokeAnnotatedFastDirect(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset,
            ByteBuffer inBuffer,
            int inLength,
            String pathParams,
            String queryString,
            String headers
    ) throws Throwable {

        Object singleValueResult = tryInvokeSingleRawValue(desc, pathParams, queryString, headers);
        if (singleValueResult != SINGLE_VALUE_FAST_PATH_MISS) {
            return writeAnnotatedResult(desc, singleValueResult, out, offset);
        }

        RequestMaps maps = RequestMaps.borrow();
        RequestValueMap paramMap = maps.params;
        RequestValueMap queryMap = maps.queryFor(desc.metadata);
        RequestValueMap headerMap = maps.headers;

        try {
            if (desc.metadata.needsPathParams) {
                parseParamsFast(paramMap, pathParams, false, desc.metadata.pathParamNames);
            }
            if (desc.metadata.needsQueryParams) {
                parseParamsFast(queryMap, queryString, true, desc.metadata.queryParamNames);
            }
            if (desc.metadata.needsHeaders) {
                parseHeadersFast(headerMap, headers, desc.metadata.headerNames);
            }

            Object result = invokeAnnotatedHandleDirect(desc, inBuffer, inLength, paramMap, queryMap, headerMap);
            return writeAnnotatedResult(desc, result, out, offset);

        } finally {
            maps.release();
        }
    }

    private int writeAnnotatedResult(
            HandlerDescriptor desc,
            Object result,
            ByteBuffer out,
            int offset
    ) {
        try {
            int written;
            if (result == null) {
                written = writeEmptyResult(desc, out, offset);
            } else {
                // Keep the hot wrapper compact for OpenJ9 inlining; secondary response kinds stay out-of-line.
                ResponseKind kind = desc.responseKind;
                if (kind == ResponseKind.OBJECT) {
                    written = writeKnownObjectResult(desc, result, out, offset);
                } else if (kind == ResponseKind.RAW) {
                    RawResponse raw = (RawResponse) result;
                    written = writeRawResponse(raw, defaultRawResponseStatus(raw), EMPTY_BYTES, out, offset);
                } else if (kind == ResponseKind.RESPONSE_ENTITY) {
                    written = writeResponseEntityOrStatic(desc, (ResponseEntity<?>) result, out, offset);
                } else {
                    written = writeSecondaryResponseKind(desc, kind, result, out, offset);
                }
            }
            if (written >= 0) return written;
            return retainBufferedResult(written, desc, result, 1);
        } catch (RuntimeException | Error failure) {
            closeManagedBody(result);
            throw failure;
        }
    }

    private int writeSecondaryResponseKind(
            HandlerDescriptor desc,
            ResponseKind kind,
            Object result,
            ByteBuffer out,
            int offset
    ) {
        return switch (kind) {
            case OBJECT_OR_PRODUCER -> result instanceof JsonBodyProducer producer
                    ? writeJsonBodyProducer(producer, 200, EMPTY_BYTES, desc.defaultContentTypeHeader, out, offset)
                    : writeKnownObjectResult(desc, result, out, offset);
            case DIRECT_JSON -> {
                DirectJsonResponse<?> direct = (DirectJsonResponse<?>) result;
                yield writeDirectJsonResponse(direct, direct.getStatusCode(), EMPTY_BYTES, out, offset);
            }
            case JSON_PRODUCER_RESPONSE -> {
                JsonProducerResponse producerResponse = (JsonProducerResponse) result;
                yield writeJsonProducerResponse(
                        producerResponse, producerResponse.getStatusCode(), EMPTY_BYTES, out, offset);
            }
            case JSON_BODY_PRODUCER -> writeJsonBodyProducer(
                    (JsonBodyProducer) result, 200, EMPTY_BYTES, desc.defaultContentTypeHeader, out, offset);
            case FILE -> writeFileResponse((FileResponse) result, 200, EMPTY_BYTES, out, offset);
            case STREAM -> {
                SseEmitter emitter = (SseEmitter) result;
                yield writeStreamResponse(emitter, emitter.statusCode(), EMPTY_BYTES, out, offset);
            }
            case INTEGER -> (Integer) result;
            case VOID -> writeEmptyResult(desc, out, offset);
            case OPTIONAL -> {
                Optional<?> optional = (Optional<?>) result;
                yield optional.isEmpty()
                        ? writeOptionalNotFound(out, offset)
                        : writeAnnotatedResultOnce(desc, optional.get(), out, offset);
            }
            case DYNAMIC -> writeDynamicTopLevelResult(desc, result, out, offset);
            case OBJECT -> writeKnownObjectResult(desc, result, out, offset);
            case RAW -> {
                RawResponse raw = (RawResponse) result;
                yield writeRawResponse(raw, defaultRawResponseStatus(raw), EMPTY_BYTES, out, offset);
            }
            case RESPONSE_ENTITY -> writeResponseEntityOrStatic(desc, (ResponseEntity<?>) result, out, offset);
        };
    }

    private int writeResponseEntityOrStatic(
            HandlerDescriptor desc, ResponseEntity<?> entity, ByteBuffer out, int offset) {
        if (entity.getBody() instanceof RawResponse raw && raw.getNativeId() > 0) {
            int status = entity.getStatus() != null ? entity.getStatus().getCode() : 200;
            return writeStaticResponseFrame(
                    raw.getNativeId(), raw.nativeStatus(status), encodeEntityHeaders(entity), raw, out, offset);
        }
        return writeResponseEntity(
                entity, desc.defaultContentTypeHeader, desc.customResponseStatus, desc.defaultFramePrefix,
                desc.directResponseWriter, desc.dslResponseWriter,
                desc.directWriterExpectedType, desc.directWriterMatchesContainer, out, offset);
    }

    private int writeDynamicTopLevelResult(
            HandlerDescriptor desc, Object result, ByteBuffer out, int offset) {
        // Raw bodies already contain encoded bytes. Keep both Java and native
        // bodies independent of the generic DTO/producer serializer graph.
        if (result instanceof RawResponse raw) {
            return writeRawResponse(raw, defaultRawResponseStatus(raw), EMPTY_BYTES, out, offset);
        }
        if (result instanceof ResponseEntity<?> entity) {
            return writeResponseEntityOrStatic(desc, entity, out, offset);
        }
        return writeAnnotatedResultOnce(desc, result, out, offset);
    }

    private int writeKnownObjectResult(
            HandlerDescriptor desc, Object result, ByteBuffer out, int offset) {
        if (desc.responseType != Void.class) {
            return writeObjectFrame(
                    desc.customResponseStatus, result, desc.defaultContentTypeHeader,
                    desc.defaultFramePrefix, desc.directResponseWriter, desc.dslResponseWriter,
                    desc.directWriterExpectedType, desc.directWriterMatchesContainer, out, offset);
        }
        return writeEmptyResult(desc, out, offset);
    }

    private int writeEmptyResult(HandlerDescriptor desc, ByteBuffer out, int offset) {
        if (desc.customResponseStatus != 200) {
            return writeFrameWithBytes(desc.customResponseStatus, desc.defaultContentTypeHeader, EMPTY_BYTES, out, offset);
        }
        return 0;
    }

    private int writeAnnotatedResultOnce(
            HandlerDescriptor desc, Object result, ByteBuffer out, int offset) {
        if (result == null) {
            return writeEmptyResult(desc, out, offset);
        }
        if (result instanceof Optional<?> optional) {
            if (optional.isEmpty()) {
                return writeOptionalNotFound(out, offset);
            }
            result = optional.get();
        }
        if (result instanceof Integer) {
            return (Integer) result;
        }
        if (result instanceof FileResponse fileResponse) {
            return writeFileResponse(fileResponse, 200, EMPTY_BYTES, out, offset);
        }
        if (result instanceof SseEmitter sseEmitter) {
            return writeStreamResponse(sseEmitter, sseEmitter.statusCode(), EMPTY_BYTES, out, offset);
        }
        if (result instanceof RawResponse rawResponse) {
            return writeRawResponse(rawResponse, defaultRawResponseStatus(rawResponse), EMPTY_BYTES, out, offset);
        }
        if (result instanceof DirectJsonResponse<?> directJsonResponse) {
            return writeDirectJsonResponse(
                    directJsonResponse,
                    directJsonResponse.getStatusCode(),
                    EMPTY_BYTES,
                    out,
                    offset
            );
        }
        if (result instanceof JsonProducerResponse producerResponse) {
            return writeJsonProducerResponse(
                    producerResponse,
                    producerResponse.getStatusCode(),
                    EMPTY_BYTES,
                    out,
                    offset
            );
        }
        if (result instanceof JsonBodyProducer producer) {
            return writeJsonBodyProducer(producer, 200, EMPTY_BYTES, desc.defaultContentTypeHeader, out, offset);
        }
        if (result instanceof ResponseEntity<?> responseEntity) {
            return writeResponseEntity(
                    responseEntity, desc.defaultContentTypeHeader, desc.directResponseWriter,
                    desc.directWriterExpectedType, desc.directWriterMatchesContainer, out, offset);
        }

        if (result != null && desc.responseType != Void.class) {
            return writeObjectFrame(
                    desc.customResponseStatus, result, desc.defaultContentTypeHeader,
                    desc.defaultFramePrefix, desc.directResponseWriter,
                    desc.directWriterExpectedType, desc.directWriterMatchesContainer, out, offset);
        }

        return writeEmptyResult(desc, out, offset);
    }

    /**
     * Fast parameter parsing into RequestValueMap.
     */
    private void parseParamsFast(RequestValueMap map, String params, boolean plusAsSpace, String[] wantedNames) {
        if (params == null || params.isEmpty()) return;

        int start = 0;
        int len = params.length();
        while (start < len) {
            int end = params.indexOf('&', start);
            if (end < 0) end = len;
            int eqIdx = params.indexOf('=', start, end);
            if (eqIdx > start) {
                String key = matchWantedParamName(params, start, eqIdx, plusAsSpace, wantedNames);
                if (key != null) {
                    String value = UrlCodec.decodeComponent(params.substring(eqIdx + 1, end), plusAsSpace);
                    map.put(key, value);
                }
            }
            start = end + 1;
        }
    }

    /**
     * Fast header parsing into RequestValueMap.
     */
    private void parseHeadersFast(RequestValueMap map, String headers, String[] wantedNames) {
        if (headers == null || headers.isEmpty()) return;

        int start = 0;
        int len = headers.length();
        while (start < len) {
            int end = headers.indexOf('\n', start);
            if (end < 0) end = len;
            int colonIdx = headers.indexOf(':', start, end);
            if (colonIdx > start) {
                int keyStart = trimLeft(headers, start, colonIdx);
                int keyEnd = trimRight(headers, keyStart, colonIdx);
                String key = matchWantedHeaderName(headers, keyStart, keyEnd, wantedNames);
                if (key != null) {
                    int valueStart = trimLeft(headers, colonIdx + 1, end);
                    int valueEnd = trimRight(headers, valueStart, end);
                    String value = headers.substring(valueStart, valueEnd);
                    map.put(key, value);
                }
            }
            start = end + 1;
        }
    }

    private Object tryInvokeSingleRawValue(
            HandlerDescriptor desc,
            String pathParams,
            String queryString,
            String headers
    ) throws Throwable {
        MethodMetadata metadata = desc.metadata;
        if (metadata.needsBody || !desc.compiledInvoker.acceptsSingleRawValue()) {
            return SINGLE_VALUE_FAST_PATH_MISS;
        }

        if (metadata.needsPathParams
                && !metadata.needsQueryParams
                && !metadata.needsHeaders
                && metadata.pathParamNames.length == 1) {
            String value = findParamValue(pathParams, metadata.pathParamNames[0], false);
            return desc.compiledInvoker.invokeSingleRawValue(value);
        }

        if (metadata.needsQueryParams
                && !metadata.needsPathParams
                && !metadata.needsHeaders
                && metadata.queryParamNames.length == 1) {
            String value = findParamValue(queryString, metadata.queryParamNames[0], true);
            return desc.compiledInvoker.invokeSingleRawValue(value);
        }

        if (metadata.needsHeaders
                && !metadata.needsPathParams
                && !metadata.needsQueryParams
                && !metadata.needsCookies
                && metadata.headerNames.length == 1) {
            String value = findHeaderValue(headers, metadata.headerNames[0]);
            return desc.compiledInvoker.invokeSingleRawValue(value);
        }

        if (metadata.needsCookies
                && !metadata.needsPathParams
                && !metadata.needsQueryParams
                && metadata.headerNames.length == 1
                && "cookie".equals(metadata.headerNames[0])) {
            String cookieHeader = findHeaderValue(headers, "cookie");
            return desc.compiledInvoker.invokeSingleRawValue(cookieHeader);
        }

        return SINGLE_VALUE_FAST_PATH_MISS;
    }

    private String findParamValue(String params, String name, boolean plusAsSpace) {
        if (params == null || params.isEmpty() || name == null || name.isEmpty()) {
            return null;
        }

        String found = null;
        int start = 0;
        int eqIdx = -1;
        int len = params.length();

        for (int i = 0; i <= len; i++) {
            char ch = i < len ? params.charAt(i) : '&';
            if (i < len && ch == '=' && eqIdx < 0) {
                eqIdx = i;
                continue;
            }
            if (i == len || ch == '&') {
                if (i > start && eqIdx > start && eqIdx < i
                        && matchesParamName(params, start, eqIdx, plusAsSpace, name)) {
                    found = UrlCodec.decodeComponent(params.substring(eqIdx + 1, i), plusAsSpace);
                }
                start = i + 1;
                eqIdx = -1;
            }
        }

        return found;
    }

    private String findHeaderValue(String headers, String name) {
        if (headers == null || headers.isEmpty() || name == null || name.isEmpty()) {
            return null;
        }

        String found = null;
        int start = 0;
        int colonIdx = -1;
        int len = headers.length();

        for (int i = 0; i <= len; i++) {
            char ch = i < len ? headers.charAt(i) : '\n';
            if (i < len && ch == ':' && colonIdx < 0) {
                colonIdx = i;
                continue;
            }
            if (i == len || ch == '\n') {
                if (i > start && colonIdx > start && colonIdx < i) {
                    int keyStart = trimLeft(headers, start, colonIdx);
                    int keyEnd = trimRight(headers, keyStart, colonIdx);
                    if (regionEqualsIgnoreCase(headers, keyStart, keyEnd, name)) {
                        int valueStart = trimLeft(headers, colonIdx + 1, i);
                        int valueEnd = trimRight(headers, valueStart, i);
                        found = headers.substring(valueStart, valueEnd);
                    }
                }
                start = i + 1;
                colonIdx = -1;
            }
        }

        return found;
    }

    private String matchWantedParamName(
            String params,
            int start,
            int end,
            boolean plusAsSpace,
            String[] wantedNames
    ) {
        if (wantedNames == null || wantedNames.length == 0) {
            return UrlCodec.decodeComponent(params.substring(start, end), plusAsSpace);
        }

        for (String wanted : wantedNames) {
            if (regionEquals(params, start, end, wanted)) {
                return wanted;
            }
        }

        boolean encoded = false;
        for (int i = start; i < end; i++) {
            char ch = params.charAt(i);
            if (ch == '%' || (plusAsSpace && ch == '+')) {
                encoded = true;
                break;
            }
        }
        if (!encoded) {
            return null;
        }

        String decoded = UrlCodec.decodeComponent(params.substring(start, end), plusAsSpace);
        for (String wanted : wantedNames) {
            if (wanted.equals(decoded)) {
                return wanted;
            }
        }
        return null;
    }

    private boolean matchesParamName(
            String params,
            int start,
            int end,
            boolean plusAsSpace,
            String wanted
    ) {
        if (regionEquals(params, start, end, wanted)) {
            return true;
        }

        boolean encoded = false;
        for (int i = start; i < end; i++) {
            char ch = params.charAt(i);
            if (ch == '%' || (plusAsSpace && ch == '+')) {
                encoded = true;
                break;
            }
        }
        return encoded && wanted.equals(UrlCodec.decodeComponent(params.substring(start, end), plusAsSpace));
    }

    private String matchWantedHeaderName(String headers, int start, int end, String[] wantedNames) {
        if (start >= end) {
            return null;
        }
        if (wantedNames == null || wantedNames.length == 0) {
            return headers.substring(start, end).toLowerCase(Locale.ROOT);
        }
        for (String wanted : wantedNames) {
            if (regionEqualsIgnoreCase(headers, start, end, wanted)) {
                return wanted;
            }
        }
        return null;
    }

    private static boolean regionEquals(String value, int start, int end, String expected) {
        int len = end - start;
        if (expected == null || expected.length() != len) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            if (value.charAt(start + i) != expected.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean regionEqualsIgnoreCase(String value, int start, int end, String expected) {
        int len = end - start;
        if (expected == null || expected.length() != len) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char a = value.charAt(start + i);
            char b = expected.charAt(i);
            if (a == b) {
                continue;
            }
            if (Character.toLowerCase(a) != b) {
                return false;
            }
        }
        return true;
    }

    private static int trimLeft(String value, int start, int end) {
        int i = start;
        while (i < end) {
            char ch = value.charAt(i);
            if (ch != ' ' && ch != '\t') {
                break;
            }
            i++;
        }
        return i;
    }

    private static int trimRight(String value, int start, int end) {
        int i = end;
        while (i > start) {
            char ch = value.charAt(i - 1);
            if (ch != ' ' && ch != '\t' && ch != '\r') {
                break;
            }
            i--;
        }
        return i;
    }

    private Object invokeAnnotatedHandle(
            HandlerDescriptor desc,
            byte[] body,
            RequestValueMap params,
            RequestValueMap queryParams,
            RequestValueMap headers
    ) throws Throwable {
        return desc.compiledInvoker.invoke(body, params, queryParams, headers);
    }

    private Object invokeAnnotatedHandleDirect(
            HandlerDescriptor desc,
            ByteBuffer body,
            int bodyLen,
            RequestValueMap params,
            RequestValueMap queryParams,
            RequestValueMap headers
    ) throws Throwable {
        return desc.compiledInvoker.invokeDirect(body, bodyLen, params, queryParams, headers);
    }

    private int safeBodyLength(ByteBuffer body, int length) {
        return RequestBodyBinding.checkedLength(body, length);
    }

    private ByteBuffer duplicateBody(ByteBuffer body, int length) {
        return safeBodyLength(body, length) == 0 ? null : RequestBodyBinding.readOnlyView(body, length);
    }

    private byte[] toByteArray(ByteBuffer body, int length) {
        if (body == null || length <= 0) {
            return EMPTY_BYTES;
        }

        ByteBuffer duplicate = body.duplicate();
        duplicate.position(0);
        int safeLength = Math.min(length, duplicate.capacity());
        duplicate.limit(safeLength);
        byte[] bytes = new byte[safeLength];
        duplicate.get(bytes);
        return bytes;
    }

    private String findCookieValue(String cookieHeader, String name) {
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
                String cookieName = UrlCodec.decodeComponent(cookieHeader.substring(start, eqIdx).trim(), false);
                if (name.equals(cookieName)) {
                    return UrlCodec.decodeComponent(cookieHeader.substring(eqIdx + 1, end).trim(), false);
                }
            }
            start = end + 1;
        }
        return null;
    }

    /**
     * Write ResponseEntity to buffer.
     */
    private int writeResponseEntity(
            ResponseEntity<?> responseEntity,
            byte[] defaultContentTypeHeader,
            ByteBuffer out,
            int offset
    ) {
        return writeResponseEntity(responseEntity, defaultContentTypeHeader, 200, null, null, null, null, false, out, offset);
    }

    private int writeResponseEntity(
            ResponseEntity<?> responseEntity,
            byte[] defaultContentTypeHeader,
            DirectJsonWriter<Object> directWriter,
            Class<?> expectedBodyType,
            ByteBuffer out,
            int offset
    ) {
        return writeResponseEntity(
                responseEntity, defaultContentTypeHeader, 200, null, directWriter, null, expectedBodyType, false, out, offset);
    }

    private int writeResponseEntity(
            ResponseEntity<?> responseEntity,
            byte[] defaultContentTypeHeader,
            DirectJsonWriter<Object> directWriter,
            Class<?> expectedBodyType,
            boolean matchesContainer,
            ByteBuffer out,
            int offset
    ) {
        return writeResponseEntity(
                responseEntity, defaultContentTypeHeader, 200, null, directWriter, null,
                expectedBodyType, matchesContainer, out, offset);
    }

    private int writeResponseEntity(
            ResponseEntity<?> responseEntity,
            byte[] defaultContentTypeHeader,
            int defaultStatus,
            byte[] defaultFramePrefix,
            DirectJsonWriter<Object> directWriter,
            com.dslplatform.json.JsonWriter.WriteObject<Object> dslWriter,
            Class<?> expectedBodyType,
            boolean matchesContainer,
            ByteBuffer out,
            int offset
    ) {
        int statusCode = responseEntity.getStatus() != null
                ? responseEntity.getStatus().getCode()
                : 200;
        Object body = responseEntity.getBody();
        boolean hasHeaders = responseEntity.hasHeaders();
        byte[] headerBytes;
        if (!hasHeaders) {
            headerBytes = body != null && !(body instanceof FileResponse) && !(body instanceof SseEmitter) && !(body instanceof RawResponse)
                    ? (defaultContentTypeHeader != null ? defaultContentTypeHeader : DEFAULT_JSON_CONTENT_TYPE_HEADER)
                    : EMPTY_BYTES;
        } else {
            headerBytes = body != null && !(body instanceof FileResponse) && !(body instanceof SseEmitter) && !(body instanceof RawResponse)
                    ? encodeEntityHeadersWithDefaultContentType(responseEntity, defaultContentTypeHeader)
                    : encodeEntityHeaders(responseEntity);
        }
        int frameAndHeadersSize = RESPONSE_FRAME_HEADER_SIZE + headerBytes.length;

        if (body == null) {
            return writeFrameWithBytes(statusCode, headerBytes, EMPTY_BYTES, out, offset);
        }

        if (body instanceof FileResponse fileResponse) {
            return writeFileResponse(fileResponse, statusCode, headerBytes, out, offset);
        }

        if (body instanceof SseEmitter sseEmitter) {
            return writeStreamResponse(sseEmitter, statusCode, headerBytes, out, offset);
        }

        if (body instanceof RawResponse rawResponse) {
            return writeRawResponse(rawResponse, statusCode, headerBytes, out, offset);
        }

        if (body instanceof DirectJsonResponse<?> directJsonResponse) {
            return writeDirectJsonResponse(directJsonResponse, statusCode, headerBytes, out, offset);
        }

        if (body instanceof JsonProducerResponse producerResponse) {
            return writeJsonProducerResponse(producerResponse, statusCode, headerBytes, out, offset);
        }

        if (body instanceof JsonBodyProducer producer) {
            return writeJsonBodyProducer(producer, statusCode, headerBytes, descDefaultContentType(defaultContentTypeHeader), out, offset);
        }

        byte[] prefix = (!hasHeaders && statusCode == defaultStatus) ? defaultFramePrefix : null;
        if (directWriter != null && (matchesContainer
                ? expectedBodyType.isInstance(body)
                : expectedBodyType == body.getClass())) {
            return prefix != null
                    ? JsonBufferWriter.writeDirectObjectFrame(directWriter, body, prefix, out, offset)
                    : JsonBufferWriter.writeDirectObjectFrame(directWriter, body, statusCode, headerBytes, out, offset);
        }
        if (directWriter == null && body instanceof String) {
            return prefix != null
                    ? JsonBufferWriter.writeDirectObjectFrame(BUILTIN_STRING_WRITER, body, prefix, out, offset)
                    : JsonBufferWriter.writeDirectObjectFrame(BUILTIN_STRING_WRITER, body, statusCode, headerBytes, out, offset);
        }

        int bodyOffset = offset + frameAndHeadersSize;
        int bodyLen = writeResponseBody(body, directWriter, dslWriter, expectedBodyType, matchesContainer, out, bodyOffset);
        if (bodyLen < 0) {
            return -(frameAndHeadersSize + -bodyLen);
        }

        writeFrameHeader(statusCode, headerBytes, bodyLen, out, offset);
        return frameAndHeadersSize + bodyLen;
    }

    /**
     * Write error response to buffer.
     */
    private int writeError(ByteBuffer out, int offset, String internalMessage) {
        return writeError(out, offset, new IllegalStateException(internalMessage));
    }

    private int writeError(ByteBuffer out, int offset, Throwable error) {
        BufferedResultRetry pending = BUFFERED_RESULT_RETRY.get();
        if (pending != null && pending.registry == this) {
            Object abandoned = pending.result;
            pending.clear();
            closeManagedBody(abandoned);
        }
        NativeBridge.captureGlowrootError(error);
        Object handled = exceptionHandlers.handleException(error);
        if (handled != null) {
            return writeExceptionHandlerResult(handled, out, offset);
        }
        HttpErrorMapper.MappedError mapped = HttpErrorMapper.map(error);
        return HttpErrorMapper.writeErrorFrame(mapped, out, offset);
    }

    private int writeExceptionHandlerResult(Object result, ByteBuffer out, int offset) {
        try {
            return retainBufferedResult(writeExceptionHandlerResultOnce(result, out, offset), null, result, 2);
        } catch (RuntimeException | Error failure) {
            closeManagedBody(result);
            throw failure;
        }
    }

    private int writeExceptionHandlerResultOnce(Object result, ByteBuffer out, int offset) {
        if (result instanceof ResponseEntity<?> responseEntity) {
            return writeResponseEntity(responseEntity, DEFAULT_JSON_CONTENT_TYPE_HEADER, out, offset);
        }
        if (result instanceof RawResponse rawResponse) {
            return writeRawResponse(rawResponse, 500, EMPTY_BYTES, out, offset);
        }
        if (result instanceof DirectJsonResponse<?> directJsonResponse) {
            return writeDirectJsonResponse(
                    directJsonResponse,
                    directJsonResponse.getStatusCode(),
                    EMPTY_BYTES,
                    out,
                    offset);
        }
        if (result instanceof JsonProducerResponse producerResponse) {
            return writeJsonProducerResponse(
                    producerResponse,
                    producerResponse.getStatusCode(),
                    EMPTY_BYTES,
                    out,
                    offset);
        }
        if (result instanceof JsonBodyProducer producer) {
            return writeJsonBodyProducer(
                    producer,
                    500,
                    EMPTY_BYTES,
                    DEFAULT_JSON_CONTENT_TYPE_HEADER,
                    out,
                    offset);
        }
        return writeObjectFrame(500, result, DEFAULT_JSON_CONTENT_TYPE_HEADER, out, offset);
    }

    private int writeObjectFrame(
            int statusCode,
            Object body,
            byte[] headerBytes,
            ByteBuffer out,
            int offset
    ) {
        return writeObjectFrame(statusCode, body, headerBytes, null, null, null, null, false, out, offset);
    }

    private int writeObjectFrame(
            int statusCode,
            Object body,
            byte[] headerBytes,
            byte[] preencodedPrefix,
            DirectJsonWriter<Object> directWriter,
            Class<?> expectedBodyType,
            boolean matchesContainer,
            ByteBuffer out,
            int offset
    ) {
        return writeObjectFrame(statusCode, body, headerBytes, preencodedPrefix, directWriter, null,
                expectedBodyType, matchesContainer, out, offset);
    }

    private int writeObjectFrame(
            int statusCode,
            Object body,
            byte[] headerBytes,
            byte[] preencodedPrefix,
            DirectJsonWriter<Object> directWriter,
            com.dslplatform.json.JsonWriter.WriteObject<Object> dslWriter,
            Class<?> expectedBodyType,
            boolean matchesContainer,
            ByteBuffer out,
            int offset
    ) {
        byte[] safeHeaderBytes = headerBytes != null ? headerBytes : DEFAULT_JSON_CONTENT_TYPE_HEADER;
        if (body != null) {
            if (directWriter != null && (matchesContainer
                    ? expectedBodyType.isInstance(body)
                    : expectedBodyType == body.getClass())) {
                return preencodedPrefix != null
                        ? JsonBufferWriter.writeDirectObjectFrame(directWriter, body, preencodedPrefix, out, offset)
                        : JsonBufferWriter.writeDirectObjectFrame(directWriter, body, statusCode, safeHeaderBytes, out, offset);
            }
            if (directWriter == null && body instanceof String) {
                return preencodedPrefix != null
                        ? JsonBufferWriter.writeDirectObjectFrame(BUILTIN_STRING_WRITER, body, preencodedPrefix, out, offset)
                        : JsonBufferWriter.writeDirectObjectFrame(BUILTIN_STRING_WRITER, body, statusCode, safeHeaderBytes, out, offset);
            }
        }
        int bodyLen = 0;
        if (body != null) {
            bodyLen = writeResponseBody(
                    body, directWriter, dslWriter, expectedBodyType, matchesContainer, out,
                    offset + RESPONSE_FRAME_HEADER_SIZE + safeHeaderBytes.length);
            if (bodyLen < 0) {
                return -(RESPONSE_FRAME_HEADER_SIZE + safeHeaderBytes.length + -bodyLen);
            }
        }
        writeFrameHeader(statusCode, safeHeaderBytes, bodyLen, out, offset);
        return RESPONSE_FRAME_HEADER_SIZE + safeHeaderBytes.length + bodyLen;
    }

    private static int writeResponseBody(
            Object body,
            DirectJsonWriter<Object> directWriter,
            com.dslplatform.json.JsonWriter.WriteObject<Object> dslWriter,
            Class<?> expectedBodyType,
            boolean matchesContainer,
            ByteBuffer out,
            int offset) {
        if (directWriter != null && (matchesContainer
                ? expectedBodyType.isInstance(body)
                : expectedBodyType == body.getClass())) {
            return directWriter.writeScoped(body, out, offset);
        }
        if (dslWriter != null && expectedBodyType == body.getClass()) {
            return DslJsonService.writeToBufferWithoutDirectWriter(body, dslWriter, out, offset);
        }
        if (expectedBodyType != null && expectedBodyType != Object.class) {
            return DslJsonService.writeToBufferWithoutDirectWriter(body, out, offset);
        }
        return DslJsonService.writeToBuffer(body, out, offset);
    }

    private int writeDirectJsonResponse(
            DirectJsonResponse<?> response,
            int statusCode,
            byte[] entityHeaderBytes,
            ByteBuffer out,
            int offset
    ) {
        byte[] directHeaderBytes = entityHeaderBytes.length == 0
                ? response.getEncodedHeadersWithDefaultJson()
                : response.getEncodedHeaders();
        int headersLen = entityHeaderBytes.length + directHeaderBytes.length;
        int frameAndHeadersSize = RESPONSE_FRAME_HEADER_SIZE + headersLen;
        int bodyOffset = offset + frameAndHeadersSize;
        int bodyLen = response.writeBody(out, bodyOffset);
        if (bodyLen < 0) {
            return -(frameAndHeadersSize + -bodyLen);
        }
        int totalSize = frameAndHeadersSize + bodyLen;
        if (totalSize > out.capacity() - offset) {
            return -totalSize;
        }

        out.position(offset);
        out.put(RESPONSE_FRAME_MAGIC);
        out.putShort((short) statusCode);
        out.putInt(headersLen);
        out.putInt(bodyLen);
        if (entityHeaderBytes.length > 0) {
            out.put(entityHeaderBytes);
        }
        if (directHeaderBytes.length > 0) {
            out.put(directHeaderBytes);
        }
        return totalSize;
    }

    private int writeJsonProducerResponse(
            JsonProducerResponse response,
            int statusCode,
            byte[] entityHeaderBytes,
            ByteBuffer out,
            int offset
    ) {
        byte[] producerHeaderBytes = entityHeaderBytes.length == 0
                ? response.getEncodedHeadersWithDefaultJson()
                : response.getEncodedHeaders();
        int headersLen = entityHeaderBytes.length + producerHeaderBytes.length;
        int frameAndHeadersSize = RESPONSE_FRAME_HEADER_SIZE + headersLen;
        int bodyOffset = offset + frameAndHeadersSize;
        int bodyLen = response.writeBody(out, bodyOffset);
        if (bodyLen < 0) {
            return -(frameAndHeadersSize + -bodyLen);
        }
        int totalSize = frameAndHeadersSize + bodyLen;
        if (totalSize > out.capacity() - offset) {
            return -totalSize;
        }

        out.position(offset);
        out.put(RESPONSE_FRAME_MAGIC);
        out.putShort((short) statusCode);
        out.putInt(headersLen);
        out.putInt(bodyLen);
        if (entityHeaderBytes.length > 0) {
            out.put(entityHeaderBytes);
        }
        if (producerHeaderBytes.length > 0) {
            out.put(producerHeaderBytes);
        }
        return totalSize;
    }

    private int writeJsonBodyProducer(
            JsonBodyProducer producer,
            int statusCode,
            byte[] headerBytes,
            byte[] defaultContentTypeHeader,
            ByteBuffer out,
            int offset
    ) {
        byte[] safeHeaderBytes = headerBytes.length == 0
                ? defaultContentTypeHeader
                : headerBytes;
        int frameAndHeadersSize = RESPONSE_FRAME_HEADER_SIZE + safeHeaderBytes.length;
        int bodyOffset = offset + frameAndHeadersSize;
        int bodyLen = producer.writeScoped(out, bodyOffset);
        if (bodyLen < 0) {
            return -(frameAndHeadersSize + -bodyLen);
        }
        int totalSize = frameAndHeadersSize + bodyLen;
        if (totalSize > out.capacity() - offset) {
            return -totalSize;
        }

        writeFrameHeader(statusCode, safeHeaderBytes, bodyLen, out, offset);
        return totalSize;
    }

    private byte[] descDefaultContentType(byte[] defaultContentTypeHeader) {
        return defaultContentTypeHeader != null ? defaultContentTypeHeader : DEFAULT_JSON_CONTENT_TYPE_HEADER;
    }

    private int writeFrameWithBytes(
            int statusCode,
            byte[] headerBytes,
            byte[] bodyBytes,
            ByteBuffer out,
            int offset
    ) {
        int totalSize = RESPONSE_FRAME_HEADER_SIZE + headerBytes.length + bodyBytes.length;
        if (totalSize > out.capacity() - offset) {
            return -totalSize;
        }

        writeFrameHeader(statusCode, headerBytes, bodyBytes.length, out, offset);
        out.position(offset + RESPONSE_FRAME_HEADER_SIZE + headerBytes.length);
        out.put(bodyBytes);
        return totalSize;
    }

    private static int defaultRawResponseStatus(RawResponse response) {
        // Zero preserves a transient body's native status; static/Java responses keep default 200.
        return response.getNativeId() > 0 && response.ownsNativeResponse() ? 0 : 200;
    }

    private int writeRawResponse(
            RawResponse rawResponse,
            int statusCode,
            byte[] entityHeaderBytes,
            ByteBuffer out,
            int offset
    ) {
        if (rawResponse.getNativeId() > 0) {
            return writeStaticResponseFrame(
                    rawResponse.getNativeId(),
                    rawResponse.nativeStatus(statusCode),
                    entityHeaderBytes,
                    rawResponse,
                    out,
                    offset
            );
        }

        int rawHeaderLen = rawResponse.encodedHeadersLength();
        byte[] bodyBytes = rawResponse.getBody();
        int headersLen = entityHeaderBytes.length + rawHeaderLen;
        int totalSize = RESPONSE_FRAME_HEADER_SIZE + headersLen + bodyBytes.length;
        if (totalSize > out.capacity() - offset) {
            return -totalSize;
        }

        out.position(offset);
        out.put(RESPONSE_FRAME_MAGIC);
        out.putShort((short) statusCode);
        out.putInt(headersLen);
        out.putInt(bodyBytes.length);
        if (entityHeaderBytes.length > 0) {
            out.put(entityHeaderBytes);
        }
        if (rawHeaderLen > 0) {
            rawResponse.writeEncodedHeadersTo(out);
        }
        if (bodyBytes.length > 0) {
            out.put(bodyBytes);
        }
        return totalSize;
    }

    private int writeStaticResponseFrame(
            int nativeId,
            int statusCode,
            byte[] entityHeaderBytes,
            RawResponse rawResponse,
            ByteBuffer out,
            int offset
    ) {
        int rawHeaderLen = rawResponse.encodedHeadersLength();
        int headersLen = entityHeaderBytes.length + rawHeaderLen;
        int totalSize = RESPONSE_FRAME_HEADER_SIZE + headersLen;
        if (totalSize > out.capacity() - offset) {
            return -totalSize;
        }

        out.position(offset);
        out.put(STATIC_RESPONSE_FRAME_MAGIC);
        out.putShort((short) statusCode);
        out.putInt(headersLen);
        out.putInt(nativeId);
        if (entityHeaderBytes.length > 0) {
            out.put(entityHeaderBytes);
        }
        if (rawHeaderLen > 0) {
            rawResponse.writeEncodedHeadersTo(out);
        }
        return totalSize;
    }

    private int writeFileResponse(
            FileResponse fileResponse,
            int statusCode,
            byte[] entityHeaderBytes,
            ByteBuffer out,
            int offset
    ) {
        byte[] fileHeaderBytes = fileResponse.getEncodedHeaders();
        byte[] pathBytes = fileResponse.getAbsolutePath().getBytes(StandardCharsets.UTF_8);
        if (pathBytes.length == 0 || pathBytes.length > MAX_FILE_RESPONSE_PATH_BYTES) {
            return writeError(out, offset, "Invalid file response path");
        }

        int headersLen = entityHeaderBytes.length + fileHeaderBytes.length;
        int totalSize = RESPONSE_FRAME_HEADER_SIZE + headersLen + pathBytes.length;
        if (totalSize > out.capacity() - offset) {
            return -totalSize;
        }

        out.position(offset);
        out.put(FILE_RESPONSE_FRAME_MAGIC);
        out.putShort((short) statusCode);
        out.putInt(headersLen);
        out.putInt(pathBytes.length);
        if (entityHeaderBytes.length > 0) {
            out.put(entityHeaderBytes);
        }
        if (fileHeaderBytes.length > 0) {
            out.put(fileHeaderBytes);
        }
        out.put(pathBytes);
        return totalSize;
    }

    private int writeStreamResponse(
            SseEmitter emitter,
            int statusCode,
            byte[] entityHeaderBytes,
            ByteBuffer out,
            int offset
    ) {
        int headersLen = entityHeaderBytes.length;
        int totalSize = RESPONSE_FRAME_HEADER_SIZE + headersLen + 8;
        if (totalSize > out.capacity() - offset) {
            return -totalSize;
        }
        out.position(offset);
        out.put(STREAM_RESPONSE_FRAME_MAGIC);
        out.putShort((short) statusCode);
        out.putInt(headersLen);
        out.putInt(8);
        if (headersLen > 0) {
            out.put(entityHeaderBytes);
        }
        out.putLong(emitter.streamId());
        return totalSize;
    }

    private void writeFrameHeader(
            int statusCode,
            byte[] headerBytes,
            int bodyLen,
            ByteBuffer out,
            int offset
    ) {
        JsonBufferWriter.writeFrameHeader(statusCode, headerBytes, bodyLen, out, offset);
    }

    private byte[] encodeEntityHeaders(ResponseEntity<?> entity) {
        if (!entity.hasHeaders()) {
            return EMPTY_BYTES;
        }
        if (entity.usesInlineHeaders()) {
            int count = entity.inlineHeaderCount();
            int total = 0;
            boolean allAscii = true;
            for (int i = 0; i < count; i++) {
                String k = entity.inlineHeaderName(i);
                String v = entity.inlineHeaderValue(i);
                if (k == null || v == null) {
                    continue;
                }
                if ("Content-Type".equalsIgnoreCase(k)) {
                    v = normalizeTextualContentType(v);
                }
                if (!isAscii(k) || !isAscii(v)) {
                    allAscii = false;
                    break;
                }
                total += k.length() + 2 + v.length() + 1;
            }
            if (allAscii) {
                if (total == 0) {
                    return EMPTY_BYTES;
                }
                byte[] out = new byte[total];
                int pos = 0;
                for (int i = 0; i < count; i++) {
                    String k = entity.inlineHeaderName(i);
                    String v = entity.inlineHeaderValue(i);
                    if (k == null || v == null) {
                        continue;
                    }
                    if ("Content-Type".equalsIgnoreCase(k)) {
                        v = normalizeTextualContentType(v);
                    }
                    for (int j = 0; j < k.length(); j++) out[pos++] = (byte) k.charAt(j);
                    out[pos++] = ':';
                    out[pos++] = ' ';
                    for (int j = 0; j < v.length(); j++) out[pos++] = (byte) v.charAt(j);
                    out[pos++] = '\n';
                }
                return out;
            }
            StringBuilder sb = new StringBuilder(count * 32);
            for (int i = 0; i < count; i++) {
                String k = entity.inlineHeaderName(i);
                String v = entity.inlineHeaderValue(i);
                if (k == null || v == null) {
                    continue;
                }
                String value = "Content-Type".equalsIgnoreCase(k) ? normalizeTextualContentType(v) : v;
                sb.append(k).append(": ").append(value).append('\n');
            }
            return sb.length() == 0 ? EMPTY_BYTES : sb.toString().getBytes(StandardCharsets.UTF_8);
        }
        return encodeHeaders(entity.readOnlyHeaders());
    }

    private byte[] encodeEntityHeadersWithDefaultContentType(
            ResponseEntity<?> entity,
            byte[] defaultContentTypeHeader
    ) {
        if (entity.usesInlineHeaders()) {
            int count = entity.inlineHeaderCount();
            boolean sawCt = false;
            for (int i = 0; i < count; i++) {
                if ("Content-Type".equalsIgnoreCase(entity.inlineHeaderName(i))) {
                    sawCt = true;
                    break;
                }
            }
            byte[] defaultHeader = defaultContentTypeHeader != null
                    ? defaultContentTypeHeader
                    : DEFAULT_JSON_CONTENT_TYPE_HEADER;
            // Fast ASCII single-pass encoding avoids StringBuilder + merged byte[] copy.
            int total = sawCt ? 0 : defaultHeader.length;
            boolean allAscii = true;
            for (int i = 0; i < count; i++) {
                String k = entity.inlineHeaderName(i);
                String v = entity.inlineHeaderValue(i);
                if (k == null || v == null) continue;
                if ("Content-Type".equalsIgnoreCase(k)) {
                    v = normalizeTextualContentType(v);
                }
                if (!isAscii(k) || !isAscii(v)) {
                    allAscii = false;
                    break;
                }
                total += k.length() + 2 + v.length() + 1;
            }
            if (allAscii) {
                byte[] out = new byte[total];
                int pos = 0;
                if (!sawCt) {
                    System.arraycopy(defaultHeader, 0, out, 0, defaultHeader.length);
                    pos = defaultHeader.length;
                }
                for (int i = 0; i < count; i++) {
                    String k = entity.inlineHeaderName(i);
                    String v = entity.inlineHeaderValue(i);
                    if (k == null || v == null) continue;
                    if ("Content-Type".equalsIgnoreCase(k)) {
                        v = normalizeTextualContentType(v);
                    }
                    for (int j = 0; j < k.length(); j++) out[pos++] = (byte) k.charAt(j);
                    out[pos++] = ':';
                    out[pos++] = ' ';
                    for (int j = 0; j < v.length(); j++) out[pos++] = (byte) v.charAt(j);
                    out[pos++] = '\n';
                }
                return out;
            }
        }
        return encodeHeadersWithDefaultContentType(entity.readOnlyHeaders(), defaultContentTypeHeader);
    }

    private static boolean isAscii(String s) {
        for (int i = 0, n = s.length(); i < n; i++) {
            if (s.charAt(i) > 0x7F) return false;
        }
        return true;
    }

    private byte[] encodeHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return EMPTY_BYTES;
        }

        StringBuilder sb = new StringBuilder(headers.size() * 32);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            String value = "Content-Type".equalsIgnoreCase(entry.getKey())
                    ? normalizeTextualContentType(entry.getValue())
                    : entry.getValue();
            sb.append(entry.getKey()).append(": ").append(value).append('\n');
        }

        if (sb.length() == 0) {
            return EMPTY_BYTES;
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private byte[] encodeHeadersWithDefaultContentType(
            Map<String, String> headers,
            byte[] defaultContentTypeHeader
    ) {
        byte[] headerBytes = encodeHeaders(headers);
        if (hasContentType(headers)) {
            return headerBytes;
        }
        byte[] defaultHeader = defaultContentTypeHeader != null
                ? defaultContentTypeHeader
                : DEFAULT_JSON_CONTENT_TYPE_HEADER;
        if (headerBytes.length == 0) {
            return defaultHeader;
        }
        byte[] merged = new byte[defaultHeader.length + headerBytes.length];
        System.arraycopy(defaultHeader, 0, merged, 0, defaultHeader.length);
        System.arraycopy(headerBytes, 0, merged, defaultHeader.length, headerBytes.length);
        return merged;
    }

    private boolean hasContentType(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return false;
        }
        for (String key : headers.keySet()) {
            if ("Content-Type".equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeTextualContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return contentType;
        }
        if (MediaType.APPLICATION_JSON_UTF8.equals(contentType)
                || "text/plain; charset=utf-8".equals(contentType)
                || "text/html; charset=utf-8".equals(contentType)) {
            return contentType;
        }
        if ("application/json".equals(contentType)) {
            return MediaType.APPLICATION_JSON_UTF8;
        }
        String value = contentType.trim();
        if (containsAsciiIgnoreCase(value, "charset=")) {
            return value;
        }
        if (startsWithAsciiIgnoreCase(value, "text/")
                || startsWithAsciiIgnoreCase(value, "application/json")
                || containsAsciiIgnoreCase(value, "+json")) {
            return value + "; charset=utf-8";
        }
        return value;
    }

    private static boolean startsWithAsciiIgnoreCase(String value, String prefix) {
        return value.length() >= prefix.length() && value.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private static boolean containsAsciiIgnoreCase(String value, String needle) {
        int n = needle.length();
        int max = value.length() - n;
        for (int i = 0; i <= max; i++) {
            if (value.regionMatches(true, i, needle, 0, n)) {
                return true;
            }
        }
        return false;
    }

    // ========================================
    // ASYNC HANDLER SUPPORT (CompletableFuture)
    // ========================================

    public CompletableFuture<byte[]> invokeAsync(
            int handlerId,
            byte[] inBytes,
            String pathParams,
            String queryString,
            String headers
    ) {
        return invokeAsyncFrame(handlerId, inBytes, pathParams, queryString, headers)
                .thenApply(frame -> {
                    try {
                        return frame.toByteArray();
                    } finally {
                        releaseAsyncResponseFrame(frame);
                    }
                });
    }

    public CompletableFuture<AsyncResponseFrame> invokeAsyncFrame(
            int handlerId,
            byte[] inBytes,
            String pathParams,
            String queryString,
            String headers
    ) {
        return invokeAsyncFrame(handlerId, inBytes, pathParams, queryString, headers, 0, null);
    }

    void dispatchAsyncFrame(int handlerId, long requestId, byte[] inBytes,
            String pathParams, String queryString, String headers,
            AsyncResponseCompletions<AsyncResponseFrame> completions) {
        java.util.Objects.requireNonNull(completions, "completions");
        invokeAsyncFrame(handlerId, inBytes, pathParams, queryString, headers, requestId, completions);
    }

    private CompletableFuture<AsyncResponseFrame> invokeAsyncFrame(
            int handlerId, byte[] inBytes, String pathParams, String queryString, String headers,
            long requestId, AsyncResponseCompletions<AsyncResponseFrame> completions) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return completeAsyncFrame(requestId,
                    encodeAsyncErrorFrame(new IllegalArgumentException("Unknown handlerId")), completions);
        }
        desc.recordInvocation();

        if (desc.isAsync) {
            try {
                Object raw = desc.guard == null
                        ? invokeAsyncRaw(desc, inBytes, pathParams, queryString, headers)
                        : invokeGuardedAsyncRaw(desc, inBytes, pathParams, queryString, headers);
                return encodeAsyncRawResult(desc, raw, requestId, completions);
            } catch (Throwable e) {
                return completeAsyncFrame(requestId, encodeAsyncErrorFrame(e), completions);
            }
        }

        return invokeSyncAsAsyncFrame(desc, inBytes, pathParams, queryString, headers, requestId, completions);
    }

    private Object invokeGuardedAsyncRaw(HandlerDescriptor desc, byte[] inBytes,
            String pathParams, String queryString, String headers) throws Throwable {
        enterGuard(desc, pathParams, queryString, headers, inBytes);
        boolean transferred = false;
        try {
            Object raw = invokeAsyncRaw(desc, inBytes, pathParams, queryString, headers);
            if (raw instanceof CompletionStage<?> stage) raw = exitGuardAsync(desc, stage);
            else exitGuard(desc, null);
            transferred = true;
            return raw;
        } catch (Throwable failure) {
            if (!transferred) exitGuard(desc, failure);
            throw failure;
        }
    }

    private CompletableFuture<AsyncResponseFrame> invokeSyncAsAsyncFrame(HandlerDescriptor desc, byte[] inBytes,
            String pathParams, String queryString, String headers, long requestId,
            AsyncResponseCompletions<AsyncResponseFrame> completions) {
        return observeAsyncFrame(requestId, asyncExecutor().submit(() -> {
            ByteBuffer buffer = asyncFramePool.acquire(initialAsyncFrameBytes);
            try {
                enterGuard(desc, pathParams, queryString, headers, inBytes);
                Throwable guardFailure = null;
                try {
                    buffer.clear();

                    int written;
                    if (desc.usesAnnotatedParams) {
                        written = invokeAnnotatedFast(desc, buffer, 0, inBytes, pathParams, queryString, headers);
                    } else {
                        written = invokeV4Async(desc, buffer, 0, inBytes, pathParams, queryString, headers);
                    }

                    return new AsyncResponseFrame(buffer, written);
                } catch (Throwable failure) {
                    guardFailure = failure;
                    throw failure;
                } finally {
                    exitGuard(desc, guardFailure);
                }

            } catch (Throwable e) {
                asyncFramePool.release(buffer);
                return encodeAsyncErrorFrame(e);
            }
        }), completions);
    }

    public CompletableFuture<AsyncResponseFrame> invokeAsyncFrameScopedDto(
            int handlerId, ByteBuffer body, int length,
            String pathParams, String queryString, String headers) {
        return invokeAsyncFrameScopedDto(handlerId, body, length, pathParams, queryString, headers, 0, null);
    }

    void dispatchAsyncFrameScopedDto(int handlerId, long requestId, ByteBuffer body, int length,
            String pathParams, String queryString, String headers,
            AsyncResponseCompletions<AsyncResponseFrame> completions) {
        java.util.Objects.requireNonNull(completions, "completions");
        invokeAsyncFrameScopedDto(handlerId, body, length, pathParams, queryString, headers, requestId, completions);
    }

    private CompletableFuture<AsyncResponseFrame> invokeAsyncFrameScopedDto(
            int handlerId, ByteBuffer body, int length, String pathParams, String queryString, String headers,
            long requestId, AsyncResponseCompletions<AsyncResponseFrame> completions) {
        HandlerDescriptor desc = descriptor(handlerId);
        try {
            if (desc == null || !desc.isAsync || !desc.usesAnnotatedParams || !desc.metadata.scopedNativeDecode) {
                throw new IllegalStateException("Handler has no scoped DTO-decode opt-in");
            }
            RequestBodyBinding.checkedLength(body, length);
            if (body != null && !body.isDirect()) {
                throw new IllegalStateException("Scoped DTO-decode input must be native direct storage");
            }
            RequestGuard guard = desc.guard;
            if (guard != null) {
                if (!guard.acceptsScopedContext() || guard.requiresAllMetadata()) {
                    // Defensive fallback before decoding or invoking business code, never after it.
                    byte[] owned = length == 0 ? EMPTY_BYTES : (byte[]) RequestBodyBinding.resolveDirect(
                            body, length, byte[].class, false, 0);
                    return invokeAsyncFrame(handlerId, owned, pathParams, queryString, headers, requestId, completions);
                }
                RequestGuardContext scoped = SCOPED_TEXT_GUARD_CONTEXT.get();
                scoped.resetText(pathParams, queryString, headers, null);
                try {
                    guard.before(scoped);
                } finally {
                    scoped.clearText();
                }
                desc.recordInvocation();
                Object raw;
                try {
                    raw = invokeAsyncScopedDtoRaw(desc, body, length, pathParams, queryString, headers);
                } catch (Throwable failure) {
                    guard.after(failure);
                    throw failure;
                }
                if (raw instanceof CompletionStage<?> stage) {
                    raw = guard.afterAsync(stage);
                } else {
                    guard.after(null);
                }
                return encodeAsyncRawResult(desc, raw, requestId, completions);
            }
            desc.recordInvocation();
            return encodeAsyncRawResult(desc, invokeAsyncScopedDtoRaw(desc, body, length,
                    pathParams, queryString, headers), requestId, completions);
        } catch (Throwable failure) {
            return completeAsyncFrame(requestId, encodeAsyncErrorFrame(failure), completions);
        }
    }

    private Object invokeAsyncScopedDtoRaw(HandlerDescriptor desc, ByteBuffer body, int length,
            String pathParams, String queryString, String headers) throws Throwable {
        RequestMaps maps = RequestMaps.borrow();
        RequestValueMap paramMap = maps.params;
        RequestValueMap queryMap = maps.queryFor(desc.metadata);
        RequestValueMap headerMap = maps.headers;
        try {
            if (desc.metadata.needsPathParams) {
                parseParamsFast(paramMap, pathParams, false, desc.metadata.pathParamNames);
            }
            if (desc.metadata.needsQueryParams) {
                parseParamsFast(queryMap, queryString, true, desc.metadata.queryParamNames);
            }
            if (desc.metadata.needsHeaders) {
                parseHeadersFast(headerMap, headers, desc.metadata.headerNames);
            }
            // Every resolver (including DTO decoding/validation) finishes before invocation.
            return invokeAnnotatedHandleDirect(desc, body, length, paramMap, queryMap, headerMap);
        } finally {
            maps.release();
        }
    }

    public CompletableFuture<AsyncResponseFrame> invokeAsyncFrameQueryInt(
            int handlerId,
            int queryInt
    ) {
        return invokeAsyncFrameQueryInt(handlerId, queryInt, 0, null);
    }

    void dispatchAsyncFrameQueryInt(int handlerId, long requestId, int queryInt,
            AsyncResponseCompletions<AsyncResponseFrame> completions) {
        java.util.Objects.requireNonNull(completions, "completions");
        invokeAsyncFrameQueryInt(handlerId, queryInt, requestId, completions);
    }

    private CompletableFuture<AsyncResponseFrame> invokeAsyncFrameQueryInt(int handlerId, int queryInt,
            long requestId, AsyncResponseCompletions<AsyncResponseFrame> completions) {
        HandlerDescriptor desc = descriptor(handlerId);

        if (desc == null) {
            return completeAsyncFrame(requestId,
                    encodeAsyncErrorFrame(new IllegalArgumentException("Unknown handlerId")), completions);
        }
        if (!desc.isAsync || !desc.usesDirectQueryInt || !desc.usesDirectScalarInt) {
            return completeAsyncFrame(requestId,
                    encodeAsyncErrorFrame(new IllegalArgumentException("Handler does not support async direct query int")), completions);
        }
        desc.recordInvocation();

        try {
            Object raw;
            if (desc.generatedPrimitiveBinding != null) {
                raw = desc.compiledInvoker.invokeInt(queryInt);
            } else if (desc.exactScalarIntHandle != null) {
                raw = (Object) desc.exactScalarIntHandle.invokeExact(queryInt);
            } else {
                raw = desc.handle.invoke(queryInt);
            }
            return encodeAsyncRawResult(desc, raw, requestId, completions);
        } catch (Throwable e) {
            return completeAsyncFrame(requestId, encodeAsyncErrorFrame(e), completions);
        }
    }

    private final AsyncResponseCompletions.ContextEncoder<HandlerDescriptor, Object, AsyncResponseFrame> asyncOutcomeEncoder =
            this::encodeAsyncOutcome;

    private CompletableFuture<AsyncResponseFrame> encodeAsyncRawResult(HandlerDescriptor desc, Object raw,
            long requestId, AsyncResponseCompletions<AsyncResponseFrame> completions) {
        if (raw instanceof CompletionStage<?> stage) {
            if (completions != null) {
                completions.observeMapped(requestId, stage, desc, asyncOutcomeEncoder);
                return null;
            }
            return stage.toCompletableFuture().handle((result, error) -> encodeAsyncOutcome(desc, result, error));
        }
        return completeAsyncFrame(requestId, encodeAsyncResultFrame(desc, raw), completions);
    }

    private AsyncResponseFrame encodeAsyncOutcome(HandlerDescriptor desc, Object result, Throwable error) {
        return error == null ? encodeAsyncResultFrame(desc, result) : encodeAsyncErrorFrame(error);
    }

    private static CompletableFuture<AsyncResponseFrame> completeAsyncFrame(long requestId,
            AsyncResponseFrame frame, AsyncResponseCompletions<AsyncResponseFrame> completions) {
        if (completions == null) return CompletableFuture.completedFuture(frame);
        completions.complete(requestId, frame);
        return null;
    }

    private static CompletableFuture<AsyncResponseFrame> observeAsyncFrame(long requestId,
            CompletableFuture<AsyncResponseFrame> frame,
            AsyncResponseCompletions<AsyncResponseFrame> completions) {
        if (completions == null) return frame;
        // Internal JNI dispatch has a sink; the public API still returns its frame future.
        completions.observe(requestId, frame);
        return null;
    }

    private Object invokeAsyncRaw(
            HandlerDescriptor desc,
            byte[] inBytes,
            String pathParams,
            String queryString,
            String headers
    ) throws Throwable {
        if (desc.usesAnnotatedParams) {
            if (desc.compiledInvoker.arity() == 0 && !desc.metadata.needsBody) {
                return desc.compiledInvoker.invokeNoArgs();
            }
            Object singleValueResult = tryInvokeSingleRawValue(desc, pathParams, queryString, headers);
            if (singleValueResult != SINGLE_VALUE_FAST_PATH_MISS) {
                return singleValueResult;
            }
            RequestMaps maps = RequestMaps.borrow();
            RequestValueMap paramMap = maps.params;
            RequestValueMap queryMap = maps.queryFor(desc.metadata);
            RequestValueMap headerMap = maps.headers;
            try {
                if (desc.metadata.needsPathParams) {
                    parseParamsFast(paramMap, pathParams, false, desc.metadata.pathParamNames);
                }
                if (desc.metadata.needsQueryParams) {
                    parseParamsFast(queryMap, queryString, true, desc.metadata.queryParamNames);
                }
                if (desc.metadata.needsHeaders) {
                    parseHeadersFast(headerMap, headers, desc.metadata.headerNames);
                }
                return invokeAnnotatedHandle(desc, inBytes, paramMap, queryMap, headerMap);
            } finally {
                maps.release();
            }
        }

        throw new IllegalStateException("Async handler has no safe non-borrowing invocation plan: " + desc.method);
    }

    private AsyncResponseFrame encodeAsyncResultFrame(HandlerDescriptor desc, Object result) {
        ByteBuffer buffer = null;
        try {
            // A native body already owns its headers and bytes. Do not build a
            // Java byte frame unless an older runtime needs the ABI-29 fallback.
            if (result instanceof ResponseEntity<?> entity
                    && entity.getBody() instanceof RawResponse raw
                    && raw.getNativeId() > 0 && raw.encodedHeadersLength() == 0
                    && !entity.hasHeaders()) {
                return new AsyncResponseFrame(raw.getNativeId(),
                        raw.nativeStatus(entity.getStatus() == null ? 200 : entity.getStatus().getCode()));
            }
            if (result instanceof RawResponse raw && raw.getNativeId() > 0
                    && raw.encodedHeadersLength() == 0) {
                return new AsyncResponseFrame(raw.getNativeId(), defaultRawResponseStatus(raw));
            }
            buffer = acquireAsyncFrame(result);
            if (result instanceof Integer written) {
                if (written < 0) {
                    throw new IllegalStateException("async direct response returned required size without retry: " + -written);
                }
                return new AsyncResponseFrame(buffer, written);
            }
            for (int attempt = 0; attempt < 3; attempt++) {
                buffer.clear();
                int written = processAsyncResult(desc, result, buffer, 0);
                if (written >= 0) {
                    return new AsyncResponseFrame(buffer, written);
                }
                int required = -written;
                if (required <= 0 || required > MAX_ASYNC_RESPONSE_FRAME_BYTES) {
                    throw new IllegalStateException("async response frame too large: " + required);
                }
                buffer = asyncFramePool.grow(buffer, required);
            }
            throw new IllegalStateException("async response frame retry exceeded");
        } catch (Throwable e) {
            closeManagedBody(result);
            if (buffer != null) asyncFramePool.release(buffer);
            return encodeAsyncErrorFrame(e);
        }
    }

    private AsyncResponseFrame encodeAsyncErrorFrame(Throwable e) {
        if (DEBUG) {
            FrameworkLogger.debugError(
                    "[HandlerRegistry] Async error: " + e.getClass().getName(),
                    e);
        }
        ByteBuffer buffer = null;
        Object handled = null;
        try {
            // Async growth owns this result locally; never replay the handler or touch a sync retry.
            NativeBridge.captureGlowrootError(e);
            handled = exceptionHandlers.handleException(e);
            HttpErrorMapper.MappedError mapped = handled == null ? HttpErrorMapper.map(e) : null;
            byte[] body = mapped == null ? null : HttpErrorMapper.toJsonBytes(mapped);
            buffer = acquireAsyncFrame(handled);
            for (int attempt = 0; attempt < 3; attempt++) {
                buffer.clear();
                int written = handled != null ? writeExceptionHandlerResultOnce(handled, buffer, 0)
                        : writeFrameWithBytes(mapped.status(), HttpErrorMapper.contentTypeHeader(), body, buffer, 0);
                if (written >= 0) {
                    return new AsyncResponseFrame(buffer, written);
                }
                int required = -written;
                if (required <= 0 || required > MAX_ASYNC_RESPONSE_FRAME_BYTES) {
                    throw new IllegalStateException("async error frame too large: " + required);
                }
                buffer = asyncFramePool.grow(buffer, required);
            }
            throw new IllegalStateException("async error frame retry exceeded");
        } catch (Throwable encodingFailure) {
            closeManagedBody(handled);
            if (buffer != null) asyncFramePool.release(buffer);
            HttpErrorMapper.MappedError mapped = HttpErrorMapper.map(encodingFailure);
            ByteBuffer fallback = asyncFramePool.acquire(initialAsyncFrameBytes);
            fallback.clear();
            byte[] body = HttpErrorMapper.toJsonBytes(mapped);
            int written = writeFrameWithBytes(
                    mapped.status(),
                    HttpErrorMapper.contentTypeHeader(),
                    body,
                    fallback,
                    0);
            return new AsyncResponseFrame(fallback, written);
        }
    }

    @SuppressWarnings("unchecked")
    private int invokeV4Async(
            HandlerDescriptor desc,
            ByteBuffer out,
            int offset,
            byte[] inBytes,
            String pathParams,
            String queryString,
            String headers
    ) throws Throwable {

        Object result = desc.handle.invoke(out, offset, inBytes, pathParams, queryString, headers);

        if (result instanceof CompletableFuture<?> future) {
            Object asyncResult = future.join();
            return processAsyncResult(desc, asyncResult, out, offset);
        }

        return processAsyncResult(desc, result, out, offset);
    }

    /**
     * Process async result - handle different return types.
     */
    private int processAsyncResult(HandlerDescriptor desc, Object result, ByteBuffer out, int offset) {
        if (result == null) {
            return 0;
        }
        // Fast path guarded against erased-generic CompletableFuture type mismatches.
        switch (desc.responseKind) {
            case RAW -> {
                if (result instanceof RawResponse rawResponse) {
                    return writeRawResponse(rawResponse, defaultRawResponseStatus(rawResponse), EMPTY_BYTES, out, offset);
                }
            }
            case RESPONSE_ENTITY -> {
                if (result instanceof ResponseEntity<?> responseEntity) {
                    return writeResponseEntity(
                            responseEntity, desc.defaultContentTypeHeader, desc.directResponseWriter,
                            desc.directWriterExpectedType, desc.directWriterMatchesContainer, out, offset);
                }
            }
            case OBJECT -> {
                if (desc.matchesDirectWriter(result) || result.getClass() == desc.responseType) {
                    return writeObjectFrame(
                            200, result, desc.defaultContentTypeHeader,
                            desc.customResponseStatus == 200 ? desc.defaultFramePrefix : null,
                            desc.directResponseWriter, desc.directWriterExpectedType,
                            desc.directWriterMatchesContainer, out, offset);
                }
            }
            default -> {}
        }
        if (result instanceof Optional<?> optional) {
            if (optional.isEmpty()) {
                return writeOptionalNotFound(out, offset);
            }
            result = optional.get();
        }

        if (result instanceof Integer) {
            return (Integer) result;
        }
        if (result instanceof FileResponse fileResponse) {
            return writeFileResponse(fileResponse, 200, EMPTY_BYTES, out, offset);
        }
        if (result instanceof SseEmitter sseEmitter) {
            return writeStreamResponse(sseEmitter, sseEmitter.statusCode(), EMPTY_BYTES, out, offset);
        }
        if (result instanceof RawResponse rawResponse) {
            return writeRawResponse(rawResponse, defaultRawResponseStatus(rawResponse), EMPTY_BYTES, out, offset);
        }
        if (result instanceof DirectJsonResponse<?> directJsonResponse) {
            return writeDirectJsonResponse(
                    directJsonResponse,
                    directJsonResponse.getStatusCode(),
                    EMPTY_BYTES,
                    out,
                    offset
            );
        }
        if (result instanceof JsonProducerResponse producerResponse) {
            return writeJsonProducerResponse(
                    producerResponse,
                    producerResponse.getStatusCode(),
                    EMPTY_BYTES,
                    out,
                    offset
            );
        }
        if (result instanceof JsonBodyProducer producer) {
            return writeJsonBodyProducer(producer, 200, EMPTY_BYTES, desc.defaultContentTypeHeader, out, offset);
        }
        if (result instanceof ResponseEntity<?> responseEntity) {
            return writeResponseEntity(
                    responseEntity, desc.defaultContentTypeHeader, desc.directResponseWriter,
                    desc.directWriterExpectedType, desc.directWriterMatchesContainer, out, offset);
        }

        if (result != null) {
            return writeObjectFrame(
                    200, result, desc.defaultContentTypeHeader,
                    desc.customResponseStatus == 200 ? desc.defaultFramePrefix : null,
                    desc.directResponseWriter, desc.directWriterExpectedType,
                    desc.directWriterMatchesContainer, out, offset);
        }

        return 0;
    }

    private int writeOptionalNotFound(ByteBuffer out, int offset) {
        return writeFrameWithBytes(
                404,
                PROBLEM_JSON_CONTENT_TYPE_HEADER,
                OPTIONAL_NOT_FOUND_BODY,
                out,
                offset);
    }
}
