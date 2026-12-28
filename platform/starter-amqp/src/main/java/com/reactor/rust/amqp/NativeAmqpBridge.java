package com.reactor.rust.amqp;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;

/**
 * JNI bridge for the isolated pure-Rust AMQP 0-9-1 engine (`librust_amqp`, ABI v1).
 * K-001: JNI is the permanent primary Java <-> Rust bridge.
 */
public final class NativeAmqpBridge {
    public static final int EXPECTED_ABI_VERSION = 1;
    public static final int PACKED_AMQP_MAGIC = 0x5241_4D31; // "RAM1"

    private static volatile boolean loaded;

    private NativeAmqpBridge() {}

    public static synchronized void ensureLoaded() {
        if (loaded) return;
        String override = System.getProperty("rust.amqp.lib.path");
        if (override == null || override.isBlank()) {
            override = System.getenv("RUST_AMQP_LIB_PATH");
        }
        if (override != null && !override.isBlank()) {
            Path p = Path.of(override).toAbsolutePath().normalize();
            System.load(p.toString());
        } else {
            loadFromClasspath();
        }
        int abi = nativeAbiVersion();
        if (abi != EXPECTED_ABI_VERSION) {
            throw new IllegalStateException("Unsupported librust_amqp ABI " + abi + " (expected " + EXPECTED_ABI_VERSION + ")");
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
            fileName = "rust_amqp.dll";
        } else if (os.contains("mac") || os.contains("darwin")) {
            platform = "macos-arm64";
            fileName = "librust_amqp.dylib";
        } else if (arch.contains("aarch64") || arch.contains("arm64")) {
            platform = "linux-arm64";
            fileName = "librust_amqp.so";
        } else {
            platform = "linux-x64";
            fileName = "librust_amqp.so";
        }
        String resource = "/native/" + platform + "/" + fileName;
        try (InputStream in = NativeAmqpBridge.class.getResourceAsStream(resource)) {
            if (in == null) {
                System.loadLibrary("rust_amqp");
                return;
            }
            Path dir = Files.createTempDirectory("reactor-rust-amqp-");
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

    public static native long nativeConnect(String configJson);

    public static native int nativeDeclareTopology(long handle, String topologyJson);

    public static native long nativePublishBatch(long handle, ByteBuffer directBuf, int len, boolean waitConfirm);

    public static native int nativeStartConsumer(long handle, String consumerJson);

    public static native int nativePollDeliveries(long handle, ByteBuffer directOut, int maxMessages, long timeoutMs);

    public static native int nativeAckSingle(long handle, long deliveryTag, boolean multiple);

    public static native int nativeAckBatch(long handle, long[] deliveryTags, boolean multiple);

    public static native int nativeNackBatch(long handle, long[] deliveryTags, boolean requeue);

    public static native void nativeClose(long handle);

    public static native String nativeMetricsPrometheus(long handle);
}
