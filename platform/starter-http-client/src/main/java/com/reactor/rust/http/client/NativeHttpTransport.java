package com.reactor.rust.http.client;

import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.metrics.Metrics;
import com.reactor.rust.bridge.NativeBridge;
import com.reactor.rust.http.RawResponse;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;

/** HTTP(S), bounded pull-completion bridge. No Java callback exists on the Rust I/O path. */
final class NativeHttpTransport implements HttpExchangeTransport {
    private static final Semaphore CLIENTS = new Semaphore(8);
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final byte[] EMPTY = new byte[0];

    private static final int CLOSING = 1 << 31;
    private static final int COUNT_MASK = Integer.MAX_VALUE;
    private static final int SLOT_BITS = 12;
    private static final int SLOT_MASK = (1 << SLOT_BITS) - 1;
    private static final int CALL_CANCELLED = 1;
    private static final int CALL_FINISHED = 2;
    private static final int CALL_RECORDED = 4;
    private final int threads = explicitSetting("threads", 1, 1, 16);
    private final int completionThreads = setting("native.completion-threads", 1, 1, 8);
    private final int maxInflight = explicitSetting("max-inflight", 8, 1, 4096);
    private final int maxInflightMask = (maxInflight & (maxInflight - 1)) == 0 ? (maxInflight - 1) : -1;
    private final int maxConnections = setting("native.max-connections", 4, 1, 1024);
    private final int maxOrigins = setting("native.max-origins", 8, 1, 256);
    private final int maxIdle = setting("native.max-idle-per-origin", 1, 1, 32);
    private final int maxRequest = explicitSetting("max-request-bytes", 16 * 1024, 1, 64 * 1024 * 1024);
    private final int maxResponse = explicitSetting("max-response-bytes", 64 * 1024, 1, 64 * 1024 * 1024);
    private final int maxHeaders = explicitSetting("max-headers", 16, 1, 256);
    private final int maxHeaderBytes = setting("native.max-header-bytes", 8192, 8192, 1024 * 1024);
    private final long byteBudget = duration("native.byte-budget-bytes", 1024 * 1024, 3L * 1024 * 1024);
    private final long connectTimeout = duration("connect-timeout-ms", 1000, 3_600_000);
    private final long idleTimeout = duration("native.idle-timeout-ms", 30_000, 3_600_000);
    private final long shutdownTimeout = duration("shutdown-timeout-ms", 5000, 3_600_000);
    private final boolean preparedRequestsEnabled = PropertiesLoader.getBoolean(
            "reactor.http-client.native.prepared-requests-enabled", false);
    // Conservative reservation covers Java + JNI copies, body growth, and encoded completion.
    private final long callBytes = 4L * (maxRequest + (long) maxResponse + 4L * maxHeaderBytes + 8192);
    private final AtomicReferenceArray<Call<?, ?>> slots = new AtomicReferenceArray<>(maxInflight);
    private final AtomicInteger admissions = new AtomicInteger();
    private final AtomicInteger cursor = new AtomicInteger();
    private final AtomicLong reservedBytes = new AtomicLong();
    private final AtomicLong generations = new AtomicLong();
    private final ArrayList<Thread> workers = new ArrayList<>(completionThreads);
    private final AtomicInteger runningWorkers = new AtomicInteger();
    private final AtomicInteger parkedWorkers = new AtomicInteger();
    private final AtomicLong idleParks = new AtomicLong();
    private final AtomicBoolean released = new AtomicBoolean();
    private volatile long handle;
    private boolean clientPermit;
    private boolean nativeResponses;
    private boolean reusableEmptyBody;
    private boolean headerlessBody;
    private boolean directMetadataPoll;

    int maxRequestBytes() { return maxRequest; }
    int maxResponseBytes() { return maxResponse; }
    int maxHeaderCount() { return maxHeaders; }
    long idleParkCount() { return idleParks.get(); }

    private boolean closed() { return admissions.get() < 0; }

    private boolean enter() {
        int state;
        do {
            state = admissions.get();
            if (state < 0 || state >= maxInflight) return false;
        } while (!admissions.compareAndSet(state, state + 1));
        long used;
        do {
            used = reservedBytes.get();
            if (used > byteBudget - callBytes) {
                admissions.decrementAndGet();
                return false;
            }
        } while (!reservedBytes.compareAndSet(used, used + callBytes));
        return true;
    }

