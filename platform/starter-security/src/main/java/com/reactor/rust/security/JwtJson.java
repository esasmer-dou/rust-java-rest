package com.reactor.rust.security;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** Shared strict signed-JWT parser; not a general JSON API. */
final class JwtJson {
    private static final byte[] KEY_ALG = "alg".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_KID = "kid".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_TYP = "typ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_CRIT = "crit".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_B64 = "b64".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_JKU = "jku".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_X5U = "x5u".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_JWK = "jwk".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_X5C = "x5c".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_ISS = "iss".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_AUD = "aud".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_EXP = "exp".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEY_NBF = "nbf".getBytes(StandardCharsets.US_ASCII);

    private JwtJson() {}

    record Header(String algorithm, String kid) {}

    static Header header(byte[] bytes, int maxStringChars) {
        return header(bytes, 0, bytes.length, maxStringChars, true);
    }

    static Header header(byte[] bytes, int offset, int length, int maxStringChars) {
        return header(bytes, offset, length, maxStringChars, true);
    }

    static String headerAlgorithm(byte[] bytes, int offset, int length, int maxStringChars) {
        return header(bytes, offset, length, maxStringChars, false).algorithm();
    }

    private static Header header(byte[] bytes, int offset, int length, int maxStringChars, boolean requireKid) {
        Cursor cursor = new Cursor(bytes, offset, length, maxStringChars, 1);
        int seenMask = 0;
        String[] extraNames = null;
        int extraCount = 0;
        int totalMembers = 0;
        String algorithm = null;
        String kid = null;
        cursor.space();
        cursor.expect('{');
        while (true) {
            cursor.space();
            if (cursor.take('}')) break;
            if (++totalMembers > 32) throw new IllegalArgumentException("Too many JWT header members");
            int keyKind = cursor.readHeaderKey();
            String customName = null;
            if (keyKind == 1) {
                duplicate((seenMask & 1) != 0, "alg");
                seenMask |= 1;
            } else if (keyKind == 2) {
                duplicate((seenMask & 2) != 0, "kid");
                seenMask |= 2;
            } else if (keyKind == 3) {
                duplicate((seenMask & 4) != 0, "typ");
                seenMask |= 4;
            } else if (keyKind == -1) {
                throw new IllegalArgumentException("Unsupported JWT header extension");
            } else {
                customName = cursor.lastKeyString;
                if (extraNames == null) extraNames = new String[32];
                for (int i = 0; i < extraCount; i++) duplicate(customName.equals(extraNames[i]), customName);
                extraNames[extraCount++] = customName;
            }
            cursor.space();
            cursor.expect(':');
            cursor.space();
            if (keyKind == 1) {
                algorithm = cursor.string();
            } else if (keyKind == 2) {
                kid = cursor.string();
            } else if (keyKind == 3) {
                cursor.skipString();
            } else {
                cursor.skipValue();
            }
            cursor.space();
            if (cursor.take('}')) break;
            cursor.expect(',');
            cursor.rejectNext('}');
        }
        cursor.end();
        if (algorithm == null || (requireKid && (kid == null || kid.isBlank() || kid.length() > JwtKeySet.MAX_KID_CHARS))) {
            throw new IllegalArgumentException("JWT alg and bounded kid are required");
        }
        return new Header(algorithm, kid);
    }

    static final class Claims {
        String subject;
        String issuer;
        String[] roles = SecurityPrincipal.EMPTY_ROLES;
        long expiry = Long.MIN_VALUE;
        long notBefore = Long.MIN_VALUE;
        boolean audienceMatched;
        boolean subjectSeen;
        boolean rolesSeen;
        boolean issuerSeen;
        boolean audienceSeen;
        boolean expirySeen;
        boolean notBeforeSeen;
    }

