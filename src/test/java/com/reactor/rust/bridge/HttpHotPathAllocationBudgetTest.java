package com.reactor.rust.bridge;

import com.reactor.rust.metrics.Metrics;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Repeatable per-request allocation budget gate (bytes/req) for REST core hot paths.
 * Pass {@code -Dreactor.test.require-fine-allocation=true} on calibrated JDK 21 CI runners.
 */
class HttpHotPathAllocationBudgetTest {

    private static final boolean REQUIRE_FINE_ACCOUNTING =
            Boolean.getBoolean("reactor.test.require-fine-allocation");
    private static volatile Object controlSink;

    @Test
    void metricsRecordRequestAndAsyncFramePoolStayWithinZeroAllocationBudget() {
        ThreadMXBean bean = requireQualifiedCounter();
        long tid = Thread.currentThread().threadId();

        Metrics metrics = Metrics.getInstance();
        metrics.configureCollection(true);
        metrics.reset();
        AsyncFrameBufferPool pool = new AsyncFrameBufferPool(4, 1024, 4096, 8192, false);
        pool.release(pool.acquire(1024, true));

        for (int i = 0; i < 5_000; i++) {
            metrics.recordRequest("GET", "/api/orders", 200, 1L);
            ByteBuffer buf = pool.acquire(1024, true);
            pool.release(buf);
        }

        final int iterations = 10_000;
        long before = bean.getThreadAllocatedBytes(tid);
        int checksum = 0;
        for (int i = 0; i < iterations; i++) {
            metrics.recordRequest("GET", "/api/orders", 200, 1L);
            ByteBuffer buf = pool.acquire(1024, true);
            checksum += buf.capacity();
            pool.release(buf);
        }
        long allocated = bean.getThreadAllocatedBytes(tid) - before;
        double bytesPerReq = (double) allocated / iterations;
        System.out.printf(
                "REST hot-path allocation gate: iterations=%d allocatedBytes=%d bytesPerReq=%.2f budgetBytesPerReq=16.0%n",
                iterations, allocated, bytesPerReq);

        assertEquals(iterations * 1024, checksum);
        assertTrue(allocated >= 0 && allocated <= iterations * 16L,
                "REST hot path allocated " + bytesPerReq + " bytes/req (budget 16 bytes/req)");
    }

    private static ThreadMXBean requireQualifiedCounter() {
        var platform = ManagementFactory.getThreadMXBean();
        require(platform instanceof ThreadMXBean, "ThreadMXBean unavailable");
        ThreadMXBean bean = (ThreadMXBean) platform;
        require(bean.isThreadAllocatedMemorySupported(), "Thread allocation accounting unsupported");
        if (!bean.isThreadAllocatedMemoryEnabled()) {
            bean.setThreadAllocatedMemoryEnabled(true);
        }
        long tid = Thread.currentThread().threadId();
        Object[] escape = new Object[100];
        controlSink = escape;
        try {
            for (int w = 0; w < 10; w++) {
                for (int i = 0; i < escape.length; i++) escape[i] = new byte[32];
            }
            for (int b = 0; b < 6; b++) {
                long before = bean.getThreadAllocatedBytes(tid);
                for (int i = 0; i < escape.length; i++) escape[i] = new byte[32];
                long delta = bean.getThreadAllocatedBytes(tid) - before;
                require(delta >= 4_000 && delta <= 6_400,
                        "Fine allocation accounting unavailable (OpenJ9 TLH coarse sample=" + delta + ")");
            }
        } finally {
            controlSink = null;
        }
        return bean;
    }

    private static void require(boolean condition, String message) {
        if (REQUIRE_FINE_ACCOUNTING) {
            assertTrue(condition, message);
        } else {
            assumeTrue(condition, message);
        }
    }
}