    void start() {
        if (callBytes > byteBudget) {
            throw new IllegalArgumentException("reactor.http-client.native.byte-budget-bytes must cover one "
                    + "worst-case call reservation of " + callBytes + " bytes");
        }
        NativeOutboundHttp.loadAndProbe();
        nativeResponses = NativeOutboundHttp.supportsNativeResponses();
        reusableEmptyBody = NativeOutboundHttp.supportsReusableEmptyBody();
        headerlessBody = NativeOutboundHttp.supportsHeaderlessBody();
        directMetadataPoll = NativeOutboundHttp.supportsDirectMetadataPoll();
        if (!CLIENTS.tryAcquire()) throw new IllegalStateException("At most 8 native outbound runtimes may be live");
        clientPermit = true;
        try {
            handle = NativeOutboundHttp.create(threads, maxInflight, maxConnections, maxOrigins, maxIdle,
                    maxRequest, maxResponse, maxHeaders, maxHeaderBytes, byteBudget, connectTimeout, idleTimeout);
            if (handle == 0) throw new IllegalStateException("Native outbound runtime creation returned zero");
            NativeOutboundHttp.configureTls(handle,
                    PropertiesLoader.get("reactor.http-client.native.tls.ca-pem-path", ""));
            long sequence = SEQUENCE.incrementAndGet();
            for (int i = 0; i < completionThreads; i++) {
                Thread worker = new Thread(null, new CompletionWorker(this, i),
                        "reactor-http-native-completion-" + sequence + "-" + i, 256L * 1024, false);
                worker.setDaemon(true);
                runningWorkers.incrementAndGet();
                try {
                    worker.start();
                    workers.add(worker);
                } catch (RuntimeException | Error failure) {
                    runningWorkers.decrementAndGet();
                    throw failure;
                }
            }
        } catch (RuntimeException | Error failure) {
            close();
            if (runningWorkers.get() == 0) releaseRuntime();
            if (failure instanceof UnsatisfiedLinkError) {
                throw new IllegalStateException("rust-native outbound HTTP requires --features outbound-http "
                        + "and API 1 in rust.lib.path; no JDK fallback", failure);
            }
            throw failure;
        }
    }

    @Override
    public void register(URI baseUri) {
        if (!("http".equalsIgnoreCase(baseUri.getScheme()) || "https".equalsIgnoreCase(baseUri.getScheme()))) {
            throw new IllegalArgumentException("Native outbound base URL must use http or https");
        }
        if (baseUri.getRawUserInfo() != null) throw new IllegalArgumentException("Outbound base URL must not contain userinfo");
        if (closed()) throw new IllegalStateException("Native outbound runtime is closed");
        NativeOutboundHttp.register(handle, origin(baseUri));
    }

    private static String origin(URI uri) {
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        String scheme = uri.getScheme().toLowerCase(java.util.Locale.ROOT);
        return scheme + "://" + host + ":" + (uri.getPort() < 0 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort());
    }

    @Override
    public <T> CompletableFuture<HttpClientResponse<T>> execute(ReactorHttpClientRuntime.Request request,
            ReactorHttpClientRuntime.ResponseDecoder<T> decoder, boolean exposeErrors) {
        if (!enter()) {
            metric("reactor_http_client_rejected_total");
            if (closed() && (admissions.get() & COUNT_MASK) == 0) releaseRuntime();
            return CompletableFuture.failedFuture(new NativeHttpAdmissionException("Native outbound capacity is full or runtime is closed"));
        }
        return executeAdmitted(request, new Call<>(decoder, exposeErrors, JdkHttpSupport.responseProjection()));
    }

    <T> CompletableFuture<T> executeBody(ReactorHttpClientRuntime.Request request,
            ReactorHttpClientRuntime.ResponseDecoder<T> decoder) {
        if (!enter()) {
            metric("reactor_http_client_rejected_total");
            if (closed() && (admissions.get() & COUNT_MASK) == 0) releaseRuntime();
            return CompletableFuture.failedFuture(new NativeHttpAdmissionException("Native outbound capacity is full or runtime is closed"));
        }
        return executeAdmitted(request, new Call<>(decoder, false, BodyProjection.instance(), false, false));
    }

    CompletableFuture<RawResponse> executeNativeResponse(ReactorHttpClientRuntime.Request request) {
        if (!nativeResponses) return CompletableFuture.failedFuture(new IllegalStateException(
                "Native HTTP response ownership requires a matching outbound-http native artifact"));
        if (!enter()) {
            metric("reactor_http_client_rejected_total");
            if (closed() && (admissions.get() & COUNT_MASK) == 0) releaseRuntime();
            return CompletableFuture.failedFuture(new NativeHttpAdmissionException("Native outbound capacity is full or runtime is closed"));
        }
        return executeAdmitted(request, new Call<RawResponse, RawResponse>(null, true, BodyProjection.instance(), false, true));
    }

    <T> CompletableFuture<HttpClientResponse<T>> executeProtected(ReactorHttpClientRuntime.Request request,
            ReactorHttpClientRuntime.ResponseDecoder<T> decoder, boolean exposeErrors, CircuitBreakerState breaker, long lease) {
        if (!enter()) {
            metric("reactor_http_client_rejected_total");
            breaker.recordFailure(lease);
            if (closed() && (admissions.get() & COUNT_MASK) == 0) releaseRuntime();
            return CompletableFuture.failedFuture(new NativeHttpAdmissionException("Native outbound capacity is full or runtime is closed"));
        }
        return executeAdmitted(request, new CircuitCall<>(decoder, exposeErrors, JdkHttpSupport.responseProjection(), breaker, lease));
    }

