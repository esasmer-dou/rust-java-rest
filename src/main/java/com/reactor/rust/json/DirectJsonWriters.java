package com.reactor.rust.json;

import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.List;
import java.util.RandomAccess;

/**
 * Container {@link DirectJsonWriter} adapters for {@link List}, {@link Collection}, and object arrays
 * whose elements have a generated {@link DirectJsonWriter} supporting {@link DirectJsonWriter#writeElement}.
 */
public final class DirectJsonWriters {

    private DirectJsonWriters() {}

    @SuppressWarnings("unchecked")
    public static DirectJsonWriter<Object> collectionWriter(
            DirectJsonWriter<Object> elementWriter,
            Class<?> elementType
    ) {
        if (elementWriter == null || elementType == null || !elementWriter.supportsElementWrite()) {
            return null;
        }
        return new CollectionDirectWriter(elementWriter, elementType);
    }

    @SuppressWarnings("unchecked")
    public static DirectJsonWriter<Object> arrayWriter(
            DirectJsonWriter<Object> elementWriter,
            Class<?> elementType
    ) {
        if (elementWriter == null || elementType == null || !elementWriter.supportsElementWrite()) {
            return null;
        }
        return new ArrayDirectWriter(elementWriter, elementType);
    }

    private static void writeFallbackElement(Object elem, JsonBufferWriter json) {
        byte[] encoded = DslJsonService.toBytes(elem);
        json.rawAscii(encoded);
    }

    private static final class CollectionDirectWriter implements DirectJsonWriter<Object> {
        private final DirectJsonWriter<Object> elementWriter;
        private final Class<?> elementType;

        private CollectionDirectWriter(DirectJsonWriter<Object> elementWriter, Class<?> elementType) {
            this.elementWriter = elementWriter;
            this.elementType = elementType;
        }

        @Override
        public int write(Object value, ByteBuffer out, int offset) {
            JsonBufferWriter json = JsonBufferWriter.reusableStaged(out, offset);
            writeElement(value, json);
            return json.result();
        }

        @Override
        public int writeFramed(Object value, JsonBufferWriter json, ByteBuffer out, int offset) {
            writeElement(value, json);
            return json.result();
        }

        @Override
        public boolean supportsElementWrite() {
            return true;
        }

        @Override
        public void writeElement(Object value, JsonBufferWriter json) {
            if (value == null) {
                json.nullValue();
                return;
            }
            json.beginArray();
            if (value instanceof List<?> list && value instanceof RandomAccess) {
                for (int i = 0, n = list.size(); i < n; i++) {
                    if (i > 0) json.comma();
                    Object elem = list.get(i);
                    if (elem == null) {
                        json.nullValue();
                    } else if (elem.getClass() == elementType) {
                        elementWriter.writeElement(elem, json);
                    } else {
                        writeFallbackElement(elem, json);
                    }
                }
            } else {
                Collection<?> col = (Collection<?>) value;
                boolean first = true;
                for (Object elem : col) {
                    if (!first) json.comma();
                    first = false;
                    if (elem == null) {
                        json.nullValue();
                    } else if (elem.getClass() == elementType) {
                        elementWriter.writeElement(elem, json);
                    } else {
                        writeFallbackElement(elem, json);
                    }
                }
            }
            json.endArray();
        }
    }

    private static final class ArrayDirectWriter implements DirectJsonWriter<Object> {
        private final DirectJsonWriter<Object> elementWriter;
        private final Class<?> elementType;

        private ArrayDirectWriter(DirectJsonWriter<Object> elementWriter, Class<?> elementType) {
            this.elementWriter = elementWriter;
            this.elementType = elementType;
        }

        @Override
        public int write(Object value, ByteBuffer out, int offset) {
            JsonBufferWriter json = JsonBufferWriter.reusableStaged(out, offset);
            writeElement(value, json);
            return json.result();
        }

        @Override
        public int writeFramed(Object value, JsonBufferWriter json, ByteBuffer out, int offset) {
            writeElement(value, json);
            return json.result();
        }

        @Override
        public boolean supportsElementWrite() {
            return true;
        }

        @Override
        public void writeElement(Object value, JsonBufferWriter json) {
            if (value == null) {
                json.nullValue();
                return;
            }
            Object[] arr = (Object[]) value;
            json.beginArray();
            for (int i = 0; i < arr.length; i++) {
                if (i > 0) json.comma();
                Object elem = arr[i];
                if (elem == null) {
                    json.nullValue();
                } else if (elem.getClass() == elementType) {
                    elementWriter.writeElement(elem, json);
                } else {
                    writeFallbackElement(elem, json);
                }
            }
            json.endArray();
        }
    }
}
