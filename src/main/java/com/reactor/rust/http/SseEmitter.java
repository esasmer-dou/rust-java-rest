package com.reactor.rust.http;

import com.reactor.rust.bridge.NativeBridge;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Non-blocking Server-Sent Events (SSE) emitter backed by Rust's bounded chunked stream channel.
 *
 * <p>Return an {@code SseEmitter} from any {@code @GetMapping} or {@code @PostMapping} handler
 * and push events asynchronously from a worker or virtual thread; Rust handles chunked HTTP/1.1
 * or HTTP/2 framing, backpressure, and client disconnect cleanup with zero overhead on non-SSE routes.</p>
 */
public final class SseEmitter implements AutoCloseable {
    public static final int SEND_OK = 0;
    public static final int SEND_BACKPRESSURE = 1;
    public static final int SEND_CLOSED = -1;

    private final long streamId;
    private final int statusCode;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private SseEmitter(long streamId, int statusCode) {
        this.streamId = streamId;
        this.statusCode = statusCode;
    }

    public static SseEmitter open() {
        return open(200, "text/event-stream; charset=utf-8");
    }

    public static SseEmitter open(int statusCode, String contentType) {
        long id = NativeBridge.openStream(contentType == null ? "text/event-stream; charset=utf-8" : contentType);
        if (id <= 0L) {
            throw new IllegalStateException("Cannot open SSE stream (active stream limit reached)");
        }
        return new SseEmitter(id, statusCode);
    }

    public long streamId() {
        return streamId;
    }

    public int statusCode() {
        return statusCode;
    }

    /** Sends an SSE event formatted per WHATWG spec ({@code id}, {@code event}, {@code data}). */
    public int sendEvent(String id, String event, String data) {
        StringBuilder sb = new StringBuilder(64 + (data == null ? 0 : data.length()));
        if (id != null && !id.isEmpty()) {
            sb.append("id: ").append(sanitizeLine(id)).append('\n');
        }
        if (event != null && !event.isEmpty()) {
            sb.append("event: ").append(sanitizeLine(event)).append('\n');
        }
        if (data == null) {
            sb.append("data:\n");
        } else {
            for (String line : data.split("\r?\n", -1)) {
                sb.append("data: ").append(line).append('\n');
            }
        }
        sb.append('\n');
        return sendRaw(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    public int sendEvent(String event, String data) {
        return sendEvent(null, event, data);
    }

    public int sendData(String data) {
        return sendEvent(null, null, data);
    }

    /** Sends an SSE keepalive comment line ({@code : <comment>\n\n}). */
    public int sendComment(String comment) {
        String line = ": " + sanitizeLine(comment == null ? "keepalive" : comment) + "\n\n";
        return sendRaw(line.getBytes(StandardCharsets.UTF_8));
    }

    /** Writes raw chunk bytes to the underlying Rust HTTP stream (for chunked JSON/NDJSON/binary streaming). */
    public int sendRaw(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        if (closed.get()) return SEND_CLOSED;
        if (bytes.length == 0) return SEND_OK;
        int rc = NativeBridge.writeStreamChunk(streamId, bytes, bytes.length);
        if (rc == SEND_CLOSED) {
            closed.set(true);
        }
        return rc;
    }

    public boolean isClosed() {
        return closed.get();
    }

    public void complete() {
        close();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            NativeBridge.closeStream(streamId);
        }
    }

    private static String sanitizeLine(String s) {
        return s.replace('\r', ' ').replace('\n', ' ');
    }
}
