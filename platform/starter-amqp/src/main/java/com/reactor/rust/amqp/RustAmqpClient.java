package com.reactor.rust.amqp;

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

/**
 * Pure-Rust-backed AMQP 0-9-1 client (RabbitMQ).
 * Rust owns sockets, framing, heartbeats, reconnects, topology restore, publisher confirms,
 * and prefetch buffering; Java submits/polls packed batches over JNI.
 */
public final class RustAmqpClient implements AutoCloseable {
    private static final int INITIAL_BUF_BYTES = 131_072;

    private final long handle;
    private final ByteBuffer pollBuffer;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ThreadLocal<ByteBuffer> pubScratch =
            ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(INITIAL_BUF_BYTES).order(ByteOrder.BIG_ENDIAN));

    private RustAmqpClient(long handle, int pollBufferBytes) {
        this.handle = handle;
        this.pollBuffer = ByteBuffer.allocateDirect(Math.max(pollBufferBytes, 65_536)).order(ByteOrder.BIG_ENDIAN);
    }

    public static RustAmqpClient connect(AmqpConfig config) {
        return connect(config, 262_144);
    }

    public static RustAmqpClient connect(AmqpConfig config, int pollBufferBytes) {
        Objects.requireNonNull(config, "config");
        NativeAmqpBridge.ensureLoaded();
        long handle = NativeAmqpBridge.nativeConnect(config.toJson());
        if (handle <= 0) {
            throw new IllegalStateException("Failed to connect Rust AMQP client");
        }
        return new RustAmqpClient(handle, pollBufferBytes);
    }

    public static RustAmqpClient fromProperties() {
        return connect(AmqpConfig.fromProperties());
    }

    public void declareTopology(AmqpConfig.Topology topology) {
        ensureOpen();
        int rc = NativeAmqpBridge.nativeDeclareTopology(handle, topology.toJson());
        if (rc != 0) throw new IllegalStateException("AMQP topology declaration failed: rc=" + rc);
    }

    public void startConsumer(AmqpConfig.ConsumerSpec spec) {
        ensureOpen();
        int rc = NativeAmqpBridge.nativeStartConsumer(handle, spec.toJson());
        if (rc != 0) throw new IllegalStateException("AMQP start consumer failed: rc=" + rc);
    }

    public long publish(AmqpMessage.Outbound message, boolean waitConfirm) {
        return publishBatch(List.of(message), waitConfirm);
    }

    public long publishBatch(List<AmqpMessage.Outbound> messages, boolean waitConfirm) {
        Objects.requireNonNull(messages, "messages");
        if (messages.isEmpty()) return 0L;
        ensureOpen();
        int needed = estimatePublishBytes(messages);
        ByteBuffer buf = pubScratch.get();
        if (buf.capacity() < needed) {
            buf = ByteBuffer.allocateDirect(Math.max(needed, buf.capacity() * 2)).order(ByteOrder.BIG_ENDIAN);
            pubScratch.set(buf);
        }
        buf.clear();
        buf.putInt(NativeAmqpBridge.PACKED_AMQP_MAGIC);
        buf.putInt(messages.size());
        for (AmqpMessage.Outbound m : messages) {
            putShortString(buf, m.exchange());
            putShortString(buf, m.routingKey());
            putShortString(buf, m.contentType());
            putShortString(buf, m.correlationId());
            putShortString(buf, m.messageId());
            buf.put((byte) (m.deliveryMode() & 0xFF));
            buf.putShort((short) m.headers().size());
            for (Map.Entry<String, String> h : m.headers().entrySet()) {
                putShortString(buf, h.getKey());
                byte[] vb = (h.getValue() == null ? "" : h.getValue()).getBytes(StandardCharsets.UTF_8);
                buf.putInt(vb.length);
                buf.put(vb);
            }
            buf.putInt(m.body().length);
            buf.put(m.body());
        }
        long sent = NativeAmqpBridge.nativePublishBatch(handle, buf, buf.position(), waitConfirm);
        if (sent < 0) throw new IllegalStateException("AMQP publish batch failed");
        return sent;
    }

    public synchronized List<AmqpMessage.Delivery> pollBatch(int maxMessages, long timeoutMs) {
        if (closed.get()) return Collections.emptyList();
        pollBuffer.clear();
        int written = NativeAmqpBridge.nativePollDeliveries(handle, pollBuffer, maxMessages, timeoutMs);
        if (written <= 0) return Collections.emptyList();
        return unpackDeliveries(pollBuffer, written);
    }

    public void ack(long deliveryTag) {
        ackBatch(new long[]{deliveryTag}, false);
    }

    public void ackBatch(long[] deliveryTags, boolean multiple) {
        if (deliveryTags == null || deliveryTags.length == 0 || closed.get()) return;
        int rc = NativeAmqpBridge.nativeAckBatch(handle, deliveryTags, multiple);
        if (rc != 0) throw new IllegalStateException("AMQP ack failed: rc=" + rc);
    }

    public void nackBatch(long[] deliveryTags, boolean requeue) {
        if (deliveryTags == null || deliveryTags.length == 0 || closed.get()) return;
        int rc = NativeAmqpBridge.nativeNackBatch(handle, deliveryTags, requeue);
        if (rc != 0) throw new IllegalStateException("AMQP nack failed: rc=" + rc);
    }

    public String metricsPrometheus() {
        if (closed.get()) return "";
        return NativeAmqpBridge.nativeMetricsPrometheus(handle);
    }

    private void ensureOpen() {
        if (closed.get()) throw new IllegalStateException("RustAmqpClient is closed");
    }

    private static int estimatePublishBytes(List<AmqpMessage.Outbound> msgs) {
        int total = 8;
        for (AmqpMessage.Outbound m : msgs) {
            total += 24 + len3(m.exchange()) + len3(m.routingKey()) + len3(m.contentType())
                    + len3(m.correlationId()) + len3(m.messageId()) + m.body().length;
            for (Map.Entry<String, String> h : m.headers().entrySet()) {
                total += 6 + len3(h.getKey()) + len3(h.getValue());
            }
        }
        return total;
    }

    private static int len3(String s) {
        return s == null ? 0 : s.length() * 3;
    }

    private static void putShortString(ByteBuffer buf, String s) {
        byte[] b = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        if (b.length > 255) throw new IllegalArgumentException("AMQP short string exceeds 255 bytes");
        buf.put((byte) b.length);
        buf.put(b);
    }

    private static List<AmqpMessage.Delivery> unpackDeliveries(ByteBuffer buf, int written) {
        buf.position(0).limit(written);
        int magic = buf.getInt();
        if (magic != NativeAmqpBridge.PACKED_AMQP_MAGIC) {
            throw new IllegalStateException("Unexpected packed AMQP magic: " + Integer.toHexString(magic));
        }
        int count = buf.getInt();
        List<AmqpMessage.Delivery> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long tag = buf.getLong();
            boolean redelivered = buf.get() != 0;
            String exchange = readShortString(buf);
            String rk = readShortString(buf);
            String ct = readShortString(buf);
            String cid = readShortString(buf);
            String mid = readShortString(buf);
            int dm = buf.get() & 0xFF;
            int hcount = buf.getShort() & 0xFFFF;
            Map<String, String> hdrs = hcount == 0 ? Collections.emptyMap() : new LinkedHashMap<>(hcount);
            for (int h = 0; h < hcount; h++) {
                String k = readShortString(buf);
                int vlen = buf.getInt();
                byte[] vb = new byte[vlen];
                buf.get(vb);
                hdrs.put(k, new String(vb, StandardCharsets.UTF_8));
            }
            int blen = buf.getInt();
            byte[] body = new byte[blen];
            buf.get(body);
            out.add(new AmqpMessage.Delivery(tag, redelivered, exchange, rk, ct, cid, mid, dm, hdrs, body));
        }
        return out;
    }

    private static String readShortString(ByteBuffer buf) {
        int len = buf.get() & 0xFF;
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            NativeAmqpBridge.nativeClose(handle);
        }
    }
}
