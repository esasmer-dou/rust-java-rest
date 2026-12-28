package com.reactor.rust.http.client;

import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.json.DslJsonService;
import com.reactor.rust.metrics.Metrics;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Shared bounded runtime used by generated outbound HTTP clients. */
public sealed class ReactorHttpClientRuntime implements AutoCloseable {
    private final ExecutorService executor;
    private final HttpClient client;
    private final Semaphore inFlight;
    private final int defaultRetries;
    private final long defaultTimeoutMs;
    private final long retryBackoffMs;
    private final int maxRequestBytes;
    private final int maxResponseBytes;
    private final int maxHeaders;
    private final long shutdownTimeoutMs;
    private final List<OutboundHeaderProvider> headerProviders;

    ReactorHttpClientRuntime(
            ExecutorService executor,
            HttpClient client,
            Semaphore inFlight,
            int defaultRetries,
            long defaultTimeoutMs,
            long retryBackoffMs,
            int maxRequestBytes,
            int maxResponseBytes,
            int maxHeaders,
            long shutdownTimeoutMs,
            List<OutboundHeaderProvider> headerProviders) {
        this.executor = executor;
        this.client = client;
        this.inFlight = inFlight;
        this.defaultRetries = defaultRetries;
        this.defaultTimeoutMs = defaultTimeoutMs;
        this.retryBackoffMs = retryBackoffMs;
        this.maxRequestBytes = maxRequestBytes;
        this.maxResponseBytes = maxResponseBytes;
        this.maxHeaders = maxHeaders;
        this.shutdownTimeoutMs = shutdownTimeoutMs;
        this.headerProviders = headerProviders;
    }

    private ReactorHttpClientRuntime(NativeHttpTransport transport) {
        this.executor = null;
        this.client = null;
        this.inFlight = null;
        this.defaultRetries = bounded("reactor.http-client.retries", 1, 0, 3);
        this.defaultTimeoutMs = positiveLong("reactor.http-client.request-timeout-ms", 2_000L);
        this.retryBackoffMs = Math.max(0L, PropertiesLoader.getLong("reactor.http-client.retry-backoff-ms", 25L));
        this.maxRequestBytes = transport.maxRequestBytes();
        this.maxResponseBytes = transport.maxResponseBytes();
        this.maxHeaders = transport.maxHeaderCount();
        this.shutdownTimeoutMs = positiveLong("reactor.http-client.shutdown-timeout-ms", 5_000L);
        this.headerProviders = loadHeaderProviders();
    }

