package com.reactor.rust.security;

import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.exception.UnauthorizedException;
import com.reactor.rust.bridge.NativeEdgeJwt;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/** Minimal HS256 verifier with issuer, audience, expiry, not-before, subject, and role checks. */
final class Hs256JwtVerifier implements JwtVerifier {
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
    private static final byte[] B64_URL = new byte[128];

    static {
        java.util.Arrays.fill(B64_URL, (byte) -1);
        for (int c = 'A'; c <= 'Z'; c++) B64_URL[c] = (byte) (c - 'A');
        for (int c = 'a'; c <= 'z'; c++) B64_URL[c] = (byte) (c - 'a' + 26);
        for (int c = '0'; c <= '9'; c++) B64_URL[c] = (byte) (c - '0' + 52);
        B64_URL['-'] = 62;
        B64_URL['_'] = 63;
    }

    private final SecretKeySpec key;
    private final String issuer;
    private final String audience;
    private final String rolesClaim;
    private final byte[] rolesClaimBytes;
    private final String subjectClaim;
    private final byte[] subjectClaimBytes;
    private final long clockSkewSeconds;
    private final int maxTokenChars;
    private final boolean requireExpiration;
    private final ThreadLocal<Hs256Scratch> scratch;

    private Hs256JwtVerifier(
            byte[] secret,
            String issuer,
            String audience,
            String rolesClaim,
            String subjectClaim,
            long clockSkewSeconds,
            int maxTokenChars,
            boolean requireExpiration) {
        this.key = new SecretKeySpec(secret, "HmacSHA256");
        this.issuer = issuer;
        this.audience = audience;
        this.rolesClaim = rolesClaim;
        this.rolesClaimBytes = rolesClaim.getBytes(StandardCharsets.UTF_8);
        this.subjectClaim = subjectClaim;
        this.subjectClaimBytes = subjectClaim.getBytes(StandardCharsets.UTF_8);
        this.clockSkewSeconds = clockSkewSeconds;
        this.maxTokenChars = maxTokenChars;
        this.requireExpiration = requireExpiration;
        this.scratch = ThreadLocal.withInitial(() -> new Hs256Scratch(newMac()));
    }

    static Hs256JwtVerifier fromProperties() {
        String secret = PropertiesLoader.require("reactor.security.jwt.hmac-secret");
        byte[] secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (secretBytes.length < 32) {
            throw new IllegalStateException("reactor.security.jwt.hmac-secret must contain at least 32 UTF-8 bytes");
        }
        String rolesClaim = claimName(
                PropertiesLoader.get("reactor.security.jwt.roles-claim", "roles"),
                "roles",
                "reactor.security.jwt.roles-claim");
        String subjectClaim = claimName(
                PropertiesLoader.get("reactor.security.jwt.subject-claim", "sub"),
                "sub",
                "reactor.security.jwt.subject-claim");
        if (rolesClaim.equals(subjectClaim)) {
            throw new IllegalStateException("JWT subject and roles claims must use different names");
        }
        return new Hs256JwtVerifier(
                secretBytes,
                trim(PropertiesLoader.get("reactor.security.jwt.issuer", "")),
                trim(PropertiesLoader.get("reactor.security.jwt.audience", "")),
                rolesClaim,
                subjectClaim,
                Math.max(0L, PropertiesLoader.getLong("reactor.security.jwt.clock-skew-seconds", 30L)),
                positive(PropertiesLoader.getInt("reactor.security.jwt.max-token-chars", 8_192),
                        "reactor.security.jwt.max-token-chars"),
                PropertiesLoader.getBoolean("reactor.security.jwt.require-expiration", true)
        );
    }

