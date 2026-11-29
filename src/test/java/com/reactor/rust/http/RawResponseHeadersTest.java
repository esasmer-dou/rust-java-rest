package com.reactor.rust.http;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RawResponseHeadersTest {
    @Test
    void nativeResponsesHaveNoImplicitJavaJsonHeader() {
        for (int nativeId : new int[]{0, -1, 42}) {
            RawResponse response = RawResponse.nativeResponse(nativeId);
            assertEquals(nativeId, response.getNativeId());
            assertEquals(0, response.getBody().length);
            byte[] encoded = response.getEncodedHeaders();
            assertEquals(0, encoded.length);
            assertTrue(response.getHeaders().isEmpty());
            assertSame(encoded, response.getEncodedHeaders());

            response.header("X-Source", "native");
            assertEquals("X-Source: native\n",
                    new String(response.getEncodedHeaders(), StandardCharsets.UTF_8));
            response.getHeaders().clear();
            assertEquals(0, response.getEncodedHeaders().length);
        }
    }

    @Test
    void explicitNativeJsonHeadersRemainResponseLocal() {
        RawResponse first = RawResponse.nativeJson(41);
        RawResponse second = RawResponse.nativeJson(42);
        byte[] encoded = first.getEncodedHeaders();
        assertEquals("Content-Type: application/json; charset=utf-8\n",
                new String(encoded, StandardCharsets.UTF_8));
        assertNotSame(encoded, second.getEncodedHeaders());
        first.getHeaders().clear();
        assertEquals(0, first.getEncodedHeaders().length);
        assertEquals(Map.of("Content-Type", MediaType.APPLICATION_JSON_UTF8), second.getHeaders());
    }

    @Test
    void jsonHeaderFastPathPreservesOwnedBytesAndMutation() {
        RawResponse first = RawResponse.json(new byte[0]);
        RawResponse second = RawResponse.json(new byte[0]);
        byte[] a = first.getEncodedHeaders();
        byte[] b = second.getEncodedHeaders();
        assertEquals("Content-Type: application/json; charset=utf-8\n", new String(a, StandardCharsets.UTF_8));
        assertNotSame(a, b);
        a[0] = '!';
        assertEquals('C', b[0]);
        assertSame(a, first.getEncodedHeaders());
        first.header("Content-Type", "text/plain");
        assertEquals("Content-Type: text/plain; charset=utf-8\n",
                new String(first.getEncodedHeaders(), StandardCharsets.UTF_8));
    }

    @Test
    void customHeadersKeepFullEncoding() {
        RawResponse response = RawResponse.json(new byte[0]).header("X-Correlation-Id", "request-1");
        String encoded = new String(response.getEncodedHeaders(), StandardCharsets.UTF_8);
        assertTrue(encoded.contains("Content-Type: application/json; charset=utf-8\n"));
        assertTrue(encoded.contains("X-Correlation-Id: request-1\n"));
        response.getHeaders().remove("X-Correlation-Id");
        assertEquals("Content-Type: application/json; charset=utf-8\n",
                new String(response.getEncodedHeaders(), StandardCharsets.UTF_8));
    }

    @Test
    void readingJsonHeadersPreservesCachedEncodedBytes() {
        RawResponse response = RawResponse.json(new byte[0]);
        byte[] encoded = response.getEncodedHeaders();
        encoded[0] = '!';

        Map<String, String> headers = response.getHeaders();
        assertEquals(Map.of("Content-Type", MediaType.APPLICATION_JSON_UTF8), headers);
        assertSame(headers, response.getHeaders());
        assertSame(encoded, response.getEncodedHeaders());
        assertEquals('!', response.getEncodedHeaders()[0]);
    }

    @Test
    void jsonHeaderMapIsMutableBeforeEncoding() {
        RawResponse response = RawResponse.json(new byte[0]);
        Map<String, String> headers = response.getHeaders();

        assertEquals(MediaType.APPLICATION_JSON_UTF8, headers.put("Content-Type", "text/plain"));
        headers.putAll(Map.of("X-Correlation-Id", "request-1"));
        String encoded = new String(response.getEncodedHeaders(), StandardCharsets.UTF_8);
        assertTrue(encoded.contains("Content-Type: text/plain; charset=utf-8\n"));
        assertTrue(encoded.contains("X-Correlation-Id: request-1\n"));
    }

    @Test
    void jsonHeaderMapMutationsInvalidateCachedBytes() {
        RawResponse response = RawResponse.json(new byte[0]);
        byte[] original = response.getEncodedHeaders();
        Map<String, String> headers = response.getHeaders();

        headers.put("Content-Type", "text/plain");
        byte[] changed = response.getEncodedHeaders();
        assertNotSame(original, changed);
        assertEquals("Content-Type: text/plain; charset=utf-8\n",
                new String(changed, StandardCharsets.UTF_8));

        headers.remove("Content-Type");
        assertEquals(0, response.getEncodedHeaders().length);
        headers.putAll(Map.of("Content-Type", "application/problem+json"));
        assertEquals("Content-Type: application/problem+json; charset=utf-8\n",
                new String(response.getEncodedHeaders(), StandardCharsets.UTF_8));
        headers.clear();
        assertEquals(0, response.getEncodedHeaders().length);
    }

    @Test
    void materializedJsonHeadersRemainResponseLocal() {
        RawResponse first = RawResponse.json(new byte[0]);
        RawResponse second = RawResponse.json(new byte[0]);
        first.getHeaders().clear();

        assertEquals(0, first.getEncodedHeaders().length);
        assertEquals(Map.of("Content-Type", MediaType.APPLICATION_JSON_UTF8), second.getHeaders());
        assertEquals("Content-Type: application/json; charset=utf-8\n",
                new String(second.getEncodedHeaders(), StandardCharsets.UTF_8));
    }

    @Test
    void jsonPreservesBodyAndHeapResponseDefaults() {
        byte[] body = {1, 2, 3};
        RawResponse response = RawResponse.json(body);

        assertSame(body, response.getBody());
        assertEquals(0, response.getNativeId());
        assertFalse(response.ownsNativeResponse());
        assertEquals(0, RawResponse.json(null).getBody().length);
    }

    @Test
    void ordinaryFactoriesPreserveTextualNormalization() {
        assertEquals("text/plain; charset=utf-8",
                RawResponse.text("body", "text/plain").getHeaders().get("Content-Type"));
        assertEquals("application/problem+json; charset=utf-8",
                RawResponse.bytes(new byte[0], "application/problem+json").getHeaders().get("Content-Type"));
        assertEquals("application/octet-stream",
                RawResponse.bytes(new byte[0], null).getHeaders().get("Content-Type"));
    }

    @Test
    void ordinaryHeadersEncodeTheSameBeforeAndAfterMapMaterialization() {
        assertEncodedContentType(RawResponse.text(null, null), MediaType.TEXT_PLAIN_UTF8);
        assertEncodedContentType(RawResponse.bytes(null, null), MediaType.APPLICATION_OCTET_STREAM);
        assertEncodedContentType(RawResponse.bytes(null, "  text/plain  "), MediaType.TEXT_PLAIN_UTF8);
        assertEncodedContentType(RawResponse.text("", " application/problem+json "),
                "application/problem+json; charset=utf-8");
        assertEncodedContentType(RawResponse.bytes(null, "text/custom; name=\u00e7"),
                "text/custom; name=\u00e7; charset=utf-8");
        assertEncodedContentType(RawResponse.bytes(null, "  "), "  ");
    }

    @Test
    void ordinaryHdrBytesAreOwnedAndMapMutationsWin() {
        RawResponse response = RawResponse.bytes(null, MediaType.TEXT_PLAIN_UTF8);
        byte[] encoded = response.getEncodedHeaders();
        encoded[0] = '!';
        assertEquals('C', RawResponse.text("", null).getEncodedHeaders()[0]);
        Map<String, String> headers = response.getHeaders();
        assertSame(encoded, response.getEncodedHeaders());
        assertEquals(MediaType.TEXT_PLAIN_UTF8, headers.put("Content-Type", "text/html"));
        assertEquals("Content-Type: text/html; charset=utf-8\n",
                new String(response.getEncodedHeaders(), StandardCharsets.UTF_8));
        assertEquals("text/html; charset=utf-8", headers.remove("Content-Type"));
        assertEquals(0, response.getEncodedHeaders().length);
        headers.putAll(Map.of("X-Source", "map"));
        assertEquals("X-Source: map\n", new String(response.getEncodedHeaders(), StandardCharsets.UTF_8));
    }

    private static void assertEncodedContentType(RawResponse response, String expected) {
        byte[] encoded = response.getEncodedHeaders();
        assertArrayEquals(("Content-Type: " + expected + "\n").getBytes(StandardCharsets.UTF_8), encoded);
        assertEquals(Map.of("Content-Type", expected), response.getHeaders());
        assertSame(encoded, response.getEncodedHeaders());
        response.getHeaders().remove("Content-Type");
        response.getHeaders().put("Content-Type", expected);
        assertArrayEquals(encoded, response.getEncodedHeaders());
    }
}
