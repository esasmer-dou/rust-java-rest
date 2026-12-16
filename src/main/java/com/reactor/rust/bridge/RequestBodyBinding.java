package com.reactor.rust.bridge;

import com.dslplatform.json.JsonReader;
import com.reactor.rust.exception.BadRequestException;
import com.reactor.rust.json.DslJsonService;

import java.nio.ByteBuffer;

/** Shared body semantics; no lease, pool, or per-request ownership wrapper. */
final class RequestBodyBinding {
    private RequestBodyBinding() {
    }

    static void validateOptions(Class<?> type, int maxRetainedBytes) {
        if (maxRetainedBytes < 0 || maxRetainedBytes > 0 && type != ByteBuffer.class) {
            throw new IllegalArgumentException(
                    "@RequestBody maxRetainedBytes must be non-negative and requires ByteBuffer when positive");
        }
    }

    static void validateScopedDto(Class<?> type) {
        if (type.isPrimitive() || type.isArray() || type.isInterface() || type.isEnum()
                || java.lang.reflect.Modifier.isAbstract(type.getModifiers())
                || type.getName().startsWith("java.") || java.io.InputStream.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException("scopedNativeDecode requires a concrete application DTO, not a raw body or scalar");
        }
    }

    static Object resolve(byte[] body, Class<?> type, boolean required, int maxRetainedBytes) {
        return resolve(body, type, required, maxRetainedBytes, null);
    }

    static Object resolve(
            byte[] body, Class<?> type, boolean required, int maxRetainedBytes,
            JsonReader.ReadObject<?> preboundReader) {
        int length = body == null ? 0 : body.length;
        checkBody(length, required, maxRetainedBytes);
        if (length == 0) return null;
        if (type == byte[].class) return body;
        // JNI async input is already Java-owned; never copy it again for retention.
        if (type == ByteBuffer.class) {
            ByteBuffer view = ByteBuffer.wrap(body);
            return maxRetainedBytes > 0 ? view.asReadOnlyBuffer() : view;
        }
        return DslJsonService.parseBytesWithReader(body, length, type, preboundReader);
    }

    static Object resolveDirect(
            ByteBuffer body, int length, Class<?> type, boolean required, int maxRetainedBytes) {
        return resolveDirect(body, length, type, required, maxRetainedBytes, true, null);
    }

    static Object resolveDirect(
            ByteBuffer body, int length, Class<?> type, boolean required, int maxRetainedBytes,
            boolean allowBorrow) {
        return resolveDirect(body, length, type, required, maxRetainedBytes, allowBorrow, null);
    }

    static Object resolveDirect(
            ByteBuffer body, int length, Class<?> type, boolean required, int maxRetainedBytes,
            boolean allowBorrow, JsonReader.ReadObject<?> preboundReader) {
        checkedLength(body, length);
        checkBody(length, required, maxRetainedBytes);
        if (length == 0) return null;
        if (type == ByteBuffer.class) {
            if (maxRetainedBytes > 0) return ByteBuffer.wrap(copy(body, length)).asReadOnlyBuffer();
            // Completing or cancelling a future cannot revoke an escaped ByteBuffer view.
            if (!allowBorrow) {
                throw new IllegalStateException(
                        "Async @RequestBody ByteBuffer requires Java-owned input or maxRetainedBytes > 0; "
                                + "native borrowing is unsupported");
            }
            return readOnlyView(body, length);
        }
        if (type == byte[].class) return copy(body, length);
        return DslJsonService.parse(body, 0, length, type, preboundReader);
    }

    static Object resolveBinarySlice(
            byte[] envelope,
            int bodyOffset,
            int length,
            ByteBuffer inBuffer,
            byte[] bodyScratch,
            Class<?> type,
            boolean required,
            int maxRetainedBytes,
            boolean allowBorrow) {
        return resolveBinarySlice(
                envelope, bodyOffset, length, inBuffer, bodyScratch, type, required, maxRetainedBytes, allowBorrow, null);
    }

    static Object resolveBinarySlice(
            byte[] envelope,
            int bodyOffset,
            int length,
            ByteBuffer inBuffer,
            byte[] bodyScratch,
            Class<?> type,
            boolean required,
            int maxRetainedBytes,
            boolean allowBorrow,
            JsonReader.ReadObject<?> preboundReader) {
        checkBody(length, required, maxRetainedBytes);
        if (length == 0) return null;
        if (type == ByteBuffer.class) {
            if (maxRetainedBytes > 0) {
                byte[] copy = new byte[length];
                if (inBuffer != null) {
                    inBuffer.get(bodyOffset, copy, 0, length);
                } else {
                    System.arraycopy(envelope, bodyOffset, copy, 0, length);
                }
                return ByteBuffer.wrap(copy).asReadOnlyBuffer();
            }
            if (!allowBorrow) {
                throw new IllegalStateException(
                        "Async @RequestBody ByteBuffer requires Java-owned input or maxRetainedBytes > 0; "
                                + "native borrowing is unsupported");
            }
            return inBuffer.slice(bodyOffset, length).asReadOnlyBuffer();
        }
        if (type == byte[].class) {
            byte[] copy = new byte[length];
            if (inBuffer != null) {
                inBuffer.get(bodyOffset, copy, 0, length);
            } else {
                System.arraycopy(envelope, bodyOffset, copy, 0, length);
            }
            return copy;
        }
        if (inBuffer != null) {
            return DslJsonService.parse(inBuffer, bodyOffset, length, type, preboundReader);
        }
        if (bodyOffset == 0) {
            return DslJsonService.parseBytesWithReader(envelope, length, type, preboundReader);
        }
        if (bodyScratch != null && length <= bodyScratch.length) {
            System.arraycopy(envelope, bodyOffset, bodyScratch, 0, length);
            return DslJsonService.parseBytesWithReader(bodyScratch, length, type, preboundReader);
        }
        byte[] bodyBytes = java.util.Arrays.copyOfRange(envelope, bodyOffset, bodyOffset + length);
        return DslJsonService.parseBytesWithReader(bodyBytes, length, type, preboundReader);
    }

    static int checkedLength(ByteBuffer body, int length) {
        if (length < 0 || body == null && length != 0 || body != null && length > body.limit()) {
            throw new BadRequestException("Invalid request body length");
        }
        return length;
    }

    static ByteBuffer readOnlyView(ByteBuffer body, int length) {
        // Native JNI input already has exact capacity: keep its existing single-view cost.
        if (body.capacity() == length) return body.asReadOnlyBuffer().clear();
        // A limit alone is insufficient: clear() must not expose bytes beyond the body.
        return body.slice(0, length).asReadOnlyBuffer();
    }

    private static byte[] copy(ByteBuffer body, int length) {
        byte[] bytes = new byte[length];
        body.get(0, bytes);
        return bytes;
    }

    private static void checkBody(int length, boolean required, int maxRetainedBytes) {
        if (maxRetainedBytes > 0 && length > maxRetainedBytes) {
            throw new BadRequestException("Request body exceeds maxRetainedBytes");
        }
        if (length == 0 && required) throw new BadRequestException("Request body is required");
    }
}
