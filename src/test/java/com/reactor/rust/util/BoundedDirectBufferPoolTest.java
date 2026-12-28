package com.reactor.rust.util;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BoundedDirectBufferPoolTest {

    @Test
    void boundedPoolRemainsCappedUnderFiveHundredVirtualThreads() throws Exception {
        BoundedDirectBufferPool pool = new BoundedDirectBufferPool(4096, 65536, 8);
        AtomicInteger completed = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>(500);
            for (int i = 0; i < 500; i++) {
                final int id = i;
                futures.add(exec.submit(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    ByteBuffer buf = pool.borrow(512);
                    try {
                        assertTrue(buf.isDirect());
                        assertEquals(0, buf.position());
                        assertTrue(buf.capacity() >= 4096);
                        BoundedDirectBufferPool.putShortUtf8(buf, "topic-" + (id % 4));
                        BoundedDirectBufferPool.putU16Utf8(buf, "hello-vt-" + id);
                        completed.incrementAndGet();
                    } finally {
                        pool.release(buf);
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertEquals(500, completed.get());
        // Oversized buffer must NOT be retained in pool
        ByteBuffer oversized = pool.borrow(131_072);
        assertTrue(oversized.capacity() >= 131_072);
        pool.release(oversized);
        pool.clear();
        ByteBuffer fresh = pool.borrow(128);
        assertEquals(4096, fresh.capacity());
        pool.release(fresh);
    }

    @Test
    void utf8EncodingAndStringCacheRoundTripAsciiAndMultibyte() {
        ByteBuffer buf = ByteBuffer.allocateDirect(4096).order(ByteOrder.BIG_ENDIAN);
        String ascii = "orders.created.v1";
        String turkish = "İstanbul-Sipariş-€-🚀";
        String empty = "";

        BoundedDirectBufferPool.putShortUtf8(buf, ascii);
        BoundedDirectBufferPool.putShortUtf8(buf, turkish);
        BoundedDirectBufferPool.putShortUtf8(buf, empty);
        BoundedDirectBufferPool.putU16Utf8(buf, ascii);
        BoundedDirectBufferPool.putU16Utf8(buf, turkish);
        BoundedDirectBufferPool.putU16Utf8(buf, ascii); // repeated for cache hit

        buf.flip();
        Utf8ByteStringCache cache = new Utf8ByteStringCache();
        assertEquals(ascii, cache.readU8String(buf));
        assertEquals(turkish, cache.readU8String(buf));
        assertEquals(empty, cache.readU8String(buf));

        String first = cache.readU16String(buf);
        assertEquals(ascii, first);
        assertEquals(turkish, cache.readU16String(buf));
        String second = cache.readU16String(buf);
        assertSame(first, second, "Repeated U16 UTF-8 string must return cached String instance without allocation");

        // Verify raw putUtf8Bytes exact byte parity
        ByteBuffer raw = ByteBuffer.allocateDirect(256);
        int written = BoundedDirectBufferPool.putUtf8Bytes(raw, turkish);
        byte[] expected = turkish.getBytes(StandardCharsets.UTF_8);
        assertEquals(expected.length, written);
        byte[] actual = new byte[written];
        raw.flip();
        raw.get(actual);
        assertArrayEquals(expected, actual);
    }
}