    @Override
    public SecurityPrincipal verify(String token) {
        try {
            if (token == null || token.length() > maxTokenChars) throw invalid();
            int firstDot = token.indexOf('.');
            int secondDot = firstDot < 0 ? -1 : token.indexOf('.', firstDot + 1);
            if (firstDot <= 0 || secondDot <= firstDot + 1 || secondDot == token.length() - 1
                    || token.indexOf('.', secondDot + 1) >= 0) {
                throw invalid();
            }

            Hs256Scratch local = scratch.get();
            byte[] headerBuf = local.decodeBuffer(decodedLength(firstDot));
            int headerLen = decodeCanonicalInto(token, 0, firstDot, headerBuf);
            String algorithm = JwtJson.headerAlgorithm(headerBuf, 0, headerLen, headerLen);
            if (!"HS256".equals(algorithm)) throw invalid();

            int sigChars = token.length() - (secondDot + 1);
            int sigExpectedLen = decodedLength(sigChars);
            byte[] sigTarget = sigExpectedLen <= local.sigBuf.length
                    ? local.sigBuf : local.decodeBuffer(sigExpectedLen);
            int sigLen = decodeCanonicalInto(token, secondDot + 1, token.length(), sigTarget);
            signInto(local, token, secondDot);
            boolean matched = constantTimeEquals(local.hmacOut, sigTarget, sigLen);
            java.util.Arrays.fill(local.hmacOut, (byte) 0);
            java.util.Arrays.fill(sigTarget, 0, sigLen, (byte) 0);
            if (!matched) throw invalid();

            int payloadChars = secondDot - (firstDot + 1);
            byte[] payloadBuf = local.decodeBuffer(decodedLength(payloadChars));
            int payloadLen = decodeCanonicalInto(token, firstDot + 1, secondDot, payloadBuf);
            JwtJson.Claims claims = JwtJson.claims(
                    payloadBuf, 0, payloadLen,
                    subjectClaim, subjectClaimBytes,
                    rolesClaim, rolesClaimBytes,
                    issuer, audience);
            long now = System.currentTimeMillis() / 1000L;
            if (requireExpiration && !claims.expirySeen) throw invalid();
            if (claims.expirySeen && now - clockSkewSeconds >= claims.expiry) throw invalid();
            if (claims.notBeforeSeen && now + clockSkewSeconds < claims.notBefore) throw invalid();
            if (!issuer.isEmpty() && !issuer.equals(claims.issuer)) throw invalid();
            if (!audience.isEmpty() && !claims.audienceMatched) throw invalid();
            if (claims.subject == null || claims.subject.isBlank()) throw invalid();
            return SecurityPrincipal.owned(claims.subject, claims.roles);
        } catch (UnauthorizedException error) {
            throw error;
        } catch (RuntimeException error) {
            throw invalid();
        }
    }

    private static void signInto(Hs256Scratch local, String token, int length) {
        Mac mac = local.mac;
        mac.reset();
        byte[] chunk = local.macChunk;
        int pos = 0;
        while (pos < length) {
            int n = Math.min(chunk.length, length - pos);
            for (int i = 0; i < n; i++) {
                char c = token.charAt(pos + i);
                chunk[i] = c < 128 ? (byte) c : (byte) '?';
            }
            mac.update(chunk, 0, n);
            pos += n;
        }
        try {
            mac.doFinal(local.hmacOut, 0);
        } catch (javax.crypto.ShortBufferException error) {
            throw new IllegalStateException("Unexpected HMAC buffer overflow", error);
        }
    }

    private static boolean constantTimeEquals(byte[] expected, byte[] actual, int actualLen) {
        if (expected.length != actualLen) return false;
        int diff = 0;
        for (int i = 0; i < actualLen; i++) {
            diff |= expected[i] ^ actual[i];
        }
        return diff == 0;
    }

    static int decodedLength(int encodedLen) {
        if (encodedLen <= 0 || (encodedLen & 3) == 1) throw invalid();
        int quads = encodedLen >>> 2;
        int rem = encodedLen & 3;
        return quads * 3 + (rem == 0 ? 0 : rem - 1);
    }

    static int decodeCanonicalInto(String value, int start, int end, byte[] dst) {
        int len = end - start;
        if (len <= 0 || (len & 3) == 1) throw invalid();
        int out = 0;
        int i = start;
        int fullEnd = start + (len & ~3);
        while (i < fullEnd) {
            int d0 = b64Digit(value.charAt(i));
            int d1 = b64Digit(value.charAt(i + 1));
            int d2 = b64Digit(value.charAt(i + 2));
            int d3 = b64Digit(value.charAt(i + 3));
            if ((d0 | d1 | d2 | d3) < 0) throw invalid();
            int triple = (d0 << 18) | (d1 << 12) | (d2 << 6) | d3;
            dst[out] = (byte) (triple >>> 16);
            dst[out + 1] = (byte) (triple >>> 8);
            dst[out + 2] = (byte) triple;
            out += 3;
            i += 4;
        }
        int rem = len & 3;
        if (rem == 2) {
            int d0 = b64Digit(value.charAt(i));
            int d1 = b64Digit(value.charAt(i + 1));
            if ((d0 | d1) < 0 || (d1 & 0x0f) != 0) throw invalid();
            dst[out++] = (byte) ((d0 << 2) | (d1 >>> 4));
        } else if (rem == 3) {
            int d0 = b64Digit(value.charAt(i));
            int d1 = b64Digit(value.charAt(i + 1));
            int d2 = b64Digit(value.charAt(i + 2));
            if ((d0 | d1 | d2) < 0 || (d2 & 0x03) != 0) throw invalid();
            int pair = (d0 << 12) | (d1 << 6) | d2;
            dst[out++] = (byte) (pair >>> 10);
            dst[out++] = (byte) (pair >>> 2);
        }
        return out;
    }

