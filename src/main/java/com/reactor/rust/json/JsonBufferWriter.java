package com.reactor.rust.json;

import java.nio.ByteBuffer;

/**
 * Allocation-free JSON writer for handlers that write directly into the native response buffer.
 *
 * <p>The writer keeps counting required bytes after capacity is exceeded. Callers can return
 * {@link #result()} directly; a negative value tells Rust the exact buffer size needed for retry.</p>
 */
public final class JsonBufferWriter {

    private static final ThreadLocal<ThreadState> THREAD_STATE =
            ThreadLocal.withInitial(ThreadState::new);

    private static final class StringScratch {
        private final char[] chars = new char[128];
        private final byte[] bytes = new byte[6 * chars.length + 2];
    }

    private static final class ThreadState {
        private final byte[] numberBuffer = new byte[32];
        private final byte[] stageBuffer = new byte[2048];
        private StringScratch stringScratch;
        private final JsonBufferWriter writer = new JsonBufferWriter(this);

        private StringScratch stringScratch() {
            StringScratch current = stringScratch;
            if (current == null) {
                current = new StringScratch();
                stringScratch = current;
            }
            return current;
        }
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private static final byte[] HEX_BYTES = {
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    };
    private static final byte[] DIGIT_TENS = new byte[100];
    private static final byte[] DIGIT_ONES = new byte[100];
    private static final boolean[] SAFE_ASCII = new boolean[128];

    static {
        for (int i = 0; i < 100; i++) {
            DIGIT_TENS[i] = (byte) ('0' + (i / 10));
            DIGIT_ONES[i] = (byte) ('0' + (i % 10));
        }
        for (int c = 0x20; c < 0x80; c++) {
            SAFE_ASCII[c] = (c != '"' && c != '\\');
        }
    }

    private static final byte[] TRUE_BYTES = {'t', 'r', 'u', 'e'};
    private static final byte[] FALSE_BYTES = {'f', 'a', 'l', 's', 'e'};
    private static final byte[] NULL_BYTES = {'n', 'u', 'l', 'l'};
    private static final byte[] ZERO_DOUBLE_BYTES = {'0', '.', '0'};
    private static final byte[] NEG_ZERO_DOUBLE_BYTES = {'-', '0', '.', '0'};
    private static final byte[] MIN_LONG_BYTES = "-9223372036854775808".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] RESPONSE_FRAME_MAGIC = {'R', 'J', 'R', 'S', 'P', 'V', '1', '!'};
    private static final int RESPONSE_FRAME_HEADER_SIZE = 18;

    private final ThreadState threadState;
    private ByteBuffer out;
    private byte[] stage;
    private int stagePos;
    private int start;
    private int limit;
    private int cursor;
    private int required;
    private ByteBuffer framedOut;
    private int framedOffset;
    private int framedBodyOffset;
    private int framedPrefixLen;
    private boolean framedActive;
    private boolean framedFlushed;
    private boolean framedWritten;

    private JsonBufferWriter(ThreadState threadState) {
        this.threadState = threadState;
        reset(null, 0);
    }

    private JsonBufferWriter(ByteBuffer out, int offset) {
        this.threadState = null;
        reset(out, offset);
    }

    public static JsonBufferWriter wrap(ByteBuffer out, int offset) {
        return new JsonBufferWriter(out, offset);
    }

    /**
     * Reuses one writer per Java thread to avoid one object allocation per direct JSON response.
     *
     * <p>The returned writer must be used synchronously and not stored beyond the current write call.</p>
     */
    public static JsonBufferWriter reusable(ByteBuffer out, int offset) {
        if (Thread.currentThread().isVirtual()) {
            return new JsonBufferWriter(out, offset);
        }
        return THREAD_STATE.get().writer.reset(out, offset, null);
    }

    /**
     * Reuses one writer per Java thread with an internal L1-cache staging buffer flushed in a
     * single bulk write on {@link #result()}.
     *
     * <p>Intended for generated {@link DirectJsonWriter} implementations that always finalize via
     * {@link #result()} and never inspect {@code out} mid-write.</p>
     */
    public static JsonBufferWriter reusableStaged(ByteBuffer out, int offset) {
        if (Thread.currentThread().isVirtual()) {
            return new JsonBufferWriter(out, offset);
        }
        ThreadState state = THREAD_STATE.get();
        JsonBufferWriter writer = state.writer;
        if (out != null && writer.framedOut == out && offset == writer.framedBodyOffset) {
            return writer.resetFramed(out, state.stageBuffer);
        }
        byte[] staging = (out != null && !out.isReadOnly() && offset >= 0) ? state.stageBuffer : null;
        return writer.reset(out, offset, staging);
    }

    /**
     * Pre-encodes an immutable RJRSPV1 frame prefix (magic + status + headerLen + zero bodyLen + headers)
     * so route descriptors can copy it into the staging buffer with one arraycopy per request.
     */
    public static byte[] encodeImmutableFramePrefix(int statusCode, byte[] headerBytes) {
        byte[] safeHeaders = headerBytes != null ? headerBytes : new byte[0];
        byte[] prefix = new byte[RESPONSE_FRAME_HEADER_SIZE + safeHeaders.length];
        encodeFramePrefix(prefix, statusCode, safeHeaders, 0);
        return prefix;
    }

