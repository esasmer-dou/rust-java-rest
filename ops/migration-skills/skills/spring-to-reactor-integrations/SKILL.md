---
name: spring-to-reactor-integrations
description: Migrate Spring Kafka, RabbitMQ/AMQP, Quartz/background jobs, Redis, Dubbo, OAuth2/JWKS Security, Outbound HTTP, and OpenTelemetry OTLP to Rust-backed Reactor starters (4.18.0).
---

# Spring Integrations to Pure-Rust Reactor Starters Skill

1. **Kafka (`spring-kafka`)** -> `rust-java-starter-kafka`: `RustKafkaProducer` + `RustKafkaConsumer` (`librust_kafka` handles wire framing, CRC32C, consumer groups, prefetch backpressure, and commits; Java owns business handlers + DLQ).
2. **RabbitMQ (`spring-amqp`)** -> `rust-java-starter-amqp`: `RustAmqpClient` (`librust_amqp` handles AMQP 0-9-1 handshake, heartbeats, reconnects, publisher confirms, QoS prefetch, and batch ack/nack).
3. **Quartz / Batch / Cron** -> `rust-java-starter-jobs` (`RustJobEngine` with WAL durability, 5/6-field cron + timezone, exponential retry, DLQ replay) or `rust-java-starter-scheduler` (`@Scheduled(cron = "...", zone = "...")`).
4. **Redis (`spring-data-redis`)** -> `rust-java-starter-cache-reader` / `starter-cache-writer`.
5. **Security (`oauth2-resource-server` & M2M client)** -> `rust-java-starter-security` (`JwksRotatingJwtVerifier` + `@Authenticated`) and `OAuth2ClientCredentialsProvider` (`starter-http-client`).
6. **Observability (`opentelemetry-java`)** -> `rust-java-starter-otlp` (`RustOtlpExporter` via `librust_otlp`) and/or built-in Glowroot (`reactor.glowroot.enabled=true`).
