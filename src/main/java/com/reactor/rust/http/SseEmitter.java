package com.reactor.rust.http;

import com.reactor.rust.bridge.NativeBridge;
import com.reactor.rust.util.BoundedDirectBufferPool;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Non-blocking Server-Sent Events (SSE) emitter backed by Rust's bounded chunked stream channel.
 *
 * <p>Formats SSE frames directly into a bounded off-heap {@link ByteBuffer} pool with zero
 * regex splitting and zero intermediate {@code String}/{@code byte[]} allocations on ASCII payloads.</p>
 */
public final class SseEmitter implements AutoCloseable {
    public static final int SEND_OK = 0;
    public static final int SEND_BACKPRESSURE = 1;
    public static final int SEND_CLOSED = -1;

    private static final byte[] PREFIX_ID = {'i', 'd', ':', ' '};
    private static final byte[] PREFIX_EVENT = {'e', 'v', 'e', 'n', 't', ':', ' '};
    private static final byte[] PREFIX_DATA = {'d', 'a', 't', 'a', ':', ' '};
    private static final byte[] EMPTY_DATA = {'d', 'a', 't', 'a', ':', '\n'};
    private static final byte[] PREFIX_COMMENT = {':', ' '};
    private static final byte[] DOUBLE_NL = {'\n', '\n'};

    private static final BoundedDirectBufferPool DIRECT_POOL =
            new BoundedDirectBufferPool(8_192, 65_536, 16);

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

    /** Sends an SSE event formatted per WHATWG spec ({@code id}, {@code event}, {@code data}) without regex or heap churn. */
    public int sendEvent(String id, String event, String data) {
        if (closed.get()) return SEND_CLOSED;
        int idLen = id == null ? 0 : id.length();
        int evLen = event == null ? 0 : event.length();
        int dataLen = data == null ? 0 : data.length();
        int lines = 1;
        if (data != null) {
            for (int i = 0; i < dataLen; i++) {
                if (data.charAt(i) == '\n') lines++;
            }
        }
        int needed = 32 + idLen * 3 + evLen * 3 + dataLen * 3 + lines * 7;
        ByteBuffer buf = DIRECT_POOL.borrow(needed);
        try {
            if (idLen > 0) {
                buf.put(PREFIX_ID);
                putSanitizedLine(buf, id);
                buf.put((byte) '\n');
            }
            if (evLen > 0) {
                buf.put(PREFIX_EVENT);
                putSanitizedLine(buf, event);
                buf.put((byte) '\n');
            }
            if (data == null) {
                buf.put(EMPTY_DATA);
            } else {
                writeMultilineData(buf, data);
            }
            buf.put((byte) '\n');
            return sendDirect(buf, buf.position());
        } finally {
            DIRECT_POOL.release(buf);
        }
    }

    public int sendEvent(String event, String data) {
        return sendEvent(null, event, data);
    }

    public int sendData(String data) {
        return sendEvent(null, null, data);
    }

    /** Sends pre-encoded UTF-8 JSON/text event bytes with zero Java String formatting. */
    public int sendEventBytes(String event, byte[] singleLineUtf8Data) {
        Objects.requireNonNull(singleLineUtf8Data, "singleLineUtf8Data");
        if (closed.get()) return SEND_CLOSED;
        int evLen = event == null ? 0 : event.length();
        int needed = 24 + evLen * 3 + singleLineUtf8Data.length;
        ByteBuffer buf = DIRECT_POOL.borrow(needed);
        try {
            if (evLen > 0) {
                buf.put(PREFIX_EVENT);
                putSanitizedLine(buf, event);
                buf.put((byte) '\n');
            }
            buf.put(PREFIX_DATA);
            buf.put(singleLineUtf8Data);
            buf.put(DOUBLE_NL);
            return sendDirect(buf, buf.position());
        } finally {
            DIRECT_POOL.release(buf);
        }
    }

    /** Sends an SSE keepalive comment line ({@code : <comment>\n\n}). */
    public int sendComment(String comment) {
        if (closed.get()) return SEND_CLOSED;
        String text = comment == null ? "keepalive" : comment;
        ByteBuffer buf = DIRECT_POOL.borrow(16 + text.length() * 3);
        try {
            buf.put(PREFIX_COMMENT);
            putSanitizedLine(buf, text);
            buf.put(DOUBLE_NL);
            return sendDirect(buf, buf.position());
        } finally {
            DIRECT_POOL.release(buf);
        }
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

    /** Writes raw bytes directly from a caller-owned direct {@link ByteBuffer} with zero array copies. */
    public int sendDirect(ByteBuffer directBuf, int len) {
        Objects.requireNonNull(directBuf, "directBuf");
        if (closed.get()) return SEND_CLOSED;
        if (len <= 0) return SEND_OK;
        int rc = NativeBridge.writeStreamChunkDirect(streamId, directBuf, len);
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

    private static void putSanitizedLine(ByteBuffer buf, String s) {
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n') {
                buf.put((byte) ' ');
            } else if (c < 0x80) {
                buf.put((byte) c);
            } else {
                String sanitized = s.substring(i).replace('\r', ' ').replace('\n', ' ');
                BoundedDirectBufferPool.putUtf8Bytes(buf, sanitized);
                return;
            }
        }
    }

    private static void writeMultilineData(ByteBuffer buf, String data) {
        int len = data.length();
        int start = 0;
        while (true) {
            int nl = data.indexOf('\n', start);
            int end = nl < 0 ? len : nl;
            int lineEnd = (end > start && data.charAt(end - 1) == '\r') ? end - 1 : end;
            buf.put(PREFIX_DATA);
            if (lineEnd > start) {
                writeSubstringUtf8(buf, data, start, lineEnd);
            }
            buf.put((byte) '\n');
            if (nl < 0) break;
            start = nl + 1;
        }
    }

    private static void writeSubstringUtf8(ByteBuffer buf, String s, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                buf.put((byte) c);
            } else {
                BoundedDirectBufferPool.putUtf8Bytes(buf, s.substring(i, end));
                return;
            }
        }
    }
}
