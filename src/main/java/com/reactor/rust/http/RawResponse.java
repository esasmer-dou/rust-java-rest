package com.reactor.rust.http;

import com.reactor.rust.bridge.NativeBridge;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * Response marker for pre-serialized bytes.
 *
 * <p>Use for pre-serialized/cached payloads where rebuilding an object graph per
 * request would dominate latency and allocation. The caller must not mutate the
 * byte array after passing it to RawResponse.</p>
 */
public final class RawResponse implements AutoCloseable {

    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final String CONTENT_TYPE = "Content-Type";
    private static final byte[] JSON_HEADERS = encodeContentType(MediaType.APPLICATION_JSON_UTF8);
    private static final byte[] TEXT_HEADERS = encodeContentType(MediaType.TEXT_PLAIN_UTF8);
    private static final byte[] BINARY_HEADERS = encodeContentType(MediaType.APPLICATION_OCTET_STREAM);
    private static final AtomicIntegerFieldUpdater<RawResponse> OWNS_NATIVE_UPDATER =
            AtomicIntegerFieldUpdater.newUpdater(RawResponse.class, "ownsNativeResponse");

    private final byte[] body;
    // Common heap responses materialize the mutable map only when requested.
    private volatile HeaderMap headers;
    private final int nativeId;
    private final String initialContentType;
    private volatile int ownsNativeResponse;
    private boolean preservesNativeStatus;
    private volatile byte[] encodedHeaders;

    private RawResponse(byte[] body, String contentType) {
        this.body = body != null ? body : EMPTY_BYTES;
        this.nativeId = 0;
        this.initialContentType = contentType;
    }

    private RawResponse(byte[] body, Map<String, String> headers, int nativeId) {
        this.body = body != null ? body : EMPTY_BYTES;
        if (headers != null && !headers.isEmpty()) {
            this.headers = new HeaderMap(this);
            this.headers.putAll(headers);
        }
        this.nativeId = nativeId;
        this.initialContentType = null;
    }

    public static RawResponse text(String body, String contentType) {
        return new RawResponse(
                body != null ? body.getBytes(StandardCharsets.UTF_8) : EMPTY_BYTES,
                contentType == null ? MediaType.TEXT_PLAIN_UTF8 : normalizeTextualContentType(contentType)
        );
    }

    public static RawResponse bytes(byte[] body, String contentType) {
        return new RawResponse(body,
                contentType == null ? MediaType.APPLICATION_OCTET_STREAM : normalizeTextualContentType(contentType));
    }

    public static RawResponse json(byte[] body) {
        return new RawResponse(body, MediaType.APPLICATION_JSON_UTF8);
    }

    /**
     * Registers immutable response bytes in Rust once and returns only a small native id per request.
     * Use for cached/read-heavy payloads, not per-request dynamic responses.
     */
    public static RawResponse registeredJson(byte[] body) {
        return registeredBytes(body, MediaType.APPLICATION_JSON_UTF8);
    }

    /**
     * Registers immutable bytes in Rust once and returns only a native id per request.
     *
     * <p>Use this for small/medium static files, precomputed exports and read-heavy
     * payloads. Large files should use {@link FileResponse} to avoid pinning the body
     * in native memory.</p>
     */
    public static RawResponse registeredBytes(byte[] body, String contentType) {
        Map<String, String> headers = contentType != null && !contentType.isBlank()
                ? Map.of("Content-Type", normalizeTextualContentType(contentType))
                : Map.of();
        return registered(body, headers, 200);
    }

    public static RawResponse registered(byte[] body, Map<String, String> headers, int statusCode) {
        byte[] safeBody = body != null ? body : EMPTY_BYTES;
        Map<String, String> normalizedHeaders = normalizeHeaders(headers);
        int nativeId = NativeBridge.registerStaticResponse(
                safeBody,
                encodeHeadersString(normalizedHeaders),
                statusCode
        );
        return new RawResponse(EMPTY_BYTES, normalizedHeaders, nativeId);
    }

    public static RawResponse nativeJson(int nativeId) {
        RawResponse response = nativeResponse(nativeId);
        response.header("Content-Type", MediaType.APPLICATION_JSON_UTF8);
        return response;
    }

