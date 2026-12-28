package com.reactor.rust.util;

/**
 * ThreadLocal pools for FastMap instances.
 * Reuses map storage across requests handled by the same thread.
 */
public final class PooledMaps {

    private PooledMaps() {}

    private static final class FastMapThreadLocal extends ThreadLocal<FastMap> {
        @Override
        protected FastMap initialValue() {
            return new FastMap();
        }
    }

    private static final ThreadLocal<FastMap> PATH_PARAMS_POOL = new FastMapThreadLocal();
    private static final ThreadLocal<FastMap> QUERY_PARAMS_POOL = new FastMapThreadLocal();
    private static final ThreadLocal<FastMap> HEADERS_POOL = new FastMapThreadLocal();
    private static final ThreadLocal<FastMap> COOKIES_POOL = new FastMapThreadLocal();
    private static final ThreadLocal<FastMap> RESOLVED_POOL = new FastMapThreadLocal();

    public static FastMap getParams() {
        return QUERY_PARAMS_POOL.get();
    }

    public static FastMap getPathParams() {
        return PATH_PARAMS_POOL.get();
    }

    public static FastMap getQueryParams() {
        return QUERY_PARAMS_POOL.get();
    }

    public static FastMap getHeaders() {
        return HEADERS_POOL.get();
    }

    public static FastMap getCookies() {
        return COOKIES_POOL.get();
    }

    public static FastMap getResolved() {
        return RESOLVED_POOL.get();
    }

    public static void parseParamsTo(FastMap map, String input) {
        parseParamsTo(map, input, true);
    }

    public static void parseParamsTo(FastMap map, String input, boolean plusAsSpace) {
        if (input == null || input.isEmpty()) {
            return;
        }
        int start = 0;
        int len = input.length();
        for (int i = 0; i < len; i++) {
            if (input.charAt(i) == '&') {
                parsePair(map, input, start, i, plusAsSpace);
                start = i + 1;
            }
        }
        if (start < len) {
            parsePair(map, input, start, len, plusAsSpace);
        }
    }

    public static void parseHeadersTo(FastMap map, String input) {
        if (input == null || input.isEmpty()) {
            return;
        }
        int start = 0;
        int len = input.length();
        for (int i = 0; i < len; i++) {
            if (input.charAt(i) == '\n') {
                parseHeaderLine(map, input, start, i);
                start = i + 1;
            }
        }
        if (start < len) {
            parseHeaderLine(map, input, start, len);
        }
    }

    public static void parseCookiesTo(FastMap map, String cookieHeader) {
        if (cookieHeader == null || cookieHeader.isEmpty()) {
            return;
        }
        int start = 0;
        int len = cookieHeader.length();
        for (int i = 0; i < len; i++) {
            if (cookieHeader.charAt(i) == ';') {
                parsePairTrim(map, cookieHeader, start, i);
                start = i + 1;
            }
        }
        if (start < len) {
            parsePairTrim(map, cookieHeader, start, len);
        }
    }

    private static void parsePair(FastMap map, String input, int start, int end, boolean plusAsSpace) {
        if (start >= end) return;
        int eqIdx = -1;
        for (int i = start; i < end; i++) {
            if (input.charAt(i) == '=') {
                eqIdx = i;
                break;
            }
        }
        if (eqIdx > start) {
            String key = UrlCodec.decodeComponent(input.substring(start, eqIdx), plusAsSpace);
            String value = UrlCodec.decodeComponent(input.substring(eqIdx + 1, end), plusAsSpace);
            map.put(key, value);
        }
    }

    private static void parsePairTrim(FastMap map, String input, int start, int end) {
        if (start >= end) return;
        while (start < end && (input.charAt(start) == ' ' || input.charAt(start) == '\t')) {
            start++;
        }
        if (start >= end) return;
        int eqIdx = -1;
        for (int i = start; i < end; i++) {
            if (input.charAt(i) == '=') {
                eqIdx = i;
                break;
            }
        }
        if (eqIdx > start) {
            String key = UrlCodec.decodeComponent(input.substring(start, eqIdx), false);
            String value = UrlCodec.decodeComponent(input.substring(eqIdx + 1, end), false);
            map.put(key, value);
        }
    }

    private static void parseHeaderLine(FastMap map, String input, int start, int end) {
        if (start >= end) return;
        while (start < end && (input.charAt(start) == ' ' || input.charAt(start) == '\t')) {
            start++;
        }
        if (start >= end) return;
        int colonIdx = -1;
        for (int i = start; i < end; i++) {
            if (input.charAt(i) == ':') {
                colonIdx = i;
                break;
            }
        }
        if (colonIdx > start) {
            String key = input.substring(start, colonIdx).toLowerCase(java.util.Locale.ROOT);
            int valueStart = colonIdx + 1;
            while (valueStart < end && (input.charAt(valueStart) == ' ' || input.charAt(valueStart) == '\t')) {
                valueStart++;
            }
            String value = input.substring(valueStart, end);
            map.put(key, value);
        }
    }
}
