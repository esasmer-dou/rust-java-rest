package com.reactor.rust.exception;

import com.reactor.rust.config.PropertiesLoader;
import com.reactor.rust.json.JsonBufferWriter;

import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Maps framework and application failures to a stable HTTP error contract.
 */
public final class HttpErrorMapper {

    private static final String KEY_INCLUDE_INTERNAL = "reactor.rust.errors.include-internal-message";
    private static final String KEY_FORMAT = "reactor.rust.errors.format";
    private static final String KEY_MAX_MESSAGE_CHARS = "reactor.rust.errors.max-message-chars";

    private static final String ENV_INCLUDE_INTERNAL = System.getenv("REACTOR_RUST_ERRORS_INCLUDE_INTERNAL_MESSAGE");
    private static final String ENV_FORMAT = System.getenv("REACTOR_RUST_ERRORS_FORMAT");
    private static final String ENV_MAX_MESSAGE_CHARS = System.getenv("REACTOR_RUST_ERRORS_MAX_MESSAGE_CHARS");

    private static final String INTERNAL_ERROR_MESSAGE = "Internal server error";
    private static final byte[] JSON_HEADER =
            "Content-Type: application/json; charset=utf-8\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] PROBLEM_JSON_HEADER =
            "Content-Type: application/problem+json; charset=utf-8\n".getBytes(StandardCharsets.UTF_8);