    public static RawResponse nativeResponse(int nativeId) {
        return new RawResponse(EMPTY_BYTES, Map.of(), nativeId);
    }

    /** Transfers a transient native body's ownership to the HTTP lifecycle, without copying its bytes. */
    public static RawResponse ownedNativeResponse(int nativeId) {
        if (nativeId <= 0) throw new IllegalArgumentException("nativeId must be positive");
        RawResponse response = nativeResponse(nativeId);
        response.ownsNativeResponse = 1;
        return response;
    }

    /** Native producers choose hit/miss/error status after I/O completes. Explicit non-200 wrappers still override it. */
    public static RawResponse deferredNativeResponse(int nativeId) {
        RawResponse response = ownedNativeResponse(nativeId);
        response.preservesNativeStatus = true;
        return response;
    }

    public int nativeStatus(int outerStatus) {
        return preservesNativeStatus && outerStatus == 200 ? 0 : outerStatus;
    }

    /** Whether this response still owns a transient native body requiring abort cleanup. */
    public boolean ownsNativeResponse() {
        return ownsNativeResponse != 0;
    }

    /** Abort-only cleanup. Successful responses are consumed by Rust; permanent/static responses are never freed here. */
    @Override
    public void close() {
        if (OWNS_NATIVE_UPDATER.compareAndSet(this, 1, 0)) {
            NativeBridge.discardNativeResponse(nativeId);
        }
    }

    /**
     * Returns the Java-resident body, not the bytes owned by a native response.
     * Native-backed responses return an empty array here; Rust sends their body
     * using {@link #getNativeId()} without materializing it on the Java heap.
     */
    public byte[] getBody() {
        return body;
    }

    public Map<String, String> getHeaders() {
        HeaderMap current = headers;
        if (current == null) {
            synchronized (this) {
                current = headers;
                if (current == null) {
                    current = new HeaderMap(this);
                    if (initialContentType != null) current.putInitialContentType(initialContentType);
                    headers = current;
                }
            }
        }
        return current;
    }

    /**
     * Returns cached UTF-8 native header bytes.
     *
     * <p>RawResponse is commonly used for cached/pre-serialized payloads. Encoding
     * headers once avoids StringBuilder and UTF-8 allocation on every request.</p>
     */
    public byte[] getEncodedHeaders() {
        byte[] cached = encodedHeaders;
        if (cached != null) {
            return cached;
        }
        HeaderMap current = headers;
        byte[] encoded = current == null ? encodeInitialContentType(true) : encodeHeaders(current, true);
        encodedHeaders = encoded;
        return encoded;
    }

    /** Returns the encoded UTF-8 header byte length without cloning shared constant templates. */
    public int encodedHeadersLength() {
        return readOnlyEncodedHeaders().length;
    }

    /** Writes encoded UTF-8 headers directly into {@code out} without cloning shared constant templates. */
    public void writeEncodedHeadersTo(ByteBuffer out) {
        byte[] bytes = readOnlyEncodedHeaders();
        if (bytes.length > 0) {
            out.put(bytes);
        }
    }

    private byte[] readOnlyEncodedHeaders() {
        byte[] cached = encodedHeaders;
        if (cached != null) {
            return cached;
        }
        HeaderMap current = headers;
        if (current == null) {
            byte[] shared = sharedInitialContentTypeHeaders();
            if (shared != null) {
                return shared;
            }
            byte[] encoded = encodeContentType(initialContentType);
            encodedHeaders = encoded;
            return encoded;
        }
        if (current.isEmpty()) {
            return EMPTY_BYTES;
        }
        if (current.size() == 1 && MediaType.APPLICATION_JSON_UTF8.equals(current.get(CONTENT_TYPE))) {
            return JSON_HEADERS;
        }
        byte[] encoded = encodeHeaders(current, false);
        encodedHeaders = encoded;
        return encoded;
    }

    private byte[] sharedInitialContentTypeHeaders() {
        if (initialContentType == null) return EMPTY_BYTES;
        if (MediaType.APPLICATION_JSON_UTF8.equals(initialContentType)) return JSON_HEADERS;
        if (MediaType.TEXT_PLAIN_UTF8.equals(initialContentType)) return TEXT_HEADERS;
        if (MediaType.APPLICATION_OCTET_STREAM.equals(initialContentType)) return BINARY_HEADERS;
        return null;
    }

