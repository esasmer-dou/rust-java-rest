package com.reactor.rust.json;

import com.dslplatform.json.ConfigurationException;
import com.dslplatform.json.DslJson;
import com.dslplatform.json.JsonReader;
import com.dslplatform.json.JsonWriter;
import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.exception.BadRequestException;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.ServiceConfigurationError;

/**
 * DSL-JSON serialization service.
 *
 * Generated configurations are discovered at startup. Thread-local writers and byte-array
 * readers reduce repeated allocation, ClassValue caches avoid ConcurrentHashMap lookups on
 * hot serialize/parse paths, and oversized writers are discarded according to the retention cap.
 */
public final class DslJsonService {

    private static final boolean FAIL_ON_SERVICE_LOADER_ERROR = PropertiesLoader.getBoolean(
            "reactor.rust.json.fail-on-service-loader-error",
            true
    );

    private static int serviceLoaderSkippedConfigurations;

    static DslJson<Object> engine() {
        return Engine.DSL_JSON;
    }

    /** Lazy DSL-JSON engine holder so RawResponse/error/direct-writer-flag paths never boot DslJson or java.sql. */
    private static final class Engine {
        static final DslJson<Object> DSL_JSON;
        static final boolean SERVICE_LOADER_FALLBACK_ACTIVE;
        static final String SERVICE_LOADER_FAILURE_MESSAGE;

        static {
            InitResult result = initializeDslJson();
            DSL_JSON = result.json;
            SERVICE_LOADER_FALLBACK_ACTIVE = result.fallbackActive;
            SERVICE_LOADER_FAILURE_MESSAGE = result.failureMessage;
        }

        static final ClassValue<JsonWriter.WriteObject<Object>> WRITER_BY_CLASS = new ClassValue<>() {
            @Override
            @SuppressWarnings("unchecked")
            protected JsonWriter.WriteObject<Object> computeValue(Class<?> type) {
                return (JsonWriter.WriteObject<Object>) DSL_JSON.tryFindWriter(type);
            }
        };

        static final ClassValue<JsonReader.ReadObject<?>> READER_BY_CLASS = new ClassValue<>() {
            @Override
            protected JsonReader.ReadObject<?> computeValue(Class<?> type) {
                return DSL_JSON.tryFindReader(type);
            }
        };

        private static InitResult initializeDslJson() {
            try {
                ClassLoader classLoader = DslJsonService.class.getClassLoader();
                if (classLoader == null) {
                    classLoader = ClassLoader.getSystemClassLoader();
                }
                DslJson<Object> json = new DslJson<>(
                        new DslJson.Settings<>().includeServiceLoader(classLoader));
                return new InitResult(json, false, "");
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                if (FAIL_ON_SERVICE_LOADER_ERROR) {
                    throw new ExceptionInInitializerError(e);
                }
                try {
                    return new InitResult(
                            new DslJson<>(new DslJson.Settings()),
                            true,
                            e.getClass().getName() + ": " + String.valueOf(e.getMessage())
                    );
                } catch (LinkageError | RuntimeException e2) {
                    return new InitResult(
                            new DslJson<>(),
                            true,
                            failureMessage(e, e2)
                    );
                }
            }
        }
    }

    private static final int WRITER_INITIAL_BYTES = Math.max(
            1024,
            PropertiesLoader.getInt("reactor.rust.json.writer-initial-bytes", 4096)
    );
    private static final int WRITER_RETAIN_MAX_BYTES = Math.max(
            WRITER_INITIAL_BYTES,
            PropertiesLoader.getInt("reactor.rust.json.writer-retain-max-bytes", 256 * 1024)
    );
    private static final boolean DIRECT_WRITER_ENABLED = PropertiesLoader.getBoolean(
            "reactor.rust.json.direct-writer-enabled",
            true
    );

