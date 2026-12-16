package com.reactor.rust.bridge;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Lazy raw request view allocated only for guarded routes. */
public final class RequestGuardContext {
    private String pathParameters;
    private String query;
    private String headers;
    private byte[] body;

    // Optional scoped binary-envelope backing (cleared before the request returns).
    private byte[] binaryEnvelope;
    private int binaryLimit;
    private java.nio.ByteBuffer binaryBuffer;
    private int binaryFullLength;
    private int headerOffset = -1;
    private int headerCount;
    private int bodyOffset = -1;
    private int bodyLength;

    public RequestGuardContext(String pathParameters, String query, String headers, byte[] body) {
        this.pathParameters = pathParameters;
        this.query = query;
        this.headers = headers;
        this.body = body;
    }

    RequestGuardContext() {
    }

    static RequestGuardContext fromBinaryCopy(byte[] envelope, int limit) {
        RequestGuardContext ctx = new RequestGuardContext();
        ctx.resetBinary(Arrays.copyOf(envelope, limit), limit);
        return ctx;
    }

    void resetBinary(byte[] envelope, int limit) {
        resetBinary(envelope, limit, null, limit);
    }

    void resetBinary(byte[] envelope, int metaLimit, java.nio.ByteBuffer inBuffer, int fullLength) {
        this.binaryEnvelope = envelope;
        this.binaryLimit = metaLimit;
        this.binaryBuffer = inBuffer;
        this.binaryFullLength = fullLength;
        this.headerOffset = -1;
        this.headerCount = 0;
        this.bodyOffset = -1;
        this.bodyLength = 0;
        this.pathParameters = null;
        this.query = null;
        this.headers = null;
        this.body = null;
    }

    void resetText(String pathParameters, String query, String headers, byte[] body) {
        this.binaryEnvelope = null;
        this.binaryLimit = 0;
        this.binaryBuffer = null;
        this.binaryFullLength = 0;
        this.headerOffset = -1;
        this.headerCount = 0;
        this.bodyOffset = -1;
        this.bodyLength = 0;
        this.pathParameters = pathParameters;
        this.query = query;
        this.headers = headers;
        this.body = body;
    }

    void clearText() {
        this.pathParameters = null;
        this.query = null;
        this.headers = null;
        this.body = null;
    }

    void clearBinary() {
        this.binaryEnvelope = null;
        this.binaryLimit = 0;
        this.binaryBuffer = null;
        this.binaryFullLength = 0;
        this.headerOffset = -1;
        this.headerCount = 0;
        this.bodyOffset = -1;
        this.bodyLength = 0;
        this.pathParameters = null;
        this.query = null;
        this.headers = null;
        this.body = null;
    }

    public String pathParameters() {
        if (pathParameters == null && binaryEnvelope != null) {
            materializeBinaryMetadata();
        }
        return pathParameters;
    }

    public String query() {
        if (query == null && binaryEnvelope != null) {
            materializeBinaryMetadata();
        }
        return query;
    }

    public byte[] body() {
        if (body == null && binaryEnvelope != null) {
            if (bodyOffset < 0) {
                locateBinaryBody();
            }
            if (bodyLength <= 0) {
                body = new byte[0];
            } else if (binaryBuffer != null) {
                byte[] copy = new byte[bodyLength];
                binaryBuffer.get(bodyOffset, copy, 0, bodyLength);
                body = copy;
            } else {
                body = Arrays.copyOfRange(binaryEnvelope, bodyOffset, bodyOffset + bodyLength);
            }
        }
        return body;
    }

    public String header(String name) {
        if (name == null || name.isEmpty()) return null;
        byte[] env = binaryEnvelope;
        if (env != null) {
            return findBinaryHeader(env, name);
        }
        if (headers == null || headers.isEmpty()) return null;
        int start = 0;
        int length = headers.length();
        while (start < length) {
            int end = headers.indexOf('\n', start);
            if (end < 0) end = length;
            int separator = headers.indexOf(':', start);
            if (separator > start && separator < end) {
                int keyStart = start;
                while (keyStart < separator && Character.isWhitespace(headers.charAt(keyStart))) keyStart++;
                int keyEnd = separator;
                while (keyEnd > keyStart && Character.isWhitespace(headers.charAt(keyEnd - 1))) keyEnd--;
                if (keyEnd - keyStart == name.length()
                        && headers.regionMatches(true, keyStart, name, 0, name.length())) {
                    int valueStart = separator + 1;
                    while (valueStart < end && Character.isWhitespace(headers.charAt(valueStart))) valueStart++;
                    int valueEnd = end;
                    while (valueEnd > valueStart && Character.isWhitespace(headers.charAt(valueEnd - 1))) valueEnd--;
                    return headers.substring(valueStart, valueEnd);
                }
            }
            start = end + 1;
        }
        return null;
    }

