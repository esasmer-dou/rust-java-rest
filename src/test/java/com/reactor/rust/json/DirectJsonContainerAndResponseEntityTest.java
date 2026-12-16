package com.reactor.rust.json;

import com.reactor.rust.http.ResponseEntity;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DirectJsonContainerAndResponseEntityTest {

    private record Item(int id, String label) {}

    private static final DirectJsonWriter<Object> ITEM_WRITER = new DirectJsonWriter<>() {
        @Override
        public int write(Object value, ByteBuffer out, int offset) {
            JsonBufferWriter json = JsonBufferWriter.reusableStaged(out, offset);
            writeElement(value, json);
            return json.result();
        }

        @Override
        public boolean supportsElementWrite() {
            return true;
        }

        @Override
        public void writeElement(Object value, JsonBufferWriter json) {
            Item item = (Item) value;
            json.beginObject()
                    .fieldInt("id", item.id())
                    .comma()
                    .fieldString("label", item.label())
                    .endObject();
        }
    };

    @Test
    void collectionDirectWriterEncodesRandomAccessAndSequentialLists() {
        DirectJsonWriter<Object> writer = DirectJsonWriters.collectionWriter(ITEM_WRITER, Item.class);
        assertNotNull(writer);
        assertTrue(writer.supportsElementWrite());

        List<Item> randomAccess = new ArrayList<>(List.of(new Item(1, "a"), new Item(2, "b")));
        List<Item> sequential = new LinkedList<>(List.of(new Item(3, "c")));

        ByteBuffer buf = ByteBuffer.allocateDirect(512);
        int n1 = writer.write(randomAccess, buf, 0);
        assertEquals("[{\"id\":1,\"label\":\"a\"},{\"id\":2,\"label\":\"b\"}]", readUtf8(buf, n1));

        int n2 = writer.write(sequential, buf, 0);
        assertEquals("[{\"id\":3,\"label\":\"c\"}]", readUtf8(buf, n2));

        int n3 = writer.write(List.of(), buf, 0);
        assertEquals("[]", readUtf8(buf, n3));
    }

    @Test
    void arrayDirectWriterEncodesObjectArraysIncludingNullElements() {
        DirectJsonWriter<Object> writer = DirectJsonWriters.arrayWriter(ITEM_WRITER, Item.class);
        assertNotNull(writer);
        Item[] items = new Item[]{new Item(7, "x"), null, new Item(8, "y")};
        ByteBuffer buf = ByteBuffer.allocateDirect(512);
        int n = writer.write(items, buf, 0);
        assertEquals("[{\"id\":7,\"label\":\"x\"},null,{\"id\":8,\"label\":\"y\"}]", readUtf8(buf, n));
    }

    @Test
    void responseEntityInlineHeadersStoreUpToFourWithoutMapAndPromoteOnFifth() {
        ResponseEntity<String> empty = ResponseEntity.ok("body");
        assertFalse(empty.hasHeaders());
        assertEquals(0, empty.inlineHeaderCount());

        ResponseEntity<String> four = ResponseEntity.ok("body")
                .header("X-One", "1")
                .header("X-Two", "2")
                .header("X-Three", "3")
                .header("X-Four", "4");
        assertTrue(four.hasHeaders());
        assertTrue(four.usesInlineHeaders());
        assertEquals(4, four.inlineHeaderCount());
        assertEquals("X-Three", four.inlineHeaderName(2));
        assertEquals("3", four.inlineHeaderValue(2));

        // Updating an existing inline header replaces in place without promoting.
        four.header("X-Two", "22");
        assertTrue(four.usesInlineHeaders());
        assertEquals(4, four.inlineHeaderCount());
        assertEquals("22", four.inlineHeaderValue(1));

        // Adding a fifth header promotes cleanly into LinkedHashMap preserving order.
        four.header("X-Five", "5");
        assertFalse(four.usesInlineHeaders());
        Map<String, String> map = four.getHeaders();
        assertEquals(List.of("X-One", "X-Two", "X-Three", "X-Four", "X-Five"), new ArrayList<>(map.keySet()));
        assertEquals("22", map.get("X-Two"));
        assertEquals("5", map.get("X-Five"));
    }

    private static String readUtf8(ByteBuffer buf, int len) {
        assertTrue(len > 0);
        byte[] bytes = new byte[len];
        buf.get(0, bytes, 0, len);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
