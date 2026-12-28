package com.reactor.rust.security;

import com.reactor.rust.exception.UnauthorizedException;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class JwksRotatingJwtVerifierTest {

    @Test
    void rotatesKeysAtomicallyAndSurvivesIdpOutage() throws Exception {
        KeyPair kp1 = generateRsa2048();
        KeyPair kp2 = generateRsa2048();
        Instant now = Instant.parse("2026-12-28T10:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        AtomicReference<String> currentJwks = new AtomicReference<>(rsaJwks("key-1", (RSAPublicKey) kp1.getPublic()));
        AtomicBoolean failIdp = new AtomicBoolean(false);

        JwtVerificationPolicy policy = JwtVerificationPolicy.forIssuerAndAudience("https://idp.test", "orders-api");
        JwksRotatingJwtVerifier.Options opts = new JwksRotatingJwtVerifier.Options(
                "https://idp.test/.well-known/jwks.json", 60_000L, 500L, 1_000L, 1_000L, 4, null);

        try (JwksRotatingJwtVerifier verifier = new JwksRotatingJwtVerifier(opts, policy, fixedClock, url -> {
            if (failIdp.get()) throw new IllegalStateException("IdP 503");
            return currentJwks.get();
        })) {
            String tok1 = signRs256(kp1, "key-1", "alice", now.plusSeconds(300).getEpochSecond());
            String tok2 = signRs256(kp2, "key-2", "bob", now.plusSeconds(300).getEpochSecond());

            assertEquals("alice", verifier.verify(tok1).subject());
            assertThrows(UnauthorizedException.class, () -> verifier.verify(tok2));

            // Rotate JWKS to key-2 and refresh
            currentJwks.set(rsaJwks("key-2", (RSAPublicKey) kp2.getPublic()));
            verifier.refreshNow();
            assertEquals("bob", verifier.verify(tok2).subject());
            assertEquals(2L, verifier.successfulRefreshCount());

            // Simulate IdP outage: stale-while-revalidate must keep serving key-2 cleanly
            failIdp.set(true);
            assertThrows(IllegalStateException.class, verifier::refreshNow);
            assertEquals("bob", verifier.verify(tok2).subject());
        }
    }

    private static KeyPair generateRsa2048() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        return kpg.generateKeyPair();
    }

    private static String rsaJwks(String kid, RSAPublicKey pub) {
        String n = b64u(unsignedBytes(pub.getModulus()));
        String e = b64u(unsignedBytes(pub.getPublicExponent()));
        return "{\"keys\":[{\"kty\":\"RSA\",\"use\":\"sig\",\"alg\":\"RS256\",\"kid\":\""
                + kid + "\",\"n\":\"" + n + "\",\"e\":\"" + e + "\"}]}";
    }

    private static byte[] unsignedBytes(BigInteger v) {
        byte[] raw = v.toByteArray();
        if (raw.length > 1 && raw[0] == 0) {
            byte[] trimmed = new byte[raw.length - 1];
            System.arraycopy(raw, 1, trimmed, 0, trimmed.length);
            return trimmed;
        }
        return raw;
    }

    private static String signRs256(KeyPair kp, String kid, String sub, long exp) throws Exception {
        String hdr = b64u(("{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + kid + "\"}").getBytes(StandardCharsets.UTF_8));
        String pay = b64u(("{\"iss\":\"https://idp.test\",\"aud\":\"orders-api\",\"sub\":\"" + sub
                + "\",\"roles\":[\"ADMIN\"],\"exp\":" + exp + "}").getBytes(StandardCharsets.UTF_8));
        String input = hdr + "." + pay;
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(kp.getPrivate());
        sig.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + b64u(sig.sign());
    }

    private static String b64u(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