    // Single lazy ThreadLocal holder: read-only threads never allocate a JsonReader and vice versa.
    private static final ThreadLocal<ThreadJsonState> THREAD_STATE = new ThreadLocal<>() {
        @Override
        protected ThreadJsonState initialValue() {
            return new ThreadJsonState();
        }
    };

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    // Pre-allocated empty & null bytes
    private static final byte[] EMPTY_BYTES = new byte[0];
    private static final byte[] NULL_BYTES = "null".getBytes(StandardCharsets.UTF_8);

    // Shared immutable error response templates avoid rebuilding common payloads.
    private static final byte[] ERROR_PREFIX = "{\"error\":\"".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ERROR_SUFFIX = "\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ERROR_TOO_LARGE =
            "{\"error\":\"error response too large\"}".getBytes(StandardCharsets.UTF_8);

    private DslJsonService() {}

    public static void warmup() {
        JsonWriter writer = THREAD_STATE.get().writer();
        writer.reset();
        DirectJsonWriterRegistry.providerCount();
    }

    public static boolean serviceLoaderFallbackActive() {
        return Engine.SERVICE_LOADER_FALLBACK_ACTIVE || serviceLoaderSkippedConfigurations > 0;
    }

    public static int serviceLoaderSkippedConfigurations() {
        return serviceLoaderSkippedConfigurations;
    }

    /** Resolves a cached DSL-JSON reader once at route startup for pre-bound @RequestBody slots. */
    @SuppressWarnings("unchecked")
    public static <T> JsonReader.ReadObject<T> findReader(Class<T> clazz) {
        return clazz == null ? null : (JsonReader.ReadObject<T>) Engine.READER_BY_CLASS.get(clazz);
    }

    /** Resolves a cached DSL-JSON writer once at route startup for pre-bound response descriptors. */
    public static JsonWriter.WriteObject<Object> findWriter(Class<?> clazz) {
        return clazz == null ? null : Engine.WRITER_BY_CLASS.get(clazz);
    }

    /** Resolves an exact generated writer once for startup-compiled response plans. */
    public static <T> DirectJsonWriter<T> findDirectWriter(Class<T> type) {
        return DIRECT_WRITER_ENABLED ? DirectJsonWriterRegistry.findWriter(type) : null;
    }

    public static boolean directWriterEnabled() {
        return DIRECT_WRITER_ENABLED;
    }

    public static String serviceLoaderFailureMessage() {
        return Engine.SERVICE_LOADER_FAILURE_MESSAGE;
    }

    private static JsonWriter newWriter() {
        return Engine.DSL_JSON.newWriter(WRITER_INITIAL_BYTES);
    }

