package com.reactor.rust.json;

import com.dslplatform.json.DslJson;
import com.dslplatform.json.JsonReader;
import com.dslplatform.json.StringConverter;
import com.reactor.rust.exception.BadRequestException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ScopedDtoInputStreamTest {
    private record CapturedDto(String value) {}

    @Test
    void boundedDecodeCannotReadStaleBytesFromPreviousRequest() {
        for (boolean direct : new boolean[]{false, true}) {
            String large = "\"" + "x".repeat(4094) + "\"";
            byte[] previous = large.getBytes(StandardCharsets.UTF_8);
            var storage = direct ? ByteBuffer.allocateDirect(previous.length) : ByteBuffer.allocate(previous.length);
            storage.put(previous).clear();
            assertEquals("x".repeat(4094), DslJsonService.parse(storage, previous.length, String.class));
            storage.put(0, (byte) '"').put(1, (byte) 'b');
            assertThrows(BadRequestException.class, () -> DslJsonService.parse(storage, 2, String.class));
            byte[] next = "\"ok\"".getBytes(StandardCharsets.UTF_8);
            storage.put(0, next);
            assertEquals("ok", DslJsonService.parse(storage, next.length, String.class));
        }
    }

    @Test
    void boundedDecodeHonorsDeclaredLengthInsteadOfScratchCapacity() {
        byte[] source = "\"ok\" trailing".getBytes(StandardCharsets.UTF_8);
        for (boolean direct : new boolean[]{false, true}) {
            var storage = direct ? ByteBuffer.allocateDirect(source.length) : ByteBuffer.allocate(source.length);
            storage.put(source).clear();
            var input = storage.asReadOnlyBuffer().position(1).mark().position(2);
            assertEquals("ok", DslJsonService.parse(input, 4, String.class));
            assertThrows(BadRequestException.class, () -> DslJsonService.parse(input, 3, String.class));
            assertCallerState(input, source.length);
        }
    }

    @Test
    void streamDecodePreservesParityAcrossReaderBoundary() {
        for (int size : new int[]{4095, 4096, 4097, 61440}) {
            String expected = "x".repeat(size - 2);
            byte[] bytes = ('"' + expected + '"').getBytes(StandardCharsets.UTF_8);
            var input = ByteBuffer.allocateDirect(size).put(bytes).clear().position(3).mark();
            assertEquals(DslJsonService.parse(bytes, String.class),
                    DslJsonService.parse(input, size, String.class));
            assertEquals(3, input.position());
            assertEquals(size, input.limit());
            assertEquals(3, input.reset().position());

            byte[] array = (" ".repeat(size - 6) + "[\"ok\"]").getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(DslJsonService.parse(array, String[].class),
                    DslJsonService.parse(ByteBuffer.wrap(array), array.length, String[].class));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamArrayFallbackPreservesRegisteredElementReadersAndReset() throws Exception {
        var jsonField = DslJsonService.class.getDeclaredField("DSL_JSON");
        jsonField.setAccessible(true);
        var json = (DslJson<Object>) jsonField.get(null);
        var original = json.tryFindReader(CapturedDto.class);
        json.registerReader(CapturedDto.class,
                reader -> new CapturedDto(StringConverter.READER.read(reader)));
        try {
            for (String source : new String[]{"[\"one\",null,\"two\"]", "[]", "null"}) {
                byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
                CapturedDto[] expected = json.deserialize(CapturedDto[].class, bytes, bytes.length);
                var input = ByteBuffer.allocateDirect(bytes.length).put(bytes).clear();
                assertArrayEquals(expected, DslJsonService.parse(input, bytes.length, CapturedDto[].class));
                assertEquals(0, input.position());
            }
            byte[] broken = "[\"one\",".getBytes(StandardCharsets.UTF_8);
            assertThrows(BadRequestException.class,
                    () -> DslJsonService.parse(ByteBuffer.wrap(broken), broken.length, CapturedDto[].class));
            byte[] next = "\"next\"".getBytes(StandardCharsets.UTF_8);
            assertEquals("next", DslJsonService.parse(ByteBuffer.wrap(next), next.length, String.class));
        } finally {
            json.registerReader(CapturedDto.class, original);
        }
    }

    @Test
    void closedDecoderStreamCannotReadOrRetainNativeAlias() throws Exception {
        var type = Class.forName(DslJsonService.class.getName() + "$ByteBufferInputStream");
        var constructor = type.getDeclaredConstructor(ByteBuffer.class, int.class);
        constructor.setAccessible(true);
        var storage = type.getDeclaredField("buffer");
        storage.setAccessible(true);
        var input = ByteBuffer.allocateDirect(4).putInt(42).clear();
        var stream = (InputStream) constructor.newInstance(input, input.limit());
        assertSame(input, storage.get(stream));
        stream.close();
        stream.close();
        assertNull(storage.get(stream));
        assertThrows(IOException.class, stream::read);
        assertThrows(IOException.class, () -> stream.read(new byte[4], 0, 4));
        assertThrows(IOException.class, () -> stream.read(new byte[0], 0, 0));
        assertThrows(IOException.class, () -> stream.read(null, 0, 0));
        assertThrows(IOException.class, () -> stream.read(new byte[4], -1, 1));
        assertEquals(42, input.getInt(0));
    }

    @Test
    void zeroLengthBulkReadsReturnZeroBeforeAndAfterEof() throws Exception {
        var input = ByteBuffer.allocateDirect(1).put((byte) 42).clear();
        var stream = newStream(input);
        byte[] target = {11, 12};
        assertEquals(0, stream.read(target, target.length, 0));
        assertEquals(0, input.position());
        assertEquals(42, stream.read());
        assertEquals(-1, stream.read());
        assertEquals(0, stream.read(target, 0, 0));
        assertEquals(0, stream.read(target, target.length, 0));
        assertEquals(0, stream.read(new byte[0], 0, 0));
        assertEquals(0, input.position());
        assertArrayEquals(new byte[]{11, 12}, target);
    }

    @Test
    void bulkReadsValidateArgumentsBeforeAndAfterEofWithoutMutation() throws Exception {
        var input = ByteBuffer.allocateDirect(1).put((byte) 42).clear();
        var stream = newStream(input);
        byte[] target = {11, 12};
        for (int attempt = 0; attempt < 2; attempt++) {
            int position = input.position();
            assertThrows(NullPointerException.class, () -> stream.read(null, 0, 0));
            assertThrows(NullPointerException.class, () -> stream.read(null, -1, -1));
            assertThrows(IndexOutOfBoundsException.class, () -> stream.read(target, -1, 0));
            assertThrows(IndexOutOfBoundsException.class, () -> stream.read(target, 0, -1));
            assertThrows(IndexOutOfBoundsException.class, () -> stream.read(target, 1, 2));
            assertThrows(IndexOutOfBoundsException.class, () -> stream.read(target, 3, 0));
            assertThrows(IndexOutOfBoundsException.class,
                    () -> stream.read(target, Integer.MAX_VALUE, Integer.MAX_VALUE));
            assertEquals(position, input.position());
            assertEquals(1, input.limit());
            assertArrayEquals(new byte[]{11, 12}, target);
            if (attempt == 0) assertEquals(42, stream.read());
        }
    }

    @Test
    void bulkReadsRespectDestinationRangeAndBoundedInputWithoutOverread() throws Exception {
        var input = ByteBuffer.allocateDirect(5)
                .put(new byte[]{99, (byte) 0x80, (byte) 0xff, 3, 88});
        input.position(1).mark().limit(4);
        var stream = newStream(input, 3);
        byte[] target = {11, 12, 13, 14, 15};
        assertEquals(3, stream.read(target, 1, 4));
        assertArrayEquals(new byte[]{11, 99, (byte) 0x80, (byte) 0xff, 15}, target);
        assertEquals(1, input.position());
        assertEquals(4, input.limit());
        assertEquals(1, input.reset().position());
        assertEquals(-1, stream.read(target, 0, target.length));
        assertArrayEquals(new byte[]{11, 99, (byte) 0x80, (byte) 0xff, 15}, target);
        assertEquals(88, input.duplicate().clear().get(4));
    }

    @Test
    void singleReadsReturnUnsignedBytesAndRespectInputLimit() throws Exception {
        var input = ByteBuffer.allocateDirect(4)
                .put(new byte[]{0, (byte) 0x80, (byte) 0xff, 99}).clear().limit(3);
        var stream = newStream(input);
        assertEquals(0, stream.read());
        assertEquals(128, stream.read());
        assertEquals(255, stream.read());
        assertEquals(-1, stream.read());
        assertEquals(-1, stream.read());
        assertEquals(0, input.position());
        assertEquals(3, input.limit());
        assertEquals(99, input.duplicate().clear().get(3));
    }

    @Test
    void retainingJsonReaderAndStreamCannotRetainNativeAliasAfterSuccessfulDecode() throws Exception {
        checkRetainingReader(false);
    }

    @Test
    void retainingJsonReaderAndStreamCannotRetainNativeAliasAfterParseFailure() throws Exception {
        checkRetainingReader(true);
    }

    @Test
    void mixedReadsKeepOneCursorAndCloseRevokesPartiallyConsumedInput() throws Exception {
        var input = ByteBuffer.allocateDirect(6)
                .put(new byte[]{0, (byte) 0x80, (byte) 0xff, 3, 4, 99}).clear();
        input.position(1).mark().position(2).limit(5);
        var stream = newStream(input);
        assertEquals(0, stream.read());
        byte[] target = {11, 12, 13, 14};
        assertEquals(2, stream.read(target, 1, 2));
        assertArrayEquals(new byte[]{11, (byte) 0x80, (byte) 0xff, 14}, target);
        assertEquals(3, stream.read());
        stream.close();
        assertThrows(IOException.class, stream::read);
        assertThrows(IOException.class, () -> stream.read(target, 0, 1));
        assertCallerState(input, 5);
    }

    @Test
    void slicedInputsUseSliceOffsetsWithoutMutatingBackingBuffer() throws Exception {
        String value = "\u0130pek\ud83d\ude80".repeat(900);
        byte[] bytes = ('"' + value + '"').getBytes(StandardCharsets.UTF_8);
        for (boolean direct : new boolean[]{false, true}) {
            for (boolean readOnly : new boolean[]{false, true}) {
                for (boolean limited : new boolean[]{false, true}) {
                    var backing = direct ? ByteBuffer.allocateDirect(bytes.length + 8)
                            : ByteBuffer.allocate(bytes.length + 8);
                    backing.putInt(0x12345678).put(bytes).putInt(0x23456789);
                    backing.position(4).mark().limit(4 + bytes.length);
                    var slice = backing.slice();
                    if (readOnly) slice = slice.asReadOnlyBuffer();
                    if (limited) slice.limit(2);
                    slice.position(1).mark().position(2);
                    int limit = slice.limit();
                    assertEquals(value, DslJsonService.parse(slice, bytes.length, String.class));
                    assertCallerState(slice, limit);
                    assertEquals(4, backing.position());
                    assertEquals(4 + bytes.length, backing.limit());
                    assertEquals(4, backing.reset().position());
                    assertEquals(0x12345678, backing.getInt(0));
                    assertEquals(0x23456789, backing.duplicate().clear().getInt(4 + bytes.length));
                }
            }
        }
    }

    @Test
    void retainedReaderCannotKeepExpandedNativeViewAfterSuccessfulDecode() throws Exception {
        checkRetainingReader(false, true);
    }

    @Test
    void retainedReaderCannotKeepExpandedNativeViewAfterParseFailure() throws Exception {
        checkRetainingReader(true, true);
    }

    @Test
    void publicParseReadsFromZeroWithoutChangingCallerState() {
        checkPublicParse("\"cursor\"", "!ignored", false, false);
    }

    @Test
    void publicParseExpandsOnlyPrivateLimitWithoutChangingCallerState() {
        checkPublicParse("\"cursor\"", "!ignored", true, false);
    }

    @Test
    void publicParseClampsRequestedLengthToCapacity() {
        checkPublicParse("\"cursor\"", "", false, true);
        checkPublicParse("\"cursor\"", "", true, true);
    }

    @Test
    void publicParseRefillsWithoutChangingCallerState() {
        String expected = "cursor".repeat(1400);
        String json = '"' + expected + '"';
        for (boolean direct : new boolean[]{false, true}) {
            for (boolean readOnly : new boolean[]{false, true}) {
                for (boolean limited : new boolean[]{false, true}) {
                    var input = inputBuffer(json, "!ignored", direct, readOnly, limited);
                    int limit = input.limit();
                    assertEquals(expected,
                            DslJsonService.parse(input, json.length(), String.class));
                    assertCallerState(input, limit);
                }
            }
        }
    }

    @Test
    void publicParseMalformedInputPreservesCallerState() {
        for (boolean direct : new boolean[]{false, true}) {
            for (boolean readOnly : new boolean[]{false, true}) {
                for (boolean limited : new boolean[]{false, true}) {
                    var input = inputBuffer("\"unterminated", "", direct, readOnly, limited);
                    int limit = input.limit();
                    assertThrows(BadRequestException.class,
                            () -> DslJsonService.parse(input, input.capacity(), String.class));
                    assertCallerState(input, limit);
                }
            }
        }
    }

    @Test
    void publicParseNonPositiveLengthAndNullInputRemainNoOps() {
        assertNull(DslJsonService.parse(null, 1, String.class));
        for (boolean direct : new boolean[]{false, true}) {
            for (boolean readOnly : new boolean[]{false, true}) {
                for (int length : new int[]{0, -1, Integer.MIN_VALUE}) {
                    var input = inputBuffer("\"cursor\"", "", direct, readOnly, false);
                    int limit = input.limit();
                    assertNull(DslJsonService.parse(input, length, String.class));
                    assertCallerState(input, limit);
                }
            }
        }
    }

    @Test
    void publicParsePositiveLengthWithEmptyBufferRemainsMalformed() {
        for (boolean direct : new boolean[]{false, true}) {
            for (boolean readOnly : new boolean[]{false, true}) {
                var storage = direct ? ByteBuffer.allocateDirect(0) : ByteBuffer.allocate(0);
                var input = readOnly ? storage.asReadOnlyBuffer() : storage;
                input.mark();
                assertThrows(BadRequestException.class,
                        () -> DslJsonService.parse(input, Integer.MAX_VALUE, String.class));
                assertEquals(0, input.position());
                assertEquals(0, input.limit());
                assertEquals(0, input.reset().position());
            }
        }
    }

    @Test
    void publicParsePreservesClassNullAndTrailingInputBehavior() {
        assertNull(DslJsonService.parse(ByteBuffer.wrap("null".getBytes(StandardCharsets.UTF_8)),
                4, String.class));
        byte[] trailing = "\"cursor\" trailing".getBytes(StandardCharsets.UTF_8);
        assertEquals("cursor", DslJsonService.parse(ByteBuffer.wrap(trailing), trailing.length, String.class));
    }

    @Test
    void streamUsesOriginalBufferUnlessRequestedLengthExceedsLimit() throws Exception {
        var input = ByteBuffer.allocateDirect(5).put(new byte[]{1, 2, 3, 4, 5});
        input.position(1).mark().position(2).limit(3);
        var common = newStream(input);
        var storage = common.getClass().getDeclaredField("buffer");
        storage.setAccessible(true);
        assertSame(input, storage.get(common));
        assertEquals(1, common.read());
        common.close();
        var expanded = newStream(input, input.capacity());
        assertNotSame(input, storage.get(expanded));
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, expanded.readAllBytes());
        expanded.close();
        assertCallerState(input, 3);
    }

    private static InputStream newStream(ByteBuffer input) throws Exception {
        return newStream(input, input.limit());
    }

    private static InputStream newStream(ByteBuffer input, int length) throws Exception {
        var type = Class.forName(DslJsonService.class.getName() + "$ByteBufferInputStream");
        var constructor = type.getDeclaredConstructor(ByteBuffer.class, int.class);
        constructor.setAccessible(true);
        return (InputStream) constructor.newInstance(input, length);
    }

    private static void checkPublicParse(String json, String suffix, boolean limited, boolean clamped) {
        int length = clamped ? Integer.MAX_VALUE : json.getBytes(StandardCharsets.UTF_8).length;
        for (boolean direct : new boolean[]{false, true}) {
            for (boolean readOnly : new boolean[]{false, true}) {
                var input = inputBuffer(json, suffix, direct, readOnly, limited);
                int limit = input.limit();
                assertEquals("cursor", DslJsonService.parse(input, length, String.class));
                assertCallerState(input, limit);
            }
        }
    }

    private static ByteBuffer inputBuffer(String json, String suffix, boolean direct,
                                         boolean readOnly, boolean limited) {
        byte[] bytes = (json + suffix).getBytes(StandardCharsets.UTF_8);
        var storage = direct ? ByteBuffer.allocateDirect(bytes.length) : ByteBuffer.allocate(bytes.length);
        storage.put(bytes).clear();
        var input = readOnly ? storage.asReadOnlyBuffer() : storage;
        if (limited) input.limit(2);
        return input.position(1).mark().position(2);
    }

    private static void assertCallerState(ByteBuffer input, int limit) {
        assertEquals(2, input.position());
        assertEquals(limit, input.limit());
        assertEquals(1, input.reset().position());
    }

    private static void checkRetainingReader(boolean fail) throws Exception {
        checkRetainingReader(fail, false);
    }

    @SuppressWarnings("unchecked")
    private static void checkRetainingReader(boolean fail, boolean limited) throws Exception {
        var jsonField = DslJsonService.class.getDeclaredField("DSL_JSON");
        jsonField.setAccessible(true);
        var json = (DslJson<Object>) jsonField.get(null);
        var readerStream = JsonReader.class.getDeclaredField("stream");
        readerStream.setAccessible(true);
        var capturedReader = new AtomicReference<JsonReader<?>>();
        var capturedStream = new AtomicReference<InputStream>();
        var original = json.tryFindReader(CapturedDto.class);
        json.registerReader(CapturedDto.class, reader -> {
            capturedReader.set(reader);
            try {
                capturedStream.set((InputStream) readerStream.get(reader));
            } catch (IllegalAccessException failure) {
                throw new IOException(failure);
            }
            if (fail) throw new IOException("injected decoder failure after retaining reader");
            return new CapturedDto(StringConverter.READER.read(reader));
        });
        byte[] bytes = (" ".repeat(4096) + "\"owned\"").getBytes(StandardCharsets.UTF_8);
        var input = ByteBuffer.allocateDirect(bytes.length).put(bytes).clear();
        if (limited) input.limit(2);
        input.position(1).mark().position(2);
        try {
            if (fail) {
                assertThrows(BadRequestException.class, () -> DslJsonService.parse(input, bytes.length, CapturedDto.class));
            } else {
                assertEquals("owned", DslJsonService.parse(input, bytes.length, CapturedDto.class).value());
            }
            assertNotNull(capturedReader.get());
            var stream = capturedStream.get();
            assertNotNull(stream, "Custom decoder must observe the real buffer-backed stream");
            var storage = stream.getClass().getDeclaredField("buffer");
            storage.setAccessible(true);
            assertNull(storage.get(stream), "Even a retained reader/stream must lose the native alias");
            assertThrows(IOException.class, stream::read);
            assertCallerState(input, limited ? 2 : input.capacity());
            byte[] next = "\"next\"".getBytes(StandardCharsets.UTF_8);
            assertEquals("next", DslJsonService.parse(ByteBuffer.wrap(next), next.length, String.class));
            assertNull(storage.get(stream), "A later decode must not rebind a retained stream");
            input.put(0, (byte) 0);
            assertThrows(IOException.class, () -> stream.read(new byte[8], 0, 8));
        } finally {
            json.registerReader(CapturedDto.class, original);
        }
    }
}