    /** Small strict parser for signed JWT objects; it intentionally is not a general JSON API. */
    static String objectString(byte[] jsonBytes, String wantedKey) {
        // Legacy HS256 still uses one configured secret and does not require kid, but must
        // reject ambiguous/unsupported JOSE headers through the same strict parser.
        if (wantedKey.equals("alg")) return header(jsonBytes, 0, jsonBytes.length, jsonBytes.length, false).algorithm();
        Cursor cursor = new Cursor(jsonBytes, 0, jsonBytes.length, jsonBytes.length, jsonBytes.length);
        String result = null;
        boolean found = false;
        cursor.space();
        cursor.expect('{');
        while (true) {
            cursor.space();
            if (cursor.take('}')) break;
            String key = cursor.string();
            cursor.space();
            cursor.expect(':');
            cursor.space();
            if (wantedKey.equals(key)) {
                if (found) throw new IllegalArgumentException("Duplicate JWT JSON member: " + wantedKey);
                result = cursor.string();
                found = true;
            } else {
                cursor.skipValue();
            }
            cursor.space();
            if (cursor.take('}')) break;
            cursor.expect(',');
            cursor.rejectNext('}');
        }
        cursor.end();
        return result;
    }

    static Claims claims(
            byte[] jsonBytes,
            String subjectClaim,
            String rolesClaim,
            String expectedIssuer,
            String expectedAudience) {
        return claims(jsonBytes, 0, jsonBytes.length,
                subjectClaim, subjectClaim.getBytes(StandardCharsets.UTF_8),
                rolesClaim, rolesClaim.getBytes(StandardCharsets.UTF_8),
                expectedIssuer, expectedAudience,
                jsonBytes.length, jsonBytes.length, jsonBytes.length);
    }

    static Claims claims(
            byte[] jsonBytes,
            int offset,
            int length,
            String subjectClaim,
            byte[] subjectClaimBytes,
            String rolesClaim,
            byte[] rolesClaimBytes,
            String expectedIssuer,
            String expectedAudience) {
        return claims(jsonBytes, offset, length,
                subjectClaim, subjectClaimBytes,
                rolesClaim, rolesClaimBytes,
                expectedIssuer, expectedAudience,
                length, length, length);
    }

    static Claims claims(byte[] jsonBytes, String subjectClaim, String rolesClaim,
                         String expectedIssuer, String expectedAudience,
                         int maxStringChars, int maxRoles, int maxClaims) {
        return claims(jsonBytes, 0, jsonBytes.length,
                subjectClaim, subjectClaim.getBytes(StandardCharsets.UTF_8),
                rolesClaim, rolesClaim.getBytes(StandardCharsets.UTF_8),
                expectedIssuer, expectedAudience,
                maxStringChars, maxRoles, maxClaims);
    }

    static Claims claims(byte[] jsonBytes, int offset, int length,
                         String subjectClaim, byte[] subjectClaimBytes,
                         String rolesClaim, byte[] rolesClaimBytes,
                         String expectedIssuer, String expectedAudience,
                         int maxStringChars, int maxRoles, int maxClaims) {
        Cursor cursor = new Cursor(jsonBytes, offset, length, maxStringChars, maxRoles);
        Claims claims = new Claims();
        int count = 0;
        cursor.space();
        cursor.expect('{');
        while (true) {
            cursor.space();
            if (cursor.take('}')) break;
            if (++count > maxClaims) throw new IllegalArgumentException("Too many JWT claims");
            int kind = cursor.readClaimKey(subjectClaim, subjectClaimBytes, rolesClaim, rolesClaimBytes);
            cursor.space();
            cursor.expect(':');
            cursor.space();
            switch (kind) {
                case 1 -> {
                    duplicate(claims.subjectSeen, subjectClaim);
                    claims.subjectSeen = true;
                    claims.subject = cursor.stringOrNull();
                }
                case 2 -> {
                    duplicate(claims.rolesSeen, rolesClaim);
                    claims.rolesSeen = true;
                    claims.roles = cursor.strings();
                }
                case 3 -> {
                    duplicate(claims.issuerSeen, "iss");
                    claims.issuerSeen = true;
                    claims.issuer = cursor.stringOrNull();
                }
                case 4 -> {
                    duplicate(claims.audienceSeen, "aud");
                    claims.audienceSeen = true;
                    claims.audienceMatched = cursor.matchesStringOrArray(expectedAudience);
                }
                case 5 -> {
                    duplicate(claims.expirySeen, "exp");
                    claims.expirySeen = true;
                    claims.expiry = cursor.longValue();
                }
                case 6 -> {
                    duplicate(claims.notBeforeSeen, "nbf");
                    claims.notBeforeSeen = true;
                    claims.notBefore = cursor.longValue();
                }
                default -> cursor.skipValue();
            }
            cursor.space();
            if (cursor.take('}')) break;
            cursor.expect(',');
            cursor.rejectNext('}');
        }
        cursor.end();
        return claims;
    }

