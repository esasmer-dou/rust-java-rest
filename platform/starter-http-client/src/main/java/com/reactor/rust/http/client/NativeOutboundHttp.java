package com.reactor.rust.http.client;

import com.reactor.rust.bridge.NativeLibraryLoader;

import java.nio.ByteBuffer;

/** Additive API, independent of the existing REST ABI 29. Never invokes Java from Tokio. */
final class NativeOutboundHttp {
    private static volatile boolean nativeResponses;
    private static volatile boolean reusableEmptyBody;
    private static volatile boolean preparedRequests;
    private static volatile boolean headerlessBody;
    private static volatile boolean directMetadataPoll;
    private NativeOutboundHttp() {}

    static void loadAndProbe() {
        try {
            NativeLibraryLoader.load();
            if (version() != 1) throw new IllegalStateException("Unsupported outbound HTTP native API version");
            // Handle zero is a documented no-op, resolving every symbol before first use.
            register(0, "");
            send(0, 0, "", "", new String[0], new byte[0], 1, 0);
            poll(0, 0);
            pollBody(0, new Object[1], 0);
            cancel(0, 0);
            stop(0);
            destroy(0);
            try {
                sendOwned(0, 0, "", "", new String[0], new byte[0], 1, 0);
                pollNativeBody(0, new Object[1], 0);
                nativeResponses = true;
            } catch (UnsatisfiedLinkError olderNative) {
                nativeResponses = false;
            }
            reusableEmptyBody = false;
            if (nativeResponses) {
                try {
                    pollNativeBodyReusable(0, new Object[1], new byte[0], 0);
                    reusableEmptyBody = true;
                } catch (UnsatisfiedLinkError olderNative) {
                    // Additive optimization: older API 1 libraries keep their original poll path.
                }
            }
            preparedRequests = false;
            try {
                if (preparedVersion() == 1) {
                    prepare(0, "", "", new String[0]);
                    sendPrepared(0, 0, 0, new byte[0], 1, 0, false);
                    preparedRequests = true;
                }
            } catch (UnsatisfiedLinkError olderNative) {
                // API 1 remains valid without the additive prepared-request capability.
            }
            headerlessBody = false;
            try {
                sendBody(0, 0, "", "", new String[0], new byte[0], 1, 0);
                if (preparedRequests) {
                    sendPreparedBody(0, 0, 0, new byte[0], 1, 0);
                }
                headerlessBody = true;
            } catch (UnsatisfiedLinkError olderNative) {
                // Additive optimization: older API 1 libraries keep send/sendPrepared.
            }
            directMetadataPoll = false;
            if (reusableEmptyBody) {
                try {
                    pollNativeBodyInto(0, null, new Object[1], new byte[0], 0);
                    directMetadataPoll = true;
                } catch (UnsatisfiedLinkError olderNative) {
                    // Additive optimization: older API 1 libraries keep pollNativeBodyReusable.
                }
            }
        } catch (UnsatisfiedLinkError missing) {
            throw new IllegalStateException("rust-native outbound HTTP requires a native library built with "
                    + "--features outbound-http (API 1 with split completion). Set rust.lib.path to the matching artifact. No JDK fallback.", missing);
        }
    }

    static native int version();
    static native long create(int threads, int maxInflight, int maxConnections, int maxOrigins,
                              int maxIdlePerOrigin, int maxRequestBytes, int maxResponseBytes,
                              int maxHeaders, int maxHeaderBytes, long byteBudget,
                              long connectTimeoutMs, long idleTimeoutMs);
    static native void register(long handle, String origin);
    static native void configureTls(long handle, String caPemPath);
    static native void send(long handle, long id, String method, String uri, String[] headers,
                            byte[] body, long timeoutMs, long delayMs);
    static native void sendBody(long handle, long id, String method, String uri, String[] headers,
                                byte[] body, long timeoutMs, long delayMs);
    static native byte[] poll(long handle, long timeoutMs);
    static native byte[] pollBody(long handle, Object[] metadata, long timeoutMs);
    static boolean supportsNativeResponses() { return nativeResponses; }
    static boolean supportsReusableEmptyBody() { return reusableEmptyBody; }
    static boolean supportsPreparedRequests() { return preparedRequests; }
    static boolean supportsHeaderlessBody() { return headerlessBody; }
    static boolean supportsDirectMetadataPoll() { return directMetadataPoll; }
    static native int preparedVersion();
    static native int prepare(long handle, String method, String uri, String[] headers);
    static native void sendPrepared(long handle, long id, int preparedId, byte[] body,
                                    long timeoutMs, long delayMs, boolean ownedResponse);
    static native void sendPreparedBody(long handle, long id, int preparedId, byte[] body,
                                        long timeoutMs, long delayMs);
    static native void sendOwned(long handle, long id, String method, String uri, String[] headers,
                                 byte[] body, long timeoutMs, long delayMs);
    static native byte[] pollNativeBody(long handle, Object[] metadata, long timeoutMs);
    static native byte[] pollNativeBodyReusable(long handle, Object[] metadata, byte[] emptyBody, long timeoutMs);
    static native byte[] pollNativeBodyInto(long handle, ByteBuffer metadataBuffer, Object[] fallbackMetadata,
                                            byte[] emptyBody, long timeoutMs);
    static native boolean cancel(long handle, long id);
    static native void stop(long handle);
    static native void destroy(long handle);
}
