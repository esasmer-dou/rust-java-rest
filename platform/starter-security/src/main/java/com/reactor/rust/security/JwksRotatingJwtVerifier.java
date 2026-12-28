package com.reactor.rust.security;

import com.reactor.rust.exception.UnauthorizedException;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EdECPoint;
import java.security.spec.EdECPublicKeySpec;
import java.security.spec.NamedParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Dynamic JWKS-backed JWT verifier using lock-free immutable snapshot replacement.
 *
 * <p>Preserves {@link JwtKeySet}'s immutability invariant: every refresh parses RFC 7517 JWKS
 * keys (RS256, ES256/P-256, EdDSA/Ed25519), constructs a brand-new immutable
 * {@link AsymmetricJwtVerifier}, and atomically swaps it into an {@link AtomicReference}.
 * Request threads never block on network I/O and never hold locks.</p>
 */
public final class JwksRotatingJwtVerifier implements JwtVerifier, AutoCloseable {
    private static final int MAX_JWKS_RESPONSE_BYTES = 512 * 1024;
    private static final ScheduledExecutorService SHARED_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "reactor-jwks-refresh");
                t.setDaemon(true);
                return t;
            });

    private final String jwksUrl;
    private final JwtVerificationPolicy policy;
    private final Clock clock;
    private final int maxWorkers;
    private final VerifiedTokenCache.Options cacheOptions;
    private final Function<String, String> fetcher;
    private final long minRefreshCooldownMs;
    private final AtomicReference<JwtVerifier> activeVerifier = new AtomicReference<>();
    private final AtomicLong lastRefreshAttemptMs = new AtomicLong(0L);
    private final AtomicLong successfulRefreshes = new AtomicLong(0L);
    private final AtomicLong failedRefreshes = new AtomicLong(0L);
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ScheduledFuture<?> refreshTask;

    public record Options(
            String jwksUrl,
            long refreshIntervalMs,
            long minRefreshCooldownMs,
            long connectTimeoutMs,
            long requestTimeoutMs,
            int maxWorkers,
            VerifiedTokenCache.Options cacheOptions) {
        public Options {
            Objects.requireNonNull(jwksUrl, "jwksUrl");
            if (jwksUrl.isBlank()) throw new IllegalArgumentException("jwksUrl must not be blank");
            if (refreshIntervalMs < 1_000L) throw new IllegalArgumentException("refreshIntervalMs must be >= 1000");
            if (minRefreshCooldownMs < 500L) throw new IllegalArgumentException("minRefreshCooldownMs must be >= 500");
        }

        public static Options defaults(String jwksUrl) {
            return new Options(jwksUrl, 300_000L, 10_000L, 2_000L, 3_000L, 8, null);
        }
    }

    public JwksRotatingJwtVerifier(Options options, JwtVerificationPolicy policy) {
        this(options, policy, Clock.systemUTC(), defaultFetcher(options));
    }

    public JwksRotatingJwtVerifier(
            Options options,
            JwtVerificationPolicy policy,
            Clock clock,
            Function<String, String> fetcher) {
        Objects.requireNonNull(options, "options");
        this.jwksUrl = options.jwksUrl();
        this.policy = Objects.requireNonNull(policy, "policy");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxWorkers = options.maxWorkers();
        this.cacheOptions = options.cacheOptions();
        this.fetcher = Objects.requireNonNull(fetcher, "fetcher");
        this.minRefreshCooldownMs = options.minRefreshCooldownMs();

        // Fail-fast initial load so startup validates connectivity & JWKS schema.
        refreshNow();

        this.refreshTask = SHARED_SCHEDULER.scheduleWithFixedDelay(
                this::tryBackgroundRefresh,
                options.refreshIntervalMs(),
                options.refreshIntervalMs(),
                TimeUnit.MILLISECONDS);
    }

    @Override
    public SecurityPrincipal verify(String token) {
        JwtVerifier current = activeVerifier.get();
        if (current == null) {
            throw JwtVerificationPolicy.invalid();
        }
        try {
            return current.verify(token);
        } catch (UnauthorizedException ex) {
            // Trigger bounded non-blocking background refresh on unknown/rotated kid (never blocks caller).
            maybeTriggerCooldownRefresh();
            throw ex;
        }
    }

    /** Forces a synchronous refresh; throws if the JWKS cannot be loaded or parsed. */
    public void refreshNow() {
        lastRefreshAttemptMs.set(clock.millis());
        String json = fetcher.apply(jwksUrl);
        JwtKeySet keySet = parseJwks(json);
        AsymmetricJwtVerifier verifier = new AsymmetricJwtVerifier(keySet, policy, clock, maxWorkers);
        JwtVerifier installed = cacheOptions != null ? verifier.withCache(cacheOptions) : verifier;
        activeVerifier.set(installed);
        successfulRefreshes.incrementAndGet();
    }

    public long successfulRefreshCount() {
        return successfulRefreshes.get();
    }

    public long failedRefreshCount() {
        return failedRefreshes.get();
    }

    private void maybeTriggerCooldownRefresh() {
        if (closed.get()) return;
        long now = clock.millis();
        long prev = lastRefreshAttemptMs.get();
        if (now - prev < minRefreshCooldownMs) return;
        if (!lastRefreshAttemptMs.compareAndSet(prev, now)) return;
        SHARED_SCHEDULER.execute(this::tryBackgroundRefresh);
    }

    private void tryBackgroundRefresh() {
        if (closed.get() || !refreshing.compareAndSet(false, true)) return;
        try {
            refreshNow();
        } catch (RuntimeException ignored) {
            // Stale-while-revalidate: keep last known-good key set active during IdP outage.
            failedRefreshes.incrementAndGet();
        } finally {
            refreshing.set(false);
        }
    }

    private static Function<String, String> defaultFetcher(Options options) {
        int connectMs = (int) Math.min(Integer.MAX_VALUE, Math.max(200L, options.connectTimeoutMs()));
        int readMs = (int) Math.min(Integer.MAX_VALUE, Math.max(200L, options.requestTimeoutMs()));
        return url -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(connectMs);
                conn.setReadTimeout(readMs);
                conn.setRequestProperty("Accept", "application/json");
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("JWKS fetch failed HTTP " + status);
                }
                try (InputStream in = conn.getInputStream()) {
                    byte[] raw = in.readNBytes(MAX_JWKS_RESPONSE_BYTES + 1);
                    if (raw.length > MAX_JWKS_RESPONSE_BYTES) {
                        throw new IllegalStateException("JWKS response exceeds " + MAX_JWKS_RESPONSE_BYTES + " bytes");
                    }
                    return new String(raw, StandardCharsets.UTF_8);
                }
            } catch (IOException e) {
                throw new IllegalStateException("JWKS fetch error: " + e.getMessage(), e);
            } finally {
                if (conn != null) conn.disconnect();
            }
        };
    }

    /** Parses RFC 7517 JWKS JSON into an immutable bounded {@link JwtKeySet} without external JSON deps. */
    static JwtKeySet parseJwks(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("Empty JWKS payload");
        }
        int keysIdx = json.indexOf("\"keys\"");
        if (keysIdx < 0) throw new IllegalArgumentException("JWKS missing 'keys' array");
        int arrStart = json.indexOf('[', keysIdx);
        if (arrStart < 0) throw new IllegalArgumentException("JWKS missing '[' after 'keys'");

        List<JwtKeySet.Key> keys = new ArrayList<>();
        int i = arrStart + 1;
        int len = json.length();
        while (i < len && keys.size() < JwtKeySet.MAX_KEYS) {
            char c = json.charAt(i);
            if (c == ']') break;
            if (c == '{') {
                int objEnd = findMatchingBrace(json, i);
                if (objEnd < 0) throw new IllegalArgumentException("Unterminated JWK object");
                Map<String, String> fields = parseFlatStringFields(json.substring(i + 1, objEnd));
                JwtKeySet.Key parsed = buildKey(fields);
                if (parsed != null) keys.add(parsed);
                i = objEnd + 1;
            } else {
                i++;
            }
        }
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("JWKS contained no supported RS256/ES256/EdDSA signing keys");
        }
        return new JwtKeySet(keys.toArray(JwtKeySet.Key[]::new));
    }

    private static JwtKeySet.Key buildKey(Map<String, String> f) {
        String use = f.get("use");
        if (use != null && !use.isEmpty() && !"sig".equals(use)) return null;
        String kid = f.get("kid");
        String kty = f.get("kty");
        if (kid == null || kid.isBlank() || kty == null) return null;
        try {
            return switch (kty) {
                case "RSA" -> {
                    String alg = f.get("alg");
                    if (alg != null && !"RS256".equals(alg)) yield null;
                    BigInteger n = new BigInteger(1, b64Url(f.get("n")));
                    BigInteger e = new BigInteger(1, b64Url(f.get("e")));
                    PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e));
                    yield new JwtKeySet.Key(kid, JwtAlgorithm.RS256, pub);
                }
                case "EC" -> {
                    if (!"P-256".equals(f.get("crv"))) yield null;
                    String alg = f.get("alg");
                    if (alg != null && !"ES256".equals(alg)) yield null;
                    BigInteger x = new BigInteger(1, b64Url(f.get("x")));
                    BigInteger y = new BigInteger(1, b64Url(f.get("y")));
                    AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
                    params.init(new ECGenParameterSpec("secp256r1"));
                    ECParameterSpec spec = params.getParameterSpec(ECParameterSpec.class);
                    PublicKey pub = KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), spec));
                    yield new JwtKeySet.Key(kid, JwtAlgorithm.ES256, pub);
                }
                case "OKP" -> {
                    if (!"Ed25519".equals(f.get("crv"))) yield null;
                    byte[] raw = b64Url(f.get("x"));
                    if (raw.length != 32) yield null;
                    boolean xOdd = (raw[31] & 0x80) != 0;
                    byte[] reversed = new byte[32];
                    for (int k = 0; k < 32; k++) reversed[k] = raw[31 - k];
                    reversed[0] &= 0x7F;
                    BigInteger y = new BigInteger(1, reversed);
                    PublicKey pub = KeyFactory.getInstance("EdDSA").generatePublic(
                            new EdECPublicKeySpec(NamedParameterSpec.ED25519, new EdECPoint(xOdd, y)));
                    yield new JwtKeySet.Key(kid, JwtAlgorithm.EdDSA, pub);
                }
                default -> null;
            };
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            return null;
        }
    }

    private static byte[] b64Url(String s) {
        if (s == null || s.isBlank()) throw new IllegalArgumentException("Missing JWK coordinate");
        return Base64.getUrlDecoder().decode(s);
    }

    private static int findMatchingBrace(String s, int openIdx) {
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    private static Map<String, String> parseFlatStringFields(String body) {
        Map<String, String> out = new LinkedHashMap<>();
        int i = 0;
        int n = body.length();
        while (i < n) {
            int kStart = body.indexOf('"', i);
            if (kStart < 0) break;
            int kEnd = findQuoteEnd(body, kStart + 1);
            if (kEnd < 0) break;
            String key = body.substring(kStart + 1, kEnd);
            int colon = body.indexOf(':', kEnd + 1);
            if (colon < 0) break;
            int v = colon + 1;
            while (v < n && Character.isWhitespace(body.charAt(v))) v++;
            if (v >= n) break;
            char ch = body.charAt(v);
            if (ch == '"') {
                int vEnd = findQuoteEnd(body, v + 1);
                if (vEnd < 0) break;
                out.put(key, body.substring(v + 1, vEnd));
                i = vEnd + 1;
            } else if (ch == '[') {
                int depth = 1;
                v++;
                while (v < n && depth > 0) {
                    if (body.charAt(v) == '[') depth++;
                    else if (body.charAt(v) == ']') depth--;
                    v++;
                }
                i = v;
            } else {
                int comma = body.indexOf(',', v);
                i = comma < 0 ? n : comma + 1;
            }
        }
        return out;
    }

    private static int findQuoteEnd(String s, int from) {
        boolean esc = false;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (esc) esc = false;
            else if (c == '\\') esc = true;
            else if (c == '"') return i;
        }
        return -1;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            refreshTask.cancel(false);
        }
    }
}
