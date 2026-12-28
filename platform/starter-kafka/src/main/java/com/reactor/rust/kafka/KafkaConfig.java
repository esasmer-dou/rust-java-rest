package com.reactor.rust.kafka;

import com.reactor.rust.config.PropertiesLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Configuration builders for the pure-Rust Kafka producer and consumer engines. */
public final class KafkaConfig {
    private KafkaConfig() {}

    public record ProducerConfig(
            String bootstrapServers,
            String clientId,
            int acks,
            int requestTimeoutMs,
            long lingerMs,
            int batchMaxBytes,
            int maxInflightBytes,
            int retries,
            long retryBackoffMs,
            int workerThreads,
            boolean tlsEnabled,
            String tlsCaPem) {

        public ProducerConfig {
            Objects.requireNonNull(bootstrapServers, "bootstrapServers");
            Objects.requireNonNull(clientId, "clientId");
        }

        public static ProducerConfig defaults(String bootstrapServers) {
            return new ProducerConfig(
                    bootstrapServers, "reactor-rust-kafka-producer", 1, 5_000, 2L,
                    65_536, 8 * 1024 * 1024, 3, 50L, 1, false, null);
        }

        public static ProducerConfig fromProperties() {
            return new ProducerConfig(
                    PropertiesLoader.get("reactor.kafka.bootstrap-servers", "127.0.0.1:9092"),
                    PropertiesLoader.get("reactor.kafka.client-id", "reactor-rust-kafka-producer"),
                    PropertiesLoader.getInt("reactor.kafka.producer.acks", 1),
                    PropertiesLoader.getInt("reactor.kafka.producer.request-timeout-ms", 5_000),
                    PropertiesLoader.getInt("reactor.kafka.producer.linger-ms", 2),
                    PropertiesLoader.getInt("reactor.kafka.producer.batch-max-bytes", 65_536),
                    PropertiesLoader.getInt("reactor.kafka.producer.max-inflight-bytes", 8 * 1024 * 1024),
                    PropertiesLoader.getInt("reactor.kafka.producer.retries", 3),
                    PropertiesLoader.getInt("reactor.kafka.producer.retry-backoff-ms", 50),
                    PropertiesLoader.getInt("reactor.kafka.worker-threads", 1),
                    PropertiesLoader.getBoolean("reactor.kafka.tls.enabled", false),
                    PropertiesLoader.get("reactor.kafka.tls.ca-pem", null));
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(256);
            sb.append("{\"bootstrap_servers\":\"").append(escape(bootstrapServers)).append('"')
              .append(",\"client_id\":\"").append(escape(clientId)).append('"')
              .append(",\"acks\":").append(acks)
              .append(",\"request_timeout_ms\":").append(requestTimeoutMs)
              .append(",\"linger_ms\":").append(lingerMs)
              .append(",\"batch_max_bytes\":").append(batchMaxBytes)
              .append(",\"max_inflight_bytes\":").append(maxInflightBytes)
              .append(",\"retries\":").append(retries)
              .append(",\"retry_backoff_ms\":").append(retryBackoffMs)
              .append(",\"worker_threads\":").append(workerThreads)
              .append(",\"tls_enabled\":").append(tlsEnabled);
            if (tlsCaPem != null && !tlsCaPem.isBlank()) {
                sb.append(",\"tls_ca_pem\":\"").append(escape(tlsCaPem)).append('"');
            }
            return sb.append('}').toString();
        }
    }