    public static ReactorHttpClientRuntime fromProperties() {
        String transport = PropertiesLoader.get("reactor.http-client.transport", "jdk");
        boolean nativeSelected = "rust-native".equals(transport) || "native".equals(transport);
        if (nativeSelected && PropertiesLoader.getBoolean("reactor.http-client.native.tls.enabled", true)) {
            // Validate shared configuration/providers before starting any native resources.
            NativeHttpTransport nativeTransport = new NativeHttpTransport();
            try {
                ReactorHttpClientRuntime runtime = new NativeRuntime(nativeTransport);
                nativeTransport.start();
                return runtime;
            } catch (RuntimeException | Error failure) {
                nativeTransport.close();
                throw failure;
            }
        }
        if (!"jdk".equals(transport) && !nativeSelected) {
            throw new IllegalArgumentException("reactor.http-client.transport must be jdk, native or rust-native");
        }
        int threads = positive("reactor.http-client.threads", 2);
        int queueCapacity = positive("reactor.http-client.queue-capacity", 256);
        int maxInFlight = positive("reactor.http-client.max-inflight", 128);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                threads,
                threads,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                new ClientThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(PropertiesLoader.getBoolean(
                "reactor.http-client.allow-core-thread-timeout", true));
        long connectTimeout = positiveLong("reactor.http-client.connect-timeout-ms", 1_000L);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeout))
                .executor(executor)
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        return new ReactorHttpClientRuntime(
                executor,
                client,
                new Semaphore(maxInFlight),
                bounded("reactor.http-client.retries", 1, 0, 3),
                positiveLong("reactor.http-client.request-timeout-ms", 2_000L),
                Math.max(0L, PropertiesLoader.getLong("reactor.http-client.retry-backoff-ms", 25L)),
                positive("reactor.http-client.max-request-bytes", 8 * 1024 * 1024),
                positive("reactor.http-client.max-response-bytes", 8 * 1024 * 1024),
                positive("reactor.http-client.max-headers", 32),
                positiveLong("reactor.http-client.shutdown-timeout-ms", 5_000L),
                loadHeaderProviders());
    }

    public Client client(String baseUrlProperty) {
        String baseUrl = PropertiesLoader.require(baseUrlProperty);
        URI baseUri = URI.create(baseUrl.endsWith("/")
                ? baseUrl.substring(0, baseUrl.length() - 1)
                : baseUrl);
        String scheme = baseUri.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                || baseUri.getHost() == null
                || baseUri.getRawQuery() != null
                || baseUri.getRawFragment() != null) {
            throw new IllegalArgumentException("Property " + baseUrlProperty + " must be an absolute HTTP(S) URL");
        }
        register(baseUri);
        return new Client(this, baseUri);
    }

    @Override
    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(shutdownTimeoutMs, TimeUnit.MILLISECONDS)) executor.shutdownNow();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    void register(URI baseUri) {}

    boolean hasActiveHeaderProvider() {
        List<OutboundHeaderProvider> providers = this.headerProviders;
        for (int i = 0; i < providers.size(); i++) {
            if (providers.get(i).isActive()) return true;
        }
        return false;
    }

    Request newRequest(Client owner, String method, String path, String contentType,
                       String accept, long timeout, int retries, boolean idempotent) {
        return new Request(owner, method, path, contentType, accept, timeout, retries, idempotent);
    }

    private static final class NativeRuntime extends ReactorHttpClientRuntime {
        private final NativeHttpTransport transport;

        private NativeRuntime(NativeHttpTransport transport) {
            super(transport);
            this.transport = transport;
        }

        @Override
        void register(URI baseUri) { transport.register(baseUri); }

        @Override
        Request newRequest(Client owner, String method, String path, String contentType,
                           String accept, long timeout, int retries, boolean idempotent) {
            return new NativeRequest(transport, owner, method, path, contentType, accept, timeout, retries, idempotent);
        }

        @Override
        public void close() { transport.close(); }
    }

    private static List<OutboundHeaderProvider> loadHeaderProviders() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader == null) loader = ReactorHttpClientRuntime.class.getClassLoader();
        var iterator = ServiceLoader.load(OutboundHeaderProvider.class, loader).iterator();
        if (!iterator.hasNext()) return List.of();
        var providers = new ArrayList<OutboundHeaderProvider>();
        do {
            providers.add(iterator.next());
        } while (iterator.hasNext());
        return List.copyOf(providers);
    }

    private static int positive(String key, int fallback) {
        int value = PropertiesLoader.getInt(key, fallback);
        if (value <= 0) throw new IllegalArgumentException(key + " must be > 0");
        return value;
    }

    private static long positiveLong(String key, long fallback) {
        long value = PropertiesLoader.getLong(key, fallback);
        if (value <= 0L) throw new IllegalArgumentException(key + " must be > 0");
        return value;
    }

    private static int bounded(String key, int fallback, int minimum, int maximum) {
        int value = PropertiesLoader.getInt(key, fallback);
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(key + " must be between " + minimum + " and " + maximum);
        }
        return value;
    }

    public static final class Client {
        private final ReactorHttpClientRuntime runtime;
        private final URI baseUri;
        private final String nativeBase;

        private Client(ReactorHttpClientRuntime runtime, URI baseUri) {
            this.runtime = runtime;
            this.baseUri = baseUri;
            this.nativeBase = runtime instanceof NativeRuntime ? asciiBase(baseUri) : null;
        }

        private static String asciiBase(URI baseUri) {
            String value = baseUri.toString();
            for (int index = 0; index < value.length(); index++) {
                if (value.charAt(index) >= 128) return null;
            }
            return value;
        }

        public Request request(
                String method,
                String path,
                String contentType,
                String accept,
                long timeoutMs,
                int retries,
                boolean idempotent) {
            return runtime.newRequest(this, method, path, contentType, accept, timeoutMs, retries, idempotent);
        }

        /** Fixed request metadata for generated parameterless methods; never caches a response. */
        public PreparedRequest prepare(String method, String path, String contentType, String accept,
                                       long timeoutMs, int retries, boolean idempotent) {
            return new PreparedRequest(this, method, path, contentType, accept, timeoutMs, retries, idempotent);
        }
    }

    public static final class PreparedRequest {
        private final Client owner;
        private final String method;
        private final String path;
        private final String contentType;
        private final String accept;
        private final long timeoutMs;
        private final int retries;
        private final boolean idempotent;
        private final NativeHttpTransport.RequestMetadata nativeMetadata;

        private PreparedRequest(Client owner, String method, String path, String contentType, String accept,
                                long timeoutMs, int retries, boolean idempotent) {
            this.owner = owner;
            this.method = method;
            this.path = path;
            this.contentType = contentType;
            this.accept = accept;
            this.timeoutMs = timeoutMs;
            this.retries = retries;
            this.idempotent = idempotent;
            Request prototype = owner.request(method, path, contentType, accept, timeoutMs, retries, idempotent);
            // Pre-build fixed native metadata for the no-active-provider path; active providers bypass it per call.
            nativeMetadata = prototype instanceof NativeRequest nativeRequest
                    ? nativeRequest.transport.prepareFixed(prototype.prepareNativeStatic()) : null;
        }

        public Request request() {
            Request request = owner.request(method, path, contentType, accept, timeoutMs, retries, idempotent);
            if (nativeMetadata != null && !owner.runtime.hasActiveHeaderProvider()) {
                ((NativeRequest) request).metadata = nativeMetadata;
            }
            return request;
        }
    }

    public static sealed class Request {
        private final Client owner;
        private final String method;
        private String path;
        private final String contentType;
        private final String accept;
        private final long timeoutMs;
        private final int retries;
        private final boolean idempotent;
        private ArrayList<String> query;
        private ArrayList<String> headers;
        private Object body;

        private Request(
                Client owner,
                String method,
                String path,
                String contentType,
                String accept,
                long timeoutMs,
                int retries,
                boolean idempotent) {
            this.owner = owner;
            this.method = Objects.requireNonNull(method, "method").toUpperCase(java.util.Locale.ROOT);
            this.path = normalizePath(path);
            this.contentType = contentType == null ? "application/json; charset=utf-8" : contentType;
            this.accept = accept == null || accept.isBlank() ? "application/json" : accept;
            this.timeoutMs = timeoutMs;
            this.retries = retries;
            this.idempotent = idempotent || "GET".equals(this.method) || "PUT".equals(this.method)
                    || "DELETE".equals(this.method);
        }

        public Request path(String name, Object value) {
            if (value == null) throw new IllegalArgumentException("Path variable " + name + " is null");
            String marker = "{" + name + '}';
            if (!path.contains(marker)) throw new IllegalArgumentException("Path template does not contain " + marker);
            path = path.replace(marker, encode(value));
            return this;
        }

        public Request query(String name, Object value) {
            if (value == null) return this;
            if (value instanceof Iterable<?> values) {
                for (Object item : values) addQuery(name, item);
                return this;
            }
            addQuery(name, value);
            return this;
        }

        private void addQuery(String name, Object value) {
            if (value == null) return;
            if (query == null) query = new ArrayList<>(4);
            query.add(encode(name));
            query.add(encode(value));
        }

        public Request header(String name, Object value) {
            if (value == null) return this;
            if (headers == null) headers = new ArrayList<>(8);
            if (headers.size() / 2 >= owner.runtime.maxHeaders) {
                throw new IllegalArgumentException("Outbound request header count exceeds " + owner.runtime.maxHeaders);
            }
            headers.add(name);
            headers.add(String.valueOf(value));
            return this;
        }

        public Request body(Object body) {
            this.body = body;
            return this;
        }

        public <T> CompletionStage<T> execute(Class<T> responseType) {
            return executeInternal(responseDecoder(responseType), false)
                    .thenApply(BodyExtractor.instance());
        }

        public <T> CompletionStage<HttpClientResponse<T>> executeResponse(Class<T> responseType) {
            return executeInternal(responseDecoder(responseType), true);
        }

        /** Transfers the upstream status, headers and body to REST without a Java payload copy. Close unused results. */
        public CompletionStage<com.reactor.rust.http.RawResponse> executeNativeResponse() {
            return CompletableFuture.failedFuture(new IllegalStateException("executeNativeResponse requires the rust-native transport"));
        }

        public <T> CompletionStage<List<T>> executeList(Class<T> elementType) {
            return executeInternal(listDecoder(elementType), false)
                    .thenApply(BodyExtractor.instance());
        }

        public <T> CompletionStage<HttpClientResponse<List<T>>> executeListResponse(Class<T> elementType) {
            return executeInternal(listDecoder(elementType), true);
        }

        // Only generated opt-in wrappers call these; ordinary Request has no breaker state/checks.
        <T> CompletionStage<HttpClientResponse<T>> circuitResponse(Class<T> responseType, boolean exposeErrors) {
            return executeInternal(responseDecoder(responseType), exposeErrors);
        }

        <T> CompletionStage<HttpClientResponse<List<T>>> circuitListResponse(Class<T> elementType, boolean exposeErrors) {
            return executeInternal(listDecoder(elementType), exposeErrors);
        }

        <T> CompletionStage<T> circuitExecute(Class<T> type, CircuitBreakerState breaker, long lease) {
            return HttpCircuitBreakerInvocation.observe(circuitResponse(type, false), breaker, lease, BodyExtractor.instance());
        }

        <T> CompletionStage<HttpClientResponse<T>> circuitExecuteResponse(Class<T> type, CircuitBreakerState breaker, long lease) {
            return HttpCircuitBreakerInvocation.observe(circuitResponse(type, true), breaker, lease, IdentityMapper.instance());
        }

        <T> CompletionStage<List<T>> circuitExecuteList(Class<T> type, CircuitBreakerState breaker, long lease) {
            return HttpCircuitBreakerInvocation.observe(circuitListResponse(type, false), breaker, lease, BodyExtractor.instance());
        }

        <T> CompletionStage<HttpClientResponse<List<T>>> circuitExecuteListResponse(Class<T> type, CircuitBreakerState breaker, long lease) {
            return HttpCircuitBreakerInvocation.observe(circuitListResponse(type, true), breaker, lease, IdentityMapper.instance());
        }

        <T> CompletableFuture<HttpClientResponse<T>> executeInternal(
                ResponseDecoder<T> decoder,
                boolean exposeErrorResponse) {
            ReactorHttpClientRuntime runtime = owner.runtime;
            if (!runtime.inFlight.tryAcquire()) {
                Metrics.getInstance().increment("reactor_http_client_rejected_total");
                return CompletableFuture.failedFuture(new HttpClientException("Outbound HTTP bulkhead is full", 503));
            }
            CompletableFuture<HttpClientResponse<T>> result;
            try {
                HttpRequest request = build();
                int configuredRetries = retries < 0
                        ? (idempotent ? runtime.defaultRetries : 0)
                        : retries;
                if (configuredRetries < 0 || configuredRetries > 3) {
                    throw new IllegalArgumentException("HTTP retries must be between 0 and 3");
                }
                if (configuredRetries > 0 && !idempotent) {
                    throw new IllegalArgumentException("Retries require an idempotent HTTP exchange");
                }
                result = attempt(request, decoder, exposeErrorResponse, configuredRetries, 0);
            } catch (Throwable failure) {
                runtime.inFlight.release();
                return CompletableFuture.failedFuture(failure);
            }
            return result.whenComplete(new PermitReleaser(runtime.inFlight));
        }

        private HttpRequest build() {
            if (path.indexOf('{') >= 0 || path.indexOf('}') >= 0) {
                throw new IllegalArgumentException("Not all outbound path variables were resolved: " + path);
            }
            StringBuilder target = new StringBuilder(owner.baseUri.toString().length() + path.length() + 32)
                    .append(owner.baseUri).append(path);
            if (query != null && !query.isEmpty()) {
                target.append('?');
                for (int index = 0; index < query.size(); index += 2) {
                    if (index > 0) target.append('&');
                    target.append(query.get(index)).append('=').append(query.get(index + 1));
                }
            }
            byte[] bytes = encodeBody(body);
            if (bytes != null && bytes.length > owner.runtime.maxRequestBytes) {
                throw new HttpClientException(
                        "Outbound HTTP request exceeds " + owner.runtime.maxRequestBytes + " bytes", 413);
            }
            HttpRequest.BodyPublisher publisher = bytes == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(bytes);
            long effectiveTimeout = timeoutMs > 0L ? timeoutMs : owner.runtime.defaultTimeoutMs;
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(target.toString()))
                    .timeout(Duration.ofMillis(effectiveTimeout))
                    .method(method, publisher)
                    .header("Accept", accept);
            if (bytes != null) builder.header("Content-Type", contentType);
            if (headers != null) {
                for (int index = 0; index < headers.size(); index += 2) {
                    builder.header(headers.get(index), headers.get(index + 1));
                }
            }
            for (OutboundHeaderProvider provider : owner.runtime.headerProviders) {
                provider.contribute(builder::header);
            }
            return builder.build();
        }

        NativeHttpTransport.RequestMetadata prepareNativeStatic() {
            if (path.indexOf('{') >= 0 || path.indexOf('}') >= 0) {
                throw new IllegalArgumentException("Not all outbound path variables were resolved: " + path);
            }
            long effectiveTimeout = timeoutMs > 0L ? timeoutMs : owner.runtime.defaultTimeoutMs;
            return ((NativeRequest) this).transport.prepare(method, nativeTarget(),
                    effectiveTimeout, path, accept, null, headers, List.of());
        }

        NativeHttpTransport.RequestMetadata prepareNative(byte[] bytes) {
            if (path.indexOf('{') >= 0 || path.indexOf('}') >= 0) {
                throw new IllegalArgumentException("Not all outbound path variables were resolved: " + path);
            }
            if (bytes != null && bytes.length > owner.runtime.maxRequestBytes) {
                throw new HttpClientException(
                        "Outbound HTTP request exceeds " + owner.runtime.maxRequestBytes + " bytes", 413);
            }
            long effectiveTimeout = timeoutMs > 0L ? timeoutMs : owner.runtime.defaultTimeoutMs;
            return ((NativeRequest) this).transport.prepare(method, nativeTarget(),
                    effectiveTimeout, path, accept, bytes == null ? null : contentType,
                    headers, owner.runtime.headerProviders);
        }

        private String nativeTarget() {
            // The origin was validated at client creation; query() only stores encoded pairs.
            boolean ascii = owner.nativeBase != null && asciiRequestPath(path);
            String base = ascii ? owner.nativeBase : owner.baseUri.toString();
            String target;
            if (query == null || query.isEmpty()) {
                target = base + path;
            } else {
                StringBuilder builder = new StringBuilder(base.length() + path.length() + 32)
                        .append(base).append(path).append('?');
                for (int index = 0; index < query.size(); index += 2) {
                    if (index > 0) builder.append('&');
                    builder.append(query.get(index)).append('=').append(query.get(index + 1));
                }
                target = builder.toString();
            }
            return ascii ? target : URI.create(target).toASCIIString();
        }

        private static boolean asciiRequestPath(String path) {
            for (int index = 0; index < path.length(); index++) {
                char ch = path.charAt(index);
                if (ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z'
                        || ch >= '0' && ch <= '9' || "-._~!$&'()*+,;=:@/?".indexOf(ch) >= 0) continue;
                if (ch != '%' || index + 2 >= path.length()
                        || !hexDigit(path.charAt(++index)) || !hexDigit(path.charAt(++index))) return false;
            }
            return true;
        }

        private static boolean hexDigit(char ch) {
            return ch >= '0' && ch <= '9' || ch >= 'a' && ch <= 'f' || ch >= 'A' && ch <= 'F';
        }

        byte[] nativeBody() {
            int maximum = owner.runtime.maxRequestBytes;
            if (body instanceof byte[] raw && raw.length > maximum
                    || body instanceof String text && text.length() > maximum) {
                throw new HttpClientException("Outbound HTTP request exceeds " + maximum + " bytes", 413);
            }
            return encodeBody(body);
        }

        int nativeRetries() {
            int configured = retries < 0 ? (idempotent ? owner.runtime.defaultRetries : 0) : retries;
            if (configured < 0 || configured > 3) {
                throw new IllegalArgumentException("HTTP retries must be between 0 and 3");
            }
            if (configured > 0 && !idempotent) {
                throw new IllegalArgumentException("Retries require an idempotent HTTP exchange");
            }
            return configured;
        }

        long nativeRetryBackoffMs() { return owner.runtime.retryBackoffMs; }

        NativeHttpTransport.RequestMetadata nativeMetadata() { return null; }

        final boolean unchangedFor(String fixedPath) {
            return query == null && headers == null && body == null && path.equals(fixedPath);
        }

        private <T> CompletableFuture<HttpClientResponse<T>> attempt(
                HttpRequest request,
                ResponseDecoder<T> decoder,
                boolean exposeErrorResponse,
                int maximumRetries,
                int attempt) {
            Metrics.getInstance().increment("reactor_http_client_requests_total");
            CompletableFuture<HttpResponse<byte[]>> response;
            try {
                response = owner.runtime.client.sendAsync(request, info -> new BoundedBodySubscriber(
                        owner.runtime.maxResponseBytes,
                        info.headers().firstValueAsLong("Content-Length").orElse(-1L)));
            } catch (RuntimeException failure) {
                return retryOrFail(request, decoder, exposeErrorResponse,
                        maximumRetries, attempt, failure);
            }
            return response.handle((value, failure) -> new Attempt(value, failure))
                    .thenCompose(outcome -> {
                        Throwable failure = unwrap(outcome.failure());
                        if (failure != null) {
                            return retryOrFail(request, decoder, exposeErrorResponse,
                                    maximumRetries, attempt, failure);
                        }
                        int status = outcome.response().statusCode();
                        if (transientStatus(status) && attempt < maximumRetries) {
                            return delayedRetry(request, decoder, exposeErrorResponse,
                                    maximumRetries, attempt + 1);
                        }
                        if (!exposeErrorResponse && (status < 200 || status >= 300)) {
                            return CompletableFuture.failedFuture(
                                    new HttpClientException.ResponseStatus(status));
                        }
                        T decoded = decoder.decode(outcome.response().body());
                        return CompletableFuture.completedFuture(new HttpClientResponse<>(
                                status, outcome.response().headers(), decoded));
                    });
        }

        private <T> CompletableFuture<HttpClientResponse<T>> retryOrFail(
                HttpRequest request,
                ResponseDecoder<T> decoder,
                boolean exposeErrorResponse,
                int maximumRetries,
                int attempt,
                Throwable failure) {
            if (attempt < maximumRetries && retryable(failure)) {
                return delayedRetry(request, decoder, exposeErrorResponse,
                        maximumRetries, attempt + 1);
            }
            Metrics.getInstance().increment("reactor_http_client_failures_total");
            HttpClientException clientFailure = find(failure, HttpClientException.class);
            if (clientFailure != null) return CompletableFuture.failedFuture(clientFailure);
            return CompletableFuture.failedFuture(new HttpClientException("Outbound HTTP request failed", failure));
        }

        private <T> CompletableFuture<HttpClientResponse<T>> delayedRetry(
                HttpRequest request,
                ResponseDecoder<T> decoder,
                boolean exposeErrorResponse,
                int maximumRetries,
                int nextAttempt) {
            Metrics.getInstance().increment("reactor_http_client_retries_total");
            long delay = owner.runtime.retryBackoffMs * Math.max(1, nextAttempt);
            if (delay == 0L) return attempt(
                    request, decoder, exposeErrorResponse, maximumRetries, nextAttempt);
            CompletableFuture<Void> waiting = new CompletableFuture<>();
            try {
                CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS, owner.runtime.executor)
                        .execute(() -> waiting.complete(null));
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
            return waiting.thenCompose(ignored -> attempt(
                    request, decoder, exposeErrorResponse, maximumRetries, nextAttempt));
        }

        private static final ResponseDecoder<byte[]> BYTE_ARRAY_DECODER = new ByteArrayDecoder();
        private static final ResponseDecoder<String> STRING_DECODER = new StringDecoder();
        private static final ResponseDecoder<Void> VOID_DECODER = new VoidDecoder();
        private static final ClassValue<ResponseDecoder<?>> RESPONSE_DECODERS = new ClassValue<>() {
            @Override
            protected ResponseDecoder<?> computeValue(Class<?> type) {
                if (type == byte[].class) return BYTE_ARRAY_DECODER;
                if (type == String.class) return STRING_DECODER;
                if (type == Void.class || type == void.class) return VOID_DECODER;
                var prebound = DslJsonService.findReader(type);
                if (prebound != null) {
                    return new PreboundObjectDecoder<>(type, prebound);
                }
                return new DynamicObjectDecoder<>(type);
            }
        };
        private static final ClassValue<ResponseDecoder<List<?>>> LIST_DECODERS = new ClassValue<>() {
            @Override
            protected ResponseDecoder<List<?>> computeValue(Class<?> elementType) {
                var prebound = DslJsonService.findReader(elementType);
                if (prebound != null) {
                    return new PreboundListDecoder<>(elementType, prebound);
                }
                return new DynamicListDecoder<>(elementType);
            }
        };

        @SuppressWarnings("unchecked")
        static <T> ResponseDecoder<T> responseDecoder(Class<T> responseType) {
            if (responseType == byte[].class) return (ResponseDecoder<T>) BYTE_ARRAY_DECODER;
            if (responseType == String.class) return (ResponseDecoder<T>) STRING_DECODER;
            if (responseType == Void.class || responseType == void.class) return (ResponseDecoder<T>) VOID_DECODER;
            return (ResponseDecoder<T>) RESPONSE_DECODERS.get(responseType);
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        static <T> ResponseDecoder<List<T>> listDecoder(Class<T> elementType) {
            return (ResponseDecoder) LIST_DECODERS.get(elementType);
        }

        @SuppressWarnings("unchecked")
        static <T> T decode(byte[] bytes, Class<T> responseType) {
            if (responseType == Void.class || responseType == void.class) return null;
            if (responseType == byte[].class) return (T) bytes;
            if (responseType == String.class) return (T) new String(bytes, StandardCharsets.UTF_8);
            try {
                return DslJsonService.parse(bytes, responseType);
            } catch (RuntimeException invalidBody) {
                throw new HttpClientException("Outbound HTTP response body is invalid", 502, invalidBody);
            }
        }

        static <T> T decodeWithReader(byte[] bytes, Class<T> responseType,
                                      com.dslplatform.json.JsonReader.ReadObject<?> prebound) {
            try {
                return DslJsonService.parseBytesWithReader(bytes, bytes.length, responseType, prebound);
            } catch (RuntimeException invalidBody) {
                throw new HttpClientException("Outbound HTTP response body is invalid", 502, invalidBody);
            }
        }

        static <T> List<T> decodeList(byte[] bytes, Class<T> elementType) {
            try {
                return DslJsonService.parseList(bytes, elementType);
            } catch (RuntimeException invalidBody) {
                throw new HttpClientException("Outbound HTTP response body is invalid", 502, invalidBody);
            }
        }

        static <T> List<T> decodeListWithReader(byte[] bytes, Class<T> elementType,
                                                com.dslplatform.json.JsonReader.ReadObject<?> prebound) {
            try {
                return DslJsonService.parseListWithReader(bytes, elementType, prebound);
            } catch (RuntimeException invalidBody) {
                throw new HttpClientException("Outbound HTTP response body is invalid", 502, invalidBody);
            }
        }

        static boolean transientStatus(int status) {
            return status == 502 || status == 503 || status == 504;
        }

        static boolean retryable(Throwable failure) {
            if (find(failure, HttpClientException.class) != null) return false;
            Throwable current = failure;
            while (current != null) {
                if (current instanceof IOException) return true;
                current = current.getCause();
            }
            return false;
        }

        private static <T extends Throwable> T find(Throwable failure, Class<T> type) {
            Throwable current = failure;
            while (current != null) {
                if (type.isInstance(current)) return type.cast(current);
                current = current.getCause();
            }
            return null;
        }

        private static Throwable unwrap(Throwable failure) {
            if (failure instanceof java.util.concurrent.CompletionException completion
                    && completion.getCause() != null) return completion.getCause();
            return failure;
        }

        private static String normalizePath(String path) {
            if (path == null || path.isBlank()) return "/";
            return path.startsWith("/") ? path : "/" + path;
        }

        private static String encode(Object value) {
            String text = String.valueOf(value);
            int len = text.length();
            for (int i = 0; i < len; i++) {
                char ch = text.charAt(i);
                if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')
                        || (ch >= '0' && ch <= '9')
                        || ch == '-' || ch == '_' || ch == '.' || ch == '*')) {
                    return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
                }
            }
            return text;
        }

        private static byte[] encodeBody(Object value) {
            if (value == null) return null;
            if (value instanceof byte[] raw) return raw;
            if (value instanceof String text) return text.getBytes(StandardCharsets.UTF_8);
            return DslJsonService.toBytes(value);
        }

        private record Attempt(HttpResponse<byte[]> response, Throwable failure) {}

        private static final class ByteArrayDecoder implements ResponseDecoder<byte[]> {
            @Override public byte[] decode(byte[] bytes) { return bytes; }
        }

        private static final class StringDecoder implements ResponseDecoder<String> {
            @Override public String decode(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
        }

        private static final class VoidDecoder implements ResponseDecoder<Void> {
            @Override public Void decode(byte[] bytes) { return null; }
        }

        private static final class PreboundObjectDecoder<T> implements ResponseDecoder<T> {
            private final Class<T> type;
            private final com.dslplatform.json.JsonReader.ReadObject<?> reader;
            PreboundObjectDecoder(Class<T> type, com.dslplatform.json.JsonReader.ReadObject<?> reader) {
                this.type = type;
                this.reader = reader;
            }
            @Override public T decode(byte[] bytes) { return decodeWithReader(bytes, type, reader); }
        }

        private static final class DynamicObjectDecoder<T> implements ResponseDecoder<T> {
            private final Class<T> type;
            DynamicObjectDecoder(Class<T> type) { this.type = type; }
            @Override public T decode(byte[] bytes) { return Request.decode(bytes, type); }
        }

        private static final class PreboundListDecoder<T> implements ResponseDecoder<List<?>> {
            private final Class<T> elementType;
            private final com.dslplatform.json.JsonReader.ReadObject<?> reader;
            PreboundListDecoder(Class<T> elementType, com.dslplatform.json.JsonReader.ReadObject<?> reader) {
                this.elementType = elementType;
                this.reader = reader;
            }
            @Override public List<?> decode(byte[] bytes) { return decodeListWithReader(bytes, elementType, reader); }
        }

        private static final class DynamicListDecoder<T> implements ResponseDecoder<List<?>> {
            private final Class<T> elementType;
            DynamicListDecoder(Class<T> elementType) { this.elementType = elementType; }
            @Override public List<?> decode(byte[] bytes) { return decodeList(bytes, elementType); }
        }

        private static final class BodyExtractor<T> implements java.util.function.Function<HttpClientResponse<T>, T> {
            private static final BodyExtractor<Object> INSTANCE = new BodyExtractor<>();
            @SuppressWarnings("unchecked")
            static <T> java.util.function.Function<HttpClientResponse<T>, T> instance() {
                return (java.util.function.Function<HttpClientResponse<T>, T>) (java.util.function.Function<?, ?>) INSTANCE;
            }
            @Override public T apply(HttpClientResponse<T> response) { return response.body(); }
        }

        private static final class IdentityMapper<T> implements java.util.function.Function<T, T> {
            private static final IdentityMapper<Object> INSTANCE = new IdentityMapper<>();
            @SuppressWarnings("unchecked")
            static <T> java.util.function.Function<T, T> instance() {
                return (java.util.function.Function<T, T>) INSTANCE;
            }
            @Override public T apply(T value) { return value; }
        }

        private static final class PermitReleaser implements java.util.function.BiConsumer<Object, Throwable> {
            private final Semaphore semaphore;
            PermitReleaser(Semaphore semaphore) { this.semaphore = semaphore; }
            @Override public void accept(Object ignored, Throwable failure) { semaphore.release(); }
        }

    }

    private static final class NativeRequest extends Request {
        private final NativeHttpTransport transport;
        private NativeHttpTransport.RequestMetadata metadata;

        private NativeRequest(NativeHttpTransport transport, Client owner, String method, String path,
                              String contentType, String accept, long timeout, int retries, boolean idempotent) {
            super(owner, method, path, contentType, accept, timeout, retries, idempotent);
            this.transport = transport;
        }

        @Override
        public CompletionStage<com.reactor.rust.http.RawResponse> executeNativeResponse() {
            return transport.executeNativeResponse(this);
        }

        @Override
        NativeHttpTransport.RequestMetadata nativeMetadata() {
            return metadata != null && unchangedFor(metadata.path()) ? metadata : null;
        }

        @Override
        public <T> CompletionStage<T> execute(Class<T> responseType) {
            return transport.executeBody(this, responseDecoder(responseType));
        }

        @Override
        public <T> CompletionStage<List<T>> executeList(Class<T> elementType) {
            return transport.executeBody(this, listDecoder(elementType));
        }

        @Override
        <T> CompletableFuture<HttpClientResponse<T>> executeInternal(ResponseDecoder<T> decoder, boolean exposeErrors) {
            return transport.execute(this, decoder, exposeErrors);
        }

        @Override
        <T> CompletionStage<T> circuitExecute(Class<T> type, CircuitBreakerState breaker, long lease) {
            return transport.executeProtectedBody(this, responseDecoder(type), breaker, lease);
        }

        @Override
        <T> CompletionStage<HttpClientResponse<T>> circuitExecuteResponse(Class<T> type, CircuitBreakerState breaker, long lease) {
            return transport.executeProtected(this, responseDecoder(type), true, breaker, lease);
        }

        @Override
        <T> CompletionStage<List<T>> circuitExecuteList(Class<T> type, CircuitBreakerState breaker, long lease) {
            return transport.executeProtectedBody(this, listDecoder(type), breaker, lease);
        }

        @Override
        <T> CompletionStage<HttpClientResponse<List<T>>> circuitExecuteListResponse(Class<T> type, CircuitBreakerState breaker, long lease) {
            return transport.executeProtected(this, listDecoder(type), true, breaker, lease);
        }
    }

    @FunctionalInterface
    interface ResponseDecoder<T> {
        T decode(byte[] bytes);
    }

    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final int maximum;
        private final boolean rejected;
        private Flow.Subscription subscription;
        private byte[] bytes;
        private int size;

        private BoundedBodySubscriber(int maximum, long declaredLength) {
            this.maximum = maximum;
            this.rejected = declaredLength > maximum;
            int initial = declaredLength >= 0L && declaredLength <= maximum
                    ? (int) declaredLength
                    : Math.min(512, maximum);
            this.bytes = new byte[Math.max(0, initial)];
            if (rejected) {
                body.completeExceptionally(new HttpClientException(
                        "Outbound HTTP response exceeds " + maximum + " bytes", 502));
            }
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (this.subscription != null) {
                subscription.cancel();
                return;
            }
            this.subscription = subscription;
            if (rejected) {
                subscription.cancel();
                return;
            }
            subscription.request(1L);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            try {
                int incoming = 0;
                for (ByteBuffer buffer : buffers) incoming = Math.addExact(incoming, buffer.remaining());
                int required = Math.addExact(size, incoming);
                if (required > maximum) {
                    subscription.cancel();
                    body.completeExceptionally(new HttpClientException(
                            "Outbound HTTP response exceeds " + maximum + " bytes", 502));
                    return;
                }
                ensureCapacity(required);
                for (ByteBuffer buffer : buffers) {
                    int length = buffer.remaining();
                    buffer.get(bytes, size, length);
                    size += length;
                }
                subscription.request(1L);
            } catch (Throwable failure) {
                subscription.cancel();
                body.completeExceptionally(failure);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            body.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            body.complete(size == bytes.length ? bytes : java.util.Arrays.copyOf(bytes, size));
        }

        private void ensureCapacity(int required) {
            if (required <= bytes.length) return;
            long doubled = Math.max(1L, (long) bytes.length * 2L);
            int capacity = (int) Math.min(maximum, Math.max(required, Math.min(maximum, doubled)));
            bytes = java.util.Arrays.copyOf(bytes, capacity);
        }
    }

    private static final class ClientThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "reactor-http-client-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
