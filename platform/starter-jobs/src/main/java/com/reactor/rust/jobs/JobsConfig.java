package com.reactor.rust.jobs;

import com.reactor.rust.config.PropertiesLoader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Objects;

/** Configuration and immutable job records for the pure-Rust background jobs engine. */
public final class JobsConfig {
    private JobsConfig() {}

    public record EngineConfig(
            String walPath,
            boolean walSyncOnWrite,
            int maxInflight,
            int maxQueuedJobs,
            long maxBackoffMs,
            int compactionThreshold,
            long tickIntervalMs) {

        public static EngineConfig inMemory() {
            return new EngineConfig(null, false, 64, 100_000, 60_000L, 10_000, 25L);
        }

        public static EngineConfig persistent(String walPath) {
            return new EngineConfig(walPath, false, 64, 100_000, 60_000L, 10_000, 25L);
        }

        public static EngineConfig fromProperties() {
            String wal = PropertiesLoader.get("reactor.jobs.wal.path", null);
            return new EngineConfig(
                    wal != null && wal.isBlank() ? null : wal,
                    PropertiesLoader.getBoolean("reactor.jobs.wal.sync-on-write", false),
                    PropertiesLoader.getInt("reactor.jobs.max-inflight", 64),
                    PropertiesLoader.getInt("reactor.jobs.max-queued", 100_000),
                    PropertiesLoader.getInt("reactor.jobs.max-backoff-ms", 60_000),
                    PropertiesLoader.getInt("reactor.jobs.wal.compaction-threshold", 10_000),
                    PropertiesLoader.getInt("reactor.jobs.tick-interval-ms", 25));
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(192);
            sb.append('{');
            if (walPath != null && !walPath.isBlank()) {
                sb.append("\"wal_path\":\"")
                  .append(walPath.replace("\\", "\\\\").replace("\"", "\\\""))
                  .append("\",");
            }
            sb.append("\"wal_sync_on_write\":").append(walSyncOnWrite)
              .append(",\"max_inflight\":").append(maxInflight)
              .append(",\"max_queued_jobs\":").append(maxQueuedJobs)
              .append(",\"max_backoff_ms\":").append(maxBackoffMs)
              .append(",\"compaction_threshold\":").append(compactionThreshold)
              .append(",\"tick_interval_ms\":").append(tickIntervalMs)
              .append('}');
            return sb.toString();
        }
    }

    public record JobSpec(
            String jobType,
            byte[] payload,
            long delayMs,
            int priority,
            int maxAttempts,
            long backoffMs,
            String dedupKey) {
        public JobSpec {
            Objects.requireNonNull(jobType, "jobType");
            payload = payload == null ? new byte[0] : payload;
        }

        public static JobSpec immediate(String jobType, String payloadUtf8) {
            return new JobSpec(jobType, payloadUtf8.getBytes(StandardCharsets.UTF_8), 0L, 0, 3, 250L, "");
        }
    }

    public record ReadyJob(
            long id,
            String jobType,
            int attempt,
            int maxAttempts,
            int priority,
            byte[] payload) {
        public String payloadUtf8() {
            return new String(payload, StandardCharsets.UTF_8);
        }
    }

    public static int resolveZoneOffsetSecs(String zone) {
        if (zone == null || zone.isBlank()) return 0;
        return ZoneId.of(zone.trim()).getRules().getOffset(Instant.now()).getTotalSeconds();
    }
}
