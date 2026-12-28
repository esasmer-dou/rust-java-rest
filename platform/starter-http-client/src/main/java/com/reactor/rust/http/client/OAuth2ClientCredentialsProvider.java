package com.reactor.rust.http.client;

import com.reactor.rust.bridge.NativeBridge;
import com.reactor.rust.bridge.NativeSecuritySupport;
import com.reactor.rust.config.PropertiesLoader;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Single-flight OAuth2 {@code client_credentials} token manager implementing {@link OutboundHeaderProvider}.
 *
 * <p>Uses Rust {@code rustls}/{@code tokio} native HTTP/HTTPS fetch when {@code librust_hyper} is available
 * (zero {@code java.net.http}, {@code sun.net.www}, or JDK JSSE TLS classes loaded), falling back
 * transparently to {@code java.base} {@code HttpURLConnection} when no native binary is present,
 * with proactive stale-while-revalidate background refresh during the expiry skew window.</p>
 */
public final class OAuth2ClientCredentialsProvider implements OutboundHeaderProvider {
    private static final int MAX_TOKEN_RESPONSE_BYTES = 64 * 1024;
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    public record Config(
            String tokenUrl,
            String clientId,
            String clientSecret,
            String scope,
            long expirySkewSeconds,
            long connectTimeoutMs,
            long requestTimeoutMs) {
        public Config {
            Objects.requireNonNull(tokenUrl, "tokenUrl");
            Objects.requireNonNull(clientId, "clientId");
            Objects.requireNonNull(clientSecret, "clientSecret");
            if (expirySkewSeconds < 0L) throw new IllegalArgumentException("expirySkewSeconds must be >= 0");
        }

        public static Config of(String tokenUrl, String clientId, String clientSecret, String scope) {
            return new Config(tokenUrl, clientId, clientSecret, scope == null ? "" : scope, 30L, 2_000L, 3_000L);
        }
    }

    public record TokenResponse(String accessToken, long expiresInSeconds) {}

    private record CachedToken(String authHeaderValue, long softRefreshAtEpochSec, long hardExpiryEpochSec) {}

    private final long expirySkewSeconds;
    private final Clock clock;
    private final Supplier<TokenResponse> tokenFetcher;
    private final ReentrantLock refreshLock = new ReentrantLock();
    private final AtomicBoolean asyncRefreshing = new AtomicBoolean(false);
    private volatile CachedToken cached;

    public OAuth2ClientCredentialsProvider(Config config) {
        this(config, Clock.systemUTC(), defaultHttpFetcher(config));
    }

    public OAuth2ClientCredentialsProvider(Config config, Clock clock, Supplier<TokenResponse> tokenFetcher) {
        Objects.requireNonNull(config, "config");
        this.expirySkewSeconds = config.expirySkewSeconds();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.tokenFetcher = Objects.requireNonNull(tokenFetcher, "tokenFetcher");
    }

    @Override
    public void contribute(BiConsumer<String, String> headers) {
        headers.accept("Authorization", currentAuthorizationHeader());
    }

    public String currentAuthorizationHeader() {
        long nowSec = Math.floorDiv(clock.millis(), 1_000L);
        CachedToken snapshot = cached;
        if (snapshot != null) {
            if (nowSec < snapshot.softRefreshAtEpochSec()) {
                return snapshot.authHeaderValue();
            }
            // Proactive stale-while-revalidate: serve still-valid token at 0 ms while refreshing off-thread.
            if (nowSec < snapshot.hardExpiryEpochSec()) {
                triggerBackgroundRefresh();
                return snapshot.authHeaderValue();
            }
        }
        return refreshBlocking();
    }

    private void triggerBackgroundRefresh() {
        if (!asyncRefreshing.compareAndSet(false, true)) return;
        Thread.ofVirtual().name("reactor-oauth2-refresh").start(() -> {
            try {
                refreshBlocking();
            } catch (RuntimeException ignored) {
                // Next caller after hardExpiry will retry synchronously.
            } finally {
                asyncRefreshing.set(false);
            }
        });
    }

    private String refreshBlocking() {
        refreshLock.lock();
        try {
            long nowSec = Math.floorDiv(clock.millis(), 1_000L);
            CachedToken snapshot = cached;
            if (snapshot != null && nowSec < snapshot.softRefreshAtEpochSec()) {
                return snapshot.authHeaderValue();
            }
            TokenResponse fresh = Objects.requireNonNull(tokenFetcher.get(), "tokenFetcher returned null");
            if (fresh.accessToken() == null || fresh.accessToken().isBlank()) {
                throw new IllegalStateException("OAuth2 token endpoint returned blank access_token");
            }
            long ttl = Math.max(1L, fresh.expiresInSeconds());
            long softTtl = Math.max(1L, ttl - expirySkewSeconds);
            long hardExpiry = nowSec + ttl;
            CachedToken next = new CachedToken("Bearer " + fresh.accessToken(), nowSec + softTtl, hardExpiry);
            cached = next;
            return next.authHeaderValue();
        } finally {
            refreshLock.unlock();
        }
    }

