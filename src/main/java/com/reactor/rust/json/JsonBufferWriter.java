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
    private static final byte[] TRUE_BYTES = {'t', 'r', 'u', 'e'};
    private static final byte[] FALSE_BYTES = {'f', 'a', 'l', 's', 'e'};
    private static final byte[] NULL_BYTES = {'n', 'u', 'l', 'l'};
    private static final byte[] MIN_LONG_BYTES = "-9223372036854775808".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    private final ThreadState threadState;
    private ByteBuffer out;
    private byte[] stage;
    private int stagePos;
    private int start;
    private int limit;
    private int cursor;
    private int required;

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
        ThreadState state = THREAD_STATE.get();
        byte[] staging = (out != null && !out.isReadOnly() && offset >= 0) ? state.stageBuffer : null;
        return state.writer.reset(out, offset, staging);
    }

    // End the framework write scope without pinning its heap/direct/native buffer on a worker.
    static void releaseReusableBuffer(ByteBuffer buffer) {
        JsonBufferWriter writer = THREAD_STATE.get().writer;
        if (writer.out == buffer) {
            writer.out = null;
            writer.stage = null;
            writer.stagePos = 0;
            writer.limit = 0;
        }
    }

    private ThreadState scratchState() {
        return threadState != null ? threadState : THREAD_STATE.get();
    }

    private JsonBufferWriter reset(ByteBuffer out, int offset) {
        return reset(out, offset, null);
    }

    private JsonBufferWriter reset(ByteBuffer out, int offset, byte[] staging) {
        this.out = out;
        this.stage = staging;
        this.stagePos = 0;
        this.start = Math.max(0, offset);
        this.cursor = this.start;
        this.required = this.start;
        this.limit = out != null ? out.limit() : 0;
        return this;
    }

    public int result() {
        if (stagePos > 0) {
            flushStage();
        }
        int needed = required - start;
        int available = Math.max(0, limit - start);
        return needed <= available ? needed : -needed;
    }

    private void flushStage() {
        int count = stagePos;
        if (count == 0) {
            return;
        }
        stagePos = 0;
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
        return this;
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
        return this;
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
        if (buf != null && len <= 128) {
            if (stagePos + len + 2 > buf.length) {
                flushStage();
            }
            int p = stagePos;
            buf[p++] = '"';
            int i = 0;
            for (; i < len; i++) {
                char ch = value.charAt(i);
                if (ch >= 0x20 && ch < 0x80 && ch != '"' && ch != '\\') {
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
            int prefixWritten = p - stagePos;
            stagePos = p;
            required += prefixWritten;
            writeStringContentFrom(value, i);
            endString();
            return this;
        }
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
            return this;
        }

        beginString();
        writeStringContent(value);
        endString();
        return this;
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
        rawAscii(Double.toString(value));
        return this;
    }

    public JsonBufferWriter fixed2Cents(long cents) {
        if (cents < 0) {
            writeByte('-');
            cents = -cents;
        }
        writeLong(cents / 100);
        writeByte('.');
        long fraction = cents % 100;
        writeByte((int) ('0' + (fraction / 10)));
        writeByte((int) ('0' + (fraction % 10)));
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
        byte[] buf = scratchState().numberBuffer;
        if (len <= buf.length && cursor >= 0 && (out == null || out.limit() == limit)
                && (long) cursor + len <= Integer.MAX_VALUE) {
            for (int i = 0; i < len; i++) {
                buf[i] = (byte) value.charAt(i);
            }
            writeBytes(buf, 0, len);
            return this;
        }
        for (int i = 0; i < len; i++) {
            writeByte(value.charAt(i));
        }
        return this;
    }

    public JsonBufferWriter rawAscii(byte[] value) {
        writeBytes(value);
        return this;
    }

    private void writeLong(long value) {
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
        if (buf != null) {
            if (stagePos == buf.length) {
                flushStage();
            }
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
        if (buf != null) {
            if (length <= buf.length - stagePos) {
                System.arraycopy(value, offset, buf, stagePos, length);
                stagePos += length;
                required += length;
                return;
            }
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
