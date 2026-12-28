package com.reactor.rust.jobs;

import com.reactor.rust.util.BoundedDirectBufferPool;
import com.reactor.rust.util.Utf8ByteStringCache;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Pure-Rust-backed background job, cron, WAL durability, retry & DLQ engine.
 * Uses a Virtual-Thread-safe bounded off-heap buffer pool, batched WAL group-commit,
 * and batched completion over JNI (K-001).
 */
public final class RustJobEngine implements AutoCloseable {
    private final long handle;
    private final ByteBuffer pollBuffer;
    private final BoundedDirectBufferPool enqueuePool =
            new BoundedDirectBufferPool(131_072, 262_144, 16);
    private final Utf8ByteStringCache jobTypeCache = new Utf8ByteStringCache();
    private final Map<String, Consumer<JobsConfig.ReadyJob>> handlers = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile Thread dispatcherThread;

    private RustJobEngine(long handle, int pollBufferBytes) {
        this.handle = handle;
        this.pollBuffer = ByteBuffer.allocateDirect(Math.max(pollBufferBytes, 65_536)).order(ByteOrder.BIG_ENDIAN);
    }

    public static RustJobEngine open(JobsConfig.EngineConfig config) {
        Objects.requireNonNull(config, "config");
        NativeJobsBridge.ensureLoaded();
        long handle = NativeJobsBridge.nativeCreateEngine(config.toJson());
        if (handle <= 0) {
            throw new IllegalStateException("Failed to create Rust jobs engine");
        }
        return new RustJobEngine(handle, 262_144);
    }

    public static RustJobEngine fromProperties() {
        return open(JobsConfig.EngineConfig.fromProperties());
    }

    public RustJobEngine registerHandler(String jobType, Consumer<JobsConfig.ReadyJob> handler) {
        handlers.put(Objects.requireNonNull(jobType, "jobType"), Objects.requireNonNull(handler, "handler"));
        return this;
    }

    public void registerCron(String name, String cronExpression, String zone,
                             byte[] payload, int maxAttempts, long backoffMs) {
        ensureOpen();
        int tzOffsetSecs = JobsConfig.resolveZoneOffsetSecs(zone);
        int rc = NativeJobsBridge.nativeRegisterCron(
                handle, name, cronExpression, tzOffsetSecs,
                payload == null ? new byte[0] : payload, maxAttempts, backoffMs);
        if (rc != 0) throw new IllegalStateException("Failed to register cron job " + name);
    }

    public long enqueue(JobsConfig.JobSpec spec) {
        ensureOpen();
        long id = NativeJobsBridge.nativeEnqueue(
                handle, spec.jobType(), spec.payload(), spec.delayMs(),
                spec.priority(), spec.maxAttempts(), spec.backoffMs(),
                spec.dedupKey() == null ? "" : spec.dedupKey());
        if (id < 0) throw new IllegalStateException("Failed to enqueue job " + spec.jobType());
        return id;
    }

    public long enqueueBatch(List<JobsConfig.JobSpec> specs) {
        Objects.requireNonNull(specs, "specs");
        if (specs.isEmpty()) return 0L;
        ensureOpen();
        int needed = 8;
        for (JobsConfig.JobSpec s : specs) {
            needed += 32 + s.jobType().length() * 3
                    + (s.dedupKey() == null ? 0 : s.dedupKey().length() * 3) + s.payload().length;
        }
        ByteBuffer buf = enqueuePool.borrow(needed);
        try {
            buf.putInt(NativeJobsBridge.PACKED_JOBS_MAGIC);
            buf.putInt(specs.size());
            for (JobsConfig.JobSpec s : specs) {
                BoundedDirectBufferPool.putU16Utf8(buf, s.jobType());
                buf.putLong(s.delayMs());
                buf.putInt(s.priority());
                buf.putInt(s.maxAttempts());
                buf.putLong(s.backoffMs());
                BoundedDirectBufferPool.putU16Utf8(buf, s.dedupKey());
                buf.putInt(s.payload().length);
                buf.put(s.payload());
            }
            long accepted = NativeJobsBridge.nativeEnqueueBatch(handle, buf, buf.position());
            if (accepted < 0) throw new IllegalStateException("Failed to enqueue job batch");
            return accepted;
        } finally {
            enqueuePool.release(buf);
        }
    }

