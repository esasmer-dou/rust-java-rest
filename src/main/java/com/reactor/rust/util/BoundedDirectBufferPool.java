package com.reactor.rust.util;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Virtual-Thread-safe, hard-bounded pool of off-heap direct {@link ByteBuffer}s.
 *
 * <p>Replaces {@code ThreadLocal<ByteBuffer>} across JNI starters so high-concurrency
 * Java 21 virtual threads never retain unbounded off-heap memory, oversized spike
 * buffers are never retained, and {@link #clear()} deterministically releases pooled
 * references on engine close.</p>
 */
public final class BoundedDirectBufferPool {
    private final int initialCapacity;
    private final int maxRetainedCapacity;
    private final int maxPooledBuffers;
    private final ConcurrentLinkedQueue<ByteBuffer> pool = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pooledCount = new AtomicInteger(0);

    public BoundedDirectBufferPool(int initialCapacity, int maxRetainedCapacity, int maxPooledBuffers) {
        if (initialCapacity < 1024) throw new IllegalArgumentException("initialCapacity must be >= 1024");
        if (maxRetainedCapacity < initialCapacity) {
            throw new IllegalArgumentException("maxRetainedCapacity must be >= initialCapacity");
        }
        if (maxPooledBuffers < 1) throw new IllegalArgumentException("maxPooledBuffers must be >= 1");
        this.initialCapacity = initialCapacity;
        this.maxRetainedCapacity = maxRetainedCapacity;
        this.maxPooledBuffers = maxPooledBuffers;
    }

    public ByteBuffer borrow(int minCapacity) {
        ByteBuffer buf = pool.poll();
        if (buf != null) {
            pooledCount.decrementAndGet();
            if (buf.capacity() >= minCapacity) {
                buf.clear();
                return buf;
            }
            // Return smaller buffer if pool still has space, then allocate required size.
            release(buf);
        }
        int alloc = Math.max(initialCapacity, minCapacity);
        return ByteBuffer.allocateDirect(alloc).order(ByteOrder.BIG_ENDIAN);
    }

    public void release(ByteBuffer buf) {
        if (buf == null || !buf.isDirect() || buf.capacity() > maxRetainedCapacity) {
            return;
        }
        if (pooledCount.incrementAndGet() <= maxPooledBuffers) {
            buf.clear();
            pool.offer(buf);
        } else {
            pooledCount.decrementAndGet();
        }
    }

    public void clear() {
        while (pool.poll() != null) {
            pooledCount.decrementAndGet();
        }
    }

    public int pooledSize() {
        return Math.max(0, pooledCount.get());
    }

    /**
     * Writes UTF-8 bytes of {@code s} directly into {@code buf} with zero {@code byte[]}
     * allocation on the ASCII fast path, returning exact UTF-8 byte length written.
     */
    public static int putUtf8Bytes(ByteBuffer buf, String s) {
        if (s == null || s.isEmpty()) return 0;
        int len = s.length();
        int start = buf.position();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                buf.put((byte) c);
            } else {
                // Non-ASCII fallback from index i onward (preserves already-written ASCII prefix).
                byte[] tail = s.substring(i).getBytes(StandardCharsets.UTF_8);
                buf.put(tail);
                return buf.position() - start;
            }
        }
        return len;
    }

    /** Writes a 1-byte length-prefixed short string (AMQP) with zero heap allocation for ASCII. */
    public static void putShortUtf8(ByteBuffer buf, String s) {
        if (s == null || s.isEmpty()) {
            buf.put((byte) 0);
            return;
        }
        int lenPos = buf.position();
        buf.put((byte) 0);
        int written = putUtf8Bytes(buf, s);
        if (written > 255) {
            throw new IllegalArgumentException("Short UTF-8 string exceeds 255 bytes: " + written);
        }
        buf.put(lenPos, (byte) written);
    }

    /** Writes a 2-byte big-endian length-prefixed UTF-8 string (Kafka/Jobs/OTLP) with zero heap allocation for ASCII. */
    public static void putU16Utf8(ByteBuffer buf, String s) {
        if (s == null || s.isEmpty()) {
            buf.putShort((short) 0);
            return;
        }
        int lenPos = buf.position();
        buf.putShort((short) 0);
        int written = putUtf8Bytes(buf, s);
        if (written > 65_535) {
            throw new IllegalArgumentException("UTF-8 string exceeds 65535 bytes: " + written);
        }
        buf.putShort(lenPos, (short) written);
    }
}