    private static int b64Digit(char ch) {
        return ch < 128 ? B64_URL[ch] : -1;
    }

    private static final class Hs256Scratch {
        final Mac mac;
        final byte[] macChunk = new byte[256];
        final byte[] hmacOut = new byte[32];
        final byte[] sigBuf = new byte[32];
        private byte[] decodeBuf = new byte[1024];

        Hs256Scratch(Mac mac) {
            this.mac = mac;
        }

        byte[] decodeBuffer(int required) {
            if (decodeBuf.length < required) {
                decodeBuf = new byte[Math.max(required, decodeBuf.length * 2)];
            }
            return decodeBuf;
        }
    }

    private Mac newMac() {
        try {
            Mac value = Mac.getInstance("HmacSHA256");
            value.init(key);
            return value;
        } catch (Exception error) {
            throw new IllegalStateException("HmacSHA256 is unavailable", error);
        }
    }

    int maxTokenCharsForCache() { return maxTokenChars; }
    Mac newMacForCache() { return newMac(); }

    JwtVerifier nativeGuardFor(Class<?> owner, java.lang.reflect.Method method) {
        if (!NativeEdgeJwt.hasGuardBinding(owner, method)) return this;
        if (!"sub".equals(subjectClaim)) throw new IllegalStateException("Native JWT guard requires subject-claim=sub");
        int policy = NativeEdgeJwt.guardPolicy(owner, method, key.getEncoded(), issuer, audience,
                maxTokenChars, clockSkewSeconds, requireExpiration);
        return token -> verifyNative(token, policy);
    }

    /** The signature belongs to Rust; identity, current time and authorization remain in Java. */
    SecurityPrincipal verifyNative(String token, int policy) {
        try {
            if (token == null || token.length() > maxTokenChars || !NativeEdgeJwt.isCurrentTokenVerified(policy, token)) {
                throw invalid();
            }
            int first = token.indexOf('.');
            int second = first < 0 ? -1 : token.indexOf('.', first + 1);
            if (first <= 0 || second <= first + 1 || token.indexOf('.', second + 1) >= 0) throw invalid();
            // No header/signature arrays or signing-input String. The proof binds all token bytes.
            Hs256Scratch local = scratch.get();
            byte[] payloadBuf = local.decodeBuffer(decodedLength(second - (first + 1)));
            int payloadLen = decodeCanonicalInto(token, first + 1, second, payloadBuf);
            JwtJson.Claims claims = JwtJson.claims(
                    payloadBuf, 0, payloadLen,
                    subjectClaim, subjectClaimBytes,
                    rolesClaim, rolesClaimBytes,
                    issuer, audience);
            long now = System.currentTimeMillis() / 1000L;
            if (requireExpiration && !claims.expirySeen) throw invalid();
            if (claims.expirySeen && now - clockSkewSeconds >= claims.expiry) throw invalid();
            if (claims.notBeforeSeen && now + clockSkewSeconds < claims.notBefore) throw invalid();
            if (!issuer.isEmpty() && !issuer.equals(claims.issuer)) throw invalid();
            if (!audience.isEmpty() && !claims.audienceMatched) throw invalid();
            if (claims.subject == null || claims.subject.isBlank()) throw invalid();
            return SecurityPrincipal.owned(claims.subject, claims.roles);
        } catch (UnauthorizedException error) { throw error; }
        catch (RuntimeException error) { throw invalid(); }
    }

