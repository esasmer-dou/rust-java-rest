package com.reactor.rust.bridge;

import com.reactor.rust.annotations.PathVariable;
import com.reactor.rust.annotations.RequestParam;
import com.reactor.rust.annotations.HeaderParam;
import com.reactor.rust.annotations.CookieValue;
import com.reactor.rust.exception.BadRequestException;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ParameterResolverTest {

    static class MixedParameterHandler {
        public void handle(
                @PathVariable("id") String pathId,
                @RequestParam("id") String queryId
        ) {}

        public void queryDefault(@RequestParam(value = "id", defaultValue = "11") int id) {}

        public void headerDefault(
                @HeaderParam(value = "X-Id", required = true, defaultValue = "12") int id) {}

        public void cookieDefault(
                @CookieValue(value = "id", required = true, defaultValue = "13") int id) {}

        public void requiredQuery(@RequestParam("id") int id) {}

        public void requiredHeader(@HeaderParam(value = "X-Id", required = true) int id) {}

        public void requiredCookie(@CookieValue(value = "id", required = true) int id) {}

        public void optional(@RequestParam(value = "id", required = false) Integer query,
                @HeaderParam("X-Id") Integer header, @CookieValue("id") Integer cookie) {}
    }

    @Test
    void keepsPathAndQueryValuesIndependentWhenNamesCollide() throws Exception {
        Method method = MixedParameterHandler.class.getDeclaredMethod("handle", String.class, String.class);

        Object[] resolved = ParameterResolver.resolveParameters(
                method,
                new byte[0],
                "id=path-value",
                "id=query-value",
                ""
        );

        assertArrayEquals(new Object[] {"path-value", "query-value"}, resolved);
    }

    private static Object[] resolve(String method, String query, String headers) throws Exception {
        return ParameterResolver.resolveParameters(
                MixedParameterHandler.class.getDeclaredMethod(method, int.class),
                new byte[0], "id=99", query, headers);
    }

    @Test
    void missingRequiredQueryUsesItsDeclaredDefault() throws Exception {
        assertArrayEquals(new Object[] {11}, resolve("queryDefault", "", "id: 99\n"));
    }

    @Test
    void explicitQueryOverridesItsDefault() throws Exception {
        assertArrayEquals(new Object[] {9}, resolve("queryDefault", "id=9", ""));
    }

    @Test
    void emptyOrInvalidQueryDoesNotFallBackToDefault() {
        for (String value : new String[] {"", "invalid", "2147483648"}) {
            assertThrows(BadRequestException.class, () -> resolve("queryDefault", "id=" + value, ""));
        }
    }

    @Test
    void missingRequiredHeaderUsesItsDeclaredDefault() throws Exception {
        assertArrayEquals(new Object[] {12}, resolve("headerDefault", "id=99", ""));
    }

    @Test
    void explicitHeaderOverridesItsDefaultWithoutCaseSensitivity() throws Exception {
        assertArrayEquals(new Object[] {9}, resolve("headerDefault", "", "x-ID: 9\n"));
    }

    @Test
    void emptyOrInvalidHeaderDoesNotFallBackToDefault() {
        for (String value : new String[] {"", "invalid", "2147483648"}) {
            assertThrows(BadRequestException.class, () -> resolve("headerDefault", "", "X-Id: " + value + "\n"));
        }
    }

    @Test
    void missingRequiredCookieUsesItsDeclaredDefault() throws Exception {
        assertArrayEquals(new Object[] {13}, resolve("cookieDefault", "id=99", "Cookie: other=99\n"));
    }

    @Test
    void explicitCookieOverridesItsDefault() throws Exception {
        assertArrayEquals(new Object[] {9}, resolve("cookieDefault", "", "Cookie: id=9\n"));
    }

    @Test
    void emptyOrInvalidCookieDoesNotFallBackToDefault() {
        for (String value : new String[] {"", "invalid", "2147483648"}) {
            assertThrows(BadRequestException.class, () -> resolve("cookieDefault", "", "Cookie: id=" + value + "\n"));
        }
    }

    @Test
    void requiredParametersWithoutDefaultAreStillRejected() {
        for (String method : new String[] {"requiredQuery", "requiredHeader", "requiredCookie"}) {
            assertThrows(BadRequestException.class, () -> resolve(method, "", ""));
        }
    }

    @Test
    void missingOptionalBoxedParametersStayNull() throws Exception {
        Method method = MixedParameterHandler.class.getDeclaredMethod("optional",
                Integer.class, Integer.class, Integer.class);
        assertArrayEquals(new Object[] {null, null, null}, ParameterResolver.resolveParameters(
                method, new byte[0], "id=99", "", ""));
    }
}
