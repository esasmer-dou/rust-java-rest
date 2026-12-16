package com.reactor.rust.http;

import com.reactor.rust.json.DslJsonService;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Response entity wrapper that includes body, status, and headers.
 *
 * Example:
 * <pre>
 * {@code
 * return ResponseEntity.ok(new OrderResponse(1, "OK"));
 * return ResponseEntity.created(new OrderResponse(1, "Created")).header("X-Request-ID", "123");
 * return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorResponse("Not found"));
 * }
 * </pre>
 */
public class ResponseEntity<T> {

    private static final int MAX_INLINE_HEADERS = 4;

    private final T body;
    private final HttpStatus status;
    private String[] inlineHeaders;
    private int inlineHeaderCount;
    private Map<String, String> headers;

    public ResponseEntity(T body, HttpStatus status) {
        this.body = body;
        this.status = status;
    }

    public ResponseEntity(T body, HttpStatus status, Map<String, String> headers) {
        this.body = body;
        this.status = status;
        if (headers != null && !headers.isEmpty()) {
            this.headers = new LinkedHashMap<>(headers);
        }
    }

    private ResponseEntity(
            T body,
            HttpStatus status,
            String[] inlineHeaders,
            int inlineHeaderCount,
            Map<String, String> headers
    ) {
        this.body = body;
        this.status = status;
        if (headers != null && !headers.isEmpty()) {
            this.headers = new LinkedHashMap<>(headers);
        } else if (inlineHeaderCount > 0 && inlineHeaders != null) {
            this.inlineHeaders = inlineHeaders.clone();
            this.inlineHeaderCount = inlineHeaderCount;
        }
    }

    public T getBody() {
        return body;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public Map<String, String> getHeaders() {
        if (headers == null) {
            headers = materializeHeaders(Math.max(4, inlineHeaderCount * 2));
        }
        return headers;
    }

    /**
     * Returns the current header map without materializing an empty mutable map.
     * Framework encoders use this view when a Map representation is required.
     */
    public final Map<String, String> readOnlyHeaders() {
        if (headers != null) {
            return headers;
        }
        if (inlineHeaderCount == 0) {
            return Collections.emptyMap();
        }
        return materializeHeaders(inlineHeaderCount * 2);
    }

    /** Returns true when at least one header has been attached to this response. */
    public final boolean hasHeaders() {
        return inlineHeaderCount > 0 || (headers != null && !headers.isEmpty());
    }

    /** Returns true when headers are stored in the zero-Map inline slot array. */
    public final boolean usesInlineHeaders() {
        return headers == null && inlineHeaderCount > 0;
    }

    public final int inlineHeaderCount() {
        return headers == null ? inlineHeaderCount : 0;
    }

    public final String inlineHeaderName(int index) {
        return inlineHeaders[index << 1];
    }

    public final String inlineHeaderValue(int index) {
        return inlineHeaders[(index << 1) + 1];
    }

    private Map<String, String> materializeHeaders(int initialCapacity) {
        Map<String, String> map = new LinkedHashMap<>(initialCapacity);
        if (inlineHeaderCount > 0 && inlineHeaders != null) {
            for (int i = 0; i < inlineHeaderCount; i++) {
                map.put(inlineHeaders[i << 1], inlineHeaders[(i << 1) + 1]);
            }
            inlineHeaders = null;
            inlineHeaderCount = 0;
        }
        this.headers = map;
        return map;
    }

    public ResponseEntity<T> header(String name, String value) {
        if (headers != null) {
            this.headers.put(name, value);
            return this;
        }
        if (inlineHeaders == null) {
            inlineHeaders = new String[MAX_INLINE_HEADERS << 1];
            inlineHeaders[0] = name;
            inlineHeaders[1] = value;
            inlineHeaderCount = 1;
            return this;
        }
        for (int i = 0; i < inlineHeaderCount; i++) {
            String existing = inlineHeaders[i << 1];
            if (existing == null ? name == null : existing.equals(name)) {
                inlineHeaders[(i << 1) + 1] = value;
                return this;
            }
        }
        if (inlineHeaderCount < MAX_INLINE_HEADERS) {
            int pos = inlineHeaderCount << 1;
            inlineHeaders[pos] = name;
            inlineHeaders[pos + 1] = value;
            inlineHeaderCount++;
            return this;
        }
        materializeHeaders(8).put(name, value);
        return this;
    }

    // Static factory methods

    public static <T> ResponseEntity<T> ok(T body) {
        return new ResponseEntity<>(body, HttpStatus.OK);
    }

    public static <T> ResponseEntity<T> created(T body) {
        return new ResponseEntity<>(body, HttpStatus.CREATED);
    }

    public static <T> ResponseEntity<T> accepted(T body) {
        return new ResponseEntity<>(body, HttpStatus.ACCEPTED);
    }

    public static <T> ResponseEntity<T> noContent() {
        return new ResponseEntity<>(null, HttpStatus.NO_CONTENT);
    }

    public static <T> ResponseEntity<T> badRequest(T body) {
        return new ResponseEntity<>(body, HttpStatus.BAD_REQUEST);
    }

    public static <T> ResponseEntity<T> notFound(T body) {
        return new ResponseEntity<>(body, HttpStatus.NOT_FOUND);
    }

    public static <T> ResponseEntity<T> internalServerError(T body) {
        return new ResponseEntity<>(body, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    public static <T> ResponseEntity<T> status(HttpStatus status) {
        return new ResponseEntity<>(null, status);
    }

    /**
     * Set the body of this response and return a new ResponseEntity.
     */
    public <B> ResponseEntity<B> body(B body) {
        return new ResponseEntity<>(body, this.status, this.inlineHeaders, this.inlineHeaderCount, this.headers);
    }

    public static <T> ResponseEntity<T> status(HttpStatus status, T body) {
        return new ResponseEntity<>(body, status);
    }

    /**
     * Serialize body to ByteBuffer for Rust response.
     */
    public int writeToBuffer(ByteBuffer out, int offset) {
        if (body == null) {
            return 0;
        }
        return DslJsonService.writeToBuffer(body, out, offset);
    }

    /**
     * Serialize headers to string for Rust response.
     */
    public String serializeHeaders() {
        if (!hasHeaders()) {
            return "";
        }
        if (usesInlineHeaders()) {
            StringBuilder sb = new StringBuilder(inlineHeaderCount * 32);
            for (int i = 0; i < inlineHeaderCount; i++) {
                sb.append(inlineHeaders[i << 1]).append(": ").append(inlineHeaders[(i << 1) + 1]).append("\n");
            }
            return sb.toString();
        }
        StringBuilder sb = new StringBuilder(headers.size() * 32);
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            sb.append(entry.getKey()).append(": ").append(entry.getValue()).append("\n");
        }
        return sb.toString();
    }
}
