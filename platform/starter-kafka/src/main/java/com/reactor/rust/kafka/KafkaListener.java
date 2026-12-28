package com.reactor.rust.kafka;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Declarative Kafka listener metadata for business methods backed by `librust_kafka`. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface KafkaListener {
    String[] topics();

    String groupId() default "";

    int maxBatchRecords() default 128;

    long pollTimeoutMs() default 100L;

    String dlqTopic() default "";
}
