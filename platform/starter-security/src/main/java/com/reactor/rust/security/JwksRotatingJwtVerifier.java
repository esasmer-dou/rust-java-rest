package com.reactor.rust.security;

import com.reactor.rust.bridge.NativeBridge;
import com.reactor.rust.bridge.NativeSecuritySupport;
import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.exception.UnauthorizedException;

import java.time.Clock;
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
 * <p>When {@code librust_hyper} is loaded, JWKS HTTP/HTTPS fetching uses Rust {@code rustls}/{@code tokio}
 * and RS256/ES256/EdDSA signature verification runs natively via Rust {@code ring}, avoiding JDK
 * {@code sun.net.www}, JSSE TLS, and JCA RSA/EC/EdDSA class loading. Falls back transparently to
 * {@link JwksJcaFallback} when running without the native library.</p>
 */
public final class JwksRotatingJwtVerifier implements JwtVerifier, AutoCloseable {
    private static final int MAX_JWKS_RESPONSE_BYTES = 512 * 1024;
    private static final char FIELD_SEP = '\u001F';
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
    private final boolean nativeRingEnabled;
    private final AtomicReference<JwtVerifier> activeVerifier = new AtomicReference<>();
    private final AtomicLong activeNativeHandle = new AtomicLong(0L);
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
        this.maxWorkers = Math.max(1, options.maxWorkers());
        this.cacheOptions = options.cacheOptions();
        this.fetcher = Objects.requireNonNull(fetcher, "fetcher");
        this.minRefreshCooldownMs = options.minRefreshCooldownMs();
        this.nativeRingEnabled = NativeSecuritySupport.isAvailable();

