package com.reactor.rust.amqp;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Immutable AMQP 0-9-1 outbound message and inbound delivery representations. */
public final class AmqpMessage {
    private AmqpMessage() {}

    public record Outbound(
            String exchange,
            String routingKey,
            String contentType,
            String correlationId,
            String messageId,
            int deliveryMode,
            Map<String, String> headers,
            byte[] body) {

        public Outbound {
            exchange = exchange == null ? "" : exchange;
            Objects.requireNonNull(routingKey, "routingKey");
            headers = headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
            body = body == null ? new byte[0] : body;
        }

        public static Outbound json(String exchange, String routingKey, String jsonPayload) {
            return new Outbound(
                    exchange, routingKey, "application/json", "", "", 2,
                    Collections.emptyMap(), jsonPayload.getBytes(StandardCharsets.UTF_8));
        }
    }

    public record Delivery(
            long deliveryTag,
            boolean redelivered,
            String exchange,
            String routingKey,
            String contentType,
            String correlationId,
            String messageId,
            int deliveryMode,
            Map<String, String> headers,
            byte[] body) {

        public String bodyUtf8() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }
}