    /**
     * Writes an RJRSPV1 response frame and a {@link DirectJsonWriter} body in a single bulk
     * {@code ByteBuffer.put} using a route-preencoded frame prefix.
     */
    public static int writeDirectObjectFrame(
            DirectJsonWriter<Object> directWriter,
            Object body,
            byte[] preencodedPrefix,
            ByteBuffer out,
            int offset
    ) {
        int prefixLen = preencodedPrefix.length;
        ThreadState state = THREAD_STATE.get();
        JsonBufferWriter writer = state.writer;
        byte[] stageBuf = state.stageBuffer;
        boolean canStageFrame = out != null
                && !out.isReadOnly()
                && offset >= 0
                && out.order() == java.nio.ByteOrder.BIG_ENDIAN
                && prefixLen <= stageBuf.length - 64;
        if (!canStageFrame) {
            return writeDirectObjectFrameUnstaged(directWriter, body, preencodedPrefix, out, offset, writer);
        }

        System.arraycopy(preencodedPrefix, 0, stageBuf, 0, prefixLen);
        writer.framedOut = out;
        writer.framedOffset = offset;
        writer.framedBodyOffset = offset + prefixLen;
        writer.framedPrefixLen = prefixLen;
        writer.resetFramed(out, stageBuf);
        int bodyLen;
        boolean writtenWithFrame;
        boolean stagePreserved;
        try {
            bodyLen = directWriter.writeFramed(body, writer, out, offset + prefixLen);
            writtenWithFrame = writer.framedWritten;
            stagePreserved = writer.framedOut == out;
        } finally {
            writer.framedOut = null;
            writer.framedActive = false;
            writer.framedFlushed = false;
            writer.framedWritten = false;
            clearReusableWriter(writer, out);
        }
        if (bodyLen < 0) {
            return -(prefixLen + -bodyLen);
        }
        int totalLen = prefixLen + bodyLen;
        if (writtenWithFrame) {
            return totalLen;
        }
        if (totalLen > out.limit() - offset) {
            return -totalLen;
        }
        if (!stagePreserved) {
            System.arraycopy(preencodedPrefix, 0, stageBuf, 0, prefixLen);
        }
        putIntBe(stageBuf, 14, bodyLen);
        out.put(offset, stageBuf, 0, prefixLen);
        return totalLen;
    }

    private static int writeDirectObjectFrameUnstaged(
            DirectJsonWriter<Object> directWriter,
            Object body,
            byte[] preencodedPrefix,
            ByteBuffer out,
            int offset,
            JsonBufferWriter writer
    ) {
        int prefixLen = preencodedPrefix.length;
        int bodyLen;
        try {
            bodyLen = directWriter.write(body, out, offset + prefixLen);
        } finally {
            clearReusableWriter(writer, out);
        }
        if (bodyLen < 0) {
            return -(prefixLen + -bodyLen);
        }
        int statusCode = ((preencodedPrefix[8] & 0xFF) << 8) | (preencodedPrefix[9] & 0xFF);
        int headerLen = prefixLen - RESPONSE_FRAME_HEADER_SIZE;
        byte[] headerBytes = headerLen == 0
                ? new byte[0]
                : java.util.Arrays.copyOfRange(preencodedPrefix, RESPONSE_FRAME_HEADER_SIZE, prefixLen);
        writeFrameHeader(statusCode, headerBytes, bodyLen, out, offset);
        return prefixLen + bodyLen;
    }

    /**
     * Writes an RJRSPV1 response frame and a {@link DirectJsonWriter} body in a single bulk
     * {@code ByteBuffer.put} when the writer uses {@link #reusableStaged(ByteBuffer, int)} and the
     * frame fits in the thread-local staging buffer.
     *
     * <p>Falls back transparently for custom {@link DirectJsonWriter} implementations that write
     * directly to {@code out} or use {@link #reusable(ByteBuffer, int)} / {@link #wrap(ByteBuffer, int)},
     * and releases the thread-local output reference without a second {@link ThreadLocal#get()}.</p>
     */
    public static int writeDirectObjectFrame(
            DirectJsonWriter<Object> directWriter,
            Object body,
            int statusCode,
            byte[] headerBytes,
            ByteBuffer out,
            int offset
    ) {
        int prefixLen = RESPONSE_FRAME_HEADER_SIZE + headerBytes.length;
        ThreadState state = THREAD_STATE.get();
        JsonBufferWriter writer = state.writer;
        byte[] stageBuf = state.stageBuffer;
        boolean canStageFrame = out != null
                && !out.isReadOnly()
                && offset >= 0
                && out.order() == java.nio.ByteOrder.BIG_ENDIAN
                && prefixLen <= stageBuf.length - 64;
        if (!canStageFrame) {
            int bodyLen;
            try {
                bodyLen = directWriter.write(body, out, offset + prefixLen);
            } finally {
                clearReusableWriter(writer, out);
            }
            if (bodyLen < 0) {
                return -(prefixLen + -bodyLen);
            }
            writeFrameHeader(statusCode, headerBytes, bodyLen, out, offset);
            return prefixLen + bodyLen;
        }

        encodeFramePrefix(stageBuf, statusCode, headerBytes, 0);
        writer.framedOut = out;
        writer.framedOffset = offset;
        writer.framedBodyOffset = offset + prefixLen;
        writer.framedPrefixLen = prefixLen;
        writer.resetFramed(out, stageBuf);
        int bodyLen;
        boolean writtenWithFrame;
        boolean stagePreserved;
        try {
            bodyLen = directWriter.writeFramed(body, writer, out, offset + prefixLen);
            writtenWithFrame = writer.framedWritten;
            stagePreserved = writer.framedOut == out;
        } finally {
            writer.framedOut = null;
            writer.framedActive = false;
            writer.framedFlushed = false;
            writer.framedWritten = false;
            clearReusableWriter(writer, out);
        }
        if (bodyLen < 0) {
            return -(prefixLen + -bodyLen);
        }
        int totalLen = prefixLen + bodyLen;
        if (writtenWithFrame) {
            return totalLen;
        }
        if (totalLen > out.limit() - offset) {
            return -totalLen;
        }
        if (!stagePreserved) {
            encodeFramePrefix(stageBuf, statusCode, headerBytes, bodyLen);
        } else {
            putIntBe(stageBuf, 14, bodyLen);
        }
        out.put(offset, stageBuf, 0, prefixLen);
        return totalLen;
    }

