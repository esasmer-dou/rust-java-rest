package com.reactor.rust.http.client;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Single-flight OAuth2 {@code client_credentials} token manager implementing {@link OutboundHeaderProvider}.
 *
 * <p>Caches the formatted {@code Bearer <token>} header in an immutable volatile snapshot so hot
 * outbound requests read a single volatile reference without locking. Concurrent callers approaching
 * token expiry coalesce behind a single-flight lock to avoid IdP token-endpoint stampedes.</p>
 */
public final class OAuth2ClientCredentialsProvider implements OutboundHeaderProvider {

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

    private record CachedToken(String authHeaderValue, long refreshAtEpochSec) {}

    private final long expirySkewSeconds;
    private final Clock clock;
    private final Supplier<TokenResponse> tokenFetcher;
    private final ReentrantLock refreshLock = new ReentrantLock();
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
        if (snapshot != null && nowSec < snapshot.refreshAtEpochSec()) {
            return snapshot.authHeaderValue();
        }
        refreshLock.lock();
        try {
            snapshot = cached;
            nowSec = Math.floorDiv(clock.millis(), 1_000L);
            if (snapshot != null && nowSec < snapshot.refreshAtEpochSec()) {
                return snapshot.authHeaderValue();
            }
            TokenResponse fresh = Objects.requireNonNull(tokenFetcher.get(), "tokenFetcher returned null");
            if (fresh.accessToken() == null || fresh.accessToken().isBlank()) {
                throw new IllegalStateException("OAuth2 token endpoint returned blank access_token");
            }
            long ttl = Math.max(1L, fresh.expiresInSeconds());
            long effectiveTtl = Math.max(1L, ttl - expirySkewSeconds);
            CachedToken next = new CachedToken("Bearer " + fresh.accessToken(), nowSec + effectiveTtl);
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
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(200L, cfg.connectTimeoutMs())))
                .build();
        String basicAuth = "Basic " + Base64.getEncoder().encodeToString(
                (cfg.clientId() + ":" + cfg.clientSecret()).getBytes(StandardCharsets.UTF_8));
        StringBuilder form = new StringBuilder("grant_type=client_credentials");
        if (cfg.scope() != null && !cfg.scope().isBlank()) {
            form.append("&scope=").append(URLEncoder.encode(cfg.scope(), StandardCharsets.UTF_8));
        }
        String formBody = form.toString();
        Duration reqTimeout = Duration.ofMillis(Math.max(200L, cfg.requestTimeoutMs()));

        return () -> {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(cfg.tokenUrl()))
                        .timeout(reqTimeout)
                        .header("Authorization", basicAuth)
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(formBody))
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IllegalStateException("OAuth2 token endpoint HTTP " + resp.statusCode());
                }
                return parseTokenJson(resp.body());
            } catch (Exception e) {
                throw new IllegalStateException("OAuth2 token fetch failed: " + e.getMessage(), e);
            }
        };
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
