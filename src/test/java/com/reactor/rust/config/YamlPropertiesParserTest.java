package com.reactor.rust.config;

import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class YamlPropertiesParserTest {

    @Test
    void flattensNestedMapsListsAndActiveProfileDocuments() {
        String yaml = """
                # Base config
                server:
                  port: 8080
                reactor:
                  runtime:
                    profile: micro-rest
                  kafka:
                    bootstrap-servers: "kafka-1:9092,kafka-2:9092"
                    consumer:
                      topics:
                        - orders
                        - payments
                ---
                spring:
                  config:
                    activate:
                      on-profile: prod
                server:
                  port: 9090
                reactor:
                  runtime:
                    profile: low-rss
                ---
                reactor:
                  config:
                    on-profile: dev
                server:
                  port: 7070
                """;

        Properties base = YamlPropertiesParser.parse(yaml, Set.of());
        assertEquals("8080", base.getProperty("server.port"));
        assertEquals("micro-rest", base.getProperty("reactor.runtime.profile"));
        assertEquals("kafka-1:9092,kafka-2:9092", base.getProperty("reactor.kafka.bootstrap-servers"));
        assertEquals("orders,payments", base.getProperty("reactor.kafka.consumer.topics"));
        assertEquals("orders", base.getProperty("reactor.kafka.consumer.topics[0]"));
        assertEquals("payments", base.getProperty("reactor.kafka.consumer.topics[1]"));

        Properties prod = YamlPropertiesParser.parse(yaml, Set.of("prod"));
        assertEquals("9090", prod.getProperty("server.port"));
        assertEquals("low-rss", prod.getProperty("reactor.runtime.profile"));
    }
}