    private static void duplicate(boolean seen, String key) {
        if (seen) throw new IllegalArgumentException("Duplicate JWT claim: " + key);
    }

    private static final class Cursor {
        private final byte[] bytes;
        private final int end;
        private final int maxStringChars;
        private final int maxRoles;
        private int index;
        private String lastKeyString;

        private Cursor(byte[] bytes, int offset, int length, int maxStringChars, int maxRoles) {
            this.bytes = bytes;
            this.index = offset;
            this.end = offset + length;
            this.maxStringChars = maxStringChars;
            this.maxRoles = maxRoles;
        }

        private void space() {
            while (index < end) {
                byte value = bytes[index];
                if (value != ' ' && value != '\n' && value != '\r' && value != '\t') return;
                index++;
            }
        }

        private boolean take(char expected) {
            if (index < end && bytes[index] == (byte) expected) {
                index++;
                return true;
            }
            return false;
        }

        private void expect(char expected) {
            if (!take(expected)) throw new IllegalArgumentException("Invalid JWT JSON");
        }

        private void end() {
            space();
            if (index != end) throw new IllegalArgumentException("Trailing JWT JSON data");
        }

        private void rejectNext(char forbidden) {
            space();
            if (index < end && bytes[index] == (byte) forbidden) {
                throw new IllegalArgumentException("Trailing comma in JWT JSON");
            }
        }

        private int readHeaderKey() {
            int save = index;
            if (index < end && bytes[index] == '"') {
                int start = index + 1;
                int p = start;
                int limit = Math.min(end, start + maxStringChars + 1);
                while (p < limit) {
                    int b = bytes[p] & 0xff;
                    if (b == '"') {
                        int len = p - start;
                        index = p + 1;
                        if (len == 3) {
                            if (bytesEqual(start, KEY_ALG)) return 1;
                            if (bytesEqual(start, KEY_KID)) return 2;
                            if (bytesEqual(start, KEY_TYP)) return 3;
                            if (bytesEqual(start, KEY_B64) || bytesEqual(start, KEY_JKU)
                                    || bytesEqual(start, KEY_X5U) || bytesEqual(start, KEY_JWK)
                                    || bytesEqual(start, KEY_X5C)) {
                                return -1;
                            }
                        } else if (len == 4 && bytesEqual(start, KEY_CRIT)) {
                            return -1;
                        }
                        lastKeyString = new String(bytes, start, len, StandardCharsets.US_ASCII);
                        return 0;
                    }
                    if (b < 0x20 || b == '\\' || b >= 0x80) break;
                    p++;
                }
            }
            index = save;
            String key = string();
            return switch (key) {
                case "alg" -> 1;
                case "kid" -> 2;
                case "typ" -> 3;
                case "crit", "b64", "jku", "x5u", "jwk", "x5c" -> -1;
                default -> {
                    lastKeyString = key;
                    yield 0;
                }
            };
        }

