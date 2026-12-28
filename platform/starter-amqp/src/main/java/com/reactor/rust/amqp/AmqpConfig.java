package com.reactor.rust.amqp;

import com.reactor.rust.config.PropertiesLoader;
import java.util.Objects;

/** Configuration records for the pure-Rust AMQP 0-9-1 engine. */
public record AmqpConfig(
        String host,
        int port,
        String username,
        String password,
        String vhost,
        int heartbeatSecs,
        boolean publisherConfirms,
        int prefetchCount,
        int maxBufferedMessages,
        int maxBufferedBytes,
        long connectTimeoutMs,
        int workerThreads,
        boolean tlsEnabled,
        String tlsCaPem) {

    public AmqpConfig {
        Objects.requireNonNull(host, "host");
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(password, "password");
        Objects.requireNonNull(vhost, "vhost");
    }

    public static AmqpConfig defaults(String host, int port) {
        return new AmqpConfig(
                host, port, "guest", "guest", "/", 30, true, 128,
                4_096, 8 * 1024 * 1024, 5_000L, 1, false, null);
    }

    public static AmqpConfig fromProperties() {
        return new AmqpConfig(
                PropertiesLoader.get("reactor.amqp.host", "127.0.0.1"),
                PropertiesLoader.getInt("reactor.amqp.port", 5672),
                PropertiesLoader.get("reactor.amqp.username", "guest"),
                PropertiesLoader.get("reactor.amqp.password", "guest"),
                PropertiesLoader.get("reactor.amqp.vhost", "/"),
                PropertiesLoader.getInt("reactor.amqp.heartbeat-secs", 30),
                PropertiesLoader.getBoolean("reactor.amqp.publisher-confirms", true),
                PropertiesLoader.getInt("reactor.amqp.prefetch-count", 128),
                PropertiesLoader.getInt("reactor.amqp.max-buffered-messages", 4_096),
                PropertiesLoader.getInt("reactor.amqp.max-buffered-bytes", 8 * 1024 * 1024),
                PropertiesLoader.getInt("reactor.amqp.connect-timeout-ms", 5_000),
                PropertiesLoader.getInt("reactor.amqp.worker-threads", 1),
                PropertiesLoader.getBoolean("reactor.amqp.tls.enabled", false),
                PropertiesLoader.get("reactor.amqp.tls.ca-pem", null));
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"host\":\"").append(escape(host)).append('"')
          .append(",\"port\":").append(port)
          .append(",\"username\":\"").append(escape(username)).append('"')
          .append(",\"password\":\"").append(escape(password)).append('"')
          .append(",\"vhost\":\"").append(escape(vhost)).append('"')
          .append(",\"heartbeat_secs\":").append(heartbeatSecs)
          .append(",\"publisher_confirms\":").append(publisherConfirms)
          .append(",\"prefetch_count\":").append(prefetchCount)
          .append(",\"max_buffered_messages\":").append(maxBufferedMessages)
          .append(",\"max_buffered_bytes\":").append(maxBufferedBytes)
          .append(",\"connect_timeout_ms\":").append(connectTimeoutMs)
          .append(",\"worker_threads\":").append(workerThreads)
          .append(",\"tls_enabled\":").append(tlsEnabled);
        if (tlsCaPem != null && !tlsCaPem.isBlank()) {
            sb.append(",\"tls_ca_pem\":\"").append(escape(tlsCaPem)).append('"');
        }
        return sb.append('}').toString();
    }

    public record Topology(
            String exchange,
            String exchangeType,
            String queue,
            String routingKey,
            boolean durable,
            boolean autoDelete,
            String deadLetterExchange,
            String deadLetterRoutingKey) {

        public String toJson() {
            StringBuilder sb = new StringBuilder(192);
            sb.append("{\"exchange\":\"").append(escape(nonNull(exchange))).append('"')
              .append(",\"exchange_type\":\"").append(escape(exchangeType == null ? "direct" : exchangeType)).append('"')
              .append(",\"queue\":\"").append(escape(nonNull(queue))).append('"')
              .append(",\"routing_key\":\"").append(escape(nonNull(routingKey))).append('"')
              .append(",\"durable\":").append(durable)
              .append(",\"auto_delete\":").append(autoDelete);
            if (deadLetterExchange != null && !deadLetterExchange.isBlank()) {
                sb.append(",\"dead_letter_exchange\":\"").append(escape(deadLetterExchange)).append('"');
            }
            if (deadLetterRoutingKey != null && !deadLetterRoutingKey.isBlank()) {
                sb.append(",\"dead_letter_routing_key\":\"").append(escape(deadLetterRoutingKey)).append('"');
            }
            return sb.append('}').toString();
        }
    }

    public record ConsumerSpec(String queue, String consumerTag, int prefetchCount, boolean noAck) {
        public String toJson() {
            return "{\"queue\":\"" + escape(nonNull(queue)) + "\""
                    + ",\"consumer_tag\":\"" + escape(consumerTag == null ? "reactor-amqp" : consumerTag) + "\""
                    + ",\"prefetch_count\":" + prefetchCount
                    + ",\"no_ack\":" + noAck + "}";
        }
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }
}
