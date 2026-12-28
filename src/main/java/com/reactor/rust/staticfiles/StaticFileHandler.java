package com.reactor.rust.staticfiles;

import com.reactor.rust.bridge.NativeArtifactDigest;
import com.reactor.rust.di.BeanContainer;
import com.reactor.rust.http.FileResponse;
import com.reactor.rust.http.HttpStatus;
import com.reactor.rust.http.ResponseEntity;
import com.reactor.rust.logging.FrameworkLogger;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Handler for serving static files.
 * Supports ETags, cache control, and MIME type detection.
 */
public class StaticFileHandler {

    private static final String[] DAYS = {"Thu", "Fri", "Sat", "Sun", "Mon", "Tue", "Wed"};
    private static final String[] MONTHS = {"Jan", "Feb", "Mar", "Apr", "May", "Jun",
            "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};

    private StaticFileConfig config;

    public StaticFileHandler() {
        this.config = null; // Lazy init from BeanContainer
    }

    public StaticFileHandler(StaticFileConfig config) {
        this.config = config;
    }

    private StaticFileConfig getConfig() {
        if (config == null) {
            List<StaticFileConfig> configs = BeanContainer.getInstance().getBeansOfType(StaticFileConfig.class);
            config = configs.isEmpty() ? new StaticFileConfig() : configs.get(0);
        }
        return config;
    }

    public ResponseEntity<?> serveFile(String requestPath, String acceptEncoding) {
        StaticFileConfig cfg = getConfig();

        if (!cfg.isEnabled()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND, null);
        }

        String filePath = extractFilePath(requestPath, cfg.getUrlPattern());
        if (filePath == null || filePath.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND, null);
        }

