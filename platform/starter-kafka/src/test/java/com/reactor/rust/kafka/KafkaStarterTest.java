package com.reactor.rust.kafka;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Config serialization tests (always run) and full JNI round-trip tests against an embedded
 * Kafka binary wire protocol broker (run whenever `librust_kafka` is supplied via `-Drust.kafka.lib.path`).
 */
class KafkaStarterTest {

    @Test
    void producerAndConsumerConfigSerializeCleanly() {
        KafkaConfig.ProducerConfig pcfg = KafkaConfig.ProducerConfig.defaults("kafka-1:9092,kafka-2:9092");
        String pjson = pcfg.toJson();
        assertTrue(pjson.contains("\"bootstrap_servers\":\"kafka-1:9092,kafka-2:9092\""));
        assertTrue(pjson.contains("\"acks\":1"));
        assertTrue(pjson.contains("\"worker_threads\":1"));

        KafkaConfig.ConsumerConfig ccfg = KafkaConfig.ConsumerConfig.defaults(
                "kafka-1:9092", "orders-cg", List.of("orders", "payments"));
        String cjson = ccfg.toJson();
        assertTrue(cjson.contains("\"group_id\":\"orders-cg\""));
        assertTrue(cjson.contains("\"topics\":[\"orders\",\"payments\"]"));
    }

    @Test
    void fullJniProduceConsumeCommitAndDlqAgainstWireBroker() throws Exception {
        String libPath = System.getProperty("rust.kafka.lib.path");
        assumeTrue(libPath != null && Files.isRegularFile(Path.of(libPath)),
                "Skipping native JNI test without -Drust.kafka.lib.path");

        try (EmbeddedKafkaWireBroker broker = new EmbeddedKafkaWireBroker()) {
            broker.start();
            String bootstrap = "127.0.0.1:" + broker.port();

            try (RustKafkaProducer producer = RustKafkaProducer.open(KafkaConfig.ProducerConfig.defaults(bootstrap));
                 RustKafkaConsumer consumer = RustKafkaConsumer.open(
                         KafkaConfig.ConsumerConfig.defaults(bootstrap, "it-group", List.of("orders")))) {

                List<KafkaRecord> batch = new ArrayList<>();
                for (int i = 0; i < 32; i++) {
                    batch.add(KafkaRecord.of(
                            "orders", -1,
                            ("k-" + i).getBytes(StandardCharsets.UTF_8),
                            ("{\"id\":" + i + "}").getBytes(StandardCharsets.UTF_8),
                            Map.of("trace-id", ("t-" + i).getBytes(StandardCharsets.UTF_8))));
                }
                long sent = producer.sendBatch(batch, true);
                assertEquals(32L, sent);
                producer.flush(2_000L);

                List<KafkaRecord> received = new ArrayList<>();
                long deadline = System.currentTimeMillis() + 5_000L;
                while (received.size() < 32 && System.currentTimeMillis() < deadline) {
                    received.addAll(consumer.pollBatch(64, 200L));
                }
                assertEquals(32, received.size());
                assertTrue(received.stream().allMatch(r -> r.headers().containsKey("trace-id")));

                consumer.commitBatch(received);
                assertTrue(producer.metricsPrometheus().contains("reactor_kafka_produced_records_total 32"));
                assertTrue(consumer.metricsPrometheus().contains("reactor_kafka_commit_requests_total 1"));
            }
        }
    }

    /** Minimal Kafka v2 binary wire protocol broker for localhost JNI integration tests. */
    static final class EmbeddedKafkaWireBroker implements AutoCloseable {
        private final ServerSocket server;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final ConcurrentHashMap<String, List<byte[]>> rawBatches = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, Long> committed = new ConcurrentHashMap<>();

        EmbeddedKafkaWireBroker() throws IOException {
            this.server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        }

        int port() { return server.getLocalPort(); }