    /**
     * Writes an RJRSPV1 response frame header + header bytes using a single bulk {@code ByteBuffer.put}
     * on the common big-endian path.
     */
    public static void writeFrameHeader(
            int statusCode,
            byte[] headerBytes,
            int bodyLen,
            ByteBuffer out,
            int offset
    ) {
        int prefixLen = RESPONSE_FRAME_HEADER_SIZE + headerBytes.length;
        ThreadState state = THREAD_STATE.get();
        JsonBufferWriter writer = state.writer;
        byte[] stageBuf = state.stageBuffer;
        if (writer.stage == null
                && out.order() == java.nio.ByteOrder.BIG_ENDIAN
                && !out.isReadOnly()
                && offset >= 0
                && prefixLen <= stageBuf.length) {
            encodeFramePrefix(stageBuf, statusCode, headerBytes, bodyLen);
            out.put(offset, stageBuf, 0, prefixLen);
            return;
        }
        writeFrameHeaderSlow(statusCode, headerBytes, bodyLen, out, offset);
    }

    private static void writeFrameHeaderSlow(
            int statusCode,
            byte[] headerBytes,
            int bodyLen,
            ByteBuffer out,
            int offset
    ) {
        out.position(offset);
        out.put(RESPONSE_FRAME_MAGIC);
        out.putShort((short) statusCode);
        out.putInt(headerBytes.length);
        out.putInt(bodyLen);
        if (headerBytes.length > 0) {
            out.put(headerBytes);
        }
    }

    private static void encodeFramePrefix(byte[] dst, int statusCode, byte[] headerBytes, int bodyLen) {
        System.arraycopy(RESPONSE_FRAME_MAGIC, 0, dst, 0, RESPONSE_FRAME_MAGIC.length);
        dst[8] = (byte) (statusCode >>> 8);
        dst[9] = (byte) statusCode;
        putIntBe(dst, 10, headerBytes.length);
        putIntBe(dst, 14, bodyLen);
        if (headerBytes.length > 0) {
            System.arraycopy(headerBytes, 0, dst, RESPONSE_FRAME_HEADER_SIZE, headerBytes.length);
        }
    }

    private static void putIntBe(byte[] dst, int off, int value) {
        dst[off] = (byte) (value >>> 24);
        dst[off + 1] = (byte) (value >>> 16);
        dst[off + 2] = (byte) (value >>> 8);
        dst[off + 3] = (byte) value;
    }

    private static void clearReusableWriter(JsonBufferWriter writer, ByteBuffer buffer) {
        if (writer.out == buffer) {
            writer.out = null;
            writer.stage = null;
            writer.stagePos = 0;
            writer.limit = 0;
        }
    }

    // End the framework write scope without pinning its heap/direct/native buffer on a worker.
    static void releaseReusableBuffer(ByteBuffer buffer) {
        clearReusableWriter(THREAD_STATE.get().writer, buffer);
    }

    private ThreadState scratchState() {
        return threadState != null ? threadState : THREAD_STATE.get();
    }

    private JsonBufferWriter reset(ByteBuffer out, int offset) {
        return reset(out, offset, null);
    }

    private JsonBufferWriter reset(ByteBuffer out, int offset, byte[] staging) {
        if (staging != null && threadState != null && staging == threadState.stageBuffer) {
            this.framedOut = null;
        }
        this.framedActive = false;
        this.framedFlushed = false;
        this.framedWritten = false;
        this.out = out;
        this.stage = staging;
        this.stagePos = 0;
        this.start = Math.max(0, offset);
        this.cursor = this.start;
        this.required = this.start;
        this.limit = out != null ? out.limit() : 0;
        return this;
    }

    private JsonBufferWriter resetFramed(ByteBuffer out, byte[] staging) {
        this.out = out;
        this.stage = staging;
        this.stagePos = this.framedPrefixLen;
        this.start = this.framedBodyOffset;
        this.cursor = this.framedOffset;
        this.required = this.framedBodyOffset;
        this.limit = out.limit();
        this.framedActive = true;
        this.framedFlushed = false;
        this.framedWritten = false;
        return this;
    }

    public int result() {
        if (framedActive) {
            return finishFramedResult();
        }
        if (stagePos > 0) {
            flushStage();
        }
        int needed = required - start;
        int available = Math.max(0, limit - start);
        return needed <= available ? needed : -needed;
    }

    private int finishFramedResult() {
        framedActive = false;
        int bodyLen = required - start;
        int totalLen = framedPrefixLen + bodyLen;
        int available = Math.max(0, limit - framedOffset);
        if (!framedFlushed) {
            int count = stagePos;
            stagePos = 0;
            if (totalLen <= available && count == totalLen) {
                byte[] buf = stage;
                putIntBe(buf, 14, bodyLen);
                out.put(framedOffset, buf, 0, totalLen);
                cursor = framedOffset + totalLen;
                framedWritten = true;
                return bodyLen;
            }
            return bodyLen == 0 ? 0 : -bodyLen;
        }
        if (stagePos > 0) {
            flushStage();
        }
        if (totalLen <= available) {
            out.putInt(framedOffset + 14, bodyLen);
            framedWritten = true;
            return bodyLen;
        }
        return bodyLen == 0 ? 0 : -bodyLen;
    }

    private void flushStage() {
        int count = stagePos;
        if (count == 0) {
            return;
        }
        stagePos = 0;
        if (framedActive) {
            framedFlushed = true;
        }
        int writable = Math.min(count, Math.max(0, limit - cursor));
        if (writable > 0) {
            out.put(cursor, stage, 0, writable);
        }
        cursor += count;
    }

    public JsonBufferWriter beginObject() {
        writeByte('{');
        return this;
    }

    public JsonBufferWriter endObject() {
        writeByte('}');
        return this;
    }