    <T> CompletableFuture<T> executeProtectedBody(ReactorHttpClientRuntime.Request request,
            ReactorHttpClientRuntime.ResponseDecoder<T> decoder, CircuitBreakerState breaker, long lease) {
        if (!enter()) {
            metric("reactor_http_client_rejected_total");
            breaker.recordFailure(lease);
            if (closed() && (admissions.get() & COUNT_MASK) == 0) releaseRuntime();
            return CompletableFuture.failedFuture(new NativeHttpAdmissionException("Native outbound capacity is full or runtime is closed"));
        }
        return executeAdmitted(request, new CircuitCall<>(decoder, false, BodyProjection.instance(), breaker, lease, false));
    }

    private <T, R> CompletableFuture<R> executeAdmitted(ReactorHttpClientRuntime.Request request, Call<T, R> call) {
        try {
            install(call);
            prepareCall(request, call);
            submit(call, 0);
        } catch (RuntimeException | Error failure) {
            call.finish(null, failure);
        }
        return call.result;
    }

    private void install(Call<?, ?> call) {
        int next = cursor.getAndIncrement();
        int start = maxInflightMask >= 0 ? (next & maxInflightMask) : Math.floorMod(next, maxInflight);
        call.slot = start;
        if (!slots.compareAndSet(start, null, call)) installContended(call, start);
    }

    private void installContended(Call<?, ?> call, int slot) {
        for (int remaining = maxInflight - 1; remaining > 0; remaining--) {
            if (++slot == maxInflight) slot = 0;
            call.slot = slot;
            if (slots.compareAndSet(slot, null, call)) return;
        }
        call.slot = -1;
        throw new NativeHttpAdmissionException("Native outbound slot capacity is full");
    }

    private void prepareCall(ReactorHttpClientRuntime.Request request, Call<?, ?> call) {
        call.retries = request.nativeRetries();
        call.backoff = request.nativeRetryBackoffMs();
        RequestMetadata fixed = request.nativeMetadata();
        if (fixed != null) {
            call.body = EMPTY;
            call.metadata = fixed;
        } else {
            call.body = request.nativeBody();
            call.metadata = request.prepareNative(call.body);
            if (call.body == null) call.body = EMPTY;
        }
        call.prepared = true;
    }

    // Private immutable metadata; JNI reads, but never mutates, the shared header array.
    static final class RequestMetadata {
        final String method;
        final String uri;
        final String[] headers;
        final long timeoutMs;
        final int preparedId;
        private final String path;

        RequestMetadata(String method, String uri, String[] headers, long timeoutMs, String path) {
            this(method, uri, headers, timeoutMs, path, 0);
        }

        private RequestMetadata(String method, String uri, String[] headers, long timeoutMs, String path, int preparedId) {
            this.method = method;
            this.uri = uri;
            this.headers = headers;
            this.timeoutMs = timeoutMs;
            this.path = path;
            this.preparedId = preparedId;
        }

        String path() { return path; }
    }

    RequestMetadata prepareFixed(RequestMetadata metadata) {
        if (closed()) throw new NativeHttpAdmissionException("Native outbound runtime is closed");
        if (!preparedRequestsEnabled || !NativeOutboundHttp.supportsPreparedRequests()) return metadata;
        int id = NativeOutboundHttp.prepare(handle, metadata.method, metadata.uri, metadata.headers);
        return id == 0 ? metadata : new RequestMetadata(metadata.method, metadata.uri, metadata.headers,
                metadata.timeoutMs, metadata.path, id);
    }

    RequestMetadata prepare(String method, String uri, long timeoutMs, String path, String accept,
            String contentType, List<String> suppliedHeaders, List<OutboundHeaderProvider> providers) {
        if (!token(method) || "CONNECT".equalsIgnoreCase(method)) {
            throw new IllegalArgumentException("Invalid outbound HTTP method: " + method);
        }
        if (uri.length() > maxHeaderBytes) {
            throw new HttpClientException("Outbound URI exceeds native header byte limit", 413);
        }
        boolean noActiveProviders = !hasActiveProvider(providers);
        String[] headers;
        if ((suppliedHeaders == null || suppliedHeaders.isEmpty()) && noActiveProviders && "application/json".equals(accept)) {
            if (contentType == null) {
                headers = DEFAULT_JSON_HEADERS;
            } else if ("application/json; charset=utf-8".equals(contentType)) {
                headers = DEFAULT_JSON_POST_HEADERS;
            } else {
                headers = prepareHeaders(accept, contentType, suppliedHeaders, providers);
            }
        } else {
            headers = prepareHeaders(accept, contentType, suppliedHeaders, providers);
        }
        return new RequestMetadata(method, uri, headers, timeoutMs, path);
    }

    private static boolean hasActiveProvider(List<OutboundHeaderProvider> providers) {
        for (int i = 0; i < providers.size(); i++) {
            if (providers.get(i).isActive()) return true;
        }
        return false;
    }

    // Validated constant header arrays fit every allowed count/byte limit. JNI only reads them.
    private static final String[] DEFAULT_JSON_HEADERS = {"Accept", "application/json"};
    private static final String[] DEFAULT_JSON_POST_HEADERS = {
            "Accept", "application/json", "Content-Type", "application/json; charset=utf-8"
    };