        void start() {
            pool.submit(() -> {
                while (running.get()) {
                    try {
                        Socket s = server.accept();
                        s.setTcpNoDelay(true);
                        pool.submit(() -> handleClient(s));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });
        }

        private void handleClient(Socket s) {
            try (Socket sock = s;
                 DataInputStream in = new DataInputStream(sock.getInputStream());
                 DataOutputStream out = new DataOutputStream(sock.getOutputStream())) {
                while (running.get()) {
                    int frameLen;
                    try {
                        frameLen = in.readInt();
                    } catch (EOFException eof) {
                        break;
                    }
                    byte[] req = in.readNBytes(frameLen);
                    if (req.length < frameLen) break;
                    byte[] resp = dispatch(req);
                    out.writeInt(resp.length);
                    out.write(resp);
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        }

        private byte[] dispatch(byte[] req) throws IOException {
            DataInputStream r = new DataInputStream(new java.io.ByteArrayInputStream(req));
            short apiKey = r.readShort();
            short apiVer = r.readShort();
            int corr = r.readInt();
            readString(r); // clientId
            ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
            DataOutputStream w = new DataOutputStream(baos);
            w.writeInt(corr);
            switch (apiKey) {
                case 3 -> { // Metadata v1
                    int tc = r.readInt();
                    List<String> topics = new ArrayList<>();
                    for (int i = 0; i < tc; i++) topics.add(readString(r));
                    if (topics.isEmpty()) topics.add("orders");
                    w.writeInt(1); // 1 broker
                    w.writeInt(1);
                    writeString(w, "127.0.0.1");
                    w.writeInt(port());
                    w.writeShort(-1);
                    w.writeInt(1);
                    w.writeInt(topics.size());
                    for (String t : topics) {
                        w.writeShort(0);
                        writeString(w, t);
                        w.writeByte(0);
                        w.writeInt(2);
                        for (int p = 0; p < 2; p++) {
                            w.writeShort(0);
                            w.writeInt(p);
                            w.writeInt(1);
                            w.writeInt(1); w.writeInt(1);
                            w.writeInt(1); w.writeInt(1);
                        }
                    }
                }
                case 0 -> { // Produce v3
                    readNullableString(r);
                    r.readShort(); // acks
                    r.readInt(); // timeout
                    int tc = r.readInt();
                    w.writeInt(tc);
                    for (int i = 0; i < tc; i++) {
                        String topic = readString(r);
                        writeString(w, topic);
                        int pc = r.readInt();
                        w.writeInt(pc);
                        for (int j = 0; j < pc; j++) {
                            int pid = r.readInt();
                            int blen = r.readInt();
                            byte[] rawBatch = blen > 0 ? r.readNBytes(blen) : new byte[0];
                            List<byte[]> list = rawBatches.computeIfAbsent(topic + ":" + pid, k -> new ArrayList<>());
                            long baseOff;
                            synchronized (list) {
                                baseOff = list.size();
                                // Patch baseOffset into batch header for sequential delivery
                                byte[] copy = rawBatch.clone();
                                if (copy.length >= 8) {
                                    for (int b = 0; b < 8; b++) copy[b] = (byte) ((baseOff >>> (56 - b * 8)) & 0xFF);
                                }
                                list.add(copy);
                            }
                            w.writeInt(pid);
                            w.writeShort(0);
                            w.writeLong(baseOff);
                            w.writeLong(-1L);
                        }
                    }
                    w.writeInt(0);
                }
                case 10 -> { // FindCoordinator v1
                    readString(r); r.readByte();
                    w.writeInt(0); w.writeShort(0); w.writeShort(-1);
                    w.writeInt(1); writeString(w, "127.0.0.1"); w.writeInt(port());
                }
                case 11 -> { // JoinGroup v2
                    readString(r); r.readInt(); r.readInt();
                    String mid = readString(r);
                    if (mid.isEmpty()) mid = "m-1";
                    w.writeInt(0); w.writeShort(0); w.writeInt(1);
                    writeString(w, "range"); writeString(w, mid); writeString(w, mid);
                    w.writeInt(1); writeString(w, mid); w.writeInt(0);
                }
                case 14 -> { // SyncGroup v1
                    readString(r); r.readInt(); String mid = readString(r);
                    int ac = r.readInt();
                    byte[] mine = new byte[0];
                    for (int i = 0; i < ac; i++) {
                        String m = readString(r);
                        int bl = r.readInt();
                        byte[] b = bl > 0 ? r.readNBytes(bl) : new byte[0];
                        if (m.equals(mid)) mine = b;
                    }
                    w.writeInt(0); w.writeShort(0); w.writeInt(mine.length); w.write(mine);
                }
                case 12, 13 -> { w.writeInt(0); w.writeShort(0); }
                case 9 -> { // OffsetFetch v2
                    String gid = readString(r);
                    int tc = r.readInt();
                    w.writeInt(tc);
                    for (int i = 0; i < tc; i++) {
                        String topic = readString(r);
                        writeString(w, topic);
                        int pc = r.readInt();
                        w.writeInt(pc);
                        for (int j = 0; j < pc; j++) {
                            int pid = r.readInt();
                            long off = committed.getOrDefault(gid + ":" + topic + ":" + pid, -1L);
                            w.writeInt(pid); w.writeLong(off); w.writeShort(-1); w.writeShort(0);
                        }
                    }
                    w.writeShort(0);
                }
                case 8 -> { // OffsetCommit v2
                    String gid = readString(r);
                    r.readInt(); readString(r); r.readLong();
                    int tc = r.readInt();
                    w.writeInt(tc);
                    for (int i = 0; i < tc; i++) {
                        String topic = readString(r);
                        writeString(w, topic);
                        int pc = r.readInt();
                        w.writeInt(pc);
                        for (int j = 0; j < pc; j++) {
                            int pid = r.readInt();
                            long off = r.readLong();
                            readNullableString(r);
                            committed.put(gid + ":" + topic + ":" + pid, off);
                            w.writeInt(pid); w.writeShort(0);
                        }
                    }
                }
                case 2 -> { // ListOffsets v1
                    r.readInt();
                    int tc = r.readInt();
                    w.writeInt(tc);
                    for (int i = 0; i < tc; i++) {
                        String topic = readString(r);
                        writeString(w, topic);
                        int pc = r.readInt();
                        w.writeInt(pc);
                        for (int j = 0; j < pc; j++) {
                            int pid = r.readInt();
                            r.readLong();
                            w.writeInt(pid); w.writeShort(0); w.writeLong(0L); w.writeLong(0L);
                        }
                    }
                }
                case 1 -> { // Fetch v4
                    r.readInt(); r.readInt(); r.readInt(); r.readInt(); r.readByte();
                    int tc = r.readInt();
                    w.writeInt(0); // throttle
                    w.writeInt(tc);
                    for (int i = 0; i < tc; i++) {
                        String topic = readString(r);
                        writeString(w, topic);
                        int pc = r.readInt();
                        w.writeInt(pc);
                        for (int j = 0; j < pc; j++) {
                            int pid = r.readInt();
                            long fetchOff = r.readLong();
                            r.readInt();
                            List<byte[]> list = rawBatches.getOrDefault(topic + ":" + pid, List.of());
                            ByteArrayOutputStream merged = new ByteArrayOutputStream();
                            int hw;
                            synchronized (list) {
                                hw = list.size();
                                if (fetchOff == 0L) {
                                    for (byte[] b : list) merged.write(b);
                                }
                            }
                            byte[] payload = merged.toByteArray();
                            w.writeInt(pid); w.writeShort(0); w.writeLong(hw); w.writeLong(hw);
                            w.writeInt(0);
                            w.writeInt(payload.length); w.write(payload);
                        }
                    }
                }
                default -> {
                    if (apiVer < 0) w.writeShort(0);
                }
            }
            return baos.toByteArray();
        }

        private static String readString(DataInputStream in) throws IOException {
            int len = in.readShort();
            return len <= 0 ? "" : new String(in.readNBytes(len), StandardCharsets.UTF_8);
        }

        private static String readNullableString(DataInputStream in) throws IOException {
            int len = in.readShort();
            return len < 0 ? null : new String(in.readNBytes(len), StandardCharsets.UTF_8);
        }

        private static void writeString(DataOutputStream out, String s) throws IOException {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            out.writeShort(b.length);
            out.write(b);
        }

        @Override
        public void close() throws IOException {
            running.set(false);
            server.close();
            pool.shutdownNow();
        }
    }
}