    public synchronized List<JobsConfig.ReadyJob> pollReady(int maxJobs, long timeoutMs) {
        if (closed.get()) return Collections.emptyList();
        pollBuffer.clear();
        int written = NativeJobsBridge.nativePollReadyBatch(handle, pollBuffer, maxJobs, timeoutMs);
        if (written <= 0) return Collections.emptyList();
        return unpackReady(pollBuffer, written);
    }

    public void complete(long jobId) {
        if (!closed.get()) NativeJobsBridge.nativeCompleteJob(handle, jobId);
    }

    /** Completes a batch of job IDs in a single JNI call + single WAL group-commit. */
    public int completeBatch(long[] jobIds) {
        if (closed.get() || jobIds == null || jobIds.length == 0) return 0;
        return Math.max(0, NativeJobsBridge.nativeCompleteBatch(handle, jobIds));
    }

    /** Returns true if scheduled for retry, false if moved to DLQ. */
    public boolean fail(long jobId, String errorMessage, boolean retryable) {
        if (closed.get()) return false;
        return NativeJobsBridge.nativeFailJob(handle, jobId, errorMessage == null ? "" : errorMessage, retryable) == 1;
    }

    public boolean cancel(long jobId) {
        if (closed.get()) return false;
        return NativeJobsBridge.nativeCancelJob(handle, jobId) == 1;
    }

    public int replayDlq(int maxCount) {
        ensureOpen();
        return Math.max(0, NativeJobsBridge.nativeReplayDlq(handle, maxCount));
    }

    /** Starts a lightweight Java dispatcher thread invoking registered handlers and batch-completing jobs. */
    public synchronized void startDispatcher(int batchSize, long pollTimeoutMs) {
        ensureOpen();
        if (dispatcherThread != null) return;
        Thread t = new Thread(() -> {
            long[] okIds = new long[Math.max(16, batchSize)];
            while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                List<JobsConfig.ReadyJob> batch = pollReady(batchSize, pollTimeoutMs);
                if (batch.isEmpty()) continue;
                if (okIds.length < batch.size()) okIds = new long[batch.size()];
                int okCount = 0;
                for (JobsConfig.ReadyJob job : batch) {
                    Consumer<JobsConfig.ReadyJob> handler = handlers.get(job.jobType());
                    if (handler == null) {
                        fail(job.id(), "No handler registered for jobType=" + job.jobType(), false);
                        continue;
                    }
                    try {
                        handler.accept(job);
                        okIds[okCount++] = job.id();
                    } catch (RuntimeException ex) {
                        fail(job.id(), ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), true);
                    }
                }
                if (okCount == okIds.length) {
                    completeBatch(okIds);
                } else if (okCount > 0) {
                    long[] slice = new long[okCount];
                    System.arraycopy(okIds, 0, slice, 0, okCount);
                    completeBatch(slice);
                }
            }
        }, "reactor-jobs-dispatch");
        t.setDaemon(true);
        t.start();
        dispatcherThread = t;
    }

    public String metricsPrometheus() {
        if (closed.get()) return "";
        return NativeJobsBridge.nativeMetricsPrometheus(handle);
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("RustJobEngine is closed");
    }

    private List<JobsConfig.ReadyJob> unpackReady(ByteBuffer buf, int written) {
        buf.position(0).limit(written);
        int magic = buf.getInt();
        if (magic != NativeJobsBridge.PACKED_JOBS_MAGIC) {
            throw new IllegalStateException("Unexpected packed jobs magic: " + Integer.toHexString(magic));
        }
        int count = buf.getInt();
        List<JobsConfig.ReadyJob> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long id = buf.getLong();
            String jt = jobTypeCache.readU16String(buf);
            int attempt = buf.getInt();
            int maxAttempts = buf.getInt();
            int priority = buf.getInt();
            int plen = buf.getInt();
            byte[] payload = new byte[plen];
            buf.get(payload);
            out.add(new JobsConfig.ReadyJob(id, jt, attempt, maxAttempts, priority, payload));
        }
        return out;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            enqueuePool.clear();
            NativeJobsBridge.nativeShutdown(handle);
            Thread t = dispatcherThread;
            if (t != null) {
                t.interrupt();
                try { t.join(1_500L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
    }
}
