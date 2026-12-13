package com.reactor.rust.bridge;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Bounded ownership pool for async response frames.
 *
 * A borrowed buffer belongs to exactly one response until {@link #release(ByteBuffer)}.
 * This avoids retaining one buffer per completion thread while keeping the async path reusable.
 */
final class AsyncFrameBufferPool {

    private static final AtomicLongFieldUpdater<AsyncFrameBufferPool> HITS_UPDATER =
            AtomicLongFieldUpdater.newUpdater(AsyncFrameBufferPool.class, "hits");
    private static final AtomicLongFieldUpdater<AsyncFrameBufferPool> MISSES_UPDATER =
            AtomicLongFieldUpdater.newUpdater(AsyncFrameBufferPool.class, "misses");
    private static final AtomicLongFieldUpdater<AsyncFrameBufferPool> RETURNED_UPDATER =
            AtomicLongFieldUpdater.newUpdater(AsyncFrameBufferPool.class, "returned");
    private static final AtomicLongFieldUpdater<AsyncFrameBufferPool> DROPPED_UPDATER =
            AtomicLongFieldUpdater.newUpdater(AsyncFrameBufferPool.class, "dropped");

    private final AtomicReferenceArray<ByteBuffer> buffers;
    private final int configuredCapacity;
    private final int capacityMask; // >= 0 when configuredCapacity is a power of two
    private final int initialBufferBytes;
    private final int retainMaxBytes;
    private final int frameMaxBytes;
    private final boolean direct;
    private volatile long hits;
    private volatile long misses;
    private volatile long returned;
    private volatile long dropped;

    AsyncFrameBufferPool(
            int configuredCapacity,
            int initialBufferBytes,
            int retainMaxBytes,
            int frameMaxBytes,
            boolean direct
    ) {
        if (configuredCapacity < 0) {
            throw new IllegalArgumentException("configuredCapacity must be >= 0");
        }
        if (initialBufferBytes <= 0 || retainMaxBytes < initialBufferBytes || frameMaxBytes < retainMaxBytes) {
            throw new IllegalArgumentException("invalid async frame buffer limits");
        }
        this.configuredCapacity = configuredCapacity;
        this.capacityMask = configuredCapacity > 0 && (configuredCapacity & (configuredCapacity - 1)) == 0
                ? configuredCapacity - 1
                : -1;
        this.initialBufferBytes = initialBufferBytes;
        this.retainMaxBytes = retainMaxBytes;
        this.frameMaxBytes = frameMaxBytes;
        this.direct = direct;
        this.buffers = new AtomicReferenceArray<>(Math.max(1, configuredCapacity));
    }

    ByteBuffer acquire(int requiredCapacity) {
        return acquire(requiredCapacity, false);
    }

    ByteBuffer acquire(int requiredCapacity, boolean requiresDirect) {
        validateRequiredCapacity(requiredCapacity);
        boolean wantDirect = direct || requiresDirect;
        if (configuredCapacity > 0) {
            ByteBuffer candidate = poll(wantDirect, requiredCapacity);
            if (candidate != null) {
                HITS_UPDATER.incrementAndGet(this);
                candidate.clear();
                return candidate;
            }
        }
        MISSES_UPDATER.incrementAndGet(this);
        return allocate(normalizedCapacity(requiredCapacity), wantDirect);
    }

    ByteBuffer grow(ByteBuffer current, int requiredCapacity) {
        validateRequiredCapacity(requiredCapacity);
        int doubled = current.capacity() > frameMaxBytes / 2
                ? frameMaxBytes
                : current.capacity() * 2;
        ByteBuffer replacement = acquire(Math.max(requiredCapacity, doubled), current.isDirect());
        release(current);
        return replacement;
    }

    void release(ByteBuffer buffer) {
        if (buffer == null) {
            return;
        }
        buffer.clear();
        if (configuredCapacity == 0 || buffer.capacity() > retainMaxBytes
                || (!offer(buffer) && !replaceOtherKind(buffer))) {
            DROPPED_UPDATER.incrementAndGet(this);
            return;
        }
        RETURNED_UPDATER.incrementAndGet(this);
    }

    Snapshot snapshot() {
        return new Snapshot(
                configuredCapacity,
                retainedBuffers(),
                initialBufferBytes,
                retainMaxBytes,
                direct,
                hits,
                misses,
                returned,
                dropped
        );
    }

    void resetMetrics() {
        hits = 0L;
        misses = 0L;
        returned = 0L;
        dropped = 0L;
    }

    void clear() {
        for (int index = 0; index < buffers.length(); index++) {
            buffers.getAndSet(index, null);
        }
    }

    private int retainedBuffers() {
        int count = 0;
        for (int index = 0; index < configuredCapacity; index++) {
            if (buffers.get(index) != null) {
                count++;
            }
        }
        return count;
    }

    private int normalizedCapacity(int requiredCapacity) {
        int capacity = initialBufferBytes;
        while (capacity < requiredCapacity && capacity <= frameMaxBytes / 2) {
            capacity *= 2;
        }
        return Math.max(requiredCapacity, Math.min(capacity, frameMaxBytes));
    }

    private void validateRequiredCapacity(int requiredCapacity) {
        if (requiredCapacity <= 0 || requiredCapacity > frameMaxBytes) {
            throw new IllegalStateException("async response frame too large: " + requiredCapacity);
        }
    }

    private ByteBuffer allocate(int capacity, boolean wantDirect) {
        return wantDirect ? ByteBuffer.allocateDirect(capacity) : ByteBuffer.allocate(capacity);
    }

    private int startSlot() {
        int tid = (int) Thread.currentThread().threadId();
        return capacityMask >= 0 ? (tid & capacityMask) : Math.floorMod(tid, configuredCapacity);
    }

    private int wrapSlot(int slot) {
        if (capacityMask >= 0) {
            return slot & capacityMask;
        }
        return slot < configuredCapacity ? slot : slot - configuredCapacity;
    }

    private ByteBuffer poll(boolean wantDirect, int requiredCapacity) {
        // Spread CAS probes across slots per thread instead of contending on slot 0.
        int start = startSlot();
        for (int step = 0; step < configuredCapacity; step++) {
            int index = wrapSlot(start + step);
            ByteBuffer candidate = buffers.get(index);
            if (candidate != null && candidate.isDirect() == wantDirect
                    && candidate.capacity() >= requiredCapacity
                    && buffers.compareAndSet(index, candidate, null)) {
                return candidate;
            }
        }
        return null;
    }

    private boolean offer(ByteBuffer buffer) {
        int start = startSlot();
        for (int step = 0; step < configuredCapacity; step++) {
            int index = wrapSlot(start + step);
            if (buffers.get(index) == null && buffers.compareAndSet(index, null, buffer)) {
                return true;
            }
        }
        return false;
    }

    // A heap-only warm pool must not force a new direct allocation on every native response.
    private boolean replaceOtherKind(ByteBuffer buffer) {
        int start = startSlot();
        for (int step = 0; step < configuredCapacity; step++) {
            int index = wrapSlot(start + step);
            ByteBuffer previous = buffers.get(index);
            if (previous != null && previous.isDirect() != buffer.isDirect()
                    && buffers.compareAndSet(index, previous, buffer)) {
                DROPPED_UPDATER.incrementAndGet(this);
                return true;
            }
        }
        return false;
    }

    record Snapshot(
            int capacity,
            int size,
            int initialBufferBytes,
            int retainMaxBytes,
            boolean direct,
            long hits,
            long misses,
            long returned,
            long dropped
    ) {}
}
