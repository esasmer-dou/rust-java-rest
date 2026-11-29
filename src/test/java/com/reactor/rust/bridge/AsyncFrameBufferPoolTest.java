package com.reactor.rust.bridge;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncFrameBufferPoolTest {

    @Test
    void largeBorrowSkipsSmallBuffersWithoutRemovingThem() {
        for (boolean direct : new boolean[]{false, true}) {
            var pool = new AsyncFrameBufferPool(2, 1024, 4096, 8192, false);
            var small = pool.acquire(1024, direct);
            var large = pool.acquire(4096, direct);
            pool.release(small);
            pool.release(large);
            pool.resetMetrics();

            assertTrue(large == pool.acquire(3000, direct));
            assertEquals(1, pool.snapshot().hits());
            assertEquals(0, pool.snapshot().misses());
            assertEquals(1, pool.snapshot().size());
            assertTrue(small == pool.acquire(1024, direct));
            assertEquals(0, pool.snapshot().size());
        }
    }

    @Test
    void undersizedAndWrongKindBuffersStayAvailableAfterAMiss() {
        var pool = new AsyncFrameBufferPool(2, 1024, 4096, 8192, false);
        var small = pool.acquire(1024);
        var direct = pool.acquire(4096, true);
        pool.release(small);
        pool.release(direct);
        pool.resetMetrics();

        var large = pool.acquire(4096);
        assertFalse(large.isDirect());
        assertEquals(4096, large.capacity());
        assertEquals(1, pool.snapshot().misses());
        assertEquals(2, pool.snapshot().size());
        assertTrue(small == pool.acquire(1024));
        assertTrue(direct == pool.acquire(4096, true));
    }

    @Test
    void simultaneousBorrowersNeverShareOwnershipOrExceedTheRetentionBudget() throws Exception {
        var pool = new AsyncFrameBufferPool(4, 1024, 2048, 8192, false);
        var borrowed = java.util.Collections.synchronizedMap(
                new java.util.IdentityHashMap<ByteBuffer, Boolean>());
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
            for (int worker = 0; worker < 8; worker++) {
                final boolean direct = (worker & 1) != 0;
                tasks.add(() -> {
                    for (int iteration = 0; iteration < 2000; iteration++) {
                        int required = iteration % 3 == 0 ? 2048 : 1024;
                        ByteBuffer buffer = pool.acquire(required, direct);
                        assertEquals(direct, buffer.isDirect());
                        assertTrue(buffer.capacity() >= required);
                        org.junit.jupiter.api.Assertions.assertNull(borrowed.put(buffer, Boolean.TRUE));
                        buffer.putInt(0, iteration);
                        assertEquals(iteration, buffer.getInt(0));
                        assertTrue(borrowed.remove(buffer));
                        pool.release(buffer);
                    }
                    return null;
                });
            }
            for (var result : executor.invokeAll(tasks)) result.get();
        }
        assertTrue(borrowed.isEmpty());
        assertTrue(pool.snapshot().size() <= 4);
    }

    @Test
    void clearingAndReturningBuffersCannotCorruptTheRetentionSize() throws Exception {
        var pool = new AsyncFrameBufferPool(4, 1024, 2048, 8192, false);
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(5)) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
            for (int worker = 0; worker < 4; worker++) {
                tasks.add(() -> {
                    for (int iteration = 0; iteration < 5000; iteration++) {
                        pool.release(pool.acquire(1024));
                        int size = pool.snapshot().size();
                        assertTrue(size >= 0 && size <= 4);
                    }
                    return null;
                });
            }
            tasks.add(() -> {
                for (int iteration = 0; iteration < 5000; iteration++) {
                    pool.clear();
                }
                return null;
            });
            for (var result : executor.invokeAll(tasks)) {
                result.get();
            }
        }
        int retained = pool.snapshot().size();
        long hits = pool.snapshot().hits();
        for (int index = 0; index < retained; index++) {
            pool.acquire(1024);
        }
        assertEquals(retained, pool.snapshot().hits() - hits);
        assertEquals(0, pool.snapshot().size());
        pool.clear();
        pool.release(pool.acquire(1024));
        assertEquals(1, pool.snapshot().size());
    }

    @Test
    void nativeResponseCanReuseSpaceInAnAlreadyWarmHeapPool() {
        var pool = new AsyncFrameBufferPool(2, 1024, 4096, 8192, false);
        var first = pool.acquire(1024);
        var second = pool.acquire(1024);
        pool.release(first);
        pool.release(second);
        var nativeFrame = pool.acquire(1024, true);
        pool.release(nativeFrame);
        assertEquals(2, pool.snapshot().size());
        assertTrue(nativeFrame == pool.acquire(1024, true));
        assertFalse(pool.acquire(1024).isDirect());
        assertEquals(1, pool.snapshot().dropped());
    }

    @Test
    void heapAndNativeFramesShareOneRetentionBudgetWithoutChangingDefaultKind() {
        var pool = new AsyncFrameBufferPool(2, 1024, 4096, 8192, false);
        var heap = pool.acquire(1024);
        var nativeFrame = pool.acquire(1024, true);
        assertFalse(heap.isDirect());
        assertTrue(nativeFrame.isDirect());
        pool.release(heap);
        pool.release(nativeFrame);
        assertEquals(2, pool.snapshot().size());
        assertTrue(nativeFrame == pool.acquire(1024, true));
        assertTrue(heap == pool.acquire(1024));
        var grown = pool.grow(nativeFrame, 3000);
        assertTrue(grown.isDirect());
        assertTrue(grown.capacity() >= 3000);
        pool.release(grown);
        pool.release(heap);
        assertEquals(2, pool.snapshot().size());
        pool.clear();
        assertEquals(0, pool.snapshot().size());
    }

    @Test
    void boundsRetainedBuffersAcrossThreads() {
        AsyncFrameBufferPool pool = new AsyncFrameBufferPool(2, 1024, 2048, 8192, false);
        ByteBuffer first = pool.acquire(1024);
        ByteBuffer second = pool.acquire(1024);
        ByteBuffer third = pool.acquire(1024);

        pool.release(first);
        pool.release(second);
        pool.release(third);

        AsyncFrameBufferPool.Snapshot snapshot = pool.snapshot();
        assertEquals(2, snapshot.size());
        assertEquals(2, snapshot.returned());
        assertEquals(1, snapshot.dropped());
        assertFalse(first.isDirect());

        ByteBuffer reused = pool.acquire(1024);
        assertTrue(reused == first || reused == second);
        assertEquals(1, pool.snapshot().hits());
    }

    @Test
    void dropsOversizedBuffersInsteadOfPinningBurstMemory() {
        AsyncFrameBufferPool pool = new AsyncFrameBufferPool(2, 1024, 2048, 8192, false);
        ByteBuffer buffer = pool.acquire(4096);

        pool.release(buffer);

        assertEquals(0, pool.snapshot().size());
        assertEquals(1, pool.snapshot().dropped());
    }
}