    private String[] prepareHeaders(String accept, String contentType, List<String> suppliedHeaders,
            List<OutboundHeaderProvider> providers) {
        NativeHeaders headers = new NativeHeaders();
        headers.accept("Accept", accept);
        if (contentType != null) headers.accept("Content-Type", contentType);
        if (suppliedHeaders != null) {
            for (int index = 0; index < suppliedHeaders.size(); index += 2) {
                headers.accept(suppliedHeaders.get(index), suppliedHeaders.get(index + 1));
            }
        }
        headers.contributing = true;
        for (OutboundHeaderProvider provider : providers) provider.contribute(headers);
        return headers.values.toArray(new String[headers.values.size()]);
    }

    // Keep validation and bounds without constructing a second, unused JDK HTTP request graph.
    private final class NativeHeaders implements java.util.function.BiConsumer<String, String> {
        final ArrayList<String> values = new ArrayList<>(4);
        int count;
        int bytes;
        boolean contributing;

        @Override
        public void accept(String name, String value) {
            java.util.Objects.requireNonNull(name, "header name");
            java.util.Objects.requireNonNull(value, "header value");
            if (name.length() > maxHeaderBytes || contributing && value.length() > maxHeaderBytes) {
                throw new HttpClientException("Outbound native header bytes exceeded", 413);
            }
            if (!token(name)) {
                throw new IllegalArgumentException("Invalid outbound header: " + name);
            }
            if (restrictedHeader(name)) rejectFramingHeader(name, value);
            String normalized = value.trim();
            if (normalized.length() > maxHeaderBytes) {
                throw new HttpClientException("Outbound native header bytes exceeded", 413);
            }
            int chargedSize = name.length() + 4 + (contributing ? value.length() : normalized.length());
            for (int index = 0; index < value.length(); index++) {
                char ch = value.charAt(index);
                if (ch != '\t' && (ch < 32 || ch == 127 || ch > 255)) {
                    throw new IllegalArgumentException("Invalid outbound header value for " + name);
                }
                if (ch >= 128) chargedSize++;
            }
            if (++count > maxHeaders || bytes > maxHeaderBytes - chargedSize) {
                throw new HttpClientException("Outbound native header count/bytes exceeded", 413);
            }
            bytes += chargedSize;
            for (int index = 0; index < values.size(); index += 2) {
                if (name.equalsIgnoreCase(values.get(index))) {
                    name = values.get(index);
                    break;
                }
            }
            values.add(name);
            values.add(normalized);
        }
    }

    private static boolean restrictedHeader(String name) {
        return name.equalsIgnoreCase("Host") || name.equalsIgnoreCase("Content-Length")
                || name.equalsIgnoreCase("Transfer-Encoding") || name.equalsIgnoreCase("Connection")
                || name.equalsIgnoreCase("Expect") || name.equalsIgnoreCase("Upgrade");
    }

    // Preserve JDK restricted-header overrides and the native framing error on invalid input only.
    private static void rejectFramingHeader(String name, String value) {
        JdkHttpSupport.rejectFramingHeader(name, value);
    }

