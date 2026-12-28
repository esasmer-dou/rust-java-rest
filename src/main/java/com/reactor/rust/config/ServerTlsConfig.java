package com.reactor.rust.config;

import com.reactor.rust.bridge.NativeBridge;

/**
 * Optional server-side TLS 1.2/1.3 & mTLS configuration helper.
 * When {@code reactor.rust.tls.enabled=false} (default), plain HTTP runs untouched on {@code http1_fast}.
 */
public final class ServerTlsConfig {
    private ServerTlsConfig() {}

    public static boolean applyFromProperties() {
        boolean enabled = PropertiesLoader.getBoolean("reactor.rust.tls.enabled", false);
        if (!enabled) {
            return false;
        }
        String certPath = PropertiesLoader.get("reactor.rust.tls.cert-path", "");
        String keyPath = PropertiesLoader.get("reactor.rust.tls.key-path", "");
        String clientCaPath = PropertiesLoader.get("reactor.rust.tls.client-ca-path", "");
        boolean requireClientAuth = PropertiesLoader.getBoolean("reactor.rust.tls.require-client-auth", false);
        int rc = NativeBridge.configureServerTls(certPath, keyPath, clientCaPath, requireClientAuth);
        if (rc != 0) {
            throw new IllegalStateException("Failed to configure Rust server TLS (cert=" + certPath + ")");
        }
        return true;
    }
}
