package com.reactor.rust.amqp;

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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class AmqpStarterTest {

    @Test
    void amqpConfigAndTopologySerializeCleanly() {
        AmqpConfig cfg = AmqpConfig.defaults("rabbit.internal", 5672);
        assertTrue(cfg.toJson().contains("\"host\":\"rabbit.internal\""));
        assertTrue(cfg.toJson().contains("\"publisher_confirms\":true"));
        AmqpConfig.Topology topo = new AmqpConfig.Topology(
                "events", "topic", "orders.q", "orders.*", true, false, "events.dlx", "orders.dlq");
        assertTrue(topo.toJson().contains("\"dead_letter_exchange\":\"events.dlx\""));
    }

    @Test
    void fullJniPublishConfirmConsumeAndAckAgainstWireBroker() throws Exception {
        String libPath = System.getProperty("rust.amqp.lib.path");
        assumeTrue(libPath != null && Files.isRegularFile(Path.of(libPath)),
                "Skipping native JNI test without -Drust.amqp.lib.path");

        try (EmbeddedAmqpWireBroker broker = new EmbeddedAmqpWireBroker()) {
            broker.start();
            AmqpConfig cfg = AmqpConfig.defaults("127.0.0.1", broker.port());
            try (RustAmqpClient client = RustAmqpClient.connect(cfg)) {
                client.declareTopology(new AmqpConfig.Topology(
                        "events", "direct", "orders.q", "orders.q", true, false, "events.dlx", "orders.dlq"));
                client.startConsumer(new AmqpConfig.ConsumerSpec("orders.q", "c1", 64, false));

                List<AmqpMessage.Outbound> msgs = new ArrayList<>();
                for (int i = 0; i < 24; i++) {
                    msgs.add(new AmqpMessage.Outbound(
                            "events", "orders.q", "application/json", "corr-" + i, "msg-" + i, 2,
                            Map.of("x-idx", Integer.toString(i)),
                            ("{\"id\":" + i + "}").getBytes(StandardCharsets.UTF_8)));
                }
                assertEquals(24L, client.publishBatch(msgs, true));

                List<AmqpMessage.Delivery> received = new ArrayList<>();
                long deadline = System.currentTimeMillis() + 5_000L;
                while (received.size() < 24 && System.currentTimeMillis() < deadline) {
                    received.addAll(client.pollBatch(64, 200L));
                }
                assertEquals(24, received.size());
                long[] tags = received.stream().mapToLong(AmqpMessage.Delivery::deliveryTag).toArray();
                client.ackBatch(tags, false);

                long ackDeadline = System.currentTimeMillis() + 2_000L;
                String prom = client.metricsPrometheus();
                while (!prom.contains("reactor_amqp_acked_messages_total 24")
                        && System.currentTimeMillis() < ackDeadline) {
                    Thread.sleep(5L);
                    prom = client.metricsPrometheus();
                }
                assertTrue(prom.contains("reactor_amqp_published_messages_total 24"));
                assertTrue(prom.contains("reactor_amqp_confirmed_messages_total 24"));
                assertTrue(prom.contains("reactor_amqp_acked_messages_total 24"));
            }
        }
    }

    static final class EmbeddedAmqpWireBroker implements AutoCloseable {
        private final ServerSocket server;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final AtomicBoolean running = new AtomicBoolean(true);

        EmbeddedAmqpWireBroker() throws IOException {
            this.server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        }

        int port() { return server.getLocalPort(); }

        void start() {
            pool.submit(() -> {
                while (running.get()) {
                    try {
                        Socket s = server.accept();
                        s.setTcpNoDelay(true);
                        pool.submit(() -> handle(s));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });
        }

        private void handle(Socket s) {
            try (Socket sock = s;
                 DataInputStream in = new DataInputStream(sock.getInputStream());
                 DataOutputStream out = new DataOutputStream(sock.getOutputStream())) {
                byte[] proto = in.readNBytes(8);
                if (proto.length < 8) return;
                // Connection.Start
                ByteArrayOutputStream startArgs = new ByteArrayOutputStream();
                DataOutputStream sw = new DataOutputStream(startArgs);
                sw.writeByte(0); sw.writeByte(9); sw.writeInt(0);
                writeLongBytes(sw, "PLAIN".getBytes(StandardCharsets.UTF_8));
                writeLongBytes(sw, "en_US".getBytes(StandardCharsets.UTF_8));
                sendMethod(out, 0, 10, 10, startArgs.toByteArray());

                long pubSeq = 0;
                long delSeq = 0;
                String ctag = "c1";
                String pendingEx = "";
                String pendingRk = "";
                byte[] pendingHeaderPayload = null;
                long pendingBodyLen = 0;
                ByteArrayOutputStream pendingBody = new ByteArrayOutputStream();

                while (running.get()) {
                    int ftype;
                    try { ftype = in.readUnsignedByte(); } catch (EOFException eof) { break; }
                    int ch = in.readUnsignedShort();
                    int size = in.readInt();
                    byte[] payload = in.readNBytes(size);
                    int end = in.readUnsignedByte();
                    if (end != 0xCE) break;

                    if (ftype == 8) {
                        sendFrame(out, 8, 0, new byte[0]);
                    } else if (ftype == 1) {
                        DataInputStream mr = new DataInputStream(new java.io.ByteArrayInputStream(payload));
                        int cid = mr.readUnsignedShort();
                        int mid = mr.readUnsignedShort();
                        if (cid == 10 && mid == 11) { // StartOk -> Tune
                            ByteArrayOutputStream ta = new ByteArrayOutputStream();
                            DataOutputStream tw = new DataOutputStream(ta);
                            tw.writeShort(2047); tw.writeInt(131_072); tw.writeShort(30);
                            sendMethod(out, 0, 10, 30, ta.toByteArray());
                        } else if (cid == 10 && mid == 40) { // Open -> OpenOk
                            sendMethod(out, 0, 10, 41, new byte[]{0});
                        } else if (cid == 20 && mid == 10) { // Channel.Open -> OpenOk
                            sendMethod(out, ch, 20, 11, new byte[]{0, 0, 0, 0});
                        } else if (cid == 85 && mid == 10) { // Confirm.Select -> SelectOk
                            sendMethod(out, ch, 85, 11, new byte[0]);
                        } else if (cid == 40 && mid == 10) { // Exchange.Declare -> Ok
                            sendMethod(out, ch, 40, 11, new byte[0]);
                        } else if (cid == 50 && mid == 10) { // Queue.Declare -> Ok
                            mr.readUnsignedShort();
                            String q = readShortStr(mr);
                            ByteArrayOutputStream qa = new ByteArrayOutputStream();
                            DataOutputStream qw = new DataOutputStream(qa);
                            writeShortStr(qw, q); qw.writeInt(0); qw.writeInt(0);
                            sendMethod(out, ch, 50, 11, qa.toByteArray());
                        } else if (cid == 50 && mid == 20) { // Queue.Bind -> Ok
                            sendMethod(out, ch, 50, 21, new byte[0]);
                        } else if (cid == 60 && mid == 10) { // Basic.Qos -> Ok
                            sendMethod(out, ch, 60, 11, new byte[0]);
                        } else if (cid == 60 && mid == 20) { // Basic.Consume -> Ok
                            mr.readUnsignedShort(); readShortStr(mr);
                            ctag = readShortStr(mr);
                            ByteArrayOutputStream ca = new ByteArrayOutputStream();
                            writeShortStr(new DataOutputStream(ca), ctag);
                            sendMethod(out, ch, 60, 21, ca.toByteArray());
                        } else if (cid == 60 && mid == 40) { // Basic.Publish
                            mr.readUnsignedShort();
                            pendingEx = readShortStr(mr);
                            pendingRk = readShortStr(mr);
                            pendingBody.reset();
                        } else if (cid == 10 && mid == 50) {
                            break;
                        }
                    } else if (ftype == 2) {
                        pendingHeaderPayload = payload;
                        DataInputStream hr = new DataInputStream(new java.io.ByteArrayInputStream(payload));
                        hr.readUnsignedShort(); hr.readUnsignedShort();
                        pendingBodyLen = hr.readLong();
                    } else if (ftype == 3) {
                        pendingBody.write(payload);
                        if (pendingBody.size() >= pendingBodyLen) {
                            pubSeq++;
                            ByteArrayOutputStream ack = new ByteArrayOutputStream();
                            DataOutputStream aw = new DataOutputStream(ack);
                            aw.writeLong(pubSeq); aw.writeByte(0);
                            sendMethod(out, ch, 60, 80, ack.toByteArray());

                            delSeq++;
                            ByteArrayOutputStream del = new ByteArrayOutputStream();
                            DataOutputStream dw = new DataOutputStream(del);
                            writeShortStr(dw, ctag);
                            dw.writeLong(delSeq);
                            dw.writeByte(0);
                            writeShortStr(dw, pendingEx);
                            writeShortStr(dw, pendingRk);
                            sendMethod(out, 2, 60, 60, del.toByteArray());
                            sendFrame(out, 2, 2, pendingHeaderPayload);
                            sendFrame(out, 3, 2, pendingBody.toByteArray());
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }

        private static void sendMethod(DataOutputStream out, int ch, int cid, int mid, byte[] args) throws IOException {
            ByteArrayOutputStream p = new ByteArrayOutputStream(4 + args.length);
            DataOutputStream pw = new DataOutputStream(p);
            pw.writeShort(cid); pw.writeShort(mid); pw.write(args);
            sendFrame(out, 1, ch, p.toByteArray());
        }

        private static void sendFrame(DataOutputStream out, int ftype, int ch, byte[] payload) throws IOException {
            out.writeByte(ftype); out.writeShort(ch); out.writeInt(payload.length);
            out.write(payload); out.writeByte(0xCE); out.flush();
        }

        private static String readShortStr(DataInputStream in) throws IOException {
            int len = in.readUnsignedByte();
            return new String(in.readNBytes(len), StandardCharsets.UTF_8);
        }

        private static void writeShortStr(DataOutputStream out, String s) throws IOException {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            out.writeByte(b.length); out.write(b);
        }

        private static void writeLongBytes(DataOutputStream out, byte[] b) throws IOException {
            out.writeInt(b.length); out.write(b);
        }

        @Override
        public void close() throws IOException {
            running.set(false);
            server.close();
            pool.shutdownNow();
        }
    }
}
