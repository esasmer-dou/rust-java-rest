package com.reactor.rust.otlp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * JNI bridge for the isolated pure-Rust OTLP/HTTP exporter (`librust_otlp`, ABI v1).
 * K-001: JNI is the permanent primary Java <-> Rust bridge.
 */
public final class NativeOtlpBridge {
    public static final int EXPECTED_ABI_VERSION = 1;
    public static final int PACKED_OTLP_MAGIC = 0x524F_5431; // "ROT1"
    private static volatile boolean loaded;

    private NativeOtlpBridge() {}

    public static synchronized void ensureLoaded() {
        if (loaded) return;
        String override = System.getProperty("rust.otlp.lib.path");
        if (override == null || override.isBlank()) {
            override = System.getenv("RUST_OTLP_LIB_PATH");
        }
        if (override != null && !override.isBlank()) {
            System.load(Path.of(override).toAbsolutePath().normalize().toString());
        } else {
            loadFromClasspath();
        }
        int abi = nativeAbiVersion();
        if (abi != EXPECTED_ABI_VERSION) {
            throw new IllegalStateException("Unsupported librust_otlp ABI " + abi);
        }
        loaded = true;
    }

    private static void loadFromClasspath() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String platform = os.contains("win") ? "windows-x64"
                : (os.contains("mac") || os.contains("darwin")) ? "macos-arm64"
                : (arch.contains("aarch64") || arch.contains("arm64")) ? "linux-arm64" : "linux-x64";
        String fileName = os.contains("win") ? "rust_otlp.dll"
                : (os.contains("mac") || os.contains("darwin")) ? "librust_otlp.dylib" : "librust_otlp.so";
        String resource = "/native/" + platform + "/" + fileName;
        try (InputStream in = NativeOtlpBridge.class.getResourceAsStream(resource)) {
            if (in == null) {
                System.loadLibrary("rust_otlp");
                return;
            }
            Path dir = Files.createTempDirectory("reactor-rust-otlp-");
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

    public static native long nativeCreateExporter(String configJson);

    public static native int nativeRecordSpan(
            long handle, String traceId, String spanId, String parentSpanId,
            String name, int kind, long startNanos, long endNanos, int statusCode, String attrsJson);

    public static native int nativeRecordSpanBatch(long handle, ByteBuffer directBuf, int len);

    public static native int nativeRecordMetric(
            long handle, String name, boolean isHistogram, double value, String attrsJson);

    public static native int nativeFlush(long handle, long timeoutMs);

    public static native String nativeMetricsPrometheus(long handle);

    public static native void nativeShutdown(long handle);
}
