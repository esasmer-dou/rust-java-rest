package com.reactor.rust.http.client;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OAuth2ClientCredentialsProviderTest {

    @Test
    void coalescesConcurrentRequestsAndRefreshesBeforeExpiry() throws Exception {
        AtomicReference<Instant> clockInstant = new AtomicReference<>(Instant.parse("2026-12-28T10:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return clockInstant.get(); }
        };

        AtomicInteger fetches = new AtomicInteger();
        OAuth2ClientCredentialsProvider provider = new OAuth2ClientCredentialsProvider(
                OAuth2ClientCredentialsProvider.Config.of("https://idp/token", "svc", "secret", "orders:read"),
                mutableClock,
                () -> {
                    int n = fetches.incrementAndGet();
                    try { Thread.sleep(25L); } catch (InterruptedException ignored) {}
                    return new OAuth2ClientCredentialsProvider.TokenResponse("tok-" + n, 120L);
                });

        // 12 concurrent callers should trigger only 1 single-flight fetch
        ExecutorService pool = Executors.newFixedThreadPool(12);
        CountDownLatch ready = new CountDownLatch(12);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(12);
        for (int i = 0; i < 12; i++) {
            pool.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    assertEquals("Bearer tok-1", provider.currentAuthorizationHeader());
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            });
        }
        assertTrue(ready.await(3, TimeUnit.SECONDS));
        go.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertEquals(1, fetches.get());

        // Advance clock into (120 - 30 = 90s..120s) proactive skew window:
        // stale-while-revalidate returns still-valid tok-1 immediately at 0ms while refreshing tok-2 off-thread.
        clockInstant.set(clockInstant.get().plusSeconds(95));
        assertEquals("Bearer tok-1", provider.currentAuthorizationHeader());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!"Bearer tok-2".equals(provider.currentAuthorizationHeader()) && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertEquals(2, fetches.get());
        Map<String, String> headers = new HashMap<>();
        provider.contribute(headers::put);
        assertEquals("Bearer tok-2", headers.get("Authorization"));

        // Advance clock past hard expiry -> forces synchronous blocking refresh to tok-3
        clockInstant.set(clockInstant.get().plusSeconds(300));
        assertEquals("Bearer tok-3", provider.currentAuthorizationHeader());
        assertEquals(3, fetches.get());

        OAuth2ClientCredentialsProvider.TokenResponse parsed =
                OAuth2ClientCredentialsProvider.parseTokenJson("{\"access_token\":\"abc123\",\"expires_in\":3600}");
        assertEquals("abc123", parsed.accessToken());
        assertEquals(3600L, parsed.expiresInSeconds());
    }
}
