package com.reactor.rust.kafka;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * JNI bridge for the isolated pure-Rust Kafka engine (`librust_kafka`, ABI v1).
 * K-001: JNI is the permanent primary Java <-> Rust bridge.
 */
public final class NativeKafkaBridge {
    public static final int EXPECTED_ABI_VERSION = 1;
    public static final int PACKED_BATCH_MAGIC = 0x524B_4631; // "RKF1"

    private static volatile boolean loaded;

    private NativeKafkaBridge() {}

    public static synchronized void ensureLoaded() {
        if (loaded) return;
        String override = System.getProperty("rust.kafka.lib.path");
        if (override == null || override.isBlank()) {
            override = System.getenv("RUST_KAFKA_LIB_PATH");
        }
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override).toAbsolutePath().normalize();
            System.load(p.toString());
        } else {
            loadFromClasspath();
        }
        int abi = nativeAbiVersion();
        if (abi != EXPECTED_ABI_VERSION) {
            throw new IllegalStateException("Unsupported librust_kafka ABI " + abi + " (expected " + EXPECTED_ABI_VERSION + ")");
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
            fileName = "rust_kafka.dll";
        } else if (os.contains("mac") || os.contains("darwin")) {
            platform = "macos-arm64";
            fileName = "librust_kafka.dylib";
        } else if (arch.contains("aarch64") || arch.contains("arm64")) {
            platform = "linux-arm64";
            fileName = "librust_kafka.so";
        } else {
            platform = "linux-x64";
            fileName = "librust_kafka.so";
        }
        String resource = "/native/" + platform + "/" + fileName;
        try (InputStream in = NativeKafkaBridge.class.getResourceAsStream(resource)) {
            if (in == null) {
                System.loadLibrary("rust_kafka");
                return;
            }
            Path dir = Files.createTempDirectory("reactor-rust-kafka-");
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

    public static native long nativeCreateProducer(String configJson);

    public static native long nativeProduceBatch(long handle, ByteBuffer directBuf, int len, boolean syncFlush);

    public static native int nativeFlushProducer(long handle, long timeoutMs);

    public static native void nativeCloseProducer(long handle);

    public static native long nativeCreateConsumer(String configJson);

    public static native int nativePollBatch(long handle, ByteBuffer directOut, int maxRecords, long timeoutMs);

    public static native int nativeCommitOffsets(long handle, byte[] packedOffsets);

    public static native void nativePauseConsumer(long handle, boolean paused);

    public static native void nativeCloseConsumer(long handle);

    public static native String nativeMetricsPrometheus(long handle);
}
