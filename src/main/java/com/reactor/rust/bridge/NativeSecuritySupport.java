package com.reactor.rust.bridge;

import com.reactor.rust.config.PropertiesLoader;

/**
 * Safe, zero-static-init probe for native Rust security capabilities ({@code rustls} HTTPS fetch
 * and {@code ring} RS256/ES256/EdDSA JWKS verification) in {@code librust_hyper}.
 *
 * <p>Kept separate from {@link NativeBridge} so probing on environments without {@code librust_hyper}
 * never triggers {@code NativeBridge.<clinit>} or {@code ExceptionInInitializerError}.</p>
 */
public final class NativeSecuritySupport {
    private static volatile int state; // 0 = unknown, 1 = available, -1 = unavailable

    private NativeSecuritySupport() {}

    public static boolean isAvailable() {
        int s = state;
        if (s != 0) return s > 0;
        synchronized (NativeSecuritySupport.class) {
            s = state;
            if (s != 0) return s > 0;
            if (PropertiesLoader.getBoolean("reactor.security.native.disabled", false)) {
                state = -1;
                return false;
            }
            try {
                NativeLibraryLoader.load();
                NativeBridge.nativeReleaseJwksKeySet(0L);
                state = 1;
                return true;
            } catch (Throwable unavailable) {
                state = -1;
                return false;
            }
        }
    }
}
