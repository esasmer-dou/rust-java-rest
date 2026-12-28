package com.reactor.rust.jobs;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * JNI bridge for the isolated pure-Rust background jobs, cron & WAL engine (`librust_jobs`, ABI v1).
 * K-001: JNI is the permanent primary Java <-> Rust bridge.
 */
public final class NativeJobsBridge {
    public static final int EXPECTED_ABI_VERSION = 1;
    public static final int PACKED_JOBS_MAGIC = 0x524A_4231; // "RJB1"

    private static volatile boolean loaded;

    private NativeJobsBridge() {}

    public static synchronized void ensureLoaded() {
        if (loaded) return;
        String override = System.getProperty("rust.jobs.lib.path");
        if (override == null || override.isBlank()) {
            override = System.getenv("RUST_JOBS_LIB_PATH");
        }
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override).toAbsolutePath().normalize();
            System.load(p.toString());
        } else {
            loadFromClasspath();
        }
        int abi = nativeAbiVersion();
        if (abi != EXPECTED_ABI_VERSION) {
            throw new IllegalStateException("Unsupported librust_jobs ABI " + abi + " (expected " + EXPECTED_ABI_VERSION + ")");
        }
        loaded = true;
    }

    private static void loadFromClasspath() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String platform;
        String fileName;
        if (os.contains("win")) {
            platform = "windows-x64";
            fileName = "rust_jobs.dll";
        } else if (os.contains("mac") || os.contains("darwin")) {
            platform = "macos-arm64";
            fileName = "librust_jobs.dylib";
        } else if (arch.contains("aarch64") || arch.contains("arm64")) {
            platform = "linux-arm64";
            fileName = "librust_jobs.so";
        } else {
            platform = "linux-x64";
            fileName = "librust_jobs.so";
        }
        String resource = "/native/" + platform + "/" + fileName;
        try (InputStream in = NativeJobsBridge.class.getResourceAsStream(resource)) {
            if (in == null) {
                System.loadLibrary("rust_jobs");
                return;
            }
            Path dir = Files.createTempDirectory("reactor-rust-jobs-");
            dir.toFile().deleteOnExit();
            Path target = dir.resolve(fileName);
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            target.toFile().deleteOnExit();
            System.load(target.toAbsolutePath().toString());
        } catch (IOException e) {
            throw new UnsatisfiedLinkError("Failed to extract native resource " + resource + ": " + e.getMessage());
        }
    }

    public static native int nativeAbiVersion();

    public static native long nativeCreateEngine(String configJson);

    public static native int nativeRegisterCron(
            long handle, String name, String cronExpr, int tzOffsetSecs,
            byte[] payload, int maxAttempts, long backoffMs);

    public static native long nativeEnqueue(
            long handle, String jobType, byte[] payload, long delayMs,
            int priority, int maxAttempts, long backoffMs, String dedupKey);

    public static native long nativeEnqueueBatch(long handle, ByteBuffer directBuf, int len);

    public static native int nativePollReadyBatch(long handle, ByteBuffer directOut, int maxJobs, long timeoutMs);

    public static native int nativeCompleteJob(long handle, long jobId);

    public static native int nativeCompleteBatch(long handle, long[] jobIds);

    public static native int nativeFailJob(long handle, long jobId, String errorMsg, boolean retryable);

    public static native int nativeCancelJob(long handle, long jobId);

    public static native int nativeReplayDlq(long handle, int maxCount);

    public static native String nativeMetricsPrometheus(long handle);

    public static native void nativeShutdown(long handle);
}