        private int readClaimKey(
                String subjectClaim, byte[] subjectClaimBytes,
                String rolesClaim, byte[] rolesClaimBytes) {
            int save = index;
            if (index < end && bytes[index] == '"') {
                int start = index + 1;
                int p = start;
                int limit = Math.min(end, start + maxStringChars + 1);
                while (p < limit) {
                    int b = bytes[p] & 0xff;
                    if (b == '"') {
                        int len = p - start;
                        index = p + 1;
                        if (len == subjectClaimBytes.length && bytesEqual(start, subjectClaimBytes)) return 1;
                        if (len == rolesClaimBytes.length && bytesEqual(start, rolesClaimBytes)) return 2;
                        if (len == 3) {
                            if (bytesEqual(start, KEY_ISS)) return 3;
                            if (bytesEqual(start, KEY_AUD)) return 4;
                            if (bytesEqual(start, KEY_EXP)) return 5;
                            if (bytesEqual(start, KEY_NBF)) return 6;
                        }
                        return 0;
                    }
                    if (b < 0x20 || b == '\\' || b >= 0x80) break;
                    p++;
                }
            }
            index = save;
            String key = string();
            if (subjectClaim.equals(key)) return 1;
            if (rolesClaim.equals(key)) return 2;
            if ("iss".equals(key)) return 3;
            if ("aud".equals(key)) return 4;
            if ("exp".equals(key)) return 5;
            if ("nbf".equals(key)) return 6;
            return 0;
        }

        private boolean bytesEqual(int start, byte[] target) {
            for (int i = 0; i < target.length; i++) {
                if (bytes[start + i] != target[i]) return false;
            }
            return true;
        }

        private String stringOrNull() {
            if (literal("null")) return null;
            return string();
        }

        private String string() {
            expect('"');
            int start = index;
            int chars = 0;
            StringBuilder escaped = null;
            while (index < end) {
                int value = bytes[index++] & 0xff;
                if (value == '"') {
                    if (escaped == null) {
                        return new String(bytes, start, index - start - 1, StandardCharsets.UTF_8);
                    }
                    return escaped.toString();
                }
                if (value < 0x20) throw new IllegalArgumentException("Invalid JWT JSON string");
                if (value == '\\') {
                    if (escaped == null) {
                        escaped = new StringBuilder(Math.min(maxStringChars, index - start + 16));
                        escaped.append(new String(bytes, start, index - start - 1, StandardCharsets.UTF_8));
                    }
                    if (index >= end) throw new IllegalArgumentException("Invalid JWT JSON escape");
                    int escape = bytes[index++] & 0xff;
                    switch (escape) {
                        case '"', '\\', '/' -> escaped.append((char) escape);
                        case 'b' -> escaped.append('\b');
                        case 'f' -> escaped.append('\f');
                        case 'n' -> escaped.append('\n');
                        case 'r' -> escaped.append('\r');
                        case 't' -> escaped.append('\t');
                        case 'u' -> {
                            char ch = unicode();
                            escaped.append(ch);
                            if (Character.isHighSurrogate(ch)) {
                                expect('\\');
                                expect('u');
                                char low = unicode();
                                if (!Character.isLowSurrogate(low)) throw new IllegalArgumentException("Invalid JSON surrogate");
                                escaped.append(low);
                            } else if (Character.isLowSurrogate(ch)) {
                                throw new IllegalArgumentException("Invalid JSON surrogate");
                            }
                        }
                        default -> throw new IllegalArgumentException("Invalid JWT JSON escape");
                    }
                    chars = escaped.length();
                } else if (value >= 0x80) {
                    int sequenceStart = index - 1;
                    int width = value >= 0xc2 && value <= 0xdf ? 2
                            : value >= 0xe0 && value <= 0xef ? 3
                            : value >= 0xf0 && value <= 0xf4 ? 4 : 0;
                    if (width == 0 || sequenceStart > end - width) throw new IllegalArgumentException("Invalid UTF-8");
                    int cp = value & (0x7f >> width);
                    for (int i = 1; i < width; i++) {
                        int next = bytes[index++] & 255;
                        if ((next & 0xc0) != 0x80) throw new IllegalArgumentException("Invalid UTF-8");
                        cp = (cp << 6) | (next & 63);
                    }
                    if ((width == 2 && cp < 0x80) || (width == 3 && cp < 0x800)
                            || (width == 4 && cp < 0x10000) || cp > 0x10ffff
                            || (cp >= 0xd800 && cp <= 0xdfff)) throw new IllegalArgumentException("Invalid UTF-8 scalar");
                    chars += Character.charCount(cp);
                    if (escaped != null) escaped.append(new String(bytes, sequenceStart, width, StandardCharsets.UTF_8));
                } else {
                    chars++;
                    if (escaped != null) escaped.append((char) value);
                }
                if (chars > maxStringChars) throw new IllegalArgumentException("JWT string claim exceeds bound");
            }
            throw new IllegalArgumentException("Unterminated JWT JSON string");
        }