    private static boolean token(String value) {
        if (value.isEmpty()) return false;
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (!(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9'
                    || "!#$%&'*+-.^_`|~".indexOf(ch) >= 0)) return false;
        }
        return true;
    }

    private void submit(Call<?, ?> call, long delay) {
        // The caller owns terminal completion; submission never runs user callbacks.
        if (closed()) throw new NativeHttpAdmissionException("Native outbound runtime is closed");
        if (call.cancelled()) throw new CancellationException();
        long generation = generations.incrementAndGet();
        if (generation <= 0 || generation > Long.MAX_VALUE >>> SLOT_BITS) {
            throw new IllegalStateException("Native outbound generation space exhausted; restart runtime");
        }
        long id = (generation << SLOT_BITS) | call.slot;
        call.setActiveId(id);
        try {
            metric("reactor_http_client_requests_total");
            RequestMetadata metadata = call.metadata;
            if (metadata.preparedId != 0) {
                if (headerlessBody && !call.materializeHeaders && !call.ownedResponse) {
                    NativeOutboundHttp.sendPreparedBody(handle, id, metadata.preparedId,
                            call.body, metadata.timeoutMs, delay);
                } else {
                    NativeOutboundHttp.sendPrepared(handle, id, metadata.preparedId,
                            call.body, metadata.timeoutMs, delay, call.ownedResponse);
                }
            } else if (call.ownedResponse) {
                NativeOutboundHttp.sendOwned(handle, id, metadata.method, metadata.uri,
                        metadata.headers, call.body, metadata.timeoutMs, delay);
            } else if (headerlessBody && !call.materializeHeaders) {
                NativeOutboundHttp.sendBody(handle, id, metadata.method, metadata.uri, metadata.headers, call.body,
                        metadata.timeoutMs, delay);
            } else {
                NativeOutboundHttp.send(handle, id, metadata.method, metadata.uri, metadata.headers, call.body,
                        metadata.timeoutMs, delay);
            }
            wakeCompletions();
            // Cancellation before native registration is harmless: recheck after registration.
            if (closed() || call.cancelled()) NativeOutboundHttp.cancel(handle, id);
        } catch (RuntimeException | Error failure) {
            call.compareAndSetActiveId(id, 0);
            if (failure instanceof NativeHttpAdmissionException) metric("reactor_http_client_rejected_total");
            throw failure;
        }
    }

    private void wakeCompletions() {
        int parked = parkedWorkers.get();
        if (parked == 0) return;
        for (int i = 0; i < workers.size(); i++) {
            if ((parked & (1 << i)) != 0) LockSupport.unpark(workers.get(i));
        }
    }

    private void awaitWork(int bit) {
        int before;
        do { before = parkedWorkers.get(); } while (!parkedWorkers.compareAndSet(before, before | bit));
        try {
            // Publication precedes the recheck: submit/close cannot lose an unpark before park.
            if (admissions.get() == 0) {
                idleParks.incrementAndGet();
                LockSupport.park(this);
            }
            if (Thread.interrupted()) throw new IllegalStateException("Native HTTP completion worker interrupted");
        } finally {
            do { before = parkedWorkers.get(); } while (!parkedWorkers.compareAndSet(before, before & ~bit));
        }
    }

    private void completeLoop(int workerIndex) {
        Object[] metadata = null;
        CompletionMetadata bytes = null;
        ByteBuffer directMeta = directMetadataPoll ? ByteBuffer.allocateDirect(4096) : null;
        try {
            bytes = new CompletionMetadata();
            metadata = new Object[1];
            boolean recentCompletion = false;
            while (true) {
                int state = admissions.get();
                if (state < 0 && (state & COUNT_MASK) == 0) break;
                if (state == 0 && !recentCompletion) {
                    awaitWork(1 << workerIndex);
                    continue;
                }
                // One interruptible native wait absorbs short gaps after activity.
                // Replies wake it immediately; timeout leads to indefinite idle park.
                recentCompletion = false;
                // cancel() signals JNI directly; submit() rechecks after native registration.
                // Scanning every slot here adds capacity-sized work to every completion.
                if (directMeta != null) {
                    byte[] body = NativeOutboundHttp.pollNativeBodyInto(handle, directMeta, metadata, EMPTY, 50);
                    if (body == null) continue;
                    recentCompletion = true;
                    int directLen = directMeta.getInt(0);
                    if (directLen > 0) {
                        bytes.resetDirect(directMeta, Integer.BYTES, directLen);
                        dispatchCompletion(bytes, body);
                    } else {
                        Object header = metadata[0];
                        metadata[0] = null;
                        dispatchCompletion(bytes, header, body);
                    }
                    continue;
                }
                byte[] body = reusableEmptyBody
                        ? NativeOutboundHttp.pollNativeBodyReusable(handle, metadata, EMPTY, 50)
                        : nativeResponses ? NativeOutboundHttp.pollNativeBody(handle, metadata, 50)
                        : NativeOutboundHttp.pollBody(handle, metadata, 50);
                if (body == null) continue;
                recentCompletion = true;
                Object header = metadata[0];
                metadata[0] = null;
                dispatchCompletion(bytes, header, body);
            }
        } catch (RuntimeException | Error failure) {
            failCompletionWorker(failure);
        } finally {
            if (bytes != null) bytes.clear();
            if (metadata != null) metadata[0] = null;
            if (runningWorkers.decrementAndGet() == 0) releaseRuntime();
        }
    }

    private void dispatchCompletion(CompletionMetadata bytes, Object header, byte[] body) {
        if (!(header instanceof byte[] event)) throw new IllegalStateException("Missing native completion metadata");
        bytes.reset(event);
        dispatchCompletion(bytes, body);
    }

    private void dispatchCompletion(CompletionMetadata bytes, byte[] body) {
        int nativeId = nativeResponses ? bytes.getInt() : 0;
        boolean handedOff = false;
        try {
            long id = bytes.getLong();
            int slot = (int) (id & SLOT_MASK);
            if (slot >= slots.length()) throw new IllegalStateException("Invalid native completion slot");
            Call<?, ?> call = slots.get(slot);
            // A late generation can never complete or cancel the next occupant of a slot.
            if (call == null || !call.compareAndSetActiveId(id, 0)) return;
            try {
                handedOff = true;
                call.accept(bytes, body, nativeId);
            } catch (RuntimeException | Error failure) {
                call.finish(null, failure);
            }
        } finally {
            bytes.clear();
            if (!handedOff && nativeId > 0) NativeBridge.discardNativeResponse(nativeId);
        }
    }

    private void markClosing() {
        int state;
        do {
            state = admissions.get();
        } while (!admissions.compareAndSet(state, state | CLOSING));
    }

    private void failCompletionWorker(Throwable failure) {
        markClosing();
        NativeOutboundHttp.stop(handle);
        wakeCompletions();
        // Failure completion still runs on this dedicated worker, never on Tokio.
        for (int slot = 0; slot < slots.length(); slot++) {
            Call<?, ?> call = slots.get(slot);
            if (call != null) {
                call.mark(CALL_CANCELLED);
                if (call.prepared) call.finish(null, failure);
            }
        }
    }

    interface ResultProjection<T, R> {
        R create(int status, Object headers, T body);
    }

    private static final class BodyProjection<T> implements ResultProjection<T, T> {
        private static final BodyProjection<Object> INSTANCE = new BodyProjection<>();

        @SuppressWarnings("unchecked")
        static <T> ResultProjection<T, T> instance() {
            return (ResultProjection<T, T>) INSTANCE;
        }

        @Override
        public T create(int status, Object headers, T body) {
            return body;
        }
    }

    private static final class CompletionWorker implements Runnable {
        private final NativeHttpTransport transport;
        private final int workerIndex;

        CompletionWorker(NativeHttpTransport transport, int workerIndex) {
            this.transport = transport;
            this.workerIndex = workerIndex;
        }

        @Override
        public void run() {
            transport.completeLoop(workerIndex);
        }
    }

    private class Call<T, R> extends AtomicInteger implements java.util.function.BooleanSupplier {
        private static final long serialVersionUID = 1L;
        final ReactorHttpClientRuntime.ResponseDecoder<T> decoder;
        final boolean exposeErrors;
        final ResultProjection<T, R> projection;
        final boolean materializeHeaders;
        final boolean ownedResponse;
        final ExchangeFuture<R> result = new ExchangeFuture<>(this);
        RequestMetadata metadata;
        byte[] body;
        int retries;
        int attempt;
        long backoff;
        @SuppressWarnings("rawtypes")
        private static final AtomicLongFieldUpdater<Call> ACTIVE_ID =
                AtomicLongFieldUpdater.newUpdater(Call.class, "activeId");
        volatile long activeId;
        int slot = -1;
        volatile boolean prepared;

        final void setActiveId(long id) { ACTIVE_ID.set(this, id); }
        final boolean compareAndSetActiveId(long expected, long next) { return ACTIVE_ID.compareAndSet(this, expected, next); }

        Call(ReactorHttpClientRuntime.ResponseDecoder<T> decoder, boolean exposeErrors, ResultProjection<T, R> projection) {
            this(decoder, exposeErrors, projection, true);
        }

        Call(ReactorHttpClientRuntime.ResponseDecoder<T> decoder, boolean exposeErrors,
                ResultProjection<T, R> projection, boolean materializeHeaders) {
            this(decoder, exposeErrors, projection, materializeHeaders, false);
        }

        Call(ReactorHttpClientRuntime.ResponseDecoder<T> decoder, boolean exposeErrors,
                ResultProjection<T, R> projection, boolean materializeHeaders, boolean ownedResponse) {
            this.decoder = decoder;
            this.exposeErrors = exposeErrors;
            this.projection = projection;
            this.materializeHeaders = materializeHeaders;
            this.ownedResponse = ownedResponse;
        }

        // Separate outcome ownership from resource release without allocating flag objects.
        final boolean mark(int bit) {
            int before;
            do {
                before = get();
                if ((before & bit) != 0) return false;
            } while (!compareAndSet(before, before | bit));
            return true;
        }

        final boolean cancelled() { return (get() & CALL_CANCELLED) != 0; }

        @Override
        public final boolean getAsBoolean() { return cancel(); }

        boolean cancel() {
            mark(CALL_CANCELLED);
            long id = activeId;
            if (id != 0) NativeOutboundHttp.cancel(handle, id);
            return true;
        }

        @SuppressWarnings("unchecked")
        void accept(CompletionMetadata event, byte[] body, int nativeId) {
            RawResponse owned = null;
            boolean handedOff = false;
            try {
            int error = event.getInt();
            int status = event.getInt();
            if (cancelled()) { finish(null, new CancellationException()); return; }
            if ((error != 0 || status < 200 || status >= 300) && !acceptOutcome(error, status)) return;
            Object headers = event.readHeadersRaw(maxHeaders, materializeHeaders);
            int length = event.getInt();
            if (length < 0 || length > maxResponse || (!ownedResponse && length != body.length) || event.hasRemaining()) {
                throw new IllegalStateException("Invalid native response body size");
            }
            T value;
            if (ownedResponse) {
                if (nativeId <= 0 || body.length != 0) throw new IllegalStateException("Missing native response ownership");
                owned = RawResponse.ownedNativeResponse(nativeId);
                value = (T) owned;
            } else value = decoder.decode(body);
            R response = projection.create(status, headers, value);
            handedOff = true;
            finish(status, response, null);
            } catch (RuntimeException | Error failure) {
                if (!handedOff && owned != null) owned.close();
                throw failure;
            } finally {
                if (nativeId > 0 && owned == null) NativeBridge.discardNativeResponse(nativeId);
            }
        }

        // Keep retry/error preparation outside the successful response's compilation graph.
        private boolean acceptOutcome(int error, int status) {
            Throwable failure = error == 0 ? null : completionFailure(error);
            if (!closed() && attempt < retries && (failure == null
                    ? ReactorHttpClientRuntime.Request.transientStatus(status)
                    : ReactorHttpClientRuntime.Request.retryable(failure))) {
                attempt++;
                metric("reactor_http_client_retries_total");
                submit(this, Math.multiplyExact(backoff, attempt));
                return false;
            }
            if (failure != null) { finish(null, failure); return false; }
            if (!exposeErrors) {
                finish(null, new HttpClientException.ResponseStatus(status));
                return false;
            }
            return true;
        }

        void finish(R response, Throwable failure) { finish(0, response, failure); }

        void finish(int status, R response, Throwable failure) {
            int previous;
            int flags = finishFlags();
            do {
                previous = get();
                if ((previous & CALL_FINISHED) != 0) { discardResponse(response); return; }
            } while (!compareAndSet(previous, previous | flags));
            try {
                completeResult(status, response, failure, previous);
            } finally {
                result.cancellation.set(null);
                if (slot >= 0) slots.compareAndSet(slot, this, null);
                reservedBytes.addAndGet(-callBytes);
                admissions.decrementAndGet();
                if (closed() && runningWorkers.get() == 0) releaseRuntime();
            }
        }

        int finishFlags() { return CALL_FINISHED; }

        void completeResult(int status, R response, Throwable failure, int previous) {
            if (failure == null) { if (!result.complete(response)) discardResponse(response); }
            else {
                metric(failure instanceof CancellationException
                        ? "reactor_http_client_cancelled_total" : "reactor_http_client_failures_total");
                if (failure instanceof IOException) {
                    result.completeExceptionally(new HttpClientException("Outbound HTTP request failed", failure));
                } else result.completeExceptionally(failure);
            }
        }
    }

    private static Throwable completionFailure(int error) {
        return switch (error) {
            case 1 -> new IOException("Native outbound HTTP I/O failed");
            case 2 -> JdkHttpSupport.timeoutException("Native outbound HTTP deadline exceeded");
            case 3 -> new HttpClientException("Native outbound response header/body limit exceeded", 502);
            case 4 -> new NativeHttpAdmissionException("Native outbound connection or byte capacity is full");
            case 5 -> new CancellationException("Native outbound request cancelled");
            default -> new NativeHttpAdmissionException("Native outbound runtime stopped");
        };
    }

    /** Reuse the native call's completion boundary; do not allocate another future/continuation. */
    private final class CircuitCall<T, R> extends Call<T, R> {
        private static final long serialVersionUID = 1L;
        private final CircuitBreakerState breaker;
        private final long lease;

        CircuitCall(ReactorHttpClientRuntime.ResponseDecoder<T> decoder, boolean exposeErrors,
                ResultProjection<T, R> projection, CircuitBreakerState breaker, long lease) {
            this(decoder, exposeErrors, projection, breaker, lease, true);
        }

        CircuitCall(ReactorHttpClientRuntime.ResponseDecoder<T> decoder, boolean exposeErrors,
                ResultProjection<T, R> projection, CircuitBreakerState breaker, long lease, boolean materializeHeaders) {
            super(decoder, exposeErrors, projection, materializeHeaders);
            this.breaker = breaker;
            this.lease = lease;
        }

        @Override boolean cancel() {
            if (!mark(CALL_RECORDED)) return false;
            breaker.recordFailure(lease);
            return super.cancel();
        }

        @Override int finishFlags() { return CALL_FINISHED | CALL_RECORDED; }

        @Override void completeResult(int responseStatus, R response, Throwable failure, int previous) {
            // Completion claims both flags in one CAS. A cancellation that already
            // recorded its outcome still wins; generation/probe recording stays once-only.
            if ((previous & CALL_RECORDED) != 0) {
                discardResponse(response);
                metric("reactor_http_client_cancelled_total");
                result.cancelFromTransport();
                return;
            }
            boolean failed = failure != null;
            if (failure instanceof HttpClientException.ResponseStatus status) {
                failed = breaker.record5xxAsFailure() && status.status() >= 500 && status.status() <= 599;
            } else if (failure == null) {
                failed = breaker.record5xxAsFailure() && responseStatus >= 500 && responseStatus <= 599;
            }
            if (failed) breaker.recordFailure(lease); else breaker.recordSuccess(lease);
            super.completeResult(responseStatus, response, failure, previous);
        }
    }

    private static void discardResponse(Object response) {
        if (response instanceof RawResponse raw) raw.close();
    }

    static void skipHeaderField(CompletionMetadata bytes) {
        int length = bytes.getInt();
        if (length < 0 || length > bytes.remaining()) throw new IllegalStateException("Invalid native header size");
        bytes.skip(length);
    }

    private static String text(CompletionMetadata bytes, java.nio.charset.Charset charset) {
        int length = bytes.getInt();
        if (length < 0 || length > bytes.remaining()) throw new IllegalStateException("Invalid native header size");
        String value;
        if (bytes.direct != null) {
            if (length == 0) {
                value = "";
            } else {
                byte[] tmp = length <= bytes.scratch.length ? bytes.scratch : new byte[length];
                bytes.direct.get(bytes.position, tmp, 0, length);
                value = new String(tmp, 0, length, charset);
            }
        } else {
            value = new String(bytes.data, bytes.position, length, charset);
        }
        bytes.skip(length);
        return value;
    }

    // One cursor per completion worker. Clear after every frame, including stale
    // generations and failures, so an idle worker never pins a JNI byte array.
    static final class CompletionMetadata {
        private byte[] data = EMPTY;
        private ByteBuffer direct;
        private final byte[] scratch = new byte[256];
        private int position;
        private int limit;

        void reset(byte[] frame) {
            direct = null;
            data = java.util.Objects.requireNonNull(frame);
            position = 0;
            limit = data.length;
        }

        void resetDirect(ByteBuffer buffer, int offset, int length) {
            if (offset < 0 || length < 0 || offset > buffer.capacity() - length) {
                throw new IllegalStateException("Invalid native direct metadata bounds");
            }
            direct = buffer;
            data = EMPTY;
            position = offset;
            limit = offset + length;
        }

        void clear() { direct = null; data = EMPTY; position = 0; limit = 0; }
        int remaining() { return limit - position; }
        boolean hasRemaining() { return remaining() != 0; }

        java.net.http.HttpHeaders readHeaders(int maxHeaders, boolean materialize) {
            return (java.net.http.HttpHeaders) readHeadersRaw(maxHeaders, materialize);
        }

        Object readHeadersRaw(int maxHeaders, boolean materialize) {
            int count = getInt();
            if (count < 0 || count > maxHeaders) throw new IllegalStateException("Invalid native header count");
            if (!materialize) {
                for (int i = 0; i < count; i++) {
                    skipHeaderField(this);
                    skipHeaderField(this);
                }
                return null;
            }
            return materializeHeaders(count);
        }

        private Object materializeHeaders(int count) {
            var headers = new HashMap<String, List<String>>();
            for (int i = 0; i < count; i++) {
                String name = text(this, StandardCharsets.US_ASCII);
                String value = text(this, StandardCharsets.ISO_8859_1);
                List<String> values = headers.get(name);
                if (values == null) {
                    values = new ArrayList<>(1);
                    headers.put(name, values);
                }
                values.add(value);
            }
            return JdkHttpSupport.materializeHeaders(headers);
        }

        int getInt() {
            if (remaining() < Integer.BYTES) throw new java.nio.BufferUnderflowException();
            int offset = position;
            position += Integer.BYTES;
            if (direct != null) return direct.getInt(offset);
            return (data[offset] & 255) << 24 | (data[offset + 1] & 255) << 16
                    | (data[offset + 2] & 255) << 8 | data[offset + 3] & 255;
        }

        long getLong() { return (long) getInt() << 32 | getInt() & 0xffff_ffffL; }

        void skip(int length) {
            if (length < 0 || length > remaining()) throw new IllegalStateException("Invalid native header size");
            position += length;
        }
    }

    private static final class ExchangeFuture<T> extends CompletableFuture<T> implements CancellableHttpExchange {
        private final AtomicReference<java.util.function.BooleanSupplier> cancellation;

        ExchangeFuture(java.util.function.BooleanSupplier cancellation) { this.cancellation = new AtomicReference<>(cancellation); }

        private ExchangeFuture(AtomicReference<java.util.function.BooleanSupplier> cancellation) { this.cancellation = cancellation; }

        @Override
        public <U> CompletableFuture<U> newIncompleteFuture() { return new ExchangeFuture<>(cancellation); }

        @Override
        public boolean cancel(boolean interrupt) {
            if (isDone()) return false;
            java.util.function.BooleanSupplier action = cancellation.get();
            if (action != null && !action.getAsBoolean()) return false;
            return super.cancel(interrupt);
        }

        void cancelFromTransport() { super.cancel(false); }
    }

    @Override
    public void close() {
        markClosing();
        if (handle != 0) NativeOutboundHttp.stop(handle);
        wakeCompletions();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(shutdownTimeout);
        for (Thread worker : workers) {
            if (worker == Thread.currentThread()) continue;
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            try {
                TimeUnit.NANOSECONDS.timedJoin(worker, remaining);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        // A blocked user continuation retains this client slot until its worker really exits.
        if (runningWorkers.get() == 0) releaseRuntime();
    }

    private void releaseRuntime() {
        if ((admissions.get() & COUNT_MASK) != 0 || runningWorkers.get() != 0) return;
        if (!released.compareAndSet(false, true)) return;
        if (handle != 0) NativeOutboundHttp.destroy(handle);
        if (clientPermit) CLIENTS.release();
    }

    private static void metric(String name) { Metrics.getInstance().increment(name); }

    private static int setting(String suffix, int fallback, int min, int max) {
        int value = PropertiesLoader.getInt("reactor.http-client." + suffix, fallback);
        if (value < min || value > max) throw new IllegalArgumentException("reactor.http-client." + suffix
                + " must be between " + min + " and " + max);
        return value;
    }

    private static int explicitSetting(String suffix, int fallback, int min, int max) {
        String key = "reactor.http-client." + suffix;
        return PropertiesLoader.hasExplicitValue(key) ? setting(suffix, fallback, min, max) : fallback;
    }

    private static long duration(String suffix, long fallback, long max) {
        long value = PropertiesLoader.getLong("reactor.http-client." + suffix, fallback);
        if (value <= 0 || value > max) throw new IllegalArgumentException("reactor.http-client." + suffix
                + " must be between 1 and " + max);
        return value;
    }
}