    public JsonBufferWriter beginArray() {
        writeByte('[');
        return this;
    }

    public JsonBufferWriter endArray() {
        writeByte(']');
        return this;
    }

    public JsonBufferWriter comma() {
        writeByte(',');
        return this;
    }

    public JsonBufferWriter fieldName(String name) {
        string(name);
        writeByte(':');
        return this;
    }

    /**
     * Writes a build-time encoded {@code "field":} prefix without scanning a String.
     *
     * <p>Generated writers keep every field prefix in one class-local byte table and pass the
     * matching slice here. Application code should normally use the String-based field methods;
     * this overload exists for generated hot paths.</p>
     */
    public JsonBufferWriter fieldPrefix(byte[] encodedFields, int offset, int length) {
        writeBytes(encodedFields, offset, length);
        return this;
    }

    /**
     * Eight pre-escaped literal bytes, low byte first, independent of buffer byte order.
     * Writes only up to the buffer limit and counts all eight bytes for capacity retry.
     * Does not change the buffer position, limit or byte order.
     */
    public JsonBufferWriter writePrebakedLong(long littleEndianWord) {
        byte[] buf = stage;
        if (buf != null) {
            if (stagePos + Long.BYTES > buf.length) {
                flushStage();
            }
            int p = stagePos;
            for (int i = 0; i < Long.BYTES; i++) {
                buf[p + i] = (byte) (littleEndianWord >>> (i * Byte.SIZE));
            }
            stagePos = p + Long.BYTES;
            required += Long.BYTES;
            return this;
        }
        writePrebakedLongUnstaged(littleEndianWord);
        return this;
    }

    private void writePrebakedLongUnstaged(long littleEndianWord) {
        int writable = Math.min(Long.BYTES, Math.max(0, limit - cursor));
        if (writable == Long.BYTES) {
            ByteBuffer target = out;
            long word = target.order() == java.nio.ByteOrder.LITTLE_ENDIAN
                    ? littleEndianWord : Long.reverseBytes(littleEndianWord);
            target.putLong(cursor, word);
        } else {
            for (int i = 0; i < writable; i++) {
                out.put(cursor + i, (byte) (littleEndianWord >>> (i * Byte.SIZE)));
            }
        }
        cursor += Long.BYTES;
        required += Long.BYTES;
    }

    /**
     * Writes a trusted, pre-escaped literal of 8 to 16 bytes using its first and last eight
     * bytes, packed low byte first. Overlapping bytes must agree; at length 8, last is ignored.
     * Preserves buffer position, limit and byte order, counting the full length for retry.
     * Invalid lengths or integer accounting overflow fail before writing or counting bytes.
     */
    public JsonBufferWriter writePrebakedLiteral(long first, long last, int byteLength) {
        if (byteLength < Long.BYTES || byteLength > 2 * Long.BYTES) {
            throw new IllegalArgumentException("Literal length must be 8 to 16 bytes");
        }
        int nextRequired = Math.addExact(required, byteLength);
        byte[] buf = stage;
        if (buf != null) {
            if (stagePos + byteLength > buf.length) {
                flushStage();
            }
            int p = stagePos;
            for (int i = 0; i < Long.BYTES; i++) {
                buf[p + i] = (byte) (first >>> (i * Byte.SIZE));
            }
            if (byteLength != Long.BYTES) {
                int secondBase = p + byteLength - Long.BYTES;
                for (int i = 0; i < Long.BYTES; i++) {
                    buf[secondBase + i] = (byte) (last >>> (i * Byte.SIZE));
                }
            }
            stagePos = p + byteLength;
            required = nextRequired;
            return this;
        }
        writePrebakedLiteralUnstaged(first, last, byteLength, nextRequired);
        return this;
    }

    private void writePrebakedLiteralUnstaged(long first, long last, int byteLength, int nextRequired) {
        int nextCursor = Math.addExact(cursor, byteLength);
        int writable = Math.min(byteLength, Math.max(0, limit - cursor));
        if (writable == byteLength) {
            ByteBuffer target = out;
            if (target.order() != java.nio.ByteOrder.LITTLE_ENDIAN) {
                first = Long.reverseBytes(first);
                last = Long.reverseBytes(last);
            }
            target.putLong(cursor, first);
            if (byteLength != Long.BYTES) {
                target.putLong(cursor + byteLength - Long.BYTES, last);
            }
        } else {
            for (int i = 0; i < writable; i++) {
                long word = i < Long.BYTES ? first : last;
                int lane = i < Long.BYTES ? i : i - (byteLength - Long.BYTES);
                out.put(cursor + i, (byte) (word >>> (lane * Byte.SIZE)));
            }
        }
        cursor = nextCursor;
        required = nextRequired;
    }

    public JsonBufferWriter fieldString(String name, String value) {
        fieldName(name);
        string(value);
        return this;
    }

    public JsonBufferWriter fieldStringAsciiPrefixInt(String name, byte[] prefix, int value) {
        fieldName(name);
        stringAsciiPrefixInt(prefix, value);
        return this;
    }

    public JsonBufferWriter fieldLong(String name, long value) {
        fieldName(name);
        number(value);
        return this;
    }

    public JsonBufferWriter fieldInt(String name, int value) {
        fieldName(name);
        number(value);
        return this;
    }

    public JsonBufferWriter fieldDouble(String name, double value) {
        fieldName(name);
        number(value);
        return this;
    }

    public JsonBufferWriter fieldBoolean(String name, boolean value) {
        fieldName(name);
        bool(value);
        return this;
    }

    public JsonBufferWriter fieldFixed2Cents(String name, long cents) {
        fieldName(name);
        fixed2Cents(cents);
        return this;
    }