        private void skipString() {
            expect('"');
            int chars = 0;
            while (index < end) {
                int value = bytes[index++] & 0xff;
                if (value == '"') return;
                if (value < 0x20) throw new IllegalArgumentException("Invalid JWT JSON string");
                if (value == '\\') {
                    if (index >= end) throw new IllegalArgumentException("Invalid JWT JSON escape");
                    int escape = bytes[index++] & 0xff;
                    switch (escape) {
                        case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> chars++;
                        case 'u' -> {
                            char ch = unicode();
                            chars++;
                            if (Character.isHighSurrogate(ch)) {
                                expect('\\');
                                expect('u');
                                char low = unicode();
                                if (!Character.isLowSurrogate(low)) throw new IllegalArgumentException("Invalid JSON surrogate");
                                chars++;
                            } else if (Character.isLowSurrogate(ch)) {
                                throw new IllegalArgumentException("Invalid JSON surrogate");
                            }
                        }
                        default -> throw new IllegalArgumentException("Invalid JWT JSON escape");
                    }
                } else if (value >= 0x80) {
                    int sequenceStart = index - 1;
                    int width = value >= 0xc2 && value <= 0xdf ? 2
                            : value >= 0xe0 && value <= 0xef ? 3
                            : value >= 0xf0 && value <= 0xf4 ? 4 : 0;
                    if (width == 0 || sequenceStart > end - width) throw new IllegalArgumentException("Invalid UTF-8");
                    int cp = value & (0x7f >> width);
                    for (int i = 1; i < width; i++) {
                        int next = bytes[index++] & 255;
                        if ((next & 0xc0) != 0x80) throw new IllegalArgumentException("Invalid UTF-8");
                        cp = (cp << 6) | (next & 63);
                    }
                    if ((width == 2 && cp < 0x80) || (width == 3 && cp < 0x800)
                            || (width == 4 && cp < 0x10000) || cp > 0x10ffff
                            || (cp >= 0xd800 && cp <= 0xdfff)) throw new IllegalArgumentException("Invalid UTF-8 scalar");
                    chars += Character.charCount(cp);
                } else {
                    chars++;
                }
                if (chars > maxStringChars) throw new IllegalArgumentException("JWT string claim exceeds bound");
            }
            throw new IllegalArgumentException("Unterminated JWT JSON string");
        }

        private char unicode() {
            if (index + 4 > end) throw new IllegalArgumentException("Invalid JWT JSON unicode escape");
            int value = 0;
            for (int count = 0; count < 4; count++) {
                int digit = Character.digit((char) bytes[index++], 16);
                if (digit < 0) throw new IllegalArgumentException("Invalid JWT JSON unicode escape");
                value = (value << 4) | digit;
            }
            return (char) value;
        }

        private String[] strings() {
            if (index >= end) throw new IllegalArgumentException("Invalid JWT string claim");
            if (bytes[index] == '"') return new String[] {string()};
            if (literal("null")) return SecurityPrincipal.EMPTY_ROLES;
            expect('[');
            space();
            if (take(']')) return SecurityPrincipal.EMPTY_ROLES;
            ArrayList<String> values = new ArrayList<>(4);
            while (true) {
                if (values.size() >= maxRoles) throw new IllegalArgumentException("Too many JWT roles");
                values.add(string());
                space();
                if (take(']')) return values.toArray(String[]::new);
                expect(',');
                rejectNext(']');
                space();
            }
        }

        private boolean matchesStringOrArray(String expected) {
            if (index >= end) throw new IllegalArgumentException("Invalid JWT audience claim");
            if (bytes[index] == '"') {
                if (expected.isEmpty()) {
                    skipString();
                    return true;
                }
                return matchesString(expected);
            }
            if (literal("null")) return expected.isEmpty();
            expect('[');
            boolean matched = expected.isEmpty();
            while (true) {
                space();
                if (take(']')) return matched;
                if (matched) {
                    skipString();
                } else if (matchesString(expected)) {
                    matched = true;
                }
                space();
                if (take(']')) return matched;
                expect(',');
                rejectNext(']');
            }
        }

