package com.reactor.rust.http.client;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

/** Isolates java.net.http types from the native outbound transport startup and headerless body paths. */
final class JdkHttpSupport {
    private static final BiPredicate<String, String> ACCEPT_ALL_HEADERS = new AcceptAllHeaders();
    private static final NativeHttpTransport.ResultProjection<Object, HttpClientResponse<Object>> RESPONSE_PROJECTION =
            new ResponseProjection();

    private JdkHttpSupport() {}

    static void rejectFramingHeader(String name, String value) {
        HttpRequest.newBuilder().header(name, value);
        throw new IllegalStateException("Native outbound framing header is not allowed: " + name);
    }

    static IOException timeoutException(String message) {
        return new HttpTimeoutException(message);
    }

    static HttpHeaders materializeHeaders(Map<String, List<String>> headers) {
        return HttpHeaders.of(headers, ACCEPT_ALL_HEADERS);
    }

    @SuppressWarnings("unchecked")
    static <T> NativeHttpTransport.ResultProjection<T, HttpClientResponse<T>> responseProjection() {
        return (NativeHttpTransport.ResultProjection<T, HttpClientResponse<T>>) (NativeHttpTransport.ResultProjection<?, ?>) RESPONSE_PROJECTION;
    }

    private static final class AcceptAllHeaders implements BiPredicate<String, String> {
        @Override
        public boolean test(String name, String value) {
            return true;
        }
    }

    private static final class ResponseProjection
            implements NativeHttpTransport.ResultProjection<Object, HttpClientResponse<Object>> {
        @Override
        public HttpClientResponse<Object> create(int status, Object headers, Object body) {
            return new HttpClientResponse<>(status, (HttpHeaders) headers, body);
        }
    }
}
