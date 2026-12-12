package com.reactor.rust.json;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ReadOnlyBufferException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonBufferWriterTest {

    @Test
    void stringFieldPreservesNullEscapesAndRetryBytes() {
        String[][] cases = {
                {"name", "value", "\"name\":\"value\""},
                {"ad\"ı", "İstanbul\n😀", "\"ad\\\"ı\":\"İstanbul\\n😀\""},
                {"name", null, "\"name\":null"},
                {null, "value", "null:\"value\""},
                {null, null, "null:null"}
        };
        for (boolean direct : new boolean[]{false, true}) {
            for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
                for (String[] entry : cases) {
                    byte[] expected = entry[2].getBytes(StandardCharsets.UTF_8);
                    for (int available = 0; available <= expected.length; available++) {
                        ByteBuffer out = (direct ? ByteBuffer.allocateDirect(expected.length + 4)
                                : ByteBuffer.allocate(expected.length + 4)).order(order);
                        for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) '!');
                        out.limit(2 + available).position(1).mark();
                        int written = JsonBufferWriter.wrap(out, 2).fieldString(entry[0], entry[1]).result();
                        assertEquals(available == expected.length ? expected.length : -expected.length, written);
                        byte[] actual = new byte[available];
                        out.get(2, actual);
                        assertArrayEquals(Arrays.copyOf(expected, available), actual);
                        assertEquals(1, out.position());
                        assertEquals(2 + available, out.limit());
                        assertSame(order, out.order());
                        out.reset();
                        assertUntouchedOutside(out, 2, available);
                    }
                }
            }
        }
    }

    @Test
    void utf8ChunksPreserveEveryEscapeSurrogateAndCapacityBoundary() {
        String pattern = "\u0130\u00e7\u4e2d\ud83d\ude80\"\\\n\u0000\ud800x\udc00";
        String encoded = "\u0130\u00e7\u4e2d\ud83d\ude80\\\"\\\\\\n\\u0000?x?";
        for (int repeat : new int[]{1, 11, 32, 80}) {
            String value = pattern.repeat(repeat);
            byte[] expected = ('"' + encoded.repeat(repeat) + '"').getBytes(StandardCharsets.UTF_8);
            for (boolean direct : new boolean[]{false, true}) {
                for (int available = 0; available <= expected.length; available++) {
                    ByteBuffer out = direct ? ByteBuffer.allocateDirect(expected.length + 4)
                            : ByteBuffer.allocate(expected.length + 4);
                    for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) '!');
                    out.limit(2 + available).position(1).mark();
                    int written = JsonBufferWriter.wrap(out, 2).string(value).result();
                    assertEquals(available == expected.length ? expected.length : -expected.length, written);
                    byte[] actual = new byte[available];
                    out.get(2, actual);
                    assertArrayEquals(Arrays.copyOf(expected, available), actual);
                    assertEquals(1, out.position());
                    out.reset();
                    assertUntouchedOutside(out, 2, available);
                }
            }
        }
    }

    @Test
    void asciiLiteralsAccountOnceAndPreserveEveryCapacityBoundary() {
        String[] literals = {"", "x", "{\"index\":{\"name\":\"segment\",\"value\":", ",\"customers\":["};
        for (boolean direct : new boolean[]{false, true}) {
            for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
                for (String literal : literals) {
                    byte[] expected = (literal + ",null").getBytes(StandardCharsets.US_ASCII);
                    for (int available = 0; available <= expected.length; available++) {
                        ByteBuffer out = (direct ? ByteBuffer.allocateDirect(expected.length + 8)
                                : ByteBuffer.allocate(expected.length + 8)).order(order);
                        for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) '!');
                        out.limit(3 + available).position(1).mark();
                        JsonBufferWriter writer = JsonBufferWriter.wrap(out, 3);
                        assertSame(writer, writer.rawAscii(""));
                        int written = writer.rawAscii(literal).comma().rawAscii("null").result();
                        assertEquals(available == expected.length ? expected.length : -expected.length, written);
                        assertEquals(1, out.position());
                        assertEquals(3 + available, out.limit());
                        assertSame(order, out.order());
                        out.reset();
                        byte[] actual = new byte[available];
                        out.get(3, actual);
                        assertArrayEquals(Arrays.copyOf(expected, available), actual);
                        assertUntouchedOutside(out, 3, available);
                    }
                }
            }
        }
    }

    @Test
    void asciiCountingNeedsNoWritableBufferButRejectsActualReadOnlyWrites() {
        assertEquals(-7, JsonBufferWriter.wrap(null, 0).rawAscii("literal").result());
        ByteBuffer out = ByteBuffer.allocateDirect(8).asReadOnlyBuffer();
        out.limit(0);
        assertEquals(-7, JsonBufferWriter.wrap(out, 0).rawAscii("literal").result());
        out.limit(1);
        assertThrows(ReadOnlyBufferException.class,
                () -> JsonBufferWriter.wrap(out, 0).rawAscii("literal"));
        assertEquals(0, out.position());
        assertEquals(1, out.limit());
    }

    @Test
    void asciiPartialFailurePreservesBytesAndCountersAfterLimitShrinks() {
        ByteBuffer out = ByteBuffer.allocate(2);
        JsonBufferWriter writer = JsonBufferWriter.wrap(out, 0);
        out.limit(1);
        assertThrows(IndexOutOfBoundsException.class, () -> writer.rawAscii("ab"));
        assertEquals(1, writer.result());
        assertEquals((byte) 'a', out.get(0));
        out.limit(2);
        assertEquals(2, writer.rawAscii(",").result());
        assertEquals((byte) 'a', out.get(0));
        assertEquals((byte) ',', out.get(1));
    }

    @Test
    void asciiCursorOverflowPreservesScalarFailureAndAccounting() {
        ByteBuffer out = ByteBuffer.allocate(1);
        JsonBufferWriter writer = JsonBufferWriter.wrap(out, Integer.MAX_VALUE);
        assertThrows(IndexOutOfBoundsException.class, () -> writer.rawAscii("ab"));
        assertEquals(-1, writer.result());
        assertEquals(0, out.get(0));
    }

    @Test
    void stringPartialFailureCountsOnlySuccessfullyWrittenPrefix() {
        ByteBuffer out = ByteBuffer.allocate(8);
        JsonBufferWriter writer = JsonBufferWriter.wrap(out, 0);
        out.limit(3);
        assertThrows(IndexOutOfBoundsException.class, () -> writer.string("abcd"));
        assertEquals(3, writer.result());
        assertArrayEquals(new byte[]{'"', 'a', 'b'}, Arrays.copyOf(out.array(), 3));
        out.limit(8);
        assertEquals(4, writer.rawAscii(",").result());
        assertEquals((byte) ',', out.get(3));
    }

    @Test
    void stringCursorOverflowPreservesScalarFailureAndAccounting() {
        ByteBuffer out = ByteBuffer.allocate(1);
        JsonBufferWriter writer = JsonBufferWriter.wrap(out, Integer.MAX_VALUE - 1);
        assertThrows(IndexOutOfBoundsException.class, () -> writer.string("ab"));
        assertEquals(-2, writer.result());
        assertEquals(0, out.get(0));
    }

    @Test
    void malformedUtf16MatchesJdkUtf8WithoutChangingBufferStateOrRequiredLength() {
        String[] values = {"", "plain", "\u0130\u0131\u015f\u011f\u00e7\u00f6\u00fc", "\ud83d\ude80",
                "\ud800", "\udc00", "a\ud800b\udc00c", "\ud800\ud800\udc00\udc00",
                "\ud800\ud83d\ude80\udc00", "\udc00\ud800"};
        for (boolean direct : new boolean[]{false, true}) {
            for (String value : values) {
                byte[] expected = ('"' + value + '"').getBytes(StandardCharsets.UTF_8);
                for (int available = 0; available <= expected.length; available++) {
                    ByteBuffer out = direct ? ByteBuffer.allocateDirect(expected.length + 8)
                            : ByteBuffer.allocate(expected.length + 8);
                    for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) '!');
                    out.limit(3 + available).position(1).mark();
                    int written = JsonBufferWriter.wrap(out, 3).string(value).result();
                    assertEquals(available == expected.length ? expected.length : -expected.length, written);
                    assertEquals(1, out.position());
                    assertEquals(3 + available, out.limit());
                    out.reset();
                    byte[] actual = new byte[available];
                    out.get(3, actual);
                    assertArrayEquals(Arrays.copyOf(expected, available), actual);
                    assertUntouchedOutside(out, 3, available);
                }
            }
        }
    }

    @Test
    void asciiPrefixSwitchesToEscapedUtf8WithoutRepeatingOrLosingBytes() {
        String[] prefixes = {"", "x".repeat(7), "x".repeat(8), "x".repeat(9),
                "x".repeat(15), "x".repeat(16), "x".repeat(17),
                "customer-", "0123456789abcdefghijklmnopqrstuvwxyz",
                "x".repeat(31), "x".repeat(32), "x".repeat(33), "x".repeat(64), "x".repeat(65),
                "x".repeat(127), "x".repeat(128), "x".repeat(129), "x".repeat(255)};
        String[] tails = {"\"\\\b\f\n\r\t\u0000\u001f", "\u0130\u0131\u015f\u011f\u00e7\u00f6\u00fc",
                "\ud83d\ude80", "\ud800x\udc00", "\u00e7\"ascii\\\ud83d\ude80"};
        String[] encodedTails = {"\\\"\\\\\\b\\f\\n\\r\\t\\u0000\\u001f", tails[1], tails[2], "?x?",
                "\u00e7\\\"ascii\\\\\ud83d\ude80"};
        for (boolean direct : new boolean[]{false, true}) {
            for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
                for (String prefix : prefixes) {
                    for (int tail = 0; tail < tails.length; tail++) {
                        String value = prefix + tails[tail] + "-end";
                        byte[] expected = ('"' + prefix + encodedTails[tail] + "-end\"")
                                .getBytes(StandardCharsets.UTF_8);
                        for (int available = 0; available <= expected.length; available++) {
                            ByteBuffer out = (direct ? ByteBuffer.allocateDirect(expected.length + 8)
                                    : ByteBuffer.allocate(expected.length + 8)).order(order);
                            for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) '!');
                            out.limit(3 + available).position(1).mark();
                            int written = JsonBufferWriter.wrap(out, 3).string(value).result();
                            assertEquals(available == expected.length ? expected.length : -expected.length, written);
                            assertEquals(1, out.position());
                            assertEquals(3 + available, out.limit());
                            assertSame(order, out.order());
                            out.reset();
                            byte[] actual = new byte[available];
                            out.get(3, actual);
                            assertArrayEquals(Arrays.copyOf(expected, available), actual);
                            assertUntouchedOutside(out, 3, available);
                        }
                    }
                }
            }
        }
    }

    @Test
    void asciiChunksAndNumberScratchDoNotContaminateEachOther() {
        for (boolean direct : new boolean[]{false, true}) {
            ByteBuffer out = direct ? ByteBuffer.allocateDirect(512) : ByteBuffer.allocate(512);
            String text = "x".repeat(97);
            int written = JsonBufferWriter.wrap(out, 0).beginArray().number(Long.MAX_VALUE).comma()
                    .string(text).comma().number(-123).comma().string("short").endArray().result();
            byte[] expected = ("[" + Long.MAX_VALUE + ",\"" + text + "\",-123,\"short\"]")
                    .getBytes(StandardCharsets.UTF_8);
            assertEquals(expected.length, written);
            byte[] actual = new byte[written];
            out.get(0, actual);
            assertArrayEquals(expected, actual);
        }
    }

    @Test
    void reusableWriterResetsStateBetweenBuffersOnSameThread() {
        ByteBuffer firstBuffer = ByteBuffer.allocate(64);
        JsonBufferWriter first = JsonBufferWriter.reusable(firstBuffer, 0);
        first.beginObject().fieldInt("id", 1).endObject();
        int firstLength = first.result();

        ByteBuffer secondBuffer = ByteBuffer.allocate(64);
        JsonBufferWriter second = JsonBufferWriter.reusable(secondBuffer, 0);
        second.beginObject().fieldString("city", "İstanbul").endObject();
        int secondLength = second.result();

        assertSame(first, second);
        assertEquals("{\"id\":1}", read(firstBuffer, firstLength));
        assertEquals("{\"city\":\"İstanbul\"}", read(secondBuffer, secondLength));
    }

    @Test
    void reusableWriterReportsRequiredLengthWhenBufferIsTooSmall() {
        ByteBuffer small = ByteBuffer.allocate(8);
        JsonBufferWriter json = JsonBufferWriter.reusable(small, 0);

        json.beginObject().fieldString("city", "İstanbul").endObject();

        int result = json.result();
        assertTrue(result < 0);
        assertEquals("{\"city\":\"İstanbul\"}".getBytes(StandardCharsets.UTF_8).length, -result);
    }

    @Test
    void asciiPrefixIntStringAvoidsCallerSideStringConcatenation() {
        ByteBuffer buffer = ByteBuffer.allocate(64);
        JsonBufferWriter json = JsonBufferWriter.reusable(buffer, 0);

        int written = json.beginObject()
                .fieldStringAsciiPrefixInt("sku", "test".getBytes(StandardCharsets.US_ASCII), 42)
                .endObject()
                .result();

        assertEquals("{\"sku\":\"test42\"}", read(buffer, written));
    }

    @Test
    void generatedFieldPrefixWritesOnlyTheSelectedUtf8Slice() {
        byte[] fields = "ignored\"şehir\":".getBytes(StandardCharsets.UTF_8);
        int offset = "ignored".getBytes(StandardCharsets.UTF_8).length;
        int length = fields.length - offset;
        ByteBuffer buffer = ByteBuffer.allocate(64);

        int written = JsonBufferWriter.reusable(buffer, 0)
                .beginObject()
                .fieldPrefix(fields, offset, length)
                .string("İstanbul")
                .endObject()
                .result();

        assertEquals("{\"şehir\":\"İstanbul\"}", read(buffer, written));
    }

    @Test
    void generatedFieldPrefixPreservesExactRetryLength() {
        byte[] field = "\"customerName\":".getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(5);

        int result = JsonBufferWriter.reusable(buffer, 0)
                .beginObject()
                .fieldPrefix(field, 0, field.length)
                .string("Ada")
                .endObject()
                .result();

        assertEquals(-"{\"customerName\":\"Ada\"}".getBytes(StandardCharsets.UTF_8).length, result);
    }

    @Test
    void scalarWritesRespectLimitAndCanRetryIntoTheSameReopenedBuffer() {
        byte[] expected = "{\"city\":\"\u0130\ud83d\ude80\\n\\\"\\\\\",\"id\":-9223372036854775808}"
                .getBytes(StandardCharsets.UTF_8);
        int offset = 5;
        for (boolean direct : new boolean[]{false, true}) {
            for (boolean reusable : new boolean[]{false, true}) {
                for (int available = 0; available <= expected.length; available++) {
                    ByteBuffer out = (direct ? ByteBuffer.allocateDirect(offset + expected.length + 8)
                            : ByteBuffer.allocate(offset + expected.length + 8)).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) '!');
                    out.limit(offset + available).position(2).mark();

                    JsonBufferWriter json = reusable ? JsonBufferWriter.reusable(out, offset)
                            : JsonBufferWriter.wrap(out, offset);
                    assertEquals(available < expected.length ? -expected.length : expected.length,
                            writeScalarDocument(json));
                    assertEquals(2, out.position());
                    assertEquals(offset + available, out.limit());
                    assertSame(ByteOrder.LITTLE_ENDIAN, out.order());
                    out.reset();
                    byte[] prefix = new byte[available];
                    out.get(offset, prefix);
                    assertArrayEquals(Arrays.copyOf(expected, available), prefix);
                    assertUntouchedOutside(out, offset, available);

                    out.limit(offset + expected.length);
                    json = reusable ? JsonBufferWriter.reusable(out, offset)
                            : JsonBufferWriter.wrap(out, offset);
                    assertEquals(expected.length, writeScalarDocument(json));
                    assertEquals(2, out.position());
                    assertEquals(offset + expected.length, out.limit());
                    out.reset();
                    byte[] complete = new byte[expected.length];
                    out.get(offset, complete);
                    assertArrayEquals(expected, complete);
                    assertUntouchedOutside(out, offset, expected.length);
                }
            }
        }
    }

    @Test
    void offsetAtOrBeyondLimitCountsWithoutWritingAndClearRestoresCapacity() {
        for (int offset : new int[]{2, 5}) {
            ByteBuffer out = ByteBuffer.allocate(32);
            Arrays.fill(out.array(), (byte) '!');
            out.limit(2).position(1);
            assertEquals(-2, JsonBufferWriter.reusable(out, offset).beginObject().endObject().result());
            assertEquals(1, out.position());
            assertEquals(2, out.limit());
            assertUntouchedOutside(out, 0, 0);
            out.clear();
            assertEquals(2, JsonBufferWriter.reusable(out, offset).beginObject().endObject().result());
            assertEquals('{', out.get(offset));
            assertEquals('}', out.get(offset + 1));
        }
    }

    @Test
    void limitedReadOnlyTargetsRejectActualScalarAndSwarWrites() {
        for (int available = 1; available <= 8; available++) {
            ByteBuffer out = ByteBuffer.allocateDirect(16).asReadOnlyBuffer();
            out.limit(available);
            assertThrows(ReadOnlyBufferException.class,
                    () -> JsonBufferWriter.reusable(out, 0).beginObject());
            assertThrows(ReadOnlyBufferException.class,
                    () -> JsonBufferWriter.reusable(out, 0).writePrebakedLong(0));
            assertEquals(0, out.position());
            assertEquals(available, out.limit());
        }
    }

    @Test
    void reusableStagedMatchesUnstagedAcrossBoundariesEscapesAndLargeSpills() {
        String longAscii = "a".repeat(2500);
        String mixed = "prefix-\u0130\"\\\n\ud83d\ude80-end";
        for (boolean direct : new boolean[]{false, true}) {
            ByteBuffer expectedBuf = ByteBuffer.allocate(4096);
            int expectedLen = writeStagedSample(JsonBufferWriter.wrap(expectedBuf, 4), longAscii, mixed);
            byte[] expected = new byte[expectedLen];
            expectedBuf.get(4, expected);

            for (int available : new int[]{0, 1, 7, 64, expectedLen - 1, expectedLen, expectedLen + 32}) {
                ByteBuffer out = direct ? ByteBuffer.allocateDirect(4 + Math.max(available, 1) + 8)
                        : ByteBuffer.allocate(4 + Math.max(available, 1) + 8);
                for (int i = 0; i < out.capacity(); i++) out.put(i, (byte) '!');
                out.limit(4 + available).position(2);
                int actualLen = writeStagedSample(JsonBufferWriter.reusableStaged(out, 4), longAscii, mixed);
                assertEquals(available >= expectedLen ? expectedLen : -expectedLen, actualLen);
                int written = Math.min(available, expectedLen);
                byte[] actual = new byte[written];
                out.get(4, actual);
                assertArrayEquals(Arrays.copyOf(expected, written), actual);
                assertEquals(2, out.position());
                assertEquals(4 + available, out.limit());
            }
        }
    }

    private static int writeStagedSample(JsonBufferWriter json, String longAscii, String mixed) {
        return json.beginObject()
                .fieldLong("id", 1001L).comma()
                .fieldString("sku", "SKU-1001").comma()
                .fieldString("mixed", mixed).comma()
                .fieldString("big", longAscii).comma()
                .fieldDouble("price", 49.95d).comma()
                .fieldBoolean("active", true)
                .endObject().result();
    }

    @Test
    void doubleFastPathMatchesDoubleToStringAcrossEdgesAndRandomValues() {
        double[] edges = {
                0.0, -0.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY,
                Double.MIN_VALUE, -Double.MIN_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE,
                1e-4, 1e-3, 0.009, 0.0099, 0.01, -0.01, 0.05, 0.1, 0.10, 0.19, 0.99, 0.999,
                1.0, -1.0, 1.05, 1.5, 9.99, 10.0, 19.99, -19.99, 19.995, 49.95, 100.0, 123.45,
                999999.99, 9999999.0, 9999999.9, 9999999.99, -9999999.99, 9999999.999, 1e7, -1e7,
                Math.PI, -Math.E, 1.0 / 3.0, 1e-20, 1e20
        };
        ByteBuffer direct = ByteBuffer.allocateDirect(64);
        ByteBuffer heap = ByteBuffer.allocate(64);
        for (double v : edges) {
            assertDoubleParity(v, direct, true);
            assertDoubleParity(v, heap, false);
        }
        java.util.SplittableRandom rng = new java.util.SplittableRandom(0x4D3034L);
        for (int i = 0; i < 10_000; i++) {
            int cents = rng.nextInt(1, 1_000_000_000);
            double v = (rng.nextBoolean() ? -1.0 : 1.0) * (cents / 100.0);
            assertDoubleParity(v, direct, true);
        }
        for (int i = 0; i < 10_000; i++) {
            double v = (rng.nextBoolean() ? -1.0 : 1.0) * rng.nextDouble(0.0, 1.2e7);
            assertDoubleParity(v, direct, true);
            assertDoubleParity(v, heap, false);
        }
    }

    private static void assertDoubleParity(double value, ByteBuffer out, boolean staged) {
        String expected = Double.isFinite(value) ? Double.toString(value) : "null";
        out.clear();
        JsonBufferWriter writer = staged
                ? JsonBufferWriter.reusableStaged(out, 0)
                : JsonBufferWriter.wrap(out, 0);
        int written = writer.number(value).result();
        assertEquals(expected.length(), written, () -> "len mismatch for " + value);
        byte[] actual = new byte[written];
        out.get(0, actual);
        assertEquals(expected, new String(actual, StandardCharsets.US_ASCII),
                () -> "text mismatch for " + value + " (staged=" + staged + ")");
    }

    @Test
    void writeDirectObjectFrameCoversSinglePutOverflowRetryFallbackAndReentrancy() {
        byte[] headerBytes = "Content-Type: application/json; charset=utf-8\n".getBytes(StandardCharsets.UTF_8);
        int prefixLen = 18 + headerBytes.length;

        // 1. Small staged DTO (single out.put)
        DirectJsonWriter<Object> smallWriter = (val, out, off) ->
                JsonBufferWriter.reusableStaged(out, off)
                        .beginObject().fieldLong("id", 42L).comma().fieldDouble("price", 19.99)
                        .comma().fieldString("name", (String) val).endObject().result();
        String expectedSmall = "{\"id\":42,\"price\":19.99,\"name\":\"alpha\"}";
        for (int offset : new int[]{0, 8}) {
            ByteBuffer out = ByteBuffer.allocateDirect(512);
            int total = JsonBufferWriter.writeDirectObjectFrame(smallWriter, "alpha", 200, headerBytes, out, offset);
            assertEquals(prefixLen + expectedSmall.length(), total);
            assertFrame(out, offset, 200, headerBytes, expectedSmall);
        }

        // 2. Overflow > 2048B staged DTO (multi-chunk flush + bodyLen backfill)
        String bigVal = "x".repeat(3100);
        String expectedBig = "{\"id\":42,\"price\":19.99,\"name\":\"" + bigVal + "\"}";
        ByteBuffer bigOut = ByteBuffer.allocateDirect(4096);
        int bigTotal = JsonBufferWriter.writeDirectObjectFrame(smallWriter, bigVal, 201, headerBytes, bigOut, 4);
        assertEquals(prefixLen + expectedBig.length(), bigTotal);
        assertFrame(bigOut, 4, 201, headerBytes, expectedBig);

        // 3. Output buffer too small (both smaller than prefix and smaller than total)
        ByteBuffer tiny = ByteBuffer.allocateDirect(32);
        assertEquals(-(prefixLen + expectedSmall.length()),
                JsonBufferWriter.writeDirectObjectFrame(smallWriter, "alpha", 200, headerBytes, tiny, 0));
        ByteBuffer almost = ByteBuffer.allocateDirect(prefixLen + expectedSmall.length() - 1);
        assertEquals(-(prefixLen + expectedSmall.length()),
                JsonBufferWriter.writeDirectObjectFrame(smallWriter, "alpha", 200, headerBytes, almost, 0));
        DirectJsonWriter<Object> emptyWriter = (val, out, off) -> JsonBufferWriter.reusableStaged(out, off).result();
        assertEquals(-prefixLen,
                JsonBufferWriter.writeDirectObjectFrame(emptyWriter, "", 200, headerBytes, tiny, 0));

        // 4. Custom non-staged DirectJsonWriter (reusable + raw ByteBuffer)
        DirectJsonWriter<Object> unstagedWriter = (val, out, off) ->
                JsonBufferWriter.reusable(out, off).beginObject().fieldString("v", (String) val).endObject().result();
        ByteBuffer unstagedOut = ByteBuffer.allocateDirect(256);
        int unstagedTotal = JsonBufferWriter.writeDirectObjectFrame(unstagedWriter, "ok", 202, headerBytes, unstagedOut, 0);
        assertEquals(prefixLen + "{\"v\":\"ok\"}".length(), unstagedTotal);
        assertFrame(unstagedOut, 0, 202, headerBytes, "{\"v\":\"ok\"}");

        // 5. Reentrant nested reusableStaged inside custom writer
        DirectJsonWriter<Object> reentrantWriter = (val, out, off) -> {
            ByteBuffer side = ByteBuffer.allocate(64);
            JsonBufferWriter.reusableStaged(side, 0).string("side").result();
            byte[] bytes = "{\"reentrant\":true}".getBytes(StandardCharsets.UTF_8);
            if (bytes.length > out.limit() - off) return -bytes.length;
            out.put(off, bytes, 0, bytes.length);
            return bytes.length;
        };
        ByteBuffer reentrantOut = ByteBuffer.allocateDirect(256);
        int reentrantTotal = JsonBufferWriter.writeDirectObjectFrame(reentrantWriter, "x", 200, headerBytes, reentrantOut, 0);
        assertEquals(prefixLen + "{\"reentrant\":true}".length(), reentrantTotal);
        assertFrame(reentrantOut, 0, 200, headerBytes, "{\"reentrant\":true}");
    }

    private static void assertFrame(
            ByteBuffer out, int offset, int expectedStatus, byte[] expectedHeaders, String expectedBody) {
        byte[] magic = new byte[8];
        out.get(offset, magic);
        assertArrayEquals("RJRSPV1!".getBytes(StandardCharsets.US_ASCII), magic);
        assertEquals(expectedStatus, out.getShort(offset + 8) & 0xFFFF);
        int hdrLen = out.getInt(offset + 10);
        int bodyLen = out.getInt(offset + 14);
        assertEquals(expectedHeaders.length, hdrLen);
        byte[] hdrs = new byte[hdrLen];
        out.get(offset + 18, hdrs);
        assertArrayEquals(expectedHeaders, hdrs);
        byte[] body = new byte[bodyLen];
        out.get(offset + 18 + hdrLen, body);
        assertEquals(expectedBody, new String(body, StandardCharsets.UTF_8));
    }

    private static int writeScalarDocument(JsonBufferWriter json) {
        return json.beginObject().fieldString("city", "\u0130\ud83d\ude80\n\"\\").comma()
                .fieldLong("id", Long.MIN_VALUE).endObject().result();
    }

    private static void assertUntouchedOutside(ByteBuffer out, int offset, int length) {
        ByteBuffer all = out.duplicate().clear();
        for (int i = 0; i < offset; i++) assertEquals((byte) '!', all.get(i));
        for (int i = offset + length; i < all.capacity(); i++) assertEquals((byte) '!', all.get(i));
    }

    private static String read(ByteBuffer buffer, int length) {
        byte[] bytes = new byte[length];
        buffer.position(0);
        buffer.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