        private boolean matchesString(String expected) {
            int save = index;
            if (index < end && bytes[index] == '"') {
                int start = index + 1;
                int p = start;
                int limit = Math.min(end, start + maxStringChars + 1);
                while (p < limit) {
                    int b = bytes[p] & 0xff;
                    if (b == '"') {
                        int len = p - start;
                        index = p + 1;
                        if (len != expected.length()) return false;
                        for (int i = 0; i < len; i++) {
                            if ((bytes[start + i] & 0xff) != expected.charAt(i)) return false;
                        }
                        return true;
                    }
                    if (b < 0x20 || b == '\\' || b >= 0x80) break;
                    p++;
                }
            }
            index = save;
            return expected.equals(string());
        }

        private long longValue() {
            boolean negative = false;
            long limit = -Long.MAX_VALUE;
            if (index < end && bytes[index] == '-') {
                negative = true;
                limit = Long.MIN_VALUE;
                index++;
            }
            int digitsStart = index;
            long multmin = limit / 10L;
            long result = 0L;
            while (index < end) {
                int b = bytes[index];
                if (b < '0' || b > '9') break;
                int digit = b - '0';
                if (result < multmin) throw new IllegalArgumentException("Invalid JWT numeric claim");
                result *= 10L;
                if (result < limit + digit) throw new IllegalArgumentException("Invalid JWT numeric claim");
                result -= digit;
                index++;
            }
            if (digitsStart == index || (index - digitsStart > 1 && bytes[digitsStart] == '0')) {
                throw new IllegalArgumentException("Invalid JWT numeric claim");
            }
            return negative ? result : -result;
        }

        private boolean literal(String value) {
            if (index + value.length() > end) return false;
            for (int i = 0; i < value.length(); i++) {
                if (bytes[index + i] != value.charAt(i)) return false;
            }
            index += value.length();
            return true;
        }

        private void skipValue() {
            skipValue(0);
        }

        private void skipValue(int depth) {
            if (depth > 16) throw new IllegalArgumentException("JWT JSON nesting is too deep");
            space();
            if (index >= end) throw new IllegalArgumentException("Invalid JWT JSON");
            byte value = bytes[index];
            if (value == '"') {
                skipString();
                return;
            }
            if (take('{')) {
                space();
                if (take('}')) return;
                while (true) {
                    space();
                    skipString();
                    space();
                    expect(':');
                    skipValue(depth + 1);
                    space();
                    if (take('}')) return;
                    expect(',');
                }
            }
            if (take('[')) {
                space();
                if (take(']')) return;
                while (true) {
                    skipValue(depth + 1);
                    space();
                    if (take(']')) return;
                    expect(',');
                }
            }
            if (literal("true") || literal("false") || literal("null")) return;
            skipNumber();
        }

        private void skipNumber() {
            if (take('-') && index >= end) throw new IllegalArgumentException("Invalid JWT JSON number");
            if (take('0')) {
                if (index < end && bytes[index] >= '0' && bytes[index] <= '9') {
                    throw new IllegalArgumentException("Invalid JWT JSON number");
                }
            } else {
                int start = index;
                while (index < end && bytes[index] >= '0' && bytes[index] <= '9') index++;
                if (start == index) throw new IllegalArgumentException("Invalid JWT JSON value");
            }
            if (take('.')) {
                int start = index;
                while (index < end && bytes[index] >= '0' && bytes[index] <= '9') index++;
                if (start == index) throw new IllegalArgumentException("Invalid JWT JSON number");
            }
            if (index < end && (bytes[index] == 'e' || bytes[index] == 'E')) {
                index++;
                if (index < end && (bytes[index] == '+' || bytes[index] == '-')) index++;
                int start = index;
                while (index < end && bytes[index] >= '0' && bytes[index] <= '9') index++;
                if (start == index) throw new IllegalArgumentException("Invalid JWT JSON number");
            }
        }
    }
}