    private byte[] encodeInitialContentType(boolean defensiveCopy) {
        byte[] shared = sharedInitialContentTypeHeaders();
        if (shared != null) {
            if (shared.length == 0 || !defensiveCopy) return shared;
            return shared.clone();
        }
        return encodeContentType(initialContentType);
    }

    private static byte[] encodeContentType(String value) {
        return (CONTENT_TYPE + ": " + value + '\n').getBytes(StandardCharsets.UTF_8);
    }

    public int getNativeId() {
        return nativeId;
    }

    public RawResponse header(String name, String value) {
        if (name != null && value != null) {
            getHeaders().put(name, value);
        }
        return this;
    }

    private void invalidateEncodedHeaders() {
        encodedHeaders = null;
    }

    private static byte[] encodeHeaders(Map<String, String> headers, boolean defensiveCopy) {
        if (headers == null || headers.isEmpty()) {
            return EMPTY_BYTES;
        }
        if (headers.size() == 1 && MediaType.APPLICATION_JSON_UTF8.equals(headers.get("Content-Type"))) {
            // Public callers own their exposed byte array; internal writers use readOnlyEncodedHeaders().
            return defensiveCopy ? JSON_HEADERS.clone() : JSON_HEADERS;
        }
        StringBuilder sb = new StringBuilder(headers.size() * 32);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            sb.append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
        }
        if (sb.length() == 0) {
            return EMPTY_BYTES;
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String encodeHeadersString(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(headers.size() * 32);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                sb.append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
            }
        }
        return sb.toString();
    }

    private static Map<String, String> normalizeHeaders(Map<String, String> headers) {
        Map<String, String> normalized = new HashMap<>();
        if (headers == null || headers.isEmpty()) {
            return normalized;
        }
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                normalized.put(entry.getKey(), normalizeHeaderValue(entry.getKey(), entry.getValue()));
            }
        }
        return normalized;
    }

    private static String normalizeTextualContentType(String contentType) {
        if (MediaType.TEXT_PLAIN.equals(contentType)) return MediaType.TEXT_PLAIN_UTF8;
        if (MediaType.TEXT_PLAIN_UTF8.equals(contentType)
                || MediaType.APPLICATION_JSON_UTF8.equals(contentType)
                || MediaType.APPLICATION_OCTET_STREAM.equals(contentType)) return contentType;
        if (contentType == null || contentType.isBlank()) {
            return contentType;
        }
        String value = contentType.trim();
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("charset=")) {
            return value;
        }
        if (lower.startsWith("text/")
                || lower.startsWith("application/json")
                || lower.contains("+json")) {
            return value + "; charset=utf-8";
        }
        return value;
    }

    private static String normalizeHeaderValue(String key, String value) {
        if (key == null || value == null) {
            return value;
        }
        return "Content-Type".equalsIgnoreCase(key)
                ? normalizeTextualContentType(value)
                : value;
    }

    private static final class HeaderMap extends HashMap<String, String> {
        private final RawResponse owner;

        private HeaderMap(RawResponse owner) {
            this.owner = owner;
        }

        private void putInitialContentType(String value) {
            // Reading the map must not invalidate already-exposed encoded bytes.
            super.put(CONTENT_TYPE, value);
        }

        @Override
        public String put(String key, String value) {
            owner.invalidateEncodedHeaders();
            return super.put(key, normalizeHeaderValue(key, value));
        }

        @Override
        public void putAll(Map<? extends String, ? extends String> map) {
            owner.invalidateEncodedHeaders();
            for (Map.Entry<? extends String, ? extends String> entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    super.put(entry.getKey(), normalizeHeaderValue(entry.getKey(), entry.getValue()));
                }
            }
        }

        @Override
        public String remove(Object key) {
            owner.invalidateEncodedHeaders();
            return super.remove(key);
        }

        @Override
        public void clear() {
            owner.invalidateEncodedHeaders();
            super.clear();
        }

        private static String normalizeHeaderValue(String key, String value) {
            if (key == null || value == null) {
                return value;
            }
            return "Content-Type".equalsIgnoreCase(key)
                    ? RawResponse.normalizeTextualContentType(value)
                    : value;
        }
    }
}