    public void invalidate() {
        cached = null;
    }

    private static Supplier<TokenResponse> defaultHttpFetcher(Config cfg) {
        String basicAuth = "Basic " + Base64.getEncoder().encodeToString(
                (cfg.clientId() + ":" + cfg.clientSecret()).getBytes(StandardCharsets.UTF_8));
        StringBuilder form = new StringBuilder("grant_type=client_credentials");
        if (cfg.scope() != null && !cfg.scope().isBlank()) {
            form.append("&scope=");
            appendFormUrlEncoded(form, cfg.scope());
        }
        byte[] formBytes = form.toString().getBytes(StandardCharsets.UTF_8);
        int connectMs = (int) Math.min(Integer.MAX_VALUE, Math.max(200L, cfg.connectTimeoutMs()));
        int readMs = (int) Math.min(Integer.MAX_VALUE, Math.max(200L, cfg.requestTimeoutMs()));
        String caPemPath = PropertiesLoader.get("reactor.http-client.native.tls.ca-pem-path", "");
        String url = cfg.tokenUrl();

        if (NativeSecuritySupport.isAvailable()) {
            return () -> {
                String body = NativeBridge.nativeHttpFetchText(
                        "POST",
                        url,
                        basicAuth,
                        "application/x-www-form-urlencoded",
                        formBytes,
                        connectMs,
                        readMs,
                        MAX_TOKEN_RESPONSE_BYTES,
                        caPemPath);
                if (body == null) {
                    throw new IllegalStateException("OAuth2 token fetch returned empty response");
                }
                return parseTokenJson(body);
            };
        }
        return () -> parseTokenJson(JdkHttpFallback.postForm(url, basicAuth, formBytes, connectMs, readMs));
    }

    /** Minimal RFC 3986/form percent-encoder avoiding java.net.URLEncoder + BitSet class load. */
    private static void appendFormUrlEncoded(StringBuilder out, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        for (byte raw : bytes) {
            int b = raw & 0xFF;
            if ((b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z')
                    || (b >= '0' && b <= '9') || b == '-' || b == '_' || b == '.' || b == '*') {
                out.append((char) b);
            } else if (b == ' ') {
                out.append('+');
            } else {
                out.append('%').append(HEX[(b >>> 4) & 0x0F]).append(HEX[b & 0x0F]);
            }
        }
    }

    /** Isolated fallback class so HttpURLConnection/sun.net.www never load when Rust native fetch is active. */
    private static final class JdkHttpFallback {
        private JdkHttpFallback() {}

        static String postForm(String url, String basicAuth, byte[] formBytes, int connectMs, int readMs) {
            java.net.HttpURLConnection conn = null;
            try {
                conn = (java.net.HttpURLConnection) java.net.URI.create(url).toURL().openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(connectMs);
                conn.setReadTimeout(readMs);
                conn.setRequestProperty("Authorization", basicAuth);
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                conn.setRequestProperty("Accept", "application/json");
                conn.setFixedLengthStreamingMode(formBytes.length);
                try (java.io.OutputStream out = conn.getOutputStream()) {
                    out.write(formBytes);
                }
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("OAuth2 token endpoint HTTP " + status);
                }
                try (java.io.InputStream in = conn.getInputStream()) {
                    byte[] raw = in.readNBytes(MAX_TOKEN_RESPONSE_BYTES + 1);
                    if (raw.length > MAX_TOKEN_RESPONSE_BYTES) {
                        throw new IllegalStateException("OAuth2 token response too large");
                    }
                    return new String(raw, StandardCharsets.UTF_8);
                }
            } catch (java.io.IOException e) {
                throw new IllegalStateException("OAuth2 token fetch failed: " + e.getMessage(), e);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    static TokenResponse parseTokenJson(String json) {
        String token = extractJsonString(json, "access_token");
        long expiresIn = extractJsonLong(json, "expires_in", 300L);
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("OAuth2 response missing access_token");
        }
        return new TokenResponse(token, expiresIn);
    }

    private static String extractJsonString(String json, String field) {
        int idx = json.indexOf("\"" + field + "\"");
        if (idx < 0) return null;
        int colon = json.indexOf(':', idx + field.length() + 2);
        if (colon < 0) return null;
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) return null;
        int q2 = json.indexOf('"', q1 + 1);
        return q2 < 0 ? null : json.substring(q1 + 1, q2);
    }

    private static long extractJsonLong(String json, String field, long fallback) {
        int idx = json.indexOf("\"" + field + "\"");
        if (idx < 0) return fallback;
        int colon = json.indexOf(':', idx + field.length() + 2);
        if (colon < 0) return fallback;
        int p = colon + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
        int start = p;
        while (p < json.length() && Character.isDigit(json.charAt(p))) p++;
        return p > start ? Long.parseLong(json.substring(start, p)) : fallback;
    }
}
