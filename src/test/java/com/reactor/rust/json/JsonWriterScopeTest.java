package com.reactor.rust.json;

import com.reactor.rust.http.DirectJsonResponse;
import com.reactor.rust.http.JsonProducerResponse;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.*;

class JsonWriterScopeTest {

    private static Object output(JsonBufferWriter writer) throws Exception {
        var field = JsonBufferWriter.class.getDeclaredField("out");
        field.setAccessible(true);
        return field.get(writer);
    }

    @Test
    void producerReleasesHeapAndDirectOutputOnSuccessAndRetry() throws Exception {
        for (boolean direct : new boolean[]{false, true}) {
            JsonBodyProducer producer = (out, offset) -> JsonBufferWriter.reusable(out, offset)
                    .beginObject().fieldLong("id", 42).endObject().result();
            ByteBuffer small = direct ? ByteBuffer.allocateDirect(1) : ByteBuffer.allocate(1);
            JsonBufferWriter writer = JsonBufferWriter.reusable(small, 0);
            assertEquals(-9, producer.writeScoped(small, 0));
            assertNull(output(writer));
            ByteBuffer large = direct ? ByteBuffer.allocateDirect(32) : ByteBuffer.allocate(32);
            assertEquals(9, JsonProducerResponse.ok(producer).writeBody(large, 3));
            assertNull(output(writer));
            assertEquals('{', large.get(3));
            assertSame(writer, JsonBufferWriter.reusable(large, 0));
            JsonBufferWriter.releaseReusableBuffer(large);
        }
    }

    @Test
    void directWriterReleasesOutputOnSuccessAndException() throws Exception {
        ByteBuffer buffer = ByteBuffer.allocateDirect(32);
        JsonBufferWriter writer = JsonBufferWriter.reusable(buffer, 0);
        DirectJsonWriter<Long> direct = (value, out, offset) -> JsonBufferWriter.reusable(out, offset)
                .number(value).result();
        assertEquals(2, DirectJsonResponse.ok(42L, direct).writeBody(buffer, 0));
        assertNull(output(writer));
        DirectJsonWriter<Long> failing = (value, out, offset) -> {
            JsonBufferWriter.reusable(out, offset).beginObject();
            throw new IllegalStateException("failed writer");
        };
        assertThrows(IllegalStateException.class, () -> failing.writeScoped(42L, buffer, 0));
        assertNull(output(writer));
        JsonBodyProducer failingProducer = (out, offset) -> {
            JsonBufferWriter.reusable(out, offset).beginObject();
            throw new IllegalArgumentException("failed producer");
        };
        assertThrows(IllegalArgumentException.class, () -> failingProducer.writeScoped(buffer, 0));
        assertNull(output(writer));
    }

    @Test
    void resultRemainsNonTerminalAndForeignCleanupDoesNotDetachTheCurrentBuffer() throws Exception {
        ByteBuffer buffer = ByteBuffer.allocate(32);
        JsonBufferWriter writer = JsonBufferWriter.reusable(buffer, 0);
        assertEquals(1, writer.beginArray().result());
        assertEquals(2, writer.endArray().result());
        JsonBufferWriter.releaseReusableBuffer(ByteBuffer.allocate(1));
        assertSame(buffer, output(writer));
        JsonBufferWriter.releaseReusableBuffer(buffer);
        assertNull(output(writer));
    }
}