    private String findBinaryHeader(byte[] buf, String name) {
        int limit = binaryLimit;
        if (limit < 10) return null;
        int off = headerOffset;
        int count;
        if (off < 0) {
            int pathCount = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
            int queryCount = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
            count = ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF);
            int cursor = skipPairs(buf, 10, limit, pathCount);
            if (cursor < 0) return null;
            cursor = skipPairs(buf, cursor, limit, queryCount);
            if (cursor < 0) return null;
            headerOffset = cursor;
            headerCount = count;
            off = cursor;
        } else {
            count = headerCount;
        }
        if (count == 0) return null;
        int nameLen = name.length();
        int cursor = off;
        for (int i = 0; i < count; i++) {
            if (limit - cursor < 2) return null;
            int kLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2;
            if (limit - cursor < kLen + 2) return null;
            int keyStart = cursor;
            cursor += kLen;
            int vLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2;
            if (limit - cursor < vLen) return null;
            int valStart = cursor;
            cursor += vLen;
            if (kLen == nameLen && asciiEqualsIgnoreCase(buf, keyStart, kLen, name)) {
                int vs = valStart;
                int ve = valStart + vLen;
                while (vs < ve && (buf[vs] & 0xFF) <= ' ') vs++;
                while (ve > vs && (buf[ve - 1] & 0xFF) <= ' ') ve--;
                return CompiledRouteInvoker.decodeUtf8Fast(buf, vs, ve - vs);
            }
        }
        return null;
    }

    private void locateBinaryBody() {
        byte[] buf = binaryEnvelope;
        int limit = binaryLimit;
        if (buf == null || limit < 10) {
            bodyOffset = 0;
            bodyLength = 0;
            return;
        }
        int pathCount = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
        int queryCount = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
        int hCount = ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF);
        int bLen = ((buf[6] & 0xFF) << 24) | ((buf[7] & 0xFF) << 16)
                | ((buf[8] & 0xFF) << 8) | (buf[9] & 0xFF);
        int cursor = skipPairs(buf, 10, limit, pathCount);
        if (cursor >= 0) cursor = skipPairs(buf, cursor, limit, queryCount);
        if (cursor >= 0) {
            headerOffset = cursor;
            headerCount = hCount;
            cursor = skipPairs(buf, cursor, limit, hCount);
        }
        int fullLimit = binaryBuffer != null ? binaryFullLength : limit;
        if (cursor < 0 || bLen < 0 || fullLimit - cursor < bLen) {
            bodyOffset = 0;
            bodyLength = 0;
        } else {
            bodyOffset = cursor;
            bodyLength = bLen;
        }
    }

    private void materializeBinaryMetadata() {
        byte[] buf = binaryEnvelope;
        int limit = binaryLimit;
        if (buf == null || limit < 10) {
            pathParameters = "";
            query = "";
            return;
        }
        int pathCount = ((buf[0] & 0xFF) << 8) | (buf[1] & 0xFF);
        int queryCount = ((buf[2] & 0xFF) << 8) | (buf[3] & 0xFF);
        int[] cursorBox = new int[] {10};
        pathParameters = HandlerRegistry.decodeBinaryPairsAsQuery(buf, cursorBox, limit, pathCount, false);
        query = HandlerRegistry.decodeBinaryPairsAsQuery(buf, cursorBox, limit, queryCount, true);
        headerOffset = cursorBox[0];
        headerCount = ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF);
    }

    private static int skipPairs(byte[] buf, int cursor, int limit, int count) {
        for (int i = 0; i < count; i++) {
            if (limit - cursor < 2) return -1;
            int kLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2 + kLen;
            if (limit - cursor < 2) return -1;
            int vLen = ((buf[cursor] & 0xFF) << 8) | (buf[cursor + 1] & 0xFF);
            cursor += 2 + vLen;
            if (cursor > limit) return -1;
        }
        return cursor;
    }

    private static boolean asciiEqualsIgnoreCase(byte[] buf, int off, int len, String name) {
        for (int i = 0; i < len; i++) {
            int b = buf[off + i] & 0xFF;
            char c = name.charAt(i);
            if (b != c) {
                int lb = (b >= 'A' && b <= 'Z') ? (b + 32) : b;
                int lc = (c >= 'A' && c <= 'Z') ? (c + 32) : c;
                if (lb != lc) return false;
            }
        }
        return true;
    }
}