    public JsonBufferWriter string(String value) {
        if (value == null) {
            nullValue();
            return this;
        }

        int len = value.length();
        byte[] buf = stage;
        if (buf != null && len <= buf.length - 2) {
            if (stagePos + len + 2 > buf.length) {
                flushStage();
            }
            int p = stagePos;
            buf[p++] = '"';
            int i = 0;
            for (; i < len; i++) {
                char ch = value.charAt(i);
                if (ch < 0x80 && SAFE_ASCII[ch]) {
                    buf[p++] = (byte) ch;
                } else {
                    break;
                }
            }
            if (i == len) {
                buf[p++] = '"';
                int written = p - stagePos;
                stagePos = p;
                required += written;
                return this;
            }
            stringStagedEscapeTail(value, i, p);
            return this;
        }
        stringSlow(value, len);
        return this;
    }

    private void stringStagedEscapeTail(String value, int index, int newStagePos) {
        int prefixWritten = newStagePos - stagePos;
        stagePos = newStagePos;
        required += prefixWritten;
        writeStringContentFrom(value, index);
        endString();
    }

    private void stringSlow(String value, int len) {
        if (len <= 128 && cursor >= 0 && (out == null || out.limit() == limit)
                && (long) cursor + 6L * len + 2L <= Integer.MAX_VALUE) {
            StringScratch scratch = scratchState().stringScratch();
            byte[] bytes = scratch.bytes;
            bytes[0] = '"';
            int i = 0;
            for (; i < len; i++) {
                char ch = value.charAt(i);
                if (ch >= 0x20 && ch < 0x80 && ch != '"' && ch != '\\') {
                    bytes[i + 1] = (byte) ch;
                } else {
                    break;
                }
            }
            int used;
            if (i == len) {
                used = len + 1;
            } else {
                int rem = len - i;
                value.getChars(i, len, scratch.chars, 0);
                used = encodeStringChunk(scratch.chars, rem, bytes, i + 1);
            }
            bytes[used++] = '"';
            writeBytes(bytes, 0, used);
            return;
        }

        beginString();
        writeStringContent(value);
        endString();
    }

    private void writeStringContent(String value) {
        writeStringContentFrom(value, 0);
    }

    private void writeStringContentFrom(String value, int start) {
        if (stage == null && (cursor < 0 || (out != null && out.limit() != limit)
                || (long) cursor + 6L * (value.length() - start) > Integer.MAX_VALUE)) {
            writeStringScalar(value, start);
            return;
        }
        // Bulk-copy chars so the UTF-8 loop has neither String coder branches nor NIO checks.
        StringScratch scratch = scratchState().stringScratch();
        while (start < value.length()) {
            int end = start + Math.min(scratch.chars.length, value.length() - start);
            if (end < value.length() && Character.isHighSurrogate(value.charAt(end - 1))) end--;
            int count = end - start;
            value.getChars(start, end, scratch.chars, 0);
            int used = encodeStringChunk(scratch.chars, count, scratch.bytes, 0);
            writeBytes(scratch.bytes, 0, used);
            start = end;
        }
    }

    private static int encodeStringChunk(char[] chars, int count, byte[] bytes, int initialOffset) {
        int used = initialOffset;
        for (int i = 0; i < count; i++) {
            char ch = chars[i];
            if (ch == '"' || ch == '\\') {
                bytes[used++] = '\\';
                bytes[used++] = (byte) ch;
            } else if (ch < 0x20) {
                int escaped = switch (ch) {
                    case '\b' -> 'b';
                    case '\f' -> 'f';
                    case '\n' -> 'n';
                    case '\r' -> 'r';
                    case '\t' -> 't';
                    default -> 0;
                };
                bytes[used++] = '\\';
                if (escaped != 0) {
                    bytes[used++] = (byte) escaped;
                } else {
                    bytes[used++] = 'u';
                    bytes[used++] = '0';
                    bytes[used++] = '0';
                    bytes[used++] = (byte) HEX[ch >>> 4];
                    bytes[used++] = (byte) HEX[ch & 0x0f];
                }
            } else if (ch < 0x80) {
                bytes[used++] = (byte) ch;
            } else if (ch < 0x800) {
                bytes[used++] = (byte) (0xc0 | (ch >>> 6));
                bytes[used++] = (byte) (0x80 | (ch & 0x3f));
            } else if (Character.isSurrogate(ch)) {
                if (Character.isHighSurrogate(ch) && i + 1 < count
                        && Character.isLowSurrogate(chars[i + 1])) {
                    int cp = Character.toCodePoint(ch, chars[++i]);
                    bytes[used++] = (byte) (0xf0 | (cp >>> 18));
                    bytes[used++] = (byte) (0x80 | ((cp >>> 12) & 0x3f));
                    bytes[used++] = (byte) (0x80 | ((cp >>> 6) & 0x3f));
                    bytes[used++] = (byte) (0x80 | (cp & 0x3f));
                } else {
                    bytes[used++] = '?';
                }
            } else {
                bytes[used++] = (byte) (0xe0 | (ch >>> 12));
                bytes[used++] = (byte) (0x80 | ((ch >>> 6) & 0x3f));
                bytes[used++] = (byte) (0x80 | (ch & 0x3f));
            }
        }
        return used;
    }