    public record ConsumerConfig(
            String bootstrapServers,
            String clientId,
            String groupId,
            List<String> topics,
            String autoOffsetReset,
            int fetchMaxWaitMs,
            int fetchMinBytes,
            int fetchMaxBytes,
            int partitionMaxBytes,
            int sessionTimeoutMs,
            long heartbeatIntervalMs,
            int maxBufferedRecords,
            int maxBufferedBytes,
            boolean verifyCrc,
            int workerThreads,
            boolean tlsEnabled,
            String tlsCaPem) {

        public ConsumerConfig {
            Objects.requireNonNull(bootstrapServers, "bootstrapServers");
            Objects.requireNonNull(clientId, "clientId");
            Objects.requireNonNull(groupId, "groupId");
            topics = List.copyOf(Objects.requireNonNull(topics, "topics"));
        }

        public static ConsumerConfig defaults(String bootstrapServers, String groupId, List<String> topics) {
            return new ConsumerConfig(
                    bootstrapServers, "reactor-rust-kafka-consumer", groupId, topics, "earliest",
                    100, 1, 1_048_576, 524_288, 15_000, 3_000L, 4_096, 8 * 1024 * 1024, true, 1, false, null);
        }

        public static ConsumerConfig fromProperties() {
            String rawTopics = PropertiesLoader.get("reactor.kafka.consumer.topics", "");
            List<String> topicList = splitTrimmedCsv(rawTopics);
            return new ConsumerConfig(
                    PropertiesLoader.get("reactor.kafka.bootstrap-servers", "127.0.0.1:9092"),
                    PropertiesLoader.get("reactor.kafka.client-id", "reactor-rust-kafka-consumer"),
                    PropertiesLoader.get("reactor.kafka.consumer.group-id", "reactor-group"),
                    topicList,
                    PropertiesLoader.get("reactor.kafka.consumer.auto-offset-reset", "earliest"),
                    PropertiesLoader.getInt("reactor.kafka.consumer.fetch-max-wait-ms", 100),
                    PropertiesLoader.getInt("reactor.kafka.consumer.fetch-min-bytes", 1),
                    PropertiesLoader.getInt("reactor.kafka.consumer.fetch-max-bytes", 1_048_576),
                    PropertiesLoader.getInt("reactor.kafka.consumer.partition-max-bytes", 524_288),
                    PropertiesLoader.getInt("reactor.kafka.consumer.session-timeout-ms", 15_000),
                    PropertiesLoader.getInt("reactor.kafka.consumer.heartbeat-interval-ms", 3_000),
                    PropertiesLoader.getInt("reactor.kafka.consumer.max-buffered-records", 4_096),
                    PropertiesLoader.getInt("reactor.kafka.consumer.max-buffered-bytes", 8 * 1024 * 1024),
                    PropertiesLoader.getBoolean("reactor.kafka.consumer.verify-crc", true),
                    PropertiesLoader.getInt("reactor.kafka.worker-threads", 1),
                    PropertiesLoader.getBoolean("reactor.kafka.tls.enabled", false),
                    PropertiesLoader.get("reactor.kafka.tls.ca-pem", null));
        }

        private static List<String> splitTrimmedCsv(String raw) {
            if (raw == null || raw.isBlank()) return List.of();
            List<String> out = new ArrayList<>(4);
            int start = 0;
            int len = raw.length();
            while (start <= len) {
                int comma = raw.indexOf(',', start);
                int end = comma < 0 ? len : comma;
                String part = raw.substring(start, end).trim();
                if (!part.isEmpty()) out.add(part);
                if (comma < 0) break;
                start = comma + 1;
            }
            return out;
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(384);
            sb.append("{\"bootstrap_servers\":\"").append(escape(bootstrapServers)).append('"')
              .append(",\"client_id\":\"").append(escape(clientId)).append('"')
              .append(",\"group_id\":\"").append(escape(groupId)).append('"')
              .append(",\"topics\":[");
            for (int i = 0; i < topics.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(escape(topics.get(i))).append('"');
            }
            sb.append(']')
              .append(",\"auto_offset_reset\":\"").append(escape(autoOffsetReset)).append('"')
              .append(",\"fetch_max_wait_ms\":").append(fetchMaxWaitMs)
              .append(",\"fetch_min_bytes\":").append(fetchMinBytes)
              .append(",\"fetch_max_bytes\":").append(fetchMaxBytes)
              .append(",\"partition_max_bytes\":").append(partitionMaxBytes)
              .append(",\"session_timeout_ms\":").append(sessionTimeoutMs)
              .append(",\"heartbeat_interval_ms\":").append(heartbeatIntervalMs)
              .append(",\"max_buffered_records\":").append(maxBufferedRecords)
              .append(",\"max_buffered_bytes\":").append(maxBufferedBytes)
              .append(",\"verify_crc\":").append(verifyCrc)
              .append(",\"worker_threads\":").append(workerThreads)
              .append(",\"tls_enabled\":").append(tlsEnabled);
            if (tlsCaPem != null && !tlsCaPem.isBlank()) {
                sb.append(",\"tls_ca_pem\":\"").append(escape(tlsCaPem)).append('"');
            }
            return sb.append('}').toString();
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
}
