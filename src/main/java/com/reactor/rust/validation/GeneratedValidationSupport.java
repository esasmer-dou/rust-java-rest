package com.reactor.rust.validation;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.regex.Pattern;

/** Allocation-aware helpers used by generated validators. */
public final class GeneratedValidationSupport {

    private GeneratedValidationSupport() {}

    public static ArrayList<ConstraintViolation> add(
            ArrayList<ConstraintViolation> violations,
            String field,
            String message,
            Object invalidValue) {
        ArrayList<ConstraintViolation> result = violations;
        if (result == null) {
            result = new ArrayList<>(2);
        }
        result.add(new ConstraintViolation(field, message, invalidValue));
        return result;
    }

    public static ValidationResult result(ArrayList<ConstraintViolation> violations) {
        return violations == null ? ValidationResult.success() : ValidationResult.of(violations);
    }

    public static boolean isBlank(Object value) {
        return !(value instanceof String text) || isBlankText(text);
    }

    static boolean isBlankText(String text) {
        int len = text.length();
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) > ' ') {
                return false;
            }
        }
        return true;
    }

    public static boolean isBlankString(Object value) {
        return value instanceof String text && text.isBlank();
    }

    public static boolean isEmpty(Object value) {
        if (value instanceof String text) return text.isEmpty();
        if (value instanceof Collection<?> collection) return collection.isEmpty();
        if (value instanceof Map<?, ?> map) return map.isEmpty();
        return value != null && value.getClass().isArray() && Array.getLength(value) == 0;
    }

    public static int length(Object value) {
        if (value instanceof String text) return text.length();
        if (value instanceof Collection<?> collection) return collection.size();
        if (value instanceof Map<?, ?> map) return map.size();
        return value != null && value.getClass().isArray() ? Array.getLength(value) : 0;
    }

    public static boolean isEmail(Object value) {
        return value instanceof String text && isValidEmail(text);
    }

    public static boolean invalidEmailIfString(Object value) {
        return value instanceof String text && !isValidEmail(text);
    }

    static boolean isValidEmail(String text) {
        int len = text.length();
        if (len < 6) {
            return false;
        }
        int pos = 0;
        while (true) {
            int segStart = pos;
            while (pos < len && isEmailLocalChar(text.charAt(pos))) {
                pos++;
            }
            if (pos == segStart || pos == len) {
                return false;
            }
            char separator = text.charAt(pos++);
            if (separator == '@') {
                break;
            }
            if (separator != '.') {
                return false;
            }
        }
        int lastDot = text.lastIndexOf('.');
        if (lastDot <= pos) {
            return false;
        }
        int tldLen = len - (lastDot + 1);
        if (tldLen < 2 || tldLen > 7) {
            return false;
        }
        for (int i = lastDot + 1; i < len; i++) {
            if (!isAsciiLetter(text.charAt(i))) {
                return false;
            }
        }
        int segLen = 0;
        for (int i = pos; i < lastDot; i++) {
            char c = text.charAt(i);
            if (c == '.') {
                if (segLen == 0) {
                    return false;
                }
                segLen = 0;
            } else if (isEmailDomainLabelChar(c)) {
                segLen++;
            } else {
                return false;
            }
        }
        return segLen > 0;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static boolean isEmailDomainLabelChar(char c) {
        return isAsciiLetter(c) || (c >= '0' && c <= '9') || c == '-';
    }

    private static boolean isEmailLocalChar(char c) {
        return isEmailDomainLabelChar(c) || c == '_' || c == '+' || c == '&' || c == '*';
    }

    public static boolean matches(Pattern pattern, Object value) {
        return value instanceof String text && pattern.matcher(text).matches();
    }

    public static boolean mismatchesIfString(Pattern pattern, Object value) {
        return value instanceof String text && !pattern.matcher(text).matches();
    }

    public static boolean isNumber(Object value) {
        return value instanceof Number;
    }

    public static double number(Object value) {
        return ((Number) value).doubleValue();
    }
}
