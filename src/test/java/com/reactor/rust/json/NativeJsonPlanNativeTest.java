package com.reactor.rust.json;

import com.reactor.rust.bridge.NativeBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static com.reactor.rust.json.NativeJsonPlan.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Run explicitly with the matching JNI artifact, never by implicitly loading a native runtime. */
@EnabledIfSystemProperty(named = "rust.json.plan.nativeTests", matches = "true")
class NativeJsonPlanNativeTest {
    @Test
    void nativeTupleMatchesScalarPacketAndJsonAndReleasesFailedLeases() {
        var plan = NativeJsonPlan.register(new NativeJsonPlan.Field("id", LONG),
                new NativeJsonPlan.Field("a", STRING), new NativeJsonPlan.Field("b", STRING),
                new NativeJsonPlan.Field("c", STRING));
        String[] strings = {"x".repeat(127) + "\ud83d\ude80\u0130\u0000", null, ""};
        var expected = new java.util.concurrent.atomic.AtomicReference<byte[]>();
        plan.withPacket(values -> values.putLong(Long.MIN_VALUE).putStrings(strings),
                (id, packet, length) -> {
                    byte[] bytes = new byte[length];
                    packet.get(0, bytes);
                    expected.set(bytes);
                });
        ByteBuffer golden = ByteBuffer.allocate(1024);
        int jsonSize = JsonBufferWriter.wrap(golden, 0).beginObject().fieldLong("id", Long.MIN_VALUE)
                .comma().fieldString("a", strings[0]).comma().fieldName("b").nullValue()
                .comma().fieldString("c", strings[2]).endObject().result();
        byte[] expectedJson = new byte[jsonSize];
        golden.get(0, expectedJson);
        for (int repeat = 0; repeat < 64; repeat++) {
            plan.withPacket(Long.MIN_VALUE, strings, (id, packet, length) -> {
                byte[] bytes = new byte[length];
                packet.get(0, bytes);
                assertArrayEquals(expected.get(), bytes);
                assertTrue(packet.isReadOnly());
                ByteBuffer output = ByteBuffer.allocateDirect(1024);
                assertEquals(jsonSize, NativeBridge.nativeWriteJsonPlan(id, packet, length,
                        output, 0, output.limit()));
                byte[] actual = new byte[jsonSize];
                output.get(0, actual);
                assertArrayEquals(expectedJson, actual);
            });
        }
        for (String invalid : new String[]{"\ud800", "x".repeat(127) + "\ud800A", "x".repeat(8190)}) {
            assertThrows(IllegalArgumentException.class, () -> plan.withPacket(1,
                    new String[]{"partially written", null, invalid},
                    (id, packet, length) -> fail("Invalid tuple reached consumer")));
            assertEquals(0, NativeJsonPlan.inFlightPackets());
        }
        strings[0] = "next row";
        plan.withPacket(Long.MAX_VALUE, strings, (id, packet, length) -> {
            assertEquals(Long.MAX_VALUE, packet.getLong(3));
            assertEquals(strings[0].length(), packet.getInt(12));
        });
        var only = NativeJsonPlan.register(new NativeJsonPlan.Field("id", LONG));
        only.withPacket(42, new String[0], (id, packet, length) -> assertEquals(11, length));
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void nativeStringBatchMatchesScalarPackingWithNullsChunkBoundariesAndReusableInputs() {
        var plan = NativeJsonPlan.register(new NativeJsonPlan.Field("id", LONG),
                new NativeJsonPlan.Field("a", STRING), new NativeJsonPlan.Field("b", STRING),
                new NativeJsonPlan.Field("c", STRING), new NativeJsonPlan.Field("d", STRING));
        String[] strings = {"\u0130\u0131\u015f\u011f", null, "",
                "x".repeat(127) + "\ud83d\ude80\u0000\"\\\n"};
        var expected = new java.util.concurrent.atomic.AtomicReference<byte[]>();
        plan.withPacket(values -> {
            values.putLong(9);
            for (String value : strings) values.putString(value);
        }, (id, packet, length) -> {
            byte[] bytes = new byte[length];
            packet.get(0, bytes);
            expected.set(bytes);
        });
        for (int repeat = 0; repeat < 64; repeat++) {
            plan.withPacket(values -> values.putLong(9).putStrings(strings), (id, packet, length) -> {
                byte[] bytes = new byte[length];
                packet.get(0, bytes);
                assertArrayEquals(expected.get(), bytes);
            });
        }
        ByteBuffer golden = ByteBuffer.allocate(1024);
        int length = JsonBufferWriter.wrap(golden, 0).beginObject().fieldLong("id", 9)
                .comma().fieldString("a", strings[0]).comma().fieldName("b").nullValue()
                .comma().fieldString("c", strings[2]).comma().fieldString("d", strings[3])
                .endObject().result();
        byte[] bytes = new byte[length];
        golden.get(0, bytes);
        try (var packed = plan.pack(values -> values.putLong(9).putStrings(strings))) {
            java.util.Arrays.fill(strings, "changed after JNI returned");
            ByteBuffer output = ByteBuffer.allocateDirect(1024);
            assertEquals(-length, packed.write(output.limit(length - 1), 0));
            assertEquals(length, packed.write(output.limit(1024), 0));
            byte[] actual = new byte[length];
            output.get(0, actual);
            assertArrayEquals(bytes, actual);
        }
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void nativeBatchRejectsInvalidInputsAndRecoversFromPartialFieldsWithoutPublishingCursor() {
        var plan = NativeJsonPlan.register(new NativeJsonPlan.Field("a", STRING),
                new NativeJsonPlan.Field("b", STRING));
        for (String invalid : new String[]{"\ud800", "\udc00", "x".repeat(127) + "\ud800A", "x".repeat(8189)}) {
            plan.withPacket(values -> {
                assertThrows(IllegalArgumentException.class,
                        () -> values.putStrings(new String[]{"partially written", invalid}));
                values.putStrings(new String[]{null, "valid"});
            }, (id, packet, length) -> {
                assertEquals(0, packet.get(2));
                assertEquals(1, packet.get(3));
                assertEquals(5, packet.getInt(4));
                assertEquals(18, length);
            });
        }
        ByteBuffer packet = ByteBuffer.allocateDirect(NativeJsonPlan.MAX_PACKET_BYTES);
        String[] valid = {"a", null};
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackStrings(packet, 2, null));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackStrings(packet, 2, new String[0]));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackStrings(packet, 2, new String[17]));
        for (int offset : new int[]{-1, 0, 1, NativeJsonPlan.MAX_PACKET_BYTES, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackStrings(packet, offset, valid));
        }
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackStrings(null, 2, valid));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackStrings(ByteBuffer.allocate(128), 2, valid));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackStrings(packet.asReadOnlyBuffer(), 2, valid));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackStrings(ByteBuffer.allocateDirect(8), 2, valid));
        assertEquals(NativeJsonPlan.MAX_PACKET_BYTES,
                NativeJsonPlan.nativePackStrings(packet, 2, new String[]{"x".repeat(8188), null}));
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void nativeStringPackingValidatesChunkBoundariesWithoutAdvancingFailedFields() {
        var plan = NativeJsonPlan.register(new NativeJsonPlan.Field("s", STRING));
        assertTrue(plan.usesNativeStringPacking(), "Matching native artifact must expose string packing");
        String text = "x".repeat(127) + "\ud83d\ude80\u0130\u015f";
        String[] invalid = {"\ud800", "\udc00", "\ud800A", "x".repeat(127) + "\ud800A"};
        for (String bad : invalid) {
            try (var packed = plan.pack(values -> {
                assertThrows(IllegalArgumentException.class, () -> values.putString(bad));
                values.putString(text);
            })) {
                ByteBuffer expected = ByteBuffer.allocate(1024);
                int length = JsonBufferWriter.wrap(expected, 0).beginObject()
                        .fieldString("s", text).endObject().result();
                ByteBuffer actual = ByteBuffer.allocateDirect(1024);
                assertEquals(length, packed.write(actual, 0));
                byte[] golden = new byte[length];
                byte[] bytes = new byte[length];
                expected.get(0, golden);
                actual.get(0, bytes);
                assertArrayEquals(golden, bytes);
            }
        }
        ByteBuffer packet = ByteBuffer.allocateDirect(NativeJsonPlan.MAX_PACKET_BYTES);
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackString(packet, -1, text));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackString(packet, 0, text));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackString(packet, Integer.MAX_VALUE, text));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackString(packet, 2, "x".repeat(8189)));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackString(packet.asReadOnlyBuffer(), 2, text));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackString(ByteBuffer.allocate(1024), 2, text));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackString(null, 2, text));
        assertThrows(IllegalArgumentException.class, () -> NativeJsonPlan.nativePackString(packet, 2, null));
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void singlePassStringPackingMatchesJavaWriterForAsciiUtf16AndPacketBoundaries() {
        var plan = NativeJsonPlan.register(new NativeJsonPlan.Field("s", STRING),
                new NativeJsonPlan.Field("n", NULL));
        int before = NativeJsonPlan.inFlightPackets();
        var produced = new AtomicInteger();
        String[] texts = {"", "ASCII\u0000\b\f\n\r\t\"\\", "\u0130\u015f\u00e9\u6f22\uffff",
                "\ud800\udc00\udbff\udfff", "x".repeat(8188), "\u6f22".repeat(8188),
                "x".repeat(8186) + "\ud83d\ude80"};
        for (String text : texts) {
            ByteBuffer golden = ByteBuffer.allocate(NativeJsonPlan.MAX_PACKET_BYTES * 4);
            int size = JsonBufferWriter.wrap(golden, 0).beginObject().fieldString("s", text)
                    .comma().fieldName("n").nullValue().endObject().result();
            assertTrue(size > 0);
            byte[] expected = new byte[size];
            golden.get(0, expected);
            try (var packed = plan.pack(values -> {
                produced.incrementAndGet();
                values.putString(text).putNull();
            })) {
                ByteBuffer output = ByteBuffer.allocateDirect(size + 8).order(ByteOrder.BIG_ENDIAN);
                output.position(2).limit(size + 4);
                output.put(3, (byte) 0x7f);
                assertEquals(size, packed.write(output, 4));
                assertEquals(2, output.position());
                assertEquals(size + 4, output.limit());
                assertEquals(ByteOrder.BIG_ENDIAN, output.order());
                assertEquals(0x7f, output.get(3));
                byte[] actual = new byte[size];
                output.get(4, actual);
                assertArrayEquals(expected, actual);
            }
            assertEquals(before, NativeJsonPlan.inFlightPackets());
        }
        assertEquals(texts.length, produced.get());
    }

    @Test
    void nativeOutputMatchesExistingWriterAcrossEveryCapacityAndOutputView() {
        NativeJsonPlan plan = NativeJsonPlan.register(
                new NativeJsonPlan.Field("id", LONG), new NativeJsonPlan.Field("name", STRING),
                new NativeJsonPlan.Field("flag", BOOLEAN), new NativeJsonPlan.Field("optional", NULL));
        String text = "\u0130pek \u015eahin\ud83d\ude80\n\"\\\u0001";
        ByteBuffer golden = ByteBuffer.allocate(512);
        int size = JsonBufferWriter.wrap(golden, 0).beginObject().fieldLong("id", Long.MIN_VALUE)
                .comma().fieldString("name", text).comma().fieldBoolean("flag", true)
                .comma().fieldName("optional").nullValue().endObject().result();
        byte[] expected = new byte[size];
        golden.get(0, expected);
        AtomicInteger produced = new AtomicInteger();
        for (int available = 0; available <= size; available++) {
            try (NativeJsonPlan.Packed packed = plan.pack(values -> {
                produced.incrementAndGet();
                values.putLong(Long.MIN_VALUE).putString(text).putBoolean(true).putNull();
            })) {
                ByteBuffer out = ByteBuffer.allocateDirect(size + 8).order(ByteOrder.BIG_ENDIAN);
                for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) 0x7f);
                out.position(2).limit(4 + available);
                int result = packed.write(out, 4);
                assertEquals(available == size ? size : -size, result);
                assertEquals(2, out.position());
                assertEquals(4 + available, out.limit());
                assertEquals(ByteOrder.BIG_ENDIAN, out.order());
                assertEquals(0x7f, out.get(3));
                if (result < 0) {
                    out.limit(out.capacity());
                    assertEquals(size, packed.write(out, 4));
                }
                byte[] actual = new byte[size];
                out.get(4, actual);
                assertArrayEquals(expected, actual);
                out.limit(out.capacity());
                assertEquals(0x7f, out.get(4 + size));
            }
        }
        assertEquals(size + 1, produced.get());
        assertEquals(0, NativeJsonPlan.inFlightPackets());
    }

    @Test
    void rawNativeEntryRejectsUnsupportedKindsReadOnlyAndOverlappingBuffers() {
        ByteBuffer schema = ByteBuffer.allocateDirect(16).order(ByteOrder.LITTLE_ENDIAN);
        schema.put((byte) 1).put((byte) 1).put((byte) 99).putShort((short) 1).put((byte) 'x');
        assertThrows(IllegalArgumentException.class, () -> NativeBridge.nativeRegisterJsonPlan(schema, 6));
        schema.put(2, (byte) 5);
        int id = NativeBridge.nativeRegisterJsonPlan(schema, 6);
        ByteBuffer packet = ByteBuffer.allocateDirect(64);
        packet.put(0, (byte) 1).put(1, (byte) 1).put(2, (byte) 0);
        assertThrows(IllegalArgumentException.class, () -> NativeBridge.nativeWriteJsonPlan(id, packet, 3, packet, 0, 64));
        assertThrows(IllegalArgumentException.class, () -> NativeBridge.nativeWriteJsonPlan(id, packet, 3,
                ByteBuffer.allocateDirect(32).asReadOnlyBuffer(), 0, 32));
        assertThrows(IllegalArgumentException.class, () -> NativeBridge.nativeWriteJsonPlan(id, packet, -1,
                ByteBuffer.allocateDirect(32), 0, 32));
        ByteBuffer output = ByteBuffer.allocateDirect(32);
        int size = NativeBridge.nativeWriteJsonPlan(id, packet, 3, output, 0, 32);
        byte[] actual = new byte[size];
        output.get(0, actual);
        assertEquals("{\"x\":null}", new String(actual, StandardCharsets.UTF_8));
    }

    @Test
    void outputOffsetBeyondLimitStillReportsBodySizeWithoutWriting() {
        NativeJsonPlan plan = NativeJsonPlan.register(new NativeJsonPlan.Field("x", NULL));
        try (NativeJsonPlan.Packed packed = plan.pack(NativeJsonPlan.Values::putNull)) {
            ByteBuffer tiny = ByteBuffer.allocateDirect(1);
            tiny.put(0, (byte) 0x7f);
            assertEquals(-10, packed.write(tiny, 32));
            assertEquals(0x7f, tiny.get(0));
            assertEquals(10, packed.write(ByteBuffer.allocateDirect(10), 0));
        }
    }
}
