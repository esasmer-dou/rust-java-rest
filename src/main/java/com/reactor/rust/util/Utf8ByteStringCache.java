package com.reactor.rust.util;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Tiny fixed-size direct-{@link ByteBuffer} UTF-8 string intern cache for hot consumer unpack loops.
 *
 * <p>Avoids allocating a fresh {@code byte[]} + {@code String} on every delivered message for
 * repeated metadata fields ({@code topic}, {@code exchange}, {@code routingKey},
 * {@code contentType}, {@code jobType}). Not thread-safe — owned per consumer/poller lock.</p>
 */
public final class Utf8ByteStringCache {
    private static final int MASK = 31; // 32 slots
    private static final int MAX_CACHED_LEN = 128;

    private final byte[][] keys = new byte[MASK + 1][];
    private final String[] values = new String[MASK + 1];

    public String readU8String(ByteBuffer buf) {
        return readString(buf, buf.get() & 0xFF);
    }

    public String readU16String(ByteBuffer buf) {
        return readString(buf, buf.getShort() & 0xFFFF);
    }

    public String readString(ByteBuffer buf, int len) {
        if (len == 0) return "";
        int pos = buf.position();
        if (len <= MAX_CACHED_LEN) {
            int hash = 1;
            for (int i = 0; i < len; i++) {
                hash = 31 * hash + (buf.get(pos + i) & 0xFF);
            }
            int slot = hash & MASK;
            byte[] cachedKey = keys[slot];
            if (cachedKey != null && cachedKey.length == len && matches(buf, pos, cachedKey, len)) {
                buf.position(pos + len);
                return values[slot];
            }
            byte[] copy = new byte[len];
            buf.get(copy);
            String str = new String(copy, StandardCharsets.UTF_8);
            keys[slot] = copy;
            values[slot] = str;
            return str;
        }
        byte[] copy = new byte[len];
        buf.get(copy);
        return new String(copy, StandardCharsets.UTF_8);
    }

    private static boolean matches(ByteBuffer buf, int pos, byte[] expected, int len) {
        for (int i = 0; i < len; i++) {
            if (buf.get(pos + i) != expected[i]) return false;
        }
        return true;
    }
}