    private void writeStringScalar(String value, int start) {
        for (int i = start; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> rawAscii("\\\"");
                case '\\' -> rawAscii("\\\\");
                case '\b' -> rawAscii("\\b");
                case '\f' -> rawAscii("\\f");
                case '\n' -> rawAscii("\\n");
                case '\r' -> rawAscii("\\r");
                case '\t' -> rawAscii("\\t");
                default -> {
                    if (ch < 0x20) {
                        unicodeEscape(ch);
                    } else if (ch < 0x80) {
                        writeByte(ch);
                    } else if (Character.isHighSurrogate(ch)) {
                        if (i + 1 < value.length() && Character.isLowSurrogate(value.charAt(i + 1))) {
                            writeCodePoint(Character.toCodePoint(ch, value.charAt(++i)));
                        } else {
                            writeByte('?');
                        }
                    } else if (Character.isLowSurrogate(ch)) {
                        // Match String.getBytes(UTF_8) without an intermediate repaired String.
                        writeByte('?');
                    } else {
                        writeCodePoint(ch);
                    }
                }
            }
        }
    }

    public JsonBufferWriter beginString() {
        writeByte('"');
        return this;
    }

    public JsonBufferWriter endString() {
        writeByte('"');
        return this;
    }

    public JsonBufferWriter stringAsciiFragment(String value) {
        rawAscii(value);
        return this;
    }

    public JsonBufferWriter stringAsciiFragment(byte[] value) {
        rawAscii(value);
        return this;
    }

    public JsonBufferWriter stringAsciiPrefixInt(byte[] prefix, int value) {
        beginString();
        rawAscii(prefix);
        stringIntFragment(value);
        endString();
        return this;
    }

    public JsonBufferWriter stringIntFragment(int value) {
        writeLong(value);
        return this;
    }

    public JsonBufferWriter stringLongFragment(long value) {
        writeLong(value);
        return this;
    }

    public JsonBufferWriter number(long value) {
        writeLong(value);
        return this;
    }

    public JsonBufferWriter number(double value) {
        if (!Double.isFinite(value)) {
            nullValue();
            return this;
        }
        if (value == 0.0) {
            writeBytes(Double.doubleToRawLongBits(value) < 0 ? NEG_ZERO_DOUBLE_BYTES : ZERO_DOUBLE_BYTES);
            return this;
        }
        boolean negative = value < 0.0;
        double abs = negative ? -value : value;
        if (abs >= 0.01 && abs < 1.0e7) {
            int scaled = (int) (abs * 100.0 + 0.5);
            if (scaled / 100.0 == abs) {
                writeFixedScaled100(negative, scaled);
                return this;
            }
        }
        numberSlow(value);
        return this;
    }

    private void writeFixedScaled100(boolean negative, int scaled) {
        int intPart = scaled / 100;
        int frac = scaled - intPart * 100;
        byte[] buf = stage;
        if (buf != null && buf.length - stagePos >= 12) {
            int p = stagePos;
            if (negative) {
                buf[p++] = '-';
            }
            p = writeNonNegativeIntDirect(buf, p, intPart);
            buf[p++] = '.';
            int tens = frac / 10;
            int ones = frac - tens * 10;
            buf[p++] = (byte) ('0' + tens);
            if (ones != 0) {
                buf[p++] = (byte) ('0' + ones);
            }
            int written = p - stagePos;
            stagePos = p;
            required += written;
            return;
        }
        writeFixedScaled100Slow(negative, intPart, frac);
    }

    private void writeFixedScaled100Slow(boolean negative, int intPart, int frac) {
        if (negative) {
            writeByte('-');
        }
        writeLong(intPart);
        writeByte('.');
        int tens = frac / 10;
        int ones = frac - tens * 10;
        writeByte('0' + tens);
        if (ones != 0) {
            writeByte('0' + ones);
        }
    }

    private static int writeNonNegativeIntDirect(byte[] buf, int pos, int value) {
        if (value < 10) {
            buf[pos] = (byte) ('0' + value);
            return pos + 1;
        }
        if (value < 100) {
            buf[pos] = DIGIT_TENS[value];
            buf[pos + 1] = DIGIT_ONES[value];
            return pos + 2;
        }
        int len;
        if (value < 1_000) {
            len = 3;
        } else if (value < 10_000) {
            len = 4;
        } else if (value < 100_000) {
            len = 5;
        } else if (value < 1_000_000) {
            len = 6;
        } else {
            len = 7;
        }
        int end = pos + len;
        int cur = end;
        while (value >= 100) {
            int q = value / 100;
            int r = value - q * 100;
            buf[--cur] = DIGIT_ONES[r];
            buf[--cur] = DIGIT_TENS[r];
            value = q;
        }
        if (value >= 10) {
            buf[--cur] = DIGIT_ONES[value];
            buf[--cur] = DIGIT_TENS[value];
        } else {
            buf[--cur] = (byte) ('0' + value);
        }
        return end;
    }

    private void numberSlow(double value) {
        rawAscii(Double.toString(value));
    }

    public JsonBufferWriter fixed2Cents(long cents) {
        byte[] buf = stage;
        if (buf != null && buf.length - stagePos >= 24 && cents != Long.MIN_VALUE) {
            int p = stagePos;
            long v = cents;
            if (v < 0) {
                buf[p++] = '-';
                v = -v;
            }
            long whole = v / 100;
            int frac = (int) (v - whole * 100);
            if (whole < 10_000_000L) {
                p = writeNonNegativeIntDirect(buf, p, (int) whole);
            } else {
                p = writePositiveLongInto(buf, p, whole);
            }
            buf[p++] = '.';
            buf[p++] = DIGIT_TENS[frac];
            buf[p++] = DIGIT_ONES[frac];
            required += p - stagePos;
            stagePos = p;
            return this;
        }
        if (cents < 0) {
            writeByte('-');
            cents = -cents;
        }
        writeLong(cents / 100);
        writeByte('.');
        int fraction = (int) (cents % 100);
        writeByte(DIGIT_TENS[fraction]);
        writeByte(DIGIT_ONES[fraction]);
        return this;
    }

    public JsonBufferWriter bool(boolean value) {
        writeBytes(value ? TRUE_BYTES : FALSE_BYTES);
        return this;
    }

    public JsonBufferWriter nullValue() {
        writeBytes(NULL_BYTES);
        return this;
    }

    /** Writes a {@link java.util.UUID} directly as a quoted RFC 4122 lowercase string without allocating. */
    public JsonBufferWriter uuid(java.util.UUID value) {
        if (value == null) {
            nullValue();
            return this;
        }
        long msb = value.getMostSignificantBits();
        long lsb = value.getLeastSignificantBits();
        byte[] buf = stage;
        if (buf != null) {
            if (stagePos + 38 > buf.length) {
                flushStage();
            }
            writeUuidQuoted(buf, stagePos, msb, lsb);
            stagePos += 38;
            required += 38;
            return this;
        }
        byte[] scratch = scratchState().stringScratch().bytes;
        writeUuidQuoted(scratch, 0, msb, lsb);
        writeBytes(scratch, 0, 38);
        return this;
    }

    private static void writeUuidQuoted(byte[] dst, int pos, long msb, long lsb) {
        byte[] hex = HEX_BYTES;
        dst[pos] = '"';
        dst[pos + 1] = hex[(int) ((msb >>> 60) & 0xF)];
        dst[pos + 2] = hex[(int) ((msb >>> 56) & 0xF)];
        dst[pos + 3] = hex[(int) ((msb >>> 52) & 0xF)];
        dst[pos + 4] = hex[(int) ((msb >>> 48) & 0xF)];
        dst[pos + 5] = hex[(int) ((msb >>> 44) & 0xF)];
        dst[pos + 6] = hex[(int) ((msb >>> 40) & 0xF)];
        dst[pos + 7] = hex[(int) ((msb >>> 36) & 0xF)];
        dst[pos + 8] = hex[(int) ((msb >>> 32) & 0xF)];
        dst[pos + 9] = '-';
        dst[pos + 10] = hex[(int) ((msb >>> 28) & 0xF)];
        dst[pos + 11] = hex[(int) ((msb >>> 24) & 0xF)];
        dst[pos + 12] = hex[(int) ((msb >>> 20) & 0xF)];
        dst[pos + 13] = hex[(int) ((msb >>> 16) & 0xF)];
        dst[pos + 14] = '-';
        dst[pos + 15] = hex[(int) ((msb >>> 12) & 0xF)];
        dst[pos + 16] = hex[(int) ((msb >>> 8) & 0xF)];
        dst[pos + 17] = hex[(int) ((msb >>> 4) & 0xF)];
        dst[pos + 18] = hex[(int) (msb & 0xF)];
        dst[pos + 19] = '-';
        dst[pos + 20] = hex[(int) ((lsb >>> 60) & 0xF)];
        dst[pos + 21] = hex[(int) ((lsb >>> 56) & 0xF)];
        dst[pos + 22] = hex[(int) ((lsb >>> 52) & 0xF)];
        dst[pos + 23] = hex[(int) ((lsb >>> 48) & 0xF)];
        dst[pos + 24] = '-';
        dst[pos + 25] = hex[(int) ((lsb >>> 44) & 0xF)];
        dst[pos + 26] = hex[(int) ((lsb >>> 40) & 0xF)];
        dst[pos + 27] = hex[(int) ((lsb >>> 36) & 0xF)];
        dst[pos + 28] = hex[(int) ((lsb >>> 32) & 0xF)];
        dst[pos + 29] = hex[(int) ((lsb >>> 28) & 0xF)];
        dst[pos + 30] = hex[(int) ((lsb >>> 24) & 0xF)];
        dst[pos + 31] = hex[(int) ((lsb >>> 20) & 0xF)];
        dst[pos + 32] = hex[(int) ((lsb >>> 16) & 0xF)];
        dst[pos + 33] = hex[(int) ((lsb >>> 12) & 0xF)];
        dst[pos + 34] = hex[(int) ((lsb >>> 8) & 0xF)];
        dst[pos + 35] = hex[(int) ((lsb >>> 4) & 0xF)];
        dst[pos + 36] = hex[(int) (lsb & 0xF)];
        dst[pos + 37] = '"';
    }

    /** Writes a {@link java.time.LocalDate} directly as a quoted ISO-8601 date without allocating for 4-digit years. */
    public JsonBufferWriter localDate(java.time.LocalDate value) {
        if (value == null) {
            nullValue();
            return this;
        }
        int year = value.getYear();
        if (year >= 0 && year <= 9999) {
            int month = value.getMonthValue();
            int day = value.getDayOfMonth();
            int century = year / 100;
            int yearInCentury = year - century * 100;
            byte[] buf = stage;
            if (buf != null) {
                if (stagePos + 12 > buf.length) {
                    flushStage();
                }
                writeIsoDateQuoted(buf, stagePos, century, yearInCentury, month, day);
                stagePos += 12;
                required += 12;
                return this;
            }
            byte[] scratch = scratchState().numberBuffer;
            writeIsoDateQuoted(scratch, 0, century, yearInCentury, month, day);
            writeBytes(scratch, 0, 12);
            return this;
        }
        return string(value.toString());
    }

    private static void writeIsoDateQuoted(
            byte[] dst, int pos, int century, int yearInCentury, int month, int day) {
        dst[pos] = '"';
        dst[pos + 1] = DIGIT_TENS[century];
        dst[pos + 2] = DIGIT_ONES[century];
        dst[pos + 3] = DIGIT_TENS[yearInCentury];
        dst[pos + 4] = DIGIT_ONES[yearInCentury];
        dst[pos + 5] = '-';
        dst[pos + 6] = DIGIT_TENS[month];
        dst[pos + 7] = DIGIT_ONES[month];
        dst[pos + 8] = '-';
        dst[pos + 9] = DIGIT_TENS[day];
        dst[pos + 10] = DIGIT_ONES[day];
        dst[pos + 11] = '"';
    }

    /** Writes an enum's canonical {@link Enum#name()} without virtual {@code toString()} dispatch. */
    public JsonBufferWriter enumName(Enum<?> value) {
        if (value == null) {
            nullValue();
            return this;
        }
        return string(value.name());
    }

    public JsonBufferWriter rawAscii(String value) {
        int len = value.length();
        if (len == 0) {
            return this;
        }
        byte[] staged = stage;
        if (staged != null && len <= staged.length) {
            if (stagePos + len > staged.length) {
                flushStage();
            }
            int p = stagePos;
            for (int i = 0; i < len; i++) {
                staged[p + i] = (byte) value.charAt(i);
            }
            stagePos = p + len;
            required += len;
            return this;
        }
        rawAsciiSlow(value, len);
        return this;
    }

    private void rawAsciiSlow(String value, int len) {
        byte[] buf = scratchState().numberBuffer;
        if (len <= buf.length && cursor >= 0 && (out == null || out.limit() == limit)
                && (long) cursor + len <= Integer.MAX_VALUE) {
            for (int i = 0; i < len; i++) {
                buf[i] = (byte) value.charAt(i);
            }
            writeBytes(buf, 0, len);
            return;
        }
        for (int i = 0; i < len; i++) {
            writeByte(value.charAt(i));
        }
    }

    public JsonBufferWriter rawAscii(byte[] value) {
        writeBytes(value);
        return this;
    }

    private void writeLong(long value) {
        byte[] buf = stage;
        if (buf != null && buf.length - stagePos >= 20 && value != Long.MIN_VALUE) {
            int p = stagePos;
            if (value < 0) {
                buf[p++] = '-';
                value = -value;
            }
            if (value < 10) {
                buf[p++] = (byte) ('0' + value);
                required += p - stagePos;
                stagePos = p;
                return;
            }
            if (value < 10_000_000L) {
                int end = writeNonNegativeIntDirect(buf, p, (int) value);
                required += end - stagePos;
                stagePos = end;
                return;
            }
            int end = writePositiveLongInto(buf, p, value);
            required += end - stagePos;
            stagePos = end;
            return;
        }
        writeLongSlow(value);
    }

    private int writePositiveLongInto(byte[] buf, int p, long value) {
        byte[] digits = scratchState().numberBuffer;
        int pos = digits.length;
        while (value >= 100L) {
            long q = value / 100L;
            int r = (int) (value - q * 100L);
            digits[--pos] = DIGIT_ONES[r];
            digits[--pos] = DIGIT_TENS[r];
            value = q;
        }
        int rem = (int) value;
        if (rem >= 10) {
            digits[--pos] = DIGIT_ONES[rem];
            digits[--pos] = DIGIT_TENS[rem];
        } else {
            digits[--pos] = (byte) ('0' + rem);
        }
        int digitLen = digits.length - pos;
        System.arraycopy(digits, pos, buf, p, digitLen);
        return p + digitLen;
    }

    private void writeLongSlow(long value) {
        if (value == Long.MIN_VALUE) {
            writeBytes(MIN_LONG_BYTES);
            return;
        }
        if (value < 0) {
            writeByte('-');
            value = -value;
        }
        byte[] digits = scratchState().numberBuffer;
        int pos = digits.length;
        do {
            long next = value / 10;
            digits[--pos] = (byte) ('0' + (value - next * 10));
            value = next;
        } while (value != 0);
        writeBytes(digits, pos, digits.length - pos);
    }

    private void unicodeEscape(char ch) {
        rawAscii("\\u");
        writeByte(HEX[(ch >>> 12) & 0x0F]);
        writeByte(HEX[(ch >>> 8) & 0x0F]);
        writeByte(HEX[(ch >>> 4) & 0x0F]);
        writeByte(HEX[ch & 0x0F]);
    }

    private void writeCodePoint(int codePoint) {
        if (codePoint <= 0x7FF) {
            writeByte(0xC0 | (codePoint >>> 6));
            writeByte(0x80 | (codePoint & 0x3F));
        } else if (codePoint <= 0xFFFF) {
            writeByte(0xE0 | (codePoint >>> 12));
            writeByte(0x80 | ((codePoint >>> 6) & 0x3F));
            writeByte(0x80 | (codePoint & 0x3F));
        } else {
            writeByte(0xF0 | (codePoint >>> 18));
            writeByte(0x80 | ((codePoint >>> 12) & 0x3F));
            writeByte(0x80 | ((codePoint >>> 6) & 0x3F));
            writeByte(0x80 | (codePoint & 0x3F));
        }
    }

    private void writeByte(int value) {
        byte[] buf = stage;
        int p = stagePos;
        if (buf != null && p < buf.length) {
            buf[p] = (byte) value;
            stagePos = p + 1;
            required++;
            return;
        }
        writeByteSlow(value);
    }

    private void writeByteSlow(int value) {
        byte[] buf = stage;
        if (buf != null) {
            flushStage();
            buf[stagePos++] = (byte) value;
            required++;
            return;
        }
        if (cursor < limit) {
            out.put(cursor, (byte) value);
        }
        cursor++;
        required++;
    }

    private void writeBytes(byte[] value) {
        writeBytes(value, 0, value.length);
    }

    private void writeBytes(byte[] value, int offset, int length) {
        byte[] buf = stage;
        int p = stagePos;
        if (buf != null && length <= buf.length - p) {
            System.arraycopy(value, offset, buf, p, length);
            stagePos = p + length;
            required += length;
            return;
        }
        writeBytesSlow(value, offset, length);
    }

    private void writeBytesSlow(byte[] value, int offset, int length) {
        byte[] buf = stage;
        if (buf != null) {
            flushStage();
            if (length <= buf.length) {
                System.arraycopy(value, offset, buf, 0, length);
                stagePos = length;
                required += length;
                return;
            }
        }
        int writable = Math.min(length, Math.max(0, limit - cursor));
        if (writable > 0) {
            out.put(cursor, value, offset, writable);
        }
        cursor += length;
        required += length;
    }
}
