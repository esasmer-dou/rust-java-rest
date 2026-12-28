package com.reactor.rust.amqp;

import com.reactor.rust.util.BoundedDirectBufferPool;
import com.reactor.rust.util.Utf8ByteStringCache;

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
 * Pure-Rust-backed AMQP 0-9-1 client (RabbitMQ) using a Virtual-Thread-safe bounded
 * direct buffer pool, zero-intermediate-copy wire encoding, fire-and-forget acks,
 * and metadata string caching over JNI (K-001).
 */
public final class RustAmqpClient implements AutoCloseable {
    private final long handle;
    private final ByteBuffer pollBuffer;
    private final Utf8ByteStringCache metaCache = new Utf8ByteStringCache();
    private final BoundedDirectBufferPool pubPool =
            new BoundedDirectBufferPool(131_072, 262_144, 16);
    private final AtomicBoolean closed = new AtomicBoolean(false);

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
        ByteBuffer buf = pubPool.borrow(needed);
        try {
            buf.putInt(NativeAmqpBridge.PACKED_AMQP_MAGIC);
            buf.putInt(messages.size());
            for (AmqpMessage.Outbound m : messages) {
                BoundedDirectBufferPool.putShortUtf8(buf, m.exchange());
                BoundedDirectBufferPool.putShortUtf8(buf, m.routingKey());
                BoundedDirectBufferPool.putShortUtf8(buf, m.contentType());
                BoundedDirectBufferPool.putShortUtf8(buf, m.correlationId());
                BoundedDirectBufferPool.putShortUtf8(buf, m.messageId());
                buf.put((byte) (m.deliveryMode() & 0xFF));
                Map<String, String> hdrs = m.headers();
                buf.putShort((short) hdrs.size());
                if (!hdrs.isEmpty()) {
                    for (Map.Entry<String, String> h : hdrs.entrySet()) {
                        BoundedDirectBufferPool.putShortUtf8(buf, h.getKey());
                        int vlenPos = buf.position();
                        buf.putInt(0);
                        int vlen = BoundedDirectBufferPool.putUtf8Bytes(buf, h.getValue());
                        buf.putInt(vlenPos, vlen);
                    }
                }
                byte[] body = m.body();
                buf.putInt(body.length);
                buf.put(body);
            }
            long sent = NativeAmqpBridge.nativePublishBatch(handle, buf, buf.position(), waitConfirm);
            if (sent < 0) throw new IllegalStateException("AMQP publish batch failed");
            return sent;
        } finally {
            pubPool.release(buf);
        }
    }

    public synchronized List<AmqpMessage.Delivery> pollBatch(int maxMessages, long timeoutMs) {
        if (closed.get()) return Collections.emptyList();
        pollBuffer.clear();
        int written = NativeAmqpBridge.nativePollDeliveries(handle, pollBuffer, maxMessages, timeoutMs);
        if (written <= 0) return Collections.emptyList();
        return unpackDeliveries(pollBuffer, written);
    }

    public void ack(long deliveryTag) {
        ack(deliveryTag, false);
    }

    public void ack(long deliveryTag, boolean multiple) {
        if (closed.get()) return;
        int rc = NativeAmqpBridge.nativeAckSingle(handle, deliveryTag, multiple);
        if (rc != 0) throw new IllegalStateException("AMQP ack failed: rc=" + rc);
    }

    public void ackBatch(long[] deliveryTags, boolean multiple) {
        if (deliveryTags == null || deliveryTags.length == 0 || closed.get()) return;
        int rc = deliveryTags.length == 1
                ? NativeAmqpBridge.nativeAckSingle(handle, deliveryTags[0], multiple)
                : NativeAmqpBridge.nativeAckBatch(handle, deliveryTags, multiple);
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

    private List<AmqpMessage.Delivery> unpackDeliveries(ByteBuffer buf, int written) {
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
            String exchange = metaCache.readU8String(buf);
            String rk = metaCache.readU8String(buf);
            String ct = metaCache.readU8String(buf);
            String cid = readShortString(buf);
            String mid = readShortString(buf);
            int dm = buf.get() & 0xFF;
            int hcount = buf.getShort() & 0xFFFF;
            Map<String, String> hdrs = hcount == 0 ? Collections.emptyMap() : new LinkedHashMap<>(hcount);
            for (int h = 0; h < hcount; h++) {
                String k = metaCache.readU8String(buf);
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
        if (len == 0) return "";
        byte[] b = new byte[len];
        buf.get(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            pubPool.clear();
            NativeAmqpBridge.nativeClose(handle);
        }
    }
}