    private static void serializeWithCachedWriter(JsonWriter writer, Object obj) throws IOException {
        JsonWriter.WriteObject<Object> writeObject = Engine.WRITER_BY_CLASS.get(obj.getClass());
        if (writeObject != null) {
            writeObject.write(writer, obj);
        } else {
            Engine.DSL_JSON.serialize(writer, obj);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> JsonReader.ReadObject<T> cachedReader(Class<T> clazz) {
        return clazz == null ? null : (JsonReader.ReadObject<T>) Engine.READER_BY_CLASS.get(clazz);
    }

    /**
     * Serialize object to ByteBuffer (zero-copy compatible).
     *
     * @param obj Object to serialize
     * @param out Target ByteBuffer
     * @param offset Starting position in buffer
     * @return Number of bytes written
     */
    public static int writeToBuffer(Object obj, ByteBuffer out, int offset) {
        if (obj == null) {
            return writeNull(out, offset);
        }

        if (DIRECT_WRITER_ENABLED) {
            @SuppressWarnings("unchecked")
            DirectJsonWriter<Object> directWriter =
                    (DirectJsonWriter<Object>) findDirectWriter(obj.getClass());
            if (directWriter != null) {
                return directWriter.writeScoped(obj, out, offset);
            }
        }

        return writeToBufferWithoutDirectWriter(obj, out, offset);
    }

    /** Serializes after a route-local exact-writer miss has already been cached. */
    public static int writeToBufferWithoutDirectWriter(Object obj, ByteBuffer out, int offset) {
        return writeToBufferWithoutDirectWriter(obj, null, out, offset);
    }

    /** Serializes using a startup-bound DSL-JSON WriteObject when the runtime type matches. */
    public static int writeToBufferWithoutDirectWriter(
            Object obj,
            JsonWriter.WriteObject<Object> preboundWriter,
            ByteBuffer out,
            int offset) {
        if (obj == null) {
            return writeNull(out, offset);
        }

        try {
            ThreadJsonState state = THREAD_STATE.get();
            JsonWriter writer = state.writer();
            try {
                writer.reset();
                if (preboundWriter != null) {
                    preboundWriter.write(writer, obj);
                } else {
                    serializeWithCachedWriter(writer, obj);
                }

                // Write directly to buffer
                byte[] data = writer.getByteBuffer();
                int size = writer.size();

                // Check if buffer has enough capacity
                int remaining = Math.max(0, out.capacity() - offset);
                if (size > remaining) {
                    return -size;
                }

                out.position(offset);
                out.put(data, 0, size);
                return size;
            } finally {
                state.releaseOversizedWriter(writer);
            }
        } catch (Exception e) {
            String errorType = e.getClass().getName();
            String errorMsg = e.getMessage();
            String fullError = errorType + ": " + (errorMsg != null ? errorMsg : "no message");
            throw new RuntimeException("Failed to serialize JSON: " + fullError, e);
        }
    }

    /**
     * Deserialize byte array to object.
     *
     * @param bytes JSON bytes
     * @param clazz Target class
     * @return Deserialized object
     */
    public static <T> T parse(byte[] bytes, Class<T> clazz) {
        return parseBytes(bytes, bytes == null ? 0 : bytes.length, clazz);
    }

    /**
     * Deserialize prefix {@code bytes[0..length)} to object without copying into an exact-sized array.
     *
     * @param bytes JSON bytes buffer
     * @param length number of valid bytes from index 0
     * @param clazz Target class
     * @return Deserialized object
     */
    public static <T> T parseBytes(byte[] bytes, int length, Class<T> clazz) {
        if (bytes == null || length <= 0) return null;
        if (length > bytes.length) {
            throw new IllegalArgumentException("JSON byte length exceeds buffer length");
        }
        try {
            JsonReader.ReadObject<T> readObject = cachedReader(clazz);
            if (readObject != null) {
                JsonReader<Object> reader = THREAD_STATE.get().byteArrayReader();
                try {
                    reader.process(bytes, length);
                    reader.getNextToken();
                    if (reader.wasNull()) return null;
                    return readObject.read(reader);
                } finally {
                    reader.process(EMPTY_BYTES, 0);
                }
            }
            return Engine.DSL_JSON.deserialize(clazz, bytes, length);
        } catch (ConfigurationException e) {
            throw new IllegalStateException("No JSON reader registered for " + clazz.getName(), e);
        } catch (IOException e) {
            throw new BadRequestException("Malformed JSON request body", e);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse JSON: " + e.getMessage(), e);
        }
    }

    private static int writeNull(ByteBuffer out, int offset) {
        int remaining = Math.max(0, out.capacity() - offset);
        if (NULL_BYTES.length > remaining) {
            return -NULL_BYTES.length;
        }
        out.position(offset);
        out.put(NULL_BYTES);
        return NULL_BYTES.length;
    }

    /** Deserializes a JSON array without constructing a reflective parameterized type. */
    public static <T> java.util.List<T> parseList(byte[] bytes, Class<T> elementType) {
        if (bytes == null || bytes.length == 0) return java.util.List.of();
        try {
            JsonReader.ReadObject<T> readObject = cachedReader(elementType);
            if (readObject != null) {
                JsonReader<Object> reader = THREAD_STATE.get().byteArrayReader();
                try {
                    reader.process(bytes, bytes.length);
                    reader.getNextToken();
                    if (reader.wasNull()) return null;
                    return reader.readCollection(readObject);
                } finally {
                    reader.process(EMPTY_BYTES, 0);
                }
            }
            return Engine.DSL_JSON.deserializeList(elementType, bytes, bytes.length);
        } catch (ConfigurationException e) {
            throw new IllegalStateException("No JSON reader registered for " + elementType.getName(), e);
        } catch (IOException e) {
            throw new BadRequestException("Malformed JSON array", e);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse JSON array: " + e.getMessage(), e);
        }
    }

    /** Deserializes a JSON array using a pre-bound element reader when available. */
    @SuppressWarnings("unchecked")
    public static <T> java.util.List<T> parseListWithReader(
            byte[] bytes,
            Class<T> elementType,
            JsonReader.ReadObject<?> preboundReader) {
        if (bytes == null || bytes.length == 0) return java.util.List.of();
        JsonReader.ReadObject<T> readObject = preboundReader != null
                ? (JsonReader.ReadObject<T>) preboundReader
                : cachedReader(elementType);
        if (readObject == null) {
            return parseList(bytes, elementType);
        }
        try {
            JsonReader<Object> reader = THREAD_STATE.get().byteArrayReader();
            try {
                reader.process(bytes, bytes.length);
                reader.getNextToken();
                if (reader.wasNull()) return null;
                return reader.readCollection(readObject);
            } finally {
                reader.process(EMPTY_BYTES, 0);
            }
        } catch (ConfigurationException e) {
            throw new IllegalStateException("No JSON reader registered for " + elementType.getName(), e);
        } catch (IOException e) {
            throw new BadRequestException("Malformed JSON array", e);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse JSON array: " + e.getMessage(), e);
        }
    }

    public static byte[] toBytes(Object obj) {
        if (obj == null) {
            return NULL_BYTES;
        }

        if (DIRECT_WRITER_ENABLED) {
            @SuppressWarnings("unchecked")
            DirectJsonWriter<Object> directWriter =
                    (DirectJsonWriter<Object>) findDirectWriter(obj.getClass());
            if (directWriter != null) {
                ThreadJsonState state = THREAD_STATE.get();
                ByteBuffer staging = state.directBytesBuffer();
                int written = directWriter.writeScoped(obj, staging, 0);
                if (written >= 0) {
                    return Arrays.copyOf(staging.array(), written);
                }
                int needed = -written;
                if (needed > 0) {
                    byte[] exact = new byte[needed];
                    int retry = directWriter.writeScoped(obj, ByteBuffer.wrap(exact), 0);
                    if (retry == needed) {
                        return exact;
                    }
                    if (retry >= 0) {
                        return Arrays.copyOf(exact, retry);
                    }
                }
            }
        }

        try {
            ThreadJsonState state = THREAD_STATE.get();
            JsonWriter writer = state.writer();
            try {
                writer.reset();
                serializeWithCachedWriter(writer, obj);
                return Arrays.copyOf(writer.getByteBuffer(), writer.size());
            } finally {
                state.releaseOversizedWriter(writer);
            }
        } catch (Exception e) {
            String errorType = e.getClass().getName();
            String errorMsg = e.getMessage();
            String fullError = errorType + ": " + (errorMsg != null ? errorMsg : "no message");
            throw new RuntimeException("Failed to serialize JSON: " + fullError, e);
        }
    }

    private static final int PUBLIC_PARSE_SCRATCH_MAX_BYTES = 4096;
    private static final int DIRECT_PARSE_SCRATCH_MAX_BYTES = 64 * 1024;

    /**
     * Deserialize directly from a ByteBuffer-backed stream.
     * For small payloads with a cached reader, performs a single bulk copy into a reusable
     * thread-local scratch array without allocating a stream wrapper.
     */
    public static <T> T parse(ByteBuffer buffer, int length, Class<T> clazz) {
        return parseInternal(buffer, 0, length, clazz, null, PUBLIC_PARSE_SCRATCH_MAX_BYTES);
    }

    /** Deserializes a slice of {@code buffer} starting at {@code offset} with length {@code length}. */
    public static <T> T parse(ByteBuffer buffer, int offset, int length, Class<T> clazz) {
        return parseInternal(buffer, offset, length, clazz, null, DIRECT_PARSE_SCRATCH_MAX_BYTES);
    }

    /** Deserializes a ByteBuffer slice using a pre-bound reader when available. */
    public static <T> T parse(
            ByteBuffer buffer,
            int offset,
            int length,
            Class<T> clazz,
            JsonReader.ReadObject<?> preboundReader) {
        return parseInternal(buffer, offset, length, clazz, preboundReader, DIRECT_PARSE_SCRATCH_MAX_BYTES);
    }

    @SuppressWarnings("unchecked")
    private static <T> T parseInternal(
            ByteBuffer buffer,
            int offset,
            int length,
            Class<T> clazz,
            JsonReader.ReadObject<?> preboundReader,
            int scratchLimit) {
        if (buffer == null || length <= 0) return null;
        int safeLen = Math.min(length, Math.max(0, buffer.capacity() - offset));
        if (safeLen > 0 && safeLen <= scratchLimit) {
            JsonReader.ReadObject<T> readObject = preboundReader != null
                    ? (JsonReader.ReadObject<T>) preboundReader
                    : cachedReader(clazz);
            if (readObject != null) {
                ThreadJsonState state = THREAD_STATE.get();
                byte[] scratch = state.parseScratch(safeLen);
                int end = offset + safeLen;
                ByteBuffer view = end > buffer.limit() ? buffer.duplicate().limit(end) : buffer;
                view.get(offset, scratch, 0, safeLen);
                JsonReader<Object> reader = state.byteArrayReader();
                try {
                    reader.process(scratch, safeLen);
                    reader.getNextToken();
                    if (reader.wasNull()) return null;
                    return readObject.read(reader);
                } catch (ConfigurationException e) {
                    throw new IllegalStateException("No JSON reader registered for " + clazz.getName(), e);
                } catch (IOException e) {
                    throw new BadRequestException("Malformed JSON request body", e);
                } catch (Exception e) {
                    throw new RuntimeException("Failed to parse JSON: " + e.getMessage(), e);
                } finally {
                    reader.process(EMPTY_BYTES, 0);
                    state.releaseOversizedParseScratch();
                }
            }
        }
        ByteBufferInputStream input = null;
        try {
            input = new ByteBufferInputStream(buffer, offset, safeLen);
            return Engine.DSL_JSON.deserialize(clazz, input);
        } catch (ConfigurationException e) {
            throw new IllegalStateException("No JSON reader registered for " + clazz.getName(), e);
        } catch (IOException e) {
            throw new BadRequestException("Malformed JSON request body", e);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse JSON: " + e.getMessage(), e);
        } finally {
            // A cached JSON reader may retain its stream, but never its native input alias.
            if (input != null) input.close();
        }
    }

    /** Parses JSON from a byte[] using a pre-bound reader when available. */
    @SuppressWarnings("unchecked")
    public static <T> T parseBytesWithReader(
            byte[] bytes,
            int length,
            Class<T> clazz,
            JsonReader.ReadObject<?> preboundReader) {
        if (bytes == null || length <= 0) return null;
        if (length > bytes.length) {
            throw new IllegalArgumentException("JSON byte length exceeds buffer length");
        }
        JsonReader.ReadObject<T> readObject = preboundReader != null
                ? (JsonReader.ReadObject<T>) preboundReader
                : cachedReader(clazz);
        if (readObject == null) {
            return parseBytes(bytes, length, clazz);
        }
        try {
            JsonReader<Object> reader = THREAD_STATE.get().byteArrayReader();
            try {
                reader.process(bytes, length);
                reader.getNextToken();
                if (reader.wasNull()) return null;
                return readObject.read(reader);
            } finally {
                reader.process(EMPTY_BYTES, 0);
            }
        } catch (ConfigurationException e) {
            throw new IllegalStateException("No JSON reader registered for " + clazz.getName(), e);
        } catch (IOException e) {
            throw new BadRequestException("Malformed JSON request body", e);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse JSON: " + e.getMessage(), e);
        }
    }

    private static final class ThreadJsonState {
        private JsonWriter writer;
        // Dedicated byte[]-only reader (zero stream refill buffer retained).
        private JsonReader<Object> byteArrayReader;
        private byte[] parseScratch;
        private ByteBuffer directBytesBuffer;

        private static final int PARSE_SCRATCH_RETAIN_MAX_BYTES = 16 * 1024;

        private ByteBuffer directBytesBuffer() {
            ByteBuffer current = directBytesBuffer;
            if (current == null) {
                current = ByteBuffer.wrap(new byte[WRITER_INITIAL_BYTES]);
                directBytesBuffer = current;
            } else {
                current.clear();
            }
            return current;
        }

        private byte[] parseScratch(int minLength) {
            byte[] buf = parseScratch;
            if (buf == null || buf.length < minLength) {
                int cap = Math.max(4096, Integer.highestOneBit(minLength - 1) << 1);
                buf = new byte[Math.min(cap, DIRECT_PARSE_SCRATCH_MAX_BYTES)];
                parseScratch = buf;
            }
            return buf;
        }

        private void releaseOversizedParseScratch() {
            byte[] buf = parseScratch;
            if (buf != null && buf.length > PARSE_SCRATCH_RETAIN_MAX_BYTES) {
                parseScratch = null;
            }
        }

        private JsonWriter writer() {
            JsonWriter current = writer;
            if (current == null) {
                current = newWriter();
                writer = current;
            }
            return current;
        }

        private void releaseOversizedWriter(JsonWriter current) {
            if (current.getByteBuffer().length > WRITER_RETAIN_MAX_BYTES) {
                writer = newWriter();
            }
        }

        private JsonReader<Object> byteArrayReader() {
            JsonReader<Object> current = byteArrayReader;
            if (current == null) {
                current = Engine.DSL_JSON.newReader(EMPTY_BYTES, 0);
                byteArrayReader = current;
            }
            return current;
        }
    }

    private static final class ByteBufferInputStream extends InputStream {
        private ByteBuffer buffer;
        private final int endOffset;
        private int position;

        private ByteBufferInputStream(ByteBuffer buffer, int length) {
            this(buffer, 0, Math.min(Math.max(0, length), buffer.capacity()));
        }

        private ByteBufferInputStream(ByteBuffer buffer, int offset, int length) {
            int end = offset + length;
            // Absolute reads preserve caller state; only limit expansion needs a private view.
            this.buffer = end > buffer.limit() ? buffer.duplicate().limit(end) : buffer;
            this.position = offset;
            this.endOffset = end;
        }

        @Override
        public int read() throws IOException {
            if (buffer == null) throw new IOException("Request decode scope is closed");
            if (position >= endOffset) {
                return -1;
            }
            int value = buffer.get(position) & 0xFF;
            position++;
            return value;
        }

        @Override
        public int read(byte[] bytes, int off, int len) throws IOException {
            if (buffer == null) throw new IOException("Request decode scope is closed");
            Objects.checkFromIndexSize(off, len, bytes.length);
            if (len == 0) return 0;
            if (position >= endOffset) {
                return -1;
            }
            int toRead = Math.min(len, endOffset - position);
            buffer.get(position, bytes, off, toRead);
            position += toRead;
            return toRead;
        }

        @Override
        public void close() {
            buffer = null;
        }
    }

    /**
     * Write error response to buffer - fast path with pre-allocated byte arrays.
     * Avoids string concatenation and temporary byte array allocation.
     *
     * @param message Error message (will be JSON escaped)
     * @param out Target ByteBuffer
     * @param offset Starting position in buffer
     * @return Number of bytes written
     */
    public static int writeErrorToBuffer(String message, ByteBuffer out, int offset) {
        if (offset < 0 || offset > out.limit()) {
            throw new IllegalArgumentException("offset is outside target buffer");
        }
        String escaped = escapeJson(message);
        byte[] escapedBytes = escaped.getBytes(StandardCharsets.UTF_8);

        int totalSize = ERROR_PREFIX.length + escapedBytes.length + ERROR_SUFFIX.length;
        int remaining = out.limit() - offset;
        if (totalSize > remaining) {
            if (ERROR_TOO_LARGE.length > remaining) {
                throw new IllegalArgumentException("target buffer is too small for JSON error response");
            }
            out.position(offset);
            out.put(ERROR_TOO_LARGE);
            return ERROR_TOO_LARGE.length;
        }

        out.position(offset);
        out.put(ERROR_PREFIX);
        out.put(escapedBytes);
        out.put(ERROR_SUFFIX);

        return totalSize;
    }

    /**
     * Escape special characters in JSON string.
     */
    private static String escapeJson(String s) {
        if (s == null) return "null";
        StringBuilder escaped = null;
        int copyFrom = 0;
        for (int i = 0; i < s.length(); i++) {
            char current = s.charAt(i);
            String replacement = switch (current) {
                case '\"' -> "\\\"";
                case '\\' -> "\\\\";
                case '\b' -> "\\b";
                case '\f' -> "\\f";
                case '\n' -> "\\n";
                case '\r' -> "\\r";
                case '\t' -> "\\t";
                default -> null;
            };
            if (replacement == null && current >= 0x20) {
                continue;
            }
            if (escaped == null) {
                escaped = new StringBuilder(s.length() + 16);
            }
            escaped.append(s, copyFrom, i);
            if (replacement != null) {
                escaped.append(replacement);
            } else {
                escaped.append("\\u00")
                        .append(HEX[(current >>> 4) & 0xf])
                        .append(HEX[current & 0xf]);
            }
            copyFrom = i + 1;
        }
        return escaped == null ? s : escaped.append(s, copyFrom, s.length()).toString();
    }

    private static String failureMessage(Throwable primary, Throwable fallback) {
        String primaryMessage = primary.getClass().getName() + ": " + String.valueOf(primary.getMessage());
        String fallbackMessage = fallback.getClass().getName() + ": " + String.valueOf(fallback.getMessage());
        return primaryMessage + "; fallback failed: " + fallbackMessage;
    }

    /**
     * Serialize object to byte array.
     * Uses ThreadLocal writer for reduced allocation.
     */
    public static byte[] serialize(Object obj) {
        if (obj == null) return NULL_BYTES;
        ThreadJsonState state = THREAD_STATE.get();
        JsonWriter writer = state.writer();
        try {
            writer.reset();
            serializeWithCachedWriter(writer, obj);
            return writer.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize JSON: " + e.getMessage(), e);
        } finally {
            state.releaseOversizedWriter(writer);
        }
    }

    /**
     * Get the size of serialized object without allocating byte array.
     * Useful for pre-sizing buffers.
     */
    public static int getSerializedSize(Object obj) {
        if (obj == null) return NULL_BYTES.length;
        ThreadJsonState state = THREAD_STATE.get();
        JsonWriter writer = state.writer();
        try {
            writer.reset();
            serializeWithCachedWriter(writer, obj);
            return writer.size();
        } catch (Exception e) {
            throw new RuntimeException("Failed to get serialized size: " + e.getMessage(), e);
        } finally {
            state.releaseOversizedWriter(writer);
        }
    }

    private static final class InitResult {
        final DslJson<Object> json;
        final boolean fallbackActive;
        final String failureMessage;

        private InitResult(DslJson<Object> json, boolean fallbackActive, String failureMessage) {
            this.json = json;
            this.fallbackActive = fallbackActive;
            this.failureMessage = failureMessage;
        }
    }
}
