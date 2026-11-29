package com.reactor.rust.json;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.reactor.rust.json.NativeJsonPlan.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeJsonPlanTest {
    private static NativeJsonPlan.Field field(String name, NativeJsonPlan.Kind kind) {
        return new NativeJsonPlan.Field(name, kind);
    }

    @Test
    void tuplePacketMatchesBuilderAndReturnsEveryLeaseIncludingNestedAndFailedCalls() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG),
                field("a", STRING), field("b", STRING), field("c", STRING)},
                1, (id, in, length, out, offset, limit) -> 2);
        String[] strings = {"\u0130pek\ud83d\ude80\u0000", null, ""};
        var expected = new AtomicReference<byte[]>();
        plan.withPacket(values -> values.putLong(Long.MIN_VALUE).putStrings(strings),
                (id, packet, length) -> {
                    byte[] bytes = new byte[length];
                    packet.get(0, bytes);
                    expected.set(bytes);
                });
        AtomicInteger calls = new AtomicInteger();
        plan.withPacket(Long.MIN_VALUE, strings, (id, packet, length) -> {
            calls.incrementAndGet();
            assertTrue(packet.isReadOnly());
            assertTrue(packet.isDirect());
            assertEquals(ByteOrder.LITTLE_ENDIAN, packet.order());
            assertEquals(length, packet.capacity());
            assertEquals(length, packet.limit());
            assertEquals(0, packet.position());
            byte[] bytes = new byte[length];
            packet.get(0, bytes);
            assertArrayEquals(expected.get(), bytes);
            assertEquals(1, NativeJsonPlan.inFlightPackets());
            plan.withPacket(7, strings, (nestedId, nested, nestedLength) -> {
                assertNotSame(packet, nested);
                assertEquals(2, NativeJsonPlan.inFlightPackets());
                assertEquals(7, nested.getLong(3));
            });
            assertEquals(Long.MIN_VALUE, packet.getLong(3));
        });
        assertEquals(1, calls.get());
        assertThrows(IllegalStateException.class, () -> plan.withPacket(1, strings,
                (id, packet, length) -> { throw new IllegalStateException("consumer failed"); }));
        assertEquals(0, NativeJsonPlan.inFlightPackets());
        strings[0] = "next row";
        plan.withPacket(Long.MAX_VALUE, strings, (id, packet, length) -> {
            assertEquals(Long.MAX_VALUE, packet.getLong(3));
            assertEquals(strings[0].length(), packet.getInt(12));
        });
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void tupleRejectsInvalidSchemasAndValuesWithoutCallingConsumerAndRecovers() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG), field("s", STRING)},
                1, (id, in, length, out, offset, limit) -> 2);
        NativeJsonPlan.PacketConsumer never = (id, packet, length) -> fail("Invalid tuple reached consumer");
        assertThrows(NullPointerException.class, () -> plan.withPacket(1, null, never));
        assertThrows(NullPointerException.class, () -> plan.withPacket(1, new String[]{"a"}, null));
        assertThrows(IllegalArgumentException.class, () -> plan.withPacket(1, new String[0], never));
        assertThrows(IllegalArgumentException.class, () -> plan.withPacket(1, new String[2], never));
        for (String invalid : new String[]{"\ud800", "\udc00", "x".repeat(8190)}) {
            assertThrows(IllegalArgumentException.class, () -> plan.withPacket(1, new String[]{invalid}, never));
            assertEquals(0, NativeJsonPlan.inFlightPackets());
        }
        var mixed = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG), field("n", INT)},
                1, (id, in, length, out, offset, limit) -> 2);
        assertThrows(IllegalArgumentException.class, () -> mixed.withPacket(1, new String[]{"a"}, never));
        var only = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG)},
                1, (id, in, length, out, offset, limit) -> 2);
        only.withPacket(Long.MAX_VALUE, new String[0], (id, packet, length) -> {
            assertEquals(11, length);
            assertEquals(Long.MAX_VALUE, packet.getLong(3));
        });
        plan.withPacket(2, new String[]{null}, (id, packet, length) -> assertEquals(12, length));
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void batchedStringsKeepScalarWireBytesAndBorrowTheReusableArrayOnlyForTheCall() {
        var fields = new NativeJsonPlan.Field[]{field("id", LONG), field("a", STRING),
                field("b", STRING), field("c", STRING), field("d", STRING)};
        var plan = new NativeJsonPlan(fields, 1, (id, in, length, out, offset, limit) -> 2);
        String[] strings = {"\u0130pek\ud83d\ude80", null, "", "x".repeat(127) + "\ud83d\ude80\u0000"};
        var expected = new AtomicReference<byte[]>();
        plan.withPacket(values -> {
            values.putLong(42);
            for (String text : strings) values.putString(text);
        }, (id, packet, length) -> {
            byte[] bytes = new byte[length];
            packet.get(0, bytes);
            expected.set(bytes);
        });
        plan.withPacket(values -> {
            values.putLong(42).putStrings(strings);
            java.util.Arrays.fill(strings, "changed after packing");
        }, (id, packet, length) -> {
            byte[] bytes = new byte[length];
            packet.get(0, bytes);
            assertArrayEquals(expected.get(), bytes);
        });
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void batchValidationAndPartialWritesNeverAdvanceFieldsOrCursorOnFailure() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("a", STRING), field("b", STRING)},
                1, (id, in, length, out, offset, limit) -> 2);
        plan.withPacket(values -> {
            assertThrows(NullPointerException.class, () -> values.putStrings(null));
            assertThrows(IllegalArgumentException.class, () -> values.putStrings(new String[0]));
            assertThrows(IllegalArgumentException.class, () -> values.putStrings(new String[3]));
            assertThrows(IllegalArgumentException.class,
                    () -> values.putStrings(new String[]{"first field was written", "\ud800"}));
            assertThrows(IllegalArgumentException.class,
                    () -> values.putStrings(new String[]{"x".repeat(8188), "x"}));
            values.putStrings(new String[]{null, "valid"});
        }, (id, packet, length) -> {
            assertEquals(0, packet.get(2));
            assertEquals(1, packet.get(3));
            assertEquals(5, packet.getInt(4));
            assertEquals(18, length);
        });
        var mixed = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("a", STRING), field("b", LONG)},
                1, (id, in, length, out, offset, limit) -> 2);
        mixed.withPacket(values -> {
            assertThrows(IllegalArgumentException.class,
                    () -> values.putStrings(new String[]{"a", "not a long"}));
            values.putString("a").putLong(7);
        }, (id, packet, length) -> assertEquals(18, length));
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void stringBatchChecksBuilderOwnershipAndClosureBeforeWriting() throws Exception {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("a", STRING)},
                1, (id, in, length, out, offset, limit) -> 2);
        var escaped = new AtomicReference<NativeJsonPlan.Values>();
        plan.withPacket(values -> {
            escaped.set(values);
            var failed = new AtomicReference<Throwable>();
            Thread thread = new Thread(() -> {
                try { values.putStrings(new String[]{"foreign"}); }
                catch (Throwable error) { failed.set(error); }
            });
            thread.start();
            try { thread.join(3000); }
            catch (InterruptedException error) { throw new AssertionError(error); }
            assertFalse(thread.isAlive());
            assertInstanceOf(IllegalStateException.class, failed.get());
            values.putStrings(new String[]{"owner"});
        }, (id, packet, length) -> {});
        assertThrows(IllegalStateException.class, () -> escaped.get().putStrings(new String[]{"closed"}));
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void packsOrderedPrimitivesAndUtf16InOneBorrowedDirectPacket() {
        AtomicInteger calls = new AtomicInteger();
        NativeJsonPlan plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{
                field("i", INT), field("id", LONG), field("flag", BOOLEAN),
                field("name", STRING), field("optional", STRING), field("none", NULL)
        }, 7, (id, packet, length, out, offset, limit) -> {
            calls.incrementAndGet();
            assertEquals(7, id);
            assertTrue(packet.isDirect());
            ByteBuffer in = packet.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(1, in.get());
            assertEquals(6, in.get());
            assertEquals(1, in.get());
            assertEquals(Integer.MIN_VALUE, in.getInt());
            assertEquals(1, in.get());
            assertEquals(Long.MAX_VALUE, in.getLong());
            assertEquals(1, in.get());
            assertEquals(1, in.get());
            assertEquals(1, in.get());
            String expected = "\u0130pek\ud83d\ude80\n\"\\";
            assertEquals(expected.length(), in.getInt());
            for (int i = 0; i < expected.length(); i++) assertEquals(expected.charAt(i), in.getChar());
            assertEquals(0, in.get());
            assertEquals(0, in.get());
            assertEquals(length, in.position());
            return JsonBufferWriter.wrap(out, offset).beginObject().endObject().result();
        });
        try (NativeJsonPlan.Packed packed = plan.pack(values -> values
                .putInt(Integer.MIN_VALUE).putLong(Long.MAX_VALUE).putBoolean(true)
                .putString("\u0130pek\ud83d\ude80\n\"\\").putString(null).putNull())) {
            assertEquals(2, packed.write(ByteBuffer.allocateDirect(8), 0));
        }
        assertEquals(1, calls.get());
    }

    @Test
    void capacityRetryReusesPacketWithoutReplayingProducerAndPreservesOutputView() {
        AtomicInteger produced = new AtomicInteger();
        AtomicInteger writes = new AtomicInteger();
        AtomicReference<ByteBuffer> packetIdentity = new AtomicReference<>();
        NativeJsonPlan plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG)}, 1,
                (id, packet, length, out, offset, limit) -> {
                    if (writes.getAndIncrement() == 0) packetIdentity.set(packet);
                    else assertSame(packetIdentity.get(), packet);
                    assertEquals(out.limit(), limit);
                    assertEquals(42, packet.getLong(3));
                    return JsonBufferWriter.wrap(out, offset)
                            .beginObject().fieldLong("id", 42).endObject().result();
                });
        int before = NativeJsonPlan.inFlightPackets();
        try (NativeJsonPlan.Packed packed = plan.pack(values -> {
            produced.incrementAndGet();
            values.putLong(42);
        })) {
            ByteBuffer out = ByteBuffer.allocateDirect(32).order(ByteOrder.BIG_ENDIAN);
            out.position(2).limit(6);
            assertEquals(-9, packed.write(out, 4));
            assertEquals(before + 1, NativeJsonPlan.inFlightPackets());
            out.limit(32);
            assertEquals(9, packed.write(out, 4));
            assertEquals(2, out.position());
            assertEquals(32, out.limit());
            assertEquals(ByteOrder.BIG_ENDIAN, out.order());
            assertThrows(IllegalStateException.class, () -> packed.write(out, 4));
        }
        assertEquals(before, NativeJsonPlan.inFlightPackets());
        assertEquals(1, produced.get());
        assertEquals(2, writes.get());
    }

    @Test
    void validatesSchemaBeforeNativeLoadingAndSnapshotsFieldArray() {
        NativeJsonPlan.Field same = field("x", STRING);
        assertThrows(IllegalArgumentException.class, NativeJsonPlan::register);
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.register(same, same));
        assertThrows(IllegalArgumentException.class, () -> field("x".repeat(129), LONG));
        assertThrows(IllegalArgumentException.class, () -> field("\u0130".repeat(65), LONG));
        assertThrows(IllegalArgumentException.class, () -> field("\ud800", STRING));
        NativeJsonPlan.Field[] fields = {field("x", LONG)};
        NativeJsonPlan plan = new NativeJsonPlan(fields, 1, (id, in, length, out, offset, limit) -> 2);
        fields[0] = field("changed", STRING);
        try (NativeJsonPlan.Packed ignored = plan.pack(values -> values.putLong(1))) {
            assertNotNull(ignored);
        }
    }

    @Test
    void unsupportedOrIncompletePackingReleasesLeaseAndInvalidatesRetainedBuilder() {
        NativeJsonPlan plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("x", STRING)}, 1,
                (id, in, length, out, offset, limit) -> fail("Invalid packing must not reach JNI"));
        int before = NativeJsonPlan.inFlightPackets();
        AtomicReference<NativeJsonPlan.Values> retained = new AtomicReference<>();
        assertThrows(IllegalArgumentException.class, () -> plan.pack(retained::set));
        assertThrows(IllegalStateException.class, () -> retained.get().putNull());
        assertThrows(IllegalArgumentException.class, () -> plan.pack(values -> values.putLong(1)));
        assertThrows(IllegalArgumentException.class, () -> plan.pack(values -> values.putString("\ud800")));
        assertThrows(IllegalArgumentException.class, () -> plan.pack(values -> values.putString("\udc00")));
        assertThrows(IllegalArgumentException.class, () -> plan.pack(values -> values.putString("x".repeat(8192))));
        assertThrows(IllegalArgumentException.class, () -> plan.pack(values -> values.putNull().putNull()));
        assertThrows(IllegalStateException.class, () -> plan.pack(values -> { throw new IllegalStateException("producer failed"); }));
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void writeFailureOrAbandonedRetryClosesPacketExactlyOnce() {
        NativeJsonPlan plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("x", NULL)}, 1,
                (id, in, length, out, offset, limit) -> -10);
        int before = NativeJsonPlan.inFlightPackets();
        NativeJsonPlan.Packed packed = plan.pack(NativeJsonPlan.Values::putNull);
        assertEquals(-10, packed.write(ByteBuffer.allocateDirect(1), 0));
        packed.close();
        packed.close();
        assertEquals(before, NativeJsonPlan.inFlightPackets());
        NativeJsonPlan.Packed heap = plan.pack(NativeJsonPlan.Values::putNull);
        assertThrows(IllegalArgumentException.class, () -> heap.write(ByteBuffer.allocate(32), 0));
        NativeJsonPlan.Packed readOnly = plan.pack(NativeJsonPlan.Values::putNull);
        assertThrows(IllegalArgumentException.class, () -> readOnly.write(ByteBuffer.allocateDirect(32).asReadOnlyBuffer(), 0));
        NativeJsonPlan failing = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("x", NULL)}, 1,
                (id, in, length, out, offset, limit) -> { throw new IllegalStateException("native failed"); });
        assertThrows(IllegalStateException.class, () -> failing.pack(NativeJsonPlan.Values::putNull).write(ByteBuffer.allocateDirect(32), 0));
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void exactPacketBoundIsAcceptedWithoutGrowingDirectStorage() {
        NativeJsonPlan plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("s", STRING), field("n", NULL)}, 1,
                (id, in, length, out, offset, limit) -> {
                    assertEquals(NativeJsonPlan.MAX_PACKET_BYTES, length);
                    return -20;
                });
        // Header (2), string marker/length (5), 8188 UTF-16 chars, null marker (1).
        for (String text : new String[]{"x".repeat(8188), "\u6f22".repeat(8188),
                "x".repeat(8186) + "\ud83d\ude80"}) {
            try (NativeJsonPlan.Packed packed = plan.pack(values -> values.putString(text).putNull())) {
                assertEquals(-20, packed.write(ByteBuffer.allocateDirect(1), 8));
            }
        }
    }

    @Test
    void stringValidationAndCopyPreserveExactUtf16LittleEndianWireBytes() {
        var plan = stringPacketPlan();
        int before = NativeJsonPlan.inFlightPackets();
        for (String text : new String[]{"", "ASCII\u0000\b\f\n\r\t\"\\", "\u0130\u015f\u00e9\u6f22\uffff",
                "\ud800\udc00", "\udbff\udfff", "a\ud83d\ude80\u0130\ud83d\ude03z"}) {
            try (var packed = plan.pack(values -> values.putString(text).putNull())) {
                assertStringPacket(packed, text);
            }
            assertEquals(before, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void malformedStringsReleaseLeaseInvalidateBuilderAndPermitLaterValidReuse() {
        var plan = stringPacketPlan();
        int before = NativeJsonPlan.inFlightPackets();
        var retained = new AtomicReference<NativeJsonPlan.Values>();
        for (String malformed : new String[]{"\ud800", "\udc00", "\ud800x", "a\udc00",
                "\ud800\ud800", "a\ud83d\ude80\udc00", "x".repeat(8187) + "\ud800"}) {
            assertThrows(IllegalArgumentException.class, () -> plan.pack(values -> {
                retained.set(values);
                values.putString(malformed).putNull();
                fail("Malformed input must not finish packing");
            }));
            assertEquals(before, NativeJsonPlan.inFlightPackets());
            assertThrows(IllegalStateException.class, () -> retained.get().putString("stale"));
            try (var packed = plan.pack(values -> values.putString("reused\u0130\ud83d\ude80").putNull())) {
                assertThrows(IllegalStateException.class, () -> retained.get().putNull());
                assertStringPacket(packed, "reused\u0130\ud83d\ude80");
            }
            assertEquals(before, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void rejectedStringDoesNotCommitCursorAndCapacityPrecheckPrecedesCopy() {
        var plan = stringPacketPlan();
        int before = NativeJsonPlan.inFlightPackets();
        try (var packed = plan.pack(values -> {
            assertThrows(IllegalArgumentException.class, () -> values.putLong(1));
            var oversized = assertThrows(IllegalArgumentException.class,
                    () -> values.putString("x".repeat(8188) + "\ud800"));
            assertEquals("Native JSON packet exceeds 16 KiB", oversized.getMessage());
            assertThrows(IllegalArgumentException.class, () -> values.putString("prefix\ud800x"));
            values.putString("replacement\ud83d\ude80").putNull();
        })) {
            assertStringPacket(packed, "replacement\ud83d\ude80");
        }
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void stringBuilderRejectsCrossThreadMutationBeforeCopying() throws Exception {
        var plan = stringPacketPlan();
        int before = NativeJsonPlan.inFlightPackets();
        var failure = new AtomicReference<Throwable>();
        try (var packed = plan.pack(values -> {
            var other = new Thread(() -> {
                try {
                    values.putString("foreign\ud83d\ude80");
                } catch (Throwable rejected) {
                    failure.set(rejected);
                }
            }, "packet-string-thread-test");
            other.start();
            try {
                other.join(2000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            assertFalse(other.isAlive());
            assertInstanceOf(IllegalStateException.class, failure.get());
            assertEquals(before + 1, NativeJsonPlan.inFlightPackets());
            values.putString("owner\u0130\ud83d\ude80").putNull();
        })) {
            assertStringPacket(packed, "owner\u0130\ud83d\ude80");
        }
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void reusedPacketStorageNeverReopensEscapedValuesOrPackedOwners() {
        var plan = stringPacketPlan();
        int before = NativeJsonPlan.inFlightPackets();
        var retained = new AtomicReference<NativeJsonPlan.Values>();
        NativeJsonPlan.Packed previous = null;
        for (int i = 0; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS * 2; i++) {
            var oldValues = retained.get();
            String text = "row" + i + "\u0130\ud83d\ude80";
            try (var packed = plan.pack(values -> {
                assertNotSame(oldValues, values);
                retained.set(values);
                if (oldValues != null) {
                    assertThrows(IllegalStateException.class, () -> oldValues.putString("stale"));
                }
                values.putString(text).putNull();
            })) {
                assertNotSame(previous, packed);
                if (previous != null) {
                    var closed = previous;
                    assertThrows(IllegalStateException.class,
                            () -> closed.consumePacket((id, buffer, length) -> fail("Closed owner reopened")));
                }
                assertStringPacket(packed, text);
                previous = packed;
            }
            assertThrows(IllegalStateException.class, () -> retained.get().putNull());
            assertEquals(before, NativeJsonPlan.inFlightPackets());
        }
    }

    private static NativeJsonPlan stringPacketPlan() {
        return new NativeJsonPlan(new NativeJsonPlan.Field[]{field("s", STRING), field("n", NULL)}, 1,
                (id, in, length, out, offset, limit) -> fail("Wire tests must not reach JNI"));
    }

    private static void assertStringPacket(NativeJsonPlan.Packed packed, String text) {
        byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
        var expected = ByteBuffer.allocate(2 + 5 + utf16.length + 1).order(ByteOrder.LITTLE_ENDIAN);
        expected.put((byte) 1).put((byte) 2).put((byte) 1).putInt(text.length()).put(utf16).put((byte) 0);
        var calls = new AtomicInteger();
        packed.consumePacket((id, packet, length) -> {
            calls.incrementAndGet();
            assertEquals(1, id);
            assertTrue(packet.isReadOnly());
            assertTrue(packet.isDirect());
            assertEquals(ByteOrder.LITTLE_ENDIAN, packet.order());
            assertEquals(expected.capacity(), length);
            byte[] actual = new byte[length];
            packet.get(actual);
            assertArrayEquals(expected.array(), actual);
        });
        assertEquals(1, calls.get());
        assertThrows(IllegalStateException.class,
                () -> packed.consumePacket((id, packet, length) -> fail("Packet replayed")));
    }

    @Test
    void boundedPacketPoolRejectsInsteadOfAllocatingBeyondInFlightLimit() {
        NativeJsonPlan plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("x", NULL)}, 1,
                (id, in, length, out, offset, limit) -> -10);
        ArrayList<NativeJsonPlan.Packed> pending = new ArrayList<>();
        try {
            for (int i = 0; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS; i++) {
                pending.add(plan.pack(NativeJsonPlan.Values::putNull));
            }
            assertThrows(RejectedExecutionException.class, () -> plan.pack(NativeJsonPlan.Values::putNull));
        } finally {
            pending.forEach(NativeJsonPlan.Packed::close);
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void synchronousPacketConsumerHoldsReadOnlyLeaseAndCannotReplayOrReenter() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG)}, 9,
                (id, in, length, out, offset, limit) -> fail("Packet consumption must not encode Java output"));
        int before = NativeJsonPlan.inFlightPackets();
        var packed = plan.pack(values -> values.putLong(Long.MIN_VALUE));
        var calls = new AtomicInteger();
        packed.consumePacket((id, packet, length) -> {
            calls.incrementAndGet();
            assertEquals(9, id);
            assertEquals(11, length);
            assertEquals(0, packet.position());
            assertEquals(length, packet.limit());
            assertEquals(Long.MIN_VALUE, packet.getLong(3));
            assertTrue(packet.isDirect());
            assertTrue(packet.isReadOnly());
            assertEquals(before + 1, NativeJsonPlan.inFlightPackets());
            assertThrows(java.nio.ReadOnlyBufferException.class, () -> packet.put(0, (byte) 0));
            assertThrows(IllegalStateException.class, packed::close);
            assertThrows(IllegalStateException.class, () -> packed.consumePacket((p, b, n) -> fail()));
            assertThrows(IllegalStateException.class, () -> packed.write(ByteBuffer.allocateDirect(16), 0));
            assertEquals(before + 1, NativeJsonPlan.inFlightPackets());
        });
        assertEquals(1, calls.get());
        assertEquals(before, NativeJsonPlan.inFlightPackets());
        assertThrows(IllegalStateException.class, () -> packed.consumePacket((id, packet, length) -> fail()));
        packed.close();
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void packetCallbackExceptionErrorAndNullReleaseLeaseWithoutRetry() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("x", NULL)}, 1,
                (id, in, length, out, offset, limit) -> -10);
        int before = NativeJsonPlan.inFlightPackets();
        for (int mode = 0; mode < 3; mode++) {
            var packed = plan.pack(NativeJsonPlan.Values::putNull);
            int failure = mode;
            if (mode == 2) assertThrows(NullPointerException.class, () -> packed.consumePacket(null));
            else {
                Class<? extends Throwable> expected = mode == 0 ? IllegalArgumentException.class : AssertionError.class;
                assertThrows(expected,
                    () -> packed.consumePacket((id, packet, length) -> {
                        if (failure == 0) throw new IllegalArgumentException("callback");
                        throw new AssertionError("callback");
                    }));
            }
            assertEquals(before, NativeJsonPlan.inFlightPackets());
            assertThrows(IllegalStateException.class, () -> packed.write(ByteBuffer.allocateDirect(32), 0));
            packed.close();
        }
    }

    @Test
    void concurrentCloseCannotRecyclePacketBeforeSynchronousConsumerReturns() throws Exception {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("x", NULL)}, 1,
                (id, in, length, out, offset, limit) -> -10);
        int before = NativeJsonPlan.inFlightPackets();
        var packed = plan.pack(NativeJsonPlan.Values::putNull);
        var started = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var closer = new Thread(() -> {
            started.countDown();
            packed.close();
            closed.countDown();
        }, "packet-close-test");
        try {
            packed.consumePacket((id, packet, length) -> {
                closer.start();
                try {
                    assertTrue(started.await(1, TimeUnit.SECONDS));
                    assertFalse(closed.await(20, TimeUnit.MILLISECONDS));
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
                assertEquals(before + 1, NativeJsonPlan.inFlightPackets());
            });
        } finally {
            packed.close();
            closer.join(2000);
        }
        assertFalse(closer.isAlive());
        assertEquals(0, closed.getCount());
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void cancelledPacketConsumerClosesLeaseAndCannotReplay() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("x", NULL)}, 1,
                (id, in, length, out, offset, limit) -> fail("No Java encoding after cancellation"));
        int before = NativeJsonPlan.inFlightPackets();
        var packed = plan.pack(NativeJsonPlan.Values::putNull);
        var calls = new AtomicInteger();
        assertThrows(java.util.concurrent.CancellationException.class, () -> packed.consumePacket((id, packet, length) -> {
            calls.incrementAndGet();
            assertEquals(before + 1, NativeJsonPlan.inFlightPackets());
            throw new java.util.concurrent.CancellationException("consumer cancelled");
        }));
        assertEquals(before, NativeJsonPlan.inFlightPackets());
        assertThrows(IllegalStateException.class, () -> packed.consumePacket((id, packet, length) -> calls.incrementAndGet()));
        packed.close();
        assertEquals(1, calls.get());
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void withPacketMatchesPackedBytesAndLendsAnExactReadOnlyLittleEndianView() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("i", INT), field("id", LONG),
                field("flag", BOOLEAN), field("s", STRING), field("optional", STRING), field("n", NULL)}, 7,
                (id, in, length, out, offset, limit) -> fail("Packet callbacks must not encode"));
        int before = NativeJsonPlan.inFlightPackets();
        for (String text : new String[]{"", "ASCII\u0000\n\"\\", "\u0130\u6f22\ud83d\ude80"}) {
            var produced = new AtomicInteger();
            Consumer<NativeJsonPlan.Values> producer = values -> {
                produced.incrementAndGet();
                values.putInt(Integer.MIN_VALUE).putLong(Long.MAX_VALUE).putBoolean(true)
                        .putString(text).putString(null).putNull();
            };
            var expected = new AtomicReference<byte[]>();
            try (var packed = plan.pack(producer)) {
                packed.consumePacket((id, packet, length) -> {
                    byte[] bytes = new byte[length];
                    packet.get(bytes);
                    expected.set(bytes);
                });
            }
            var consumed = new AtomicInteger();
            plan.withPacket(producer, (id, packet, length) -> {
                consumed.incrementAndGet();
                assertEquals(7, id);
                assertTrue(packet.isDirect());
                assertTrue(packet.isReadOnly());
                assertEquals(ByteOrder.LITTLE_ENDIAN, packet.order());
                assertEquals(0, packet.position());
                assertEquals(length, packet.limit());
                assertEquals(length, packet.capacity());
                assertEquals(before + 1, NativeJsonPlan.inFlightPackets());
                assertThrows(java.nio.ReadOnlyBufferException.class, () -> packet.put(0, (byte) 0));
                assertThrows(IndexOutOfBoundsException.class, () -> packet.get(length));
                packet.clear();
                assertEquals(length, packet.remaining());
                byte[] actual = new byte[length];
                packet.get(actual);
                assertArrayEquals(expected.get(), actual);
            });
            assertEquals(2, produced.get()); // One call per API, never a retry within either call.
            assertEquals(1, consumed.get());
            assertEquals(before, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void withPacketClosesValuesBeforeConsumerAndNeverReopensEscapedValues() {
        var plan = stringPacketPlan();
        int before = NativeJsonPlan.inFlightPackets();
        var retained = new AtomicReference<NativeJsonPlan.Values>();
        for (int i = 0; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS * 2; i++) {
            var old = retained.get();
            plan.withPacket(values -> {
                assertNotSame(old, values);
                if (old != null) assertThrows(IllegalStateException.class, () -> old.putString("stale"));
                retained.set(values);
                values.putString("row").putNull();
            }, (id, packet, length) -> {
                assertThrows(IllegalStateException.class, () -> retained.get().putNull());
                assertEquals(3, packet.getInt(3));
            });
            assertThrows(IllegalStateException.class, () -> retained.get().putNull());
            assertEquals(before, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void withPacketReturnsLeaseOnProducerAndConsumerExceptionsErrorsAndCancellation() {
        var plan = stringPacketPlan();
        int before = NativeJsonPlan.inFlightPackets();
        for (Throwable failure : new Throwable[]{new IllegalArgumentException("callback"),
                new AssertionError("callback"), new java.util.concurrent.CancellationException("cancelled")}) {
            for (boolean producerFailure : new boolean[]{true, false}) {
                var retained = new AtomicReference<NativeJsonPlan.Values>();
                var produced = new AtomicInteger();
                var consumed = new AtomicInteger();
                var actual = assertThrows(failure.getClass(), () -> plan.withPacket(values -> {
                    produced.incrementAndGet();
                    retained.set(values);
                    if (producerFailure) throwPacketFailure(failure);
                    values.putString("row").putNull();
                }, (id, packet, length) -> {
                    consumed.incrementAndGet();
                    assertThrows(IllegalStateException.class, () -> retained.get().putNull());
                    throwPacketFailure(failure);
                }));
                assertSame(failure, actual);
                assertEquals(1, produced.get());
                assertEquals(producerFailure ? 0 : 1, consumed.get());
                assertThrows(IllegalStateException.class, () -> retained.get().putNull());
                assertEquals(before, NativeJsonPlan.inFlightPackets());
                plan.withPacket(values -> values.putString("recovery").putNull(),
                        (id, packet, length) -> assertEquals(8, packet.getInt(3)));
                assertEquals(before, NativeJsonPlan.inFlightPackets());
            }
        }
    }

    @Test
    void withPacketFinishAndPackingValidationFailuresNeverReachConsumer() {
        var plan = stringPacketPlan();
        int before = NativeJsonPlan.inFlightPackets();
        var retained = new AtomicReference<NativeJsonPlan.Values>();
        for (String invalid : new String[]{null, "\ud800", "x".repeat(8192)}) {
            var calls = new AtomicInteger();
            assertThrows(IllegalArgumentException.class, () -> plan.withPacket(values -> {
                calls.incrementAndGet();
                retained.set(values);
                if (invalid != null) values.putString(invalid).putNull();
            }, (id, packet, length) -> fail("Invalid packet must not be consumed")));
            assertEquals(1, calls.get());
            assertEquals(before, NativeJsonPlan.inFlightPackets());
            assertThrows(IllegalStateException.class, () -> retained.get().putNull());
        }
        plan.withPacket(values -> values.putString("valid").putNull(),
                (id, packet, length) -> assertEquals(5, packet.getInt(3)));
        plan.withPacket(values -> values.putString("x".repeat(8188)).putNull(), (id, packet, length) -> {
            assertEquals(NativeJsonPlan.MAX_PACKET_BYTES, length);
            assertEquals(length, packet.capacity());
        });
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void withPacketChecksNullInputsBeforePoolAdmissionOrProducerSideEffects() {
        var plan = stringPacketPlan();
        int before = NativeJsonPlan.inFlightPackets();
        assertThrows(NullPointerException.class, () -> plan.withPacket(null, (id, packet, length) -> fail()));
        assertThrows(NullPointerException.class, () -> plan.withPacket(values -> fail("Producer ran"), null));
        assertThrows(NullPointerException.class, () -> plan.withPacket(null, null));
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void withPacketSharesPackedPoolCapAndRejectsWithoutCallbackReplay() {
        var plan = stringPacketPlan();
        var pending = new ArrayList<NativeJsonPlan.Packed>();
        var produced = new AtomicInteger();
        try {
            for (int i = 0; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS; i++) {
                pending.add(plan.pack(values -> values.putString("held").putNull()));
            }
            assertThrows(NullPointerException.class, () -> plan.withPacket(values -> produced.incrementAndGet(), null));
            assertThrows(NullPointerException.class, () -> plan.withPacket(null, (id, packet, length) -> fail()));
            assertThrows(RejectedExecutionException.class, () -> plan.withPacket(values -> produced.incrementAndGet(),
                    (id, packet, length) -> fail("Rejected packet consumed")));
            assertEquals(0, produced.get());
            assertEquals(NativeJsonPlan.MAX_IN_FLIGHT_PACKETS, NativeJsonPlan.inFlightPackets());
        } finally {
            pending.forEach(NativeJsonPlan.Packed::close);
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
        plan.withPacket(values -> values.putString("recovery").putNull(), (id, packet, length) -> {});
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void withPacketSupportsProducerAndConsumerReentryWithoutOuterPacketMutation() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG)}, 1,
                (id, in, length, out, offset, limit) -> fail("No output encoding"));
        int before = NativeJsonPlan.inFlightPackets();
        plan.withPacket(values -> {
            values.putLong(17);
            plan.withPacket(inner -> inner.putLong(23), (id, packet, length) -> {
                assertEquals(23, packet.getLong(3));
                assertEquals(before + 2, NativeJsonPlan.inFlightPackets());
            });
        }, (id, packet, length) -> {
            assertEquals(17, packet.getLong(3));
            plan.withPacket(inner -> inner.putLong(29), (innerId, innerPacket, innerLength) -> {
                assertEquals(29, innerPacket.getLong(3));
                innerPacket.position(innerLength);
                assertEquals(before + 2, NativeJsonPlan.inFlightPackets());
            });
            assertEquals(0, packet.position());
            assertEquals(17, packet.getLong(3));
        });
        assertEquals(before, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void withPacketRecursiveReentryStopsAtGlobalCapAndUnwindsEveryLease() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG)}, 1,
                (id, in, length, out, offset, limit) -> fail("No output encoding"));
        var calls = new AtomicInteger();
        assertEquals(0, NativeJsonPlan.inFlightPackets());
        withRecursivePacket(plan, 1, calls);
        assertEquals(NativeJsonPlan.MAX_IN_FLIGHT_PACKETS, calls.get());
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void slotReuseKeepsExactReadOnlyViewsIndependentOfConsumerCursorChanges() {
        var plan = stringPacketPlan();
        String[] texts = {"x".repeat(8188), "", "\u0130\ud83d\ude80"};
        assertEquals(0, NativeJsonPlan.inFlightPackets());
        for (int i = 0; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS * 3; i++) {
            String text = texts[i % texts.length];
            plan.withPacket(values -> values.putString(text).putNull(), (id, packet, length) -> {
                assertTrue(packet.isDirect());
                assertTrue(packet.isReadOnly());
                assertEquals(ByteOrder.LITTLE_ENDIAN, packet.order());
                assertEquals(0, packet.position());
                assertEquals(8 + text.length() * Character.BYTES, length);
                assertEquals(length, packet.limit());
                assertEquals(length, packet.capacity());
                assertEquals(text.length(), packet.getInt(3));
                for (int ch = 0; ch < text.length(); ch++) assertEquals(text.charAt(ch), packet.getChar(7 + ch * 2));
                packet.position(length).mark();
                packet.limit(0);
                packet.clear();
                assertEquals(length, packet.remaining());
                assertThrows(IndexOutOfBoundsException.class, () -> packet.get(length));
                assertThrows(java.nio.ReadOnlyBufferException.class, () -> packet.put(0, (byte) 0));
                packet.order(ByteOrder.BIG_ENDIAN).limit(0);
            });
            assertEquals(0, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void legacyConsumerKeepsFullCapacityWithoutMutatingReusedSlotTemplate() {
        var plan = longPacketPlan();
        assertEquals(0, NativeJsonPlan.inFlightPackets());
        for (int i = 0; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS * 2; i++) {
            long value = i;
            try (var packed = plan.pack(values -> values.putLong(value))) {
                packed.consumePacket((id, packet, length) -> {
                    assertEquals(11, length);
                    assertEquals(0, packet.position());
                    assertEquals(length, packet.limit());
                    assertEquals(NativeJsonPlan.MAX_PACKET_BYTES, packet.capacity());
                    assertTrue(packet.isDirect());
                    assertTrue(packet.isReadOnly());
                    assertEquals(ByteOrder.LITTLE_ENDIAN, packet.order());
                    assertEquals(value, packet.getLong(3));
                    packet.clear();
                    assertEquals(NativeJsonPlan.MAX_PACKET_BYTES, packet.remaining());
                    packet.order(ByteOrder.BIG_ENDIAN).position(packet.capacity()).limit(0);
                });
                plan.withPacket(values -> values.putLong(-value), (id, packet, length) -> {
                    packed.close();
                    assertEquals(1, NativeJsonPlan.inFlightPackets());
                    assertEquals(0, packet.position());
                    assertEquals(length, packet.capacity());
                    packet.clear();
                    assertEquals(length, packet.limit());
                    assertEquals(ByteOrder.LITTLE_ENDIAN, packet.order());
                    assertEquals(-value, packet.getLong(3));
                });
            }
            assertEquals(0, NativeJsonPlan.inFlightPackets());
        }
    }

    @Test
    void mixedLeasesRejectAtCapAndClosedOwnerCannotReturnReborrowedSlot() {
        var plan = longPacketPlan();
        var held = new ArrayList<NativeJsonPlan.Packed>();
        try {
            for (int i = 1; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS; i++) {
                held.add(plan.pack(values -> values.putLong(17)));
            }
            plan.withPacket(values -> values.putLong(23), (id, packet, length) -> {
                assertPacketPoolFull(plan);
                var closed = held.remove(held.size() - 1);
                closed.close();
                try (var replacement = plan.pack(values -> values.putLong(29))) {
                    closed.close();
                    assertPacketPoolFull(plan);
                    replacement.consumePacket((p, buffer, n) -> assertEquals(29, buffer.getLong(3)));
                    assertEquals(23, packet.getLong(3));
                    assertEquals(NativeJsonPlan.MAX_IN_FLIGHT_PACKETS - 1, NativeJsonPlan.inFlightPackets());
                }
            });
        } finally {
            held.forEach(NativeJsonPlan.Packed::close);
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void concurrentProducersOnTheSamePlanNeverShareThePoolMonitor() throws Exception {
        var plan = longPacketPlan();
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(2));
        var tasks = new ArrayList<Future<?>>();
        try {
            for (int i = 0; i < 2; i++) {
                long value = i + 1;
                boolean packedPath = i == 0;
                tasks.add(executor.submit(() -> {
                    Consumer<NativeJsonPlan.Values> producer = values -> {
                        entered.countDown();
                        awaitPacketLatch(release);
                        values.putLong(value);
                    };
                    if (packedPath) {
                        try (var packed = plan.pack(producer)) {
                            packed.consumePacket((id, packet, length) ->
                                    assertEquals(value, packet.getLong(3)));
                        }
                    } else {
                        plan.withPacket(producer, (id, packet, length) ->
                                assertEquals(value, packet.getLong(3)));
                    }
                }));
            }
            awaitPacketLatch(entered);
            assertEquals(2, NativeJsonPlan.inFlightPackets());
            release.countDown();
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void concurrentMixedConsumersKeepExclusiveSlotsUntilCallbackReturn() throws Exception {
        var plan = longPacketPlan();
        int workers = 4;
        var entered = new CountDownLatch(workers);
        var release = new CountDownLatch(1);
        var executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<Runnable>(workers));
        var held = new ArrayList<NativeJsonPlan.Packed>();
        var tasks = new ArrayList<Future<?>>();
        var consumed = new AtomicInteger();
        try {
            for (int i = workers; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS; i++) {
                held.add(plan.pack(values -> values.putLong(-1)));
            }
            for (int i = 0; i < workers; i++) {
                long value = 100 + i;
                boolean legacy = i % 2 == 0;
                tasks.add(executor.submit(() -> {
                    NativeJsonPlan.PacketConsumer consumer = (id, packet, length) -> {
                        entered.countDown();
                        awaitPacketLatch(release);
                        assertEquals(value, packet.getLong(3));
                        assertEquals(ByteOrder.LITTLE_ENDIAN, packet.order());
                        assertEquals(legacy ? NativeJsonPlan.MAX_PACKET_BYTES : length, packet.capacity());
                        packet.order(ByteOrder.BIG_ENDIAN).limit(0);
                        consumed.incrementAndGet();
                    };
                    if (legacy) {
                        try (var packed = plan.pack(values -> values.putLong(value))) {
                            packed.consumePacket(consumer);
                        }
                    } else {
                        plan.withPacket(values -> values.putLong(value), consumer);
                    }
                }));
            }
            awaitPacketLatch(entered);
            assertPacketPoolFull(plan);
            var closed = held.remove(held.size() - 1);
            closed.close();
            plan.withPacket(values -> values.putLong(999), (id, packet, length) -> {
                closed.close();
                assertPacketPoolFull(plan);
                assertEquals(999, packet.getLong(3));
            });
            release.countDown();
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
            assertEquals(workers, consumed.get());
            assertEquals(held.size(), NativeJsonPlan.inFlightPackets());
        } finally {
            release.countDown();
            executor.shutdownNow();
            try {
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            } finally {
                held.forEach(NativeJsonPlan.Packed::close);
            }
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void callbackFailuresReturnTheOnlyFreeSlotWithoutReopeningValuesOrReplaying() {
        var plan = longPacketPlan();
        var held = new ArrayList<NativeJsonPlan.Packed>();
        try {
            for (int i = 1; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS; i++) {
                held.add(plan.pack(values -> values.putLong(1)));
            }
            for (Throwable failure : new Throwable[]{new IllegalArgumentException("slot callback"),
                    new AssertionError("slot callback"), new java.util.concurrent.CancellationException("slot cancelled")}) {
                for (boolean producerFailure : new boolean[]{true, false}) {
                    var retained = new AtomicReference<NativeJsonPlan.Values>();
                    var produced = new AtomicInteger();
                    var consumed = new AtomicInteger();
                    assertSame(failure, assertThrows(failure.getClass(), () -> plan.withPacket(values -> {
                        retained.set(values);
                        produced.incrementAndGet();
                        values.putLong(7);
                        if (producerFailure) throwPacketFailure(failure);
                    }, (id, packet, length) -> {
                        consumed.incrementAndGet();
                        assertThrows(IllegalStateException.class, () -> retained.get().putLong(8));
                        packet.order(ByteOrder.BIG_ENDIAN).limit(0);
                        throwPacketFailure(failure);
                    })));
                    assertEquals(1, produced.get());
                    assertEquals(producerFailure ? 0 : 1, consumed.get());
                    assertEquals(held.size(), NativeJsonPlan.inFlightPackets());
                    plan.withPacket(values -> {
                        assertNotSame(retained.get(), values);
                        assertThrows(IllegalStateException.class, () -> retained.get().putLong(9));
                        values.putLong(11);
                    }, (id, packet, length) -> {
                        assertPacketPoolFull(plan);
                        assertEquals(0, packet.position());
                        assertEquals(length, packet.limit());
                        assertEquals(length, packet.capacity());
                        assertEquals(ByteOrder.LITTLE_ENDIAN, packet.order());
                        assertEquals(11, packet.getLong(3));
                    });
                }
            }
        } finally {
            held.forEach(NativeJsonPlan.Packed::close);
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void legacyRetryRetainsSlotUntilSuccessAndCannotReleaseNextBorrower() {
        var identity = new AtomicReference<ByteBuffer>();
        var writes = new AtomicInteger();
        var produced = new AtomicInteger();
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG)}, 1,
                (id, packet, length, out, offset, limit) -> {
                    if (writes.getAndIncrement() == 0) identity.set(packet);
                    else assertSame(identity.get(), packet);
                    assertEquals(73, packet.getLong(3));
                    if (limit - offset < length) return -length;
                    for (int i = 0; i < length; i++) out.put(offset + i, packet.get(i));
                    return length;
                });
        var held = new ArrayList<NativeJsonPlan.Packed>();
        try {
            for (int i = 1; i < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS; i++) {
                held.add(plan.pack(values -> values.putLong(1)));
            }
            try (var packed = plan.pack(values -> {
                produced.incrementAndGet();
                values.putLong(73);
            })) {
                assertEquals(-11, packed.write(ByteBuffer.allocateDirect(1), 0));
                assertPacketPoolFull(plan);
                var output = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN);
                assertEquals(11, packed.write(output, 0));
                assertEquals(73, output.getLong(3));
                assertEquals(held.size(), NativeJsonPlan.inFlightPackets());
                plan.withPacket(values -> values.putLong(79), (id, packet, length) -> {
                    packed.close();
                    packed.close();
                    assertPacketPoolFull(plan);
                    assertEquals(79, packet.getLong(3));
                });
                assertThrows(IllegalStateException.class, () -> packed.write(output, 0));
            }
        } finally {
            held.forEach(NativeJsonPlan.Packed::close);
        }
        assertEquals(1, produced.get());
        assertEquals(2, writes.get());
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    private static NativeJsonPlan longPacketPlan() {
        return new NativeJsonPlan(new NativeJsonPlan.Field[]{field("id", LONG)}, 1,
                (id, packet, length, out, offset, limit) -> fail("Packet callback must not encode"));
    }

    @Test
    void stringsPreserveBothByteAlignmentsAndRecoverAfterInvalidUnicode() {
        var plan = new NativeJsonPlan(new NativeJsonPlan.Field[]{field("a", STRING),
                field("b", STRING), field("flag", BOOLEAN), field("c", STRING)}, 1,
                (id, packet, length, out, offset, limit) -> fail("No encoding expected"));
        String[] texts = {"", "ascii", "\u0130\u0131\u00e7\u011f\u00fc\ud83d\ude80", "\u6f22".repeat(1024)};
        for (int i = 0; i < 64; i++) {
            String a = texts[i % texts.length];
            String b = texts[(i + 1) % texts.length];
            String c = texts[(i + 2) % texts.length];
            plan.withPacket(values -> {
                values.putString(a);
                assertThrows(IllegalArgumentException.class, () -> values.putString("bad\ud800x"));
                values.putString(b).putBoolean(true).putString(c);
            }, (id, packet, length) -> {
                packet.position(2);
                for (String expected : new String[]{a, b}) assertPacketString(packet, expected);
                assertEquals(1, packet.get());
                assertEquals(1, packet.get());
                assertPacketString(packet, c);
                assertEquals(length, packet.position());
            });
            assertEquals(0, NativeJsonPlan.inFlightPackets());
        }
    }

    private static void assertPacketString(ByteBuffer packet, String expected) {
        assertEquals(1, packet.get());
        assertEquals(expected.length(), packet.getInt());
        for (int i = 0; i < expected.length(); i++) assertEquals(expected.charAt(i), packet.getChar());
    }

    private static void assertPacketPoolFull(NativeJsonPlan plan) {
        assertEquals(NativeJsonPlan.MAX_IN_FLIGHT_PACKETS, NativeJsonPlan.inFlightPackets());
        assertThrows(RejectedExecutionException.class, () -> plan.pack(values -> fail("Rejected producer ran")));
        assertThrows(RejectedExecutionException.class, () -> plan.withPacket(values -> fail("Rejected producer ran"),
                (id, packet, length) -> fail("Rejected consumer ran")));
    }

    private static void awaitPacketLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "Packet test coordination did not complete");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static void withRecursivePacket(NativeJsonPlan plan, int depth, AtomicInteger calls) {
        plan.withPacket(values -> {
            calls.incrementAndGet();
            values.putLong(depth);
        }, (id, packet, length) -> {
            assertEquals(depth, NativeJsonPlan.inFlightPackets());
            if (depth < NativeJsonPlan.MAX_IN_FLIGHT_PACKETS) withRecursivePacket(plan, depth + 1, calls);
            else assertThrows(RejectedExecutionException.class, () -> plan.withPacket(
                    values -> fail("Rejected producer replayed"), (p, b, n) -> fail("Rejected consumer ran")));
            assertEquals(depth, packet.getLong(3));
            assertEquals(depth, NativeJsonPlan.inFlightPackets());
        });
    }

    private static void throwPacketFailure(Throwable failure) {
        if (failure instanceof RuntimeException runtime) throw runtime;
        throw (Error) failure;
    }
}
