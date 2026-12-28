package com.reactor.rust.kafka;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Immutable Kafka record transferred across the batched JNI boundary. */
public record KafkaRecord(
        String topic,
        int partition,
        long offset,
        long timestampMs,
        byte[] key,
        byte[] value,
        Map<String, byte[]> headers) {

    public KafkaRecord {
        Objects.requireNonNull(topic, "topic");
        headers = headers == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    public static KafkaRecord of(String topic, byte[] key, byte[] value) {
        return new KafkaRecord(topic, -1, -1L, System.currentTimeMillis(), key, value, Collections.emptyMap());
    }

    public static KafkaRecord of(String topic, String key, String value) {
        return of(
                topic,
                key == null ? null : key.getBytes(StandardCharsets.UTF_8),
                value == null ? null : value.getBytes(StandardCharsets.UTF_8));
    }

    public static KafkaRecord of(String topic, int partition, byte[] key, byte[] value, Map<String, byte[]> headers) {
        return new KafkaRecord(topic, partition, -1L, System.currentTimeMillis(), key, value, headers);
    }

    public String keyUtf8() {
        return key == null ? null : new String(key, StandardCharsets.UTF_8);
    }

    public String valueUtf8() {
        return value == null ? null : new String(value, StandardCharsets.UTF_8);
    }
}