    private static final byte[] PROBLEM_PREFIX =
            "{\"type\":\"about:blank\",\"title\":\"".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PROBLEM_STATUS =
            "\",\"status\":".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PROBLEM_DETAIL =
            ",\"detail\":".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PROBLEM_CODE =
            ",\"code\":".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] LEGACY_PREFIX =
            "{\"error\":".getBytes(StandardCharsets.US_ASCII);

    private static volatile int cachedGeneration = -1;
    private static volatile boolean cachedIncludeInternal;
    private static volatile boolean cachedProblemDetails = true;
    private static volatile int cachedMaxMessageChars = 512;

    private HttpErrorMapper() {
    }

    private static void refreshConfigIfNeeded() {
        int gen = PropertiesLoader.generation();
        if (cachedGeneration == gen) {
            return;
        }
        String inc = ENV_INCLUDE_INTERNAL != null ? ENV_INCLUDE_INTERNAL
                : PropertiesLoader.getLoadedProperty(KEY_INCLUDE_INTERNAL);
        cachedIncludeInternal = inc != null && Boolean.parseBoolean(inc.trim());

        String fmt = ENV_FORMAT != null ? ENV_FORMAT
                : PropertiesLoader.getLoadedProperty(KEY_FORMAT);
        cachedProblemDetails = fmt == null || "problem-details".equalsIgnoreCase(fmt.trim());

        String maxStr = ENV_MAX_MESSAGE_CHARS != null ? ENV_MAX_MESSAGE_CHARS
                : PropertiesLoader.getLoadedProperty(KEY_MAX_MESSAGE_CHARS);
        int parsedMax = 512;
        if (maxStr != null) {
            try {
                parsedMax = Math.max(64, Integer.parseInt(maxStr.trim()));
            } catch (NumberFormatException ignored) {
                parsedMax = 512;
            }
        }
        cachedMaxMessageChars = parsedMax;
        cachedGeneration = gen;
    }

    private static boolean includeInternalMessage() {
        String sys = System.getProperty(KEY_INCLUDE_INTERNAL);
        if (sys != null) {
            return Boolean.parseBoolean(sys.trim());
        }
        refreshConfigIfNeeded();
        return cachedIncludeInternal;
    }

    public static boolean isProblemDetailsEnabled() {
        String sys = System.getProperty(KEY_FORMAT);
        if (sys != null) {
            return "problem-details".equalsIgnoreCase(sys.trim());
        }
        refreshConfigIfNeeded();
        return cachedProblemDetails;
    }

    private static int maxMessageChars() {
        String sys = System.getProperty(KEY_MAX_MESSAGE_CHARS);
        if (sys != null) {
            try {
                return Math.max(64, Integer.parseInt(sys.trim()));
            } catch (NumberFormatException ignored) {
                return 512;
            }
        }
        refreshConfigIfNeeded();
        return cachedMaxMessageChars;
    }

    public static MappedError map(Throwable error) {
        Throwable root = unwrap(error);

        if (root instanceof BadRequestException
                || root instanceof ValidationException
                || root instanceof NumberFormatException) {
            return mapped(400, "bad_request", publicMessage(root, "Invalid request"));
        }
        if (root instanceof NotFoundException) {
            return mapped(404, "not_found", publicMessage(root, "Resource not found"));
        }
        if (root instanceof ConflictException) {
            return mapped(409, "conflict", publicMessage(root, "Resource conflict"));
        }
        if (root instanceof DependencyFailure) {
            return mapped(503, "dependency_unavailable", "Dependency is temporarily unavailable");
        }
        if (root instanceof UnauthorizedException) {
            return mapped(401, "unauthorized", publicMessage(root, "Authentication required"));
        }
        if (root instanceof ForbiddenException) {
            return mapped(403, "forbidden", publicMessage(root, "Access denied"));
        }
        if (root instanceof MethodNotAllowedException) {
            return mapped(405, "method_not_allowed", publicMessage(root, "Method not allowed"));
        }
        if (root instanceof RejectedExecutionException) {
            return mapped(503, "service_unavailable", "Service is temporarily busy");
        }
        if (root instanceof TimeoutException) {
            return mapped(504, "gateway_timeout", "Request timed out");
        }

        return mapped(
                500,
                "internal_server_error",
                includeInternalMessage() ? publicMessage(root, INTERNAL_ERROR_MESSAGE) : INTERNAL_ERROR_MESSAGE
        );
    }

    private static String titleForStatus(int status) {
        return switch (status) {
            case 400 -> "Bad Request";
            case 404 -> "Not Found";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 405 -> "Method Not Allowed";
            case 409 -> "Conflict";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            default -> "Internal Server Error";
        };
    }

    /**
     * Writes an error response frame directly into {@code out} using {@link JsonBufferWriter},
     * avoiding intermediate StringBuilder/String/byte[] allocations on 4xx/5xx paths.
     */
    public static int writeErrorFrame(MappedError error, ByteBuffer out, int offset) {
        boolean problem = isProblemDetailsEnabled();
        byte[] headerBytes = problem ? PROBLEM_JSON_HEADER : JSON_HEADER;
        return JsonBufferWriter.writeDirectObjectFrame(
                (value, target, bodyOffset) -> writeErrorJson(error, problem, JsonBufferWriter.reusableStaged(target, bodyOffset)),
                error,
                error.status(),
                headerBytes,
                out,
                offset);
    }

    private static int writeErrorJson(MappedError error, boolean problem, JsonBufferWriter writer) {
        if (problem) {
            writer.rawAscii(PROBLEM_PREFIX)
                    .rawAscii(titleForStatus(error.status()))
                    .rawAscii(PROBLEM_STATUS)
                    .number(error.status())
                    .rawAscii(PROBLEM_DETAIL)
                    .string(error.message())
                    .rawAscii(PROBLEM_CODE)
                    .string(error.code())
                    .endObject();
        } else {
            writer.rawAscii(LEGACY_PREFIX)
                    .string(error.message())
                    .rawAscii(PROBLEM_CODE)
                    .string(error.code())
                    .endObject();
        }
        return writer.result();
    }

    public static byte[] toJsonBytes(MappedError error) {
        if (isProblemDetailsEnabled()) {
            String title = titleForStatus(error.status());
            StringBuilder json = new StringBuilder(error.message().length() + error.code().length() + 96);
            json.append("{\"type\":\"about:blank\",\"title\":\"");
            appendJsonString(json, title);
            json.append("\",\"status\":").append(error.status()).append(",\"detail\":\"");
            appendJsonString(json, error.message());
            json.append("\",\"code\":\"");
            appendJsonString(json, error.code());
            json.append("\"}");
            return json.toString().getBytes(StandardCharsets.UTF_8);
        }
        StringBuilder json = new StringBuilder(error.message().length() + error.code().length() + 32);
        json.append("{\"error\":\"");
        appendJsonString(json, error.message());
        json.append("\",\"code\":\"");
        appendJsonString(json, error.code());
        json.append("\"}");
        return json.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static byte[] contentTypeHeader() {
        return isProblemDetailsEnabled() ? PROBLEM_JSON_HEADER : JSON_HEADER;
    }

    public static Throwable unwrap(Throwable error) {
        Throwable current = error == null ? new IllegalStateException("Unknown framework error") : error;
        int depth = 0;
        while (depth++ < 32 && (current instanceof CompletionException
                || current instanceof ExecutionException
                || current instanceof InvocationTargetException)
                && current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static MappedError mapped(int status, String code, String message) {
        return new MappedError(status, code, limit(message));
    }

    private static String publicMessage(Throwable error, String fallback) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? fallback : message;
    }

    private static String limit(String message) {
        int maxChars = maxMessageChars();
        if (message.length() <= maxChars) {
            return message;
        }
        return message.substring(0, maxChars);
    }

    private static void appendJsonString(StringBuilder target, String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> target.append("\\\"");
                case '\\' -> target.append("\\\\");
                case '\b' -> target.append("\\b");
                case '\f' -> target.append("\\f");
                case '\n' -> target.append("\\n");
                case '\r' -> target.append("\\r");
                case '\t' -> target.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        target.append("\\u00");
                        target.append(Character.forDigit((ch >>> 4) & 0xF, 16));
                        target.append(Character.forDigit(ch & 0xF, 16));
                    } else {
                        target.append(ch);
                    }
                }
            }
        }
    }

    public record MappedError(int status, String code, String message) {
    }
}