        // Fail-fast initial key load at startup so server starts with verified keys.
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
        } catch (UnauthorizedException firstFailure) {
            // Trigger cooldown-guarded background rotation on unknown kid without blocking request thread.
            long now = System.currentTimeMillis();
            long prev = lastRefreshAttemptMs.get();
            if (now - prev >= minRefreshCooldownMs && lastRefreshAttemptMs.compareAndSet(prev, now)) {
                SHARED_SCHEDULER.execute(this::tryBackgroundRefresh);
            }
            throw firstFailure;
        }
    }

    public void refreshNow() {
        lastRefreshAttemptMs.set(System.currentTimeMillis());
        String json = fetcher.apply(jwksUrl);
        if (nativeRingEnabled) {
            long newHandle = NativeBridge.nativeRegisterJwksKeySet(json);
            if (newHandle <= 0L) {
                throw new IllegalArgumentException("Native JWKS keyset registration failed");
            }
            NativeRingClaimsSource source = new NativeRingClaimsSource(newHandle, policy, clock);
            JwtVerifier next = cacheOptions == null ? source : new VerifiedTokenCache(source, cacheOptions);
            activeVerifier.set(next);
            long prevHandle = activeNativeHandle.getAndSet(newHandle);
            if (prevHandle > 0L) {
                NativeBridge.nativeReleaseJwksKeySet(prevHandle);
            }
            successfulRefreshes.incrementAndGet();
            return;
        }
        JwtVerifier next = JwksJcaFallback.buildVerifier(json, policy, clock, maxWorkers, cacheOptions);
        activeVerifier.set(next);
        successfulRefreshes.incrementAndGet();
    }

    public long successfulRefreshCount() { return successfulRefreshes.get(); }
    public long failedRefreshCount() { return failedRefreshes.get(); }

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
        String caPemPath = PropertiesLoader.get("reactor.security.jwks.tls.ca-pem-path", "");
        if (NativeSecuritySupport.isAvailable()) {
            return url -> {
                String body = NativeBridge.nativeHttpFetchText(
                        "GET", url, null, null, null, connectMs, readMs, MAX_JWKS_RESPONSE_BYTES, caPemPath);
                if (body == null) {
                    throw new IllegalStateException("JWKS fetch returned empty response");
                }
                return body;
            };
        }
        return url -> JwksJcaFallback.fetchHttp(url, connectMs, readMs, MAX_JWKS_RESPONSE_BYTES);
    }

    static JwtKeySet parseJwks(String json) {
        return JwksJcaFallback.parseJwks(json);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            refreshTask.cancel(false);
            long prevHandle = activeNativeHandle.getAndSet(0L);
            if (prevHandle > 0L) {
                NativeBridge.nativeReleaseJwksKeySet(prevHandle);
            }
        }
    }

    /** Zero-JCA native {@code ring} JWT verifier implementing {@link VerifiedClaimsSource}. */
    private static final class NativeRingClaimsSource implements JwtVerifier, VerifiedClaimsSource {
        private final long handle;
        private final JwtVerificationPolicy policy;
        private final Clock clock;

        NativeRingClaimsSource(long handle, JwtVerificationPolicy policy, Clock clock) {
            this.handle = handle;
            this.policy = policy;
            this.clock = clock;
        }

        @Override
        public int maxTokenChars() { return policy.maxTokenChars(); }

        @Override
        public long now() { return Math.floorDiv(clock.millis(), 1_000L); }

        @Override
        public void validateTime(JwtClaims claims, long now) { policy.validateTime(claims, now); }

        @Override
        public SecurityPrincipal verify(String token) { return verifyClaims(token).principal(); }

        @Override
        public JwtClaims verifyClaims(String token) {
            if (token == null || token.isEmpty() || token.length() > policy.maxTokenChars()) {
                throw JwtVerificationPolicy.invalid();
            }
            String packed = NativeBridge.nativeVerifyAsymmetricJwt(
                    handle,
                    token,
                    policy.issuer(),
                    policy.audience(),
                    policy.subjectClaim(),
                    policy.rolesClaim(),
                    now(),
                    policy.clockSkewSeconds(),
                    policy.requireExpiration(),
                    policy.maxTokenChars(),
                    policy.maxClaimChars(),
                    policy.maxRoles(),
                    policy.maxClaims());
            if (packed == null) {
                throw JwtVerificationPolicy.invalid();
            }
            return unpackClaims(packed);
        }

        private static JwtClaims unpackClaims(String packed) {
            // Format: hasExp\x1Fexp\x1FhasNbf\x1Fnbf\x1Fissuer\x1Fsubject[\x1Frole1...]
            int p0 = packed.indexOf(FIELD_SEP);
            int p1 = p0 < 0 ? -1 : packed.indexOf(FIELD_SEP, p0 + 1);
            int p2 = p1 < 0 ? -1 : packed.indexOf(FIELD_SEP, p1 + 1);
            int p3 = p2 < 0 ? -1 : packed.indexOf(FIELD_SEP, p2 + 1);
            int p4 = p3 < 0 ? -1 : packed.indexOf(FIELD_SEP, p3 + 1);
            if (p4 < 0) throw JwtVerificationPolicy.invalid();

            boolean hasExp = p0 == 1 && packed.charAt(0) == '1';
            long exp = Long.parseLong(packed, p0 + 1, p1, 10);
            boolean hasNbf = (p2 - p1 - 1) == 1 && packed.charAt(p1 + 1) == '1';
            long nbf = Long.parseLong(packed, p2 + 1, p3, 10);
            String issuer = packed.substring(p3 + 1, p4);

            int p5 = packed.indexOf(FIELD_SEP, p4 + 1);
            if (p5 < 0) {
                String subject = packed.substring(p4 + 1);
                return new JwtClaims(
                        SecurityPrincipal.owned(subject, SecurityPrincipal.EMPTY_ROLES),
                        issuer, hasExp, exp, hasNbf, nbf);
            }
            String subject = packed.substring(p4 + 1, p5);
            int roleCount = 1;
            for (int i = p5 + 1; i < packed.length(); i++) {
                if (packed.charAt(i) == FIELD_SEP) roleCount++;
            }
            String[] roles = new String[roleCount];
            int idx = 0;
            int start = p5 + 1;
            while (start <= packed.length()) {
                int next = packed.indexOf(FIELD_SEP, start);
                int end = next < 0 ? packed.length() : next;
                roles[idx++] = packed.substring(start, end);
                if (next < 0) break;
                start = next + 1;
            }
            return new JwtClaims(SecurityPrincipal.owned(subject, roles), issuer, hasExp, exp, hasNbf, nbf);
        }
    }
}