        if (filePath.contains("..") || filePath.contains("//")) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN, null);
        }

        try {
            String contentType = StaticFileConfig.getMimeType(filePath);
            Map<String, String> headers = new HashMap<>();
            byte[] content;

            Path fsPath = Paths.get(cfg.getResourcePath(), filePath);
            if (Files.exists(fsPath) && Files.isRegularFile(fsPath)) {
                long lastModified = Files.getLastModifiedTime(fsPath).toMillis();
                headers.put("Last-Modified", formatHttpDate(lastModified));

                if (cfg.isEnableEtag()) {
                    String etag = generateFileETag(Files.size(fsPath), lastModified);
                    headers.put("ETag", "\"" + etag + "\"");
                }

                if (cfg.getCacheMaxAge() > 0) {
                    headers.put("Cache-Control", "public, max-age=" + cfg.getCacheMaxAge());
                }

                FileResponse response = FileResponse.of(fsPath, contentType);
                for (Map.Entry<String, String> header : headers.entrySet()) {
                    response.header(header.getKey(), header.getValue());
                }

                return ResponseEntity.status(HttpStatus.OK, response);
            } else {
                String resourcePath = cfg.getResourcePath() + "/" + filePath;
                try (InputStream is = getClass().getClassLoader().getResourceAsStream(resourcePath)) {
                    if (is == null) {
                        return ResponseEntity.status(HttpStatus.NOT_FOUND, null);
                    }
                    content = is.readAllBytes();

                    if (cfg.isEnableEtag()) {
                        String etag = generateETag(content, System.currentTimeMillis());
                        headers.put("ETag", "\"" + etag + "\"");
                    }
                }
            }

            boolean useGzip = cfg.isEnableGzip() &&
                    StaticFileConfig.shouldGzip(contentType) &&
                    acceptEncoding != null &&
                    acceptEncoding.contains("gzip");

            byte[] responseBody = content;
            if (useGzip) {
                responseBody = gzip(content);
                headers.put("Content-Encoding", "gzip");
            }

            if (cfg.getCacheMaxAge() > 0) {
                headers.put("Cache-Control", "public, max-age=" + cfg.getCacheMaxAge());
            }

            headers.put("Content-Type", contentType);

            StaticFileResponse response = new StaticFileResponse(responseBody, contentType);

            ResponseEntity<StaticFileResponse> entity = ResponseEntity.status(HttpStatus.OK, response);
            for (Map.Entry<String, String> header : headers.entrySet()) {
                entity.header(header.getKey(), header.getValue());
            }

            return entity;

        } catch (IOException e) {
            FrameworkLogger.warn("[StaticFiles] Error serving file: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR, null);
        }
    }

    public boolean isStaticFileRequest(String requestPath) {
        StaticFileConfig cfg = getConfig();
        if (!cfg.isEnabled()) {
            return false;
        }

        String pattern = cfg.getUrlPattern();
        if (!pattern.startsWith("/")) {
            pattern = "/" + pattern;
        }

        return requestPath != null && requestPath.startsWith(pattern);
    }

    private String extractFilePath(String requestPath, String urlPattern) {
        if (requestPath == null || urlPattern == null) {
            return null;
        }
        String pattern = urlPattern;
        if (!pattern.startsWith("/")) {
            pattern = "/" + pattern;
        }
        if (requestPath.startsWith(pattern)) {
            String filePath = requestPath.substring(pattern.length());
            if (filePath.startsWith("/")) {
                filePath = filePath.substring(1);
            }
            return filePath;
        }
        return null;
    }

    private String generateETag(byte[] content, long lastModified) {
        NativeArtifactDigest.Stream digest = new NativeArtifactDigest.Stream();
        digest.update(content, 0, content.length);
        byte[] ts = Long.toString(lastModified).getBytes(StandardCharsets.UTF_8);
        digest.update(ts, 0, ts.length);
        return digest.finishHex().substring(0, 16);
    }

    private String generateFileETag(long size, long lastModified) {
        return Long.toHexString(size) + "-" + Long.toHexString(lastModified);
    }

    /** Formats epoch milliseconds as RFC 1123 GMT date without SimpleDateFormat or java.text. */
    private static String formatHttpDate(long epochMillis) {
        long epochSec = Math.floorDiv(epochMillis, 1000L);
        long days = Math.floorDiv(epochSec, 86_400L);
        int secsOfDay = (int) Math.floorMod(epochSec, 86_400L);
        int hour = secsOfDay / 3600;
        int min = (secsOfDay % 3600) / 60;
        int sec = secsOfDay % 60;
        int dow = (int) Math.floorMod(days, 7L); // 1970-01-01 was Thursday (index 0)

        // Civil date from days since 1970-01-01 (Howard Hinnant algorithm)
        long z = days + 719_468L;
        long era = (z >= 0 ? z : z - 146_096L) / 146_097L;
        long doe = z - era * 146_097L;
        long yoe = (doe - doe / 1460L + doe / 36_524L - doe / 146_096L) / 365L;
        long year = yoe + era * 400L;
        long doy = doe - (365L * yoe + yoe / 4L - yoe / 100L);
        long mp = (5L * doy + 2L) / 153L;
        int day = (int) (doy - (153L * mp + 2L) / 5L + 1L);
        int month = (int) (mp + (mp < 10 ? 3 : -9));
        if (month <= 2) year++;

        StringBuilder sb = new StringBuilder(29);
        sb.append(DAYS[dow]).append(", ");
        append2(sb, day);
        sb.append(' ').append(MONTHS[month - 1]).append(' ');
        append4(sb, (int) year);
        sb.append(' ');
        append2(sb, hour);
        sb.append(':');
        append2(sb, min);
        sb.append(':');
        append2(sb, sec);
        sb.append(" GMT");
        return sb.toString();
    }

    private static void append2(StringBuilder sb, int v) {
        sb.append((char) ('0' + (v / 10) % 10)).append((char) ('0' + v % 10));
    }

    private static void append4(StringBuilder sb, int v) {
        sb.append((char) ('0' + (v / 1000) % 10))
                .append((char) ('0' + (v / 100) % 10))
                .append((char) ('0' + (v / 10) % 10))
                .append((char) ('0' + v % 10));
    }

    private byte[] gzip(byte[] data) throws IOException {
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream gzip = new java.util.zip.GZIPOutputStream(baos)) {
            gzip.write(data);
        }
        return baos.toByteArray();
    }

    public record StaticFileResponse(byte[] content, String contentType) {}
}
