package com.reactor.rust.kafka;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Pure-Rust-backed Kafka consumer. Rust runs consumer-group coordination, heartbeats,
 * fetch prefetching, and bounded ring backpressure; Java polls packed batches into a reusable
 * direct ByteBuffer and executes business logic.
 */
public final class RustKafkaConsumer implements AutoCloseable {
    private static final int DEFAULT_POLL_BUF_BYTES = 262_144;

    private final long handle;
    private final ByteBuffer pollBuffer;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private RustKafkaConsumer(long handle, int pollBufferBytes) {
        this.handle = handle;
        this.pollBuffer = ByteBuffer.allocateDirect(Math.max(pollBufferBytes, 65_536)).order(ByteOrder.BIG_ENDIAN);
    }

    public static RustKafkaConsumer open(KafkaConfig.ConsumerConfig config) {
        return open(config, DEFAULT_POLL_BUF_BYTES);
    }

    public static RustKafkaConsumer open(KafkaConfig.ConsumerConfig config, int pollBufferBytes) {
        Objects.requireNonNull(config, "config");
        NativeKafkaBridge.ensureLoaded();
        long handle = NativeKafkaBridge.nativeCreateConsumer(config.toJson());
        if (handle <= 0) {
            throw new IllegalStateException("Failed to create Rust Kafka consumer");
        }
        return new RustKafkaConsumer(handle, pollBufferBytes);
    }

    public static RustKafkaConsumer fromProperties() {
        return open(KafkaConfig.ConsumerConfig.fromProperties());
    }

    public synchronized List<KafkaRecord> pollBatch(int maxRecords, long timeoutMs) {
        if (closed.get()) return Collections.emptyList();
        pollBuffer.clear();
        int written = NativeKafkaBridge.nativePollBatch(handle, pollBuffer, maxRecords, timeoutMs);
        if (written <= 0) return Collections.emptyList();
        return unpackBatch(pollBuffer, written);
    }

    public void commitOffsets(Map<TopicPartition, Long> nextOffsets) {
        Objects.requireNonNull(nextOffsets, "nextOffsets");
        if (nextOffsets.isEmpty() || closed.get()) return;
        byte[] packed = packOffsets(nextOffsets);
        int rc = NativeKafkaBridge.nativeCommitOffsets(handle, packed);
        if (rc != 0) {
            throw new IllegalStateException("Kafka offset commit failed: rc=" + rc);
        }
    }

    public void commitBatch(List<KafkaRecord> processed) {
        if (processed == null || processed.isEmpty()) return;
        Map<TopicPartition, Long> next = new LinkedHashMap<>();
        for (KafkaRecord rec : processed) {
            TopicPartition tp = new TopicPartition(rec.topic(), rec.partition());
            long candidate = rec.offset() + 1L;
            next.merge(tp, candidate, Math::max);
        }
        commitOffsets(next);
    }

    public void pause() {
        if (!closed.get()) NativeKafkaBridge.nativePauseConsumer(handle, true);
    }

    public void resume() {
        if (!closed.get()) NativeKafkaBridge.nativePauseConsumer(handle, false);
    }

    /** Runs a bounded poll-process-commit loop until closed, routing failed records to an optional DLQ. */
    public void runLoop(int maxBatchRecords, long pollTimeoutMs, Consumer<KafkaRecord> handler,
                        RustKafkaProducer dlqProducer, String dlqTopic) {
        Objects.requireNonNull(handler, "handler");
        while (!closed.get() && !Thread.currentThread().isInterrupted()) {
            List<KafkaRecord> batch = pollBatch(maxBatchRecords, pollTimeoutMs);
            if (batch.isEmpty()) continue;
            for (KafkaRecord rec : batch) {
                try {
                    handler.accept(rec);
                } catch (RuntimeException failure) {
                    if (dlqProducer != null && dlqTopic != null && !dlqTopic.isBlank()) {
                        Map<String, byte[]> dlqHeaders = new LinkedHashMap<>(rec.headers());
                        dlqHeaders.put("x-dlq-original-topic", rec.topic().getBytes(StandardCharsets.UTF_8));
                        dlqHeaders.put("x-dlq-original-partition", Integer.toString(rec.partition()).getBytes(StandardCharsets.UTF_8));
                        dlqHeaders.put("x-dlq-original-offset", Long.toString(rec.offset()).getBytes(StandardCharsets.UTF_8));
                        String msg = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
                        dlqHeaders.put("x-dlq-error", msg.getBytes(StandardCharsets.UTF_8));
                        dlqProducer.sendSync(KafkaRecord.of(dlqTopic, -1, rec.key(), rec.value(), dlqHeaders));
                    } else {
                        throw failure;
                    }
                }
            }
            commitBatch(batch);
        }
    }

    public String metricsPrometheus() {
        if (closed.get()) return "";
        return NativeKafkaBridge.nativeMetricsPrometheus(handle);
    }

    public record TopicPartition(String topic, int partition) {}

    private static List<KafkaRecord> unpackBatch(ByteBuffer buf, int written) {
        buf.position(0).limit(written);
        int magic = buf.getInt();
        if (magic != NativeKafkaBridge.PACKED_BATCH_MAGIC) {
            throw new IllegalStateException("Unexpected packed Kafka batch magic: " + Integer.toHexString(magic));
        }
        int count = buf.getInt();
        List<KafkaRecord> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String topic = readShortString(buf);
            int partition = buf.getInt();
            long offset = buf.getLong();
            long ts = buf.getLong();
            byte[] key = readNullableBytes(buf);
            byte[] value = readNullableBytes(buf);
            int hdrCount = buf.getShort() & 0xFFFF;
            Map<String, byte[]> headers = hdrCount == 0 ? Collections.emptyMap() : new LinkedHashMap<>(hdrCount);
            for (int h = 0; h < hdrCount; h++) {
                String hk = readShortString(buf);
                byte[] hv = readNullableBytes(buf);
                headers.put(hk, hv == null ? new byte[0] : hv);
            }
            out.add(new KafkaRecord(topic, partition, offset, ts, key, value, headers));
        }
        return out;
    }

    private static String readShortString(ByteBuffer buf) {
        int len = buf.getShort() & 0xFFFF;
        byte[] bytes = new byte[len];
        buf.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static byte[] readNullableBytes(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0) return null;
        byte[] bytes = new byte[len];
        buf.get(bytes);
        return bytes;
    }

    private static byte[] packOffsets(Map<TopicPartition, Long> offsets) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(offsets.size() * 32 + 4);
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeInt(offsets.size());
            for (Map.Entry<TopicPartition, Long> e : offsets.entrySet()) {
                byte[] tb = e.getKey().topic().getBytes(StandardCharsets.UTF_8);
                dos.writeShort(tb.length);
                dos.write(tb);
                dos.writeInt(e.getKey().partition());
                dos.writeLong(e.getValue());
            }
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to pack offsets", e);
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            NativeKafkaBridge.nativeCloseConsumer(handle);
        }
    }
}
