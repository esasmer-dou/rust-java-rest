package com.reactor.rust.jobs;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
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
 * Rust runs the timing wheel, cron parser, WAL persistence, retry backoff, and DLQ;
 * Java registers business handlers and processes batched ready jobs.
 */
public final class RustJobEngine implements AutoCloseable {
    private final long handle;
    private final ByteBuffer pollBuffer;
    private final ThreadLocal<ByteBuffer> enqueueScratch =
            ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(131_072).order(ByteOrder.BIG_ENDIAN));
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
        ByteBuffer buf = enqueueScratch.get();
        if (buf.capacity() < needed) {
            buf = ByteBuffer.allocateDirect(Math.max(needed, buf.capacity() * 2)).order(ByteOrder.BIG_ENDIAN);
            enqueueScratch.set(buf);
        }
        buf.clear();
        buf.putInt(NativeJobsBridge.PACKED_JOBS_MAGIC);
        buf.putInt(specs.size());
        for (JobsConfig.JobSpec s : specs) {
            putStr(buf, s.jobType());
            buf.putLong(s.delayMs());
            buf.putInt(s.priority());
            buf.putInt(s.maxAttempts());
            buf.putLong(s.backoffMs());
            putStr(buf, s.dedupKey() == null ? "" : s.dedupKey());
            buf.putInt(s.payload().length);
            buf.put(s.payload());
        }
        long accepted = NativeJobsBridge.nativeEnqueueBatch(handle, buf, buf.position());
        if (accepted < 0) throw new IllegalStateException("Failed to enqueue job batch");
        return accepted;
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

    /** Starts a lightweight Java dispatcher thread invoking registered handlers for Rust-scheduled batches. */
    public synchronized void startDispatcher(int batchSize, long pollTimeoutMs) {
        ensureOpen();
        if (dispatcherThread != null) return;
        Thread t = new Thread(() -> {
            while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                List<JobsConfig.ReadyJob> batch = pollReady(batchSize, pollTimeoutMs);
                for (JobsConfig.ReadyJob job : batch) {
                    Consumer<JobsConfig.ReadyJob> handler = handlers.get(job.jobType());
                    if (handler == null) {
                        fail(job.id(), "No handler registered for jobType=" + job.jobType(), false);
                        continue;
                    }
                    try {
                        handler.accept(job);
                        complete(job.id());
                    } catch (RuntimeException ex) {
                        fail(job.id(), ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), true);
                    }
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

    private static void putStr(ByteBuffer buf, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        buf.putShort((short) b.length);
        buf.put(b);
    }

    private static List<JobsConfig.ReadyJob> unpackReady(ByteBuffer buf, int written) {
        buf.position(0).limit(written);
        int magic = buf.getInt();
        if (magic != NativeJobsBridge.PACKED_JOBS_MAGIC) {
            throw new IllegalStateException("Unexpected packed jobs magic: " + Integer.toHexString(magic));
        }
        int count = buf.getInt();
        List<JobsConfig.ReadyJob> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long id = buf.getLong();
            int tlen = buf.getShort() & 0xFFFF;
            byte[] tb = new byte[tlen];
            buf.get(tb);
            String jt = new String(tb, StandardCharsets.UTF_8);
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
            NativeJobsBridge.nativeShutdown(handle);
            Thread t = dispatcherThread;
            if (t != null) {
                t.interrupt();
                try { t.join(1_500L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        }
    }
}