    /** Optional pooled miss path ONLY. Default verify() never calls this or allocates JwtClaims. */
    JwtClaims verifyClaimsForCache(String token, Mac local, byte[] input,
                                  byte[] decodeBuf, byte[] hmacOut, byte[] sigBuf,
                                  java.util.concurrent.atomic.AtomicLong macCalls) {
        int maxDecodeUsed = 0;
        int sigLen = 0;
        try {
            if (token == null || token.length() > maxTokenChars) throw invalid();
            int firstDot = token.indexOf('.');
            int secondDot = firstDot < 0 ? -1 : token.indexOf('.', firstDot + 1);
            if (firstDot <= 0 || secondDot <= firstDot + 1 || secondDot == token.length() - 1
                    || token.indexOf('.', secondDot + 1) >= 0) throw invalid();
            int headerLen = decodeCanonicalInto(token, 0, firstDot, decodeBuf);
            maxDecodeUsed = headerLen;
            if (!"HS256".equals(JwtJson.headerAlgorithm(decodeBuf, 0, headerLen, headerLen))) throw invalid();
            int sigChars = token.length() - (secondDot + 1);
            int sigExpectedLen = decodedLength(sigChars);
            byte[] sigTarget = sigExpectedLen <= sigBuf.length ? sigBuf : decodeBuf;
            sigLen = decodeCanonicalInto(token, secondDot + 1, token.length(), sigTarget);
            if (sigTarget == decodeBuf && sigLen > maxDecodeUsed) maxDecodeUsed = sigLen;
            local.reset();
            local.update(input, 0, secondDot);
            macCalls.incrementAndGet();
            try {
                local.doFinal(hmacOut, 0);
            } catch (javax.crypto.ShortBufferException error) {
                throw new IllegalStateException("Unexpected HMAC buffer overflow", error);
            }
            if (!constantTimeEquals(hmacOut, sigTarget, sigLen)) throw invalid();
            int payloadLen = decodeCanonicalInto(token, firstDot + 1, secondDot, decodeBuf);
            if (payloadLen > maxDecodeUsed) maxDecodeUsed = payloadLen;
            JwtJson.Claims claims = JwtJson.claims(
                    decodeBuf, 0, payloadLen,
                    subjectClaim, subjectClaimBytes,
                    rolesClaim, rolesClaimBytes,
                    issuer, audience);
            if (!issuer.isEmpty() && !issuer.equals(claims.issuer)) throw invalid();
            if (!audience.isEmpty() && !claims.audienceMatched) throw invalid();
            if (claims.subject == null || claims.subject.isBlank()) throw invalid();
            return new JwtClaims(SecurityPrincipal.owned(claims.subject, claims.roles), claims.issuer,
                    claims.expirySeen, claims.expiry, claims.notBeforeSeen, claims.notBefore);
        } catch (UnauthorizedException error) {
            throw error;
        } catch (RuntimeException error) {
            throw invalid();
        } finally {
            if (maxDecodeUsed > 0) java.util.Arrays.fill(decodeBuf, 0, maxDecodeUsed, (byte) 0);
            java.util.Arrays.fill(hmacOut, (byte) 0);
            if (sigLen > 0) java.util.Arrays.fill(sigBuf, 0, sigLen, (byte) 0);
        }
    }

    /** Deliberately preserves legacy arithmetic and policy instead of applying new asymmetric bounds. */
    void validateCachedTime(JwtClaims claims, long now) {
        if (requireExpiration && !claims.hasExpiration()) throw invalid();
        if (claims.hasExpiration() && now - clockSkewSeconds >= claims.expirationEpochSecond()) throw invalid();
        if (claims.hasNotBefore() && now + clockSkewSeconds < claims.notBeforeEpochSecond()) throw invalid();
    }

    static byte[] decodeCanonical(String value) {
        if (value.isEmpty() || value.indexOf('=') >= 0 || (value.length() & 3) == 1) throw invalid();
        int remainder = value.length() & 3;
        if (remainder != 0) {
            char last = value.charAt(value.length() - 1);
            int digit = last >= 'A' && last <= 'Z' ? last - 'A'
                    : last >= 'a' && last <= 'z' ? last - 'a' + 26
                    : last >= '0' && last <= '9' ? last - '0' + 52
                    : last == '-' ? 62 : last == '_' ? 63 : -1;
            int unusedBits = remainder == 2 ? 15 : 3;
            if (digit < 0 || (digit & unusedBits) != 0) throw invalid();
        }
        return URL_DECODER.decode(value);
    }

    private static int positive(int value, String key) {
        if (value <= 0) throw new IllegalArgumentException(key + " must be > 0");
        return value;
    }

    private static UnauthorizedException invalid() {
        return new UnauthorizedException("Bearer token is invalid or expired");
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String nonBlank(String value, String fallback) {
        String normalized = trim(value);
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static String claimName(String value, String fallback, String key) {
        String normalized = nonBlank(value, fallback);
        if ("iss".equals(normalized) || "aud".equals(normalized)
                || "exp".equals(normalized) || "nbf".equals(normalized)) {
            throw new IllegalStateException(key + " must not shadow a registered JWT claim");
        }
        return normalized;
    }

}
