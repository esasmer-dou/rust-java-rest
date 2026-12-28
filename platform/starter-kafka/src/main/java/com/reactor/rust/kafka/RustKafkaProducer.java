package com.reactor.rust.kafka;

import com.reactor.rust.util.BoundedDirectBufferPool;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Rust-backed Kafka producer using batched direct ByteBuffer JNI transfers.
 * Java builds records; Rust owns framing, CRC32C, batching, sockets, retries, and backpressure.
 */
public final class RustKafkaProducer implements AutoCloseable {
    private static final int INITIAL_BUF_BYTES = 131_072;
    private static final int MAX_POOLED_BUF_BYTES = 4 * 1024 * 1024;
    private static final int POOL_SLOTS = 16;

    private final long handle;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final BoundedDirectBufferPool bufferPool =
            new BoundedDirectBufferPool(INITIAL_BUF_BYTES, MAX_POOLED_BUF_BYTES, POOL_SLOTS);

    private RustKafkaProducer(long handle) {
        this.handle = handle;
    }

    public static RustKafkaProducer open(KafkaConfig.ProducerConfig config) {
        Objects.requireNonNull(config, "config");
        NativeKafkaBridge.ensureLoaded();
        long handle = NativeKafkaBridge.nativeCreateProducer(config.toJson());
        if (handle <= 0) {
            throw new IllegalStateException("Failed to create Rust Kafka producer");
        }
        return new RustKafkaProducer(handle);
    }

    public static RustKafkaProducer fromProperties() {
        return open(KafkaConfig.ProducerConfig.fromProperties());
    }

    public long send(KafkaRecord record) {
        return sendBatch(List.of(record), false);
    }

    public long sendSync(KafkaRecord record) {
        return sendBatch(List.of(record), true);
    }

    public long sendBatch(List<KafkaRecord> records, boolean syncFlush) {
        Objects.requireNonNull(records, "records");
        if (records.isEmpty()) return 0L;
        ensureOpen();
        int needed = estimateBatchBytes(records);
        ByteBuffer buf = bufferPool.borrow(needed);
        try {
            buf.putInt(NativeKafkaBridge.PACKED_BATCH_MAGIC);
            buf.putInt(records.size());
            for (int i = 0; i < records.size(); i++) {
                KafkaRecord rec = records.get(i);
                BoundedDirectBufferPool.putU16Utf8(buf, rec.topic());
                buf.putInt(rec.partition());
                buf.putLong(rec.timestampMs());
                putNullableBytes(buf, rec.key());
                putNullableBytes(buf, rec.value());
                Map<String, byte[]> hdrs = rec.headers();
                buf.putShort((short) hdrs.size());
                if (!hdrs.isEmpty()) {
                    for (Map.Entry<String, byte[]> entry : hdrs.entrySet()) {
                        BoundedDirectBufferPool.putU16Utf8(buf, entry.getKey());
                        putNullableBytes(buf, entry.getValue());
                    }
                }
            }
            int len = buf.position();
            long sent = NativeKafkaBridge.nativeProduceBatch(handle, buf, len, syncFlush);
            if (sent < 0) {
                throw new IllegalStateException("Kafka produce batch failed");
            }
            return sent;
        } finally {
            bufferPool.release(buf);
        }
    }

    public void flush(long timeoutMs) {
        ensureOpen();
        int rc = NativeKafkaBridge.nativeFlushProducer(handle, timeoutMs);
        if (rc != 0) {
            throw new IllegalStateException("Kafka producer flush failed: rc=" + rc);
        }
    }

    public String metricsPrometheus() {
        if (closed.get()) return "";
        return NativeKafkaBridge.nativeMetricsPrometheus(handle);
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("RustKafkaProducer is closed");
        }
    }

    private static int estimateBatchBytes(List<KafkaRecord> records) {
        int total = 8;
        for (int i = 0; i < records.size(); i++) {
            KafkaRecord r = records.get(i);
            total += 2 + r.topic().length() * 3 + 4 + 8 + 4 + 4 + 2;
            if (r.key() != null) total += r.key().length;
            if (r.value() != null) total += r.value().length;
            Map<String, byte[]> hdrs = r.headers();
            if (!hdrs.isEmpty()) {
                for (Map.Entry<String, byte[]> e : hdrs.entrySet()) {
                    total += 2 + e.getKey().length() * 3 + 4 + (e.getValue() == null ? 0 : e.getValue().length);
                }
            }
        }
        return total;
    }

    private static void putNullableBytes(ByteBuffer buf, byte[] bytes) {
        if (bytes == null) {
            buf.putInt(-1);
        } else {
            buf.putInt(bytes.length);
            buf.put(bytes);
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            bufferPool.clear();
            NativeKafkaBridge.nativeCloseProducer(handle);
        }
    }
}
