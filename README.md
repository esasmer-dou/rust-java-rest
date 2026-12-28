# Rust-Java REST

[English](README.md) | [Türkçe](README.tr.md)

[![Release](https://img.shields.io/badge/release-4.19.0-blue.svg)](https://github.com/esasmer-dou/rust-java-rest/releases/tag/v4.19.0)
[![Java](https://img.shields.io/badge/Java-21-orange.svg)](https://adoptium.net/)
[![Native Engine](https://img.shields.io/badge/engine-Rust%20Hyper%20%2B%20JNI-green.svg)](https://github.com/esasmer-dou/rust-spring)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

**A lightweight, reflection-free Java 21 REST framework powered by a Rust/Hyper native I/O plane.**

Write clean, familiar Java handlers, services, and business logic while Rust handles TCP accept loops, HTTP parsing, file streaming, WebSockets, and memory-bounded backpressure over JNI.

---

## Why Rust-Java REST?

- **Java owns business logic:** Controllers, services, records, validation, JDBC, and RPC calls stay in standard Java 21.
- **Rust owns network I/O:** Hyper/Tokio handles sockets, HTTP framing, multipart scanning, file streaming, and native buffer budgets.
- **Compile-time code generation:** Routes, DI wiring, JSON codecs, and parameter binding are generated at build time — no classpath scanning or runtime reflection on hot paths.
- **Tiny footprint by default:** Built-in runtime profiles (`micro-rest`, `low-rss`, `balanced-dubbo`, `throughput`) keep RSS predictable even in `1 CPU / 128 MiB` containers.
- **Batteries included via Starters:** Modular starters for REST, WebSocket, Security (JWT), OpenAPI, Outbound HTTP, Tracing, Scheduler, Redis Cache, and Dubbo.

---

## Quick Start (5 Minutes)

### 1. Configure GitHub Packages

Add the GitHub Packages repository server to `~/.m2/settings.xml` (requires a personal access token with `read:packages`):

```xml
<settings>
  <servers>
    <server>
      <id>github</id>
      <username>YOUR_GITHUB_USERNAME</username>
      <password>${env.GITHUB_PACKAGES_TOKEN}</password>
    </server>
  </servers>
</settings>
```

### 2. Create `pom.xml`

Use `rust-java-platform-parent` and add only the starters you need:

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>

  <parent>
    <groupId>com.reactor</groupId>
    <artifactId>rust-java-platform-parent</artifactId>
    <version>4.19.0</version>
  </parent>

  <groupId>com.example</groupId>
  <artifactId>hello-api</artifactId>
  <version>1.0.0</version>

  <repositories>
    <repository>
      <id>github</id>
      <url>https://maven.pkg.github.com/esasmer-dou/rust-java-rest</url>
    </repository>
  </repositories>

  <dependencies>
    <dependency>
      <groupId>com.reactor</groupId>
      <artifactId>rust-java-starter-rest</artifactId>
    </dependency>
  </dependencies>
</project>
```

> **Note:** Native binaries for Linux x64, Windows x64, Linux ARM64, and macOS ARM64 are bundled automatically. No manual DLL/SO setup is required.

### 3. Write a Handler and Entry Point

```java
package com.example;

import com.dslplatform.json.CompiledJson;
import com.reactor.rust.annotations.GetMapping;
import com.reactor.rust.annotations.PathVariable;
import com.reactor.rust.annotations.RestController;
import com.reactor.rust.app.RestApplication;

@CompiledJson
public record Greeting(long id, String message) {}

@RestController
public final class HelloHandler {

    @GetMapping("/api/hello/{id}")
    public Greeting hello(@PathVariable("id") long id) {
        return new Greeting(id, "Hello from Rust-Java REST");
    }

    public static void main(String[] args) {
        RestApplication.run(HelloHandler.class);
    }
}
```

### 4. Build and Run

```bash
mvn clean package
java -jar target/hello-api-1.0.0.jar
```

Verify with `curl`:

```bash
curl http://127.0.0.1:8080/api/hello/42
# {"id":42,"message":"Hello from Rust-Java REST"}
```

---

## Common Patterns

### Pre-Serialized / Zero-Overhead JSON (`RawResponse`)

Use `RawResponse.json(byte[])` when your handler already has UTF-8 JSON bytes (for example from a cache or static payload):

```java
private static final byte[] OK = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);

@GetMapping(value = "/app/health", responseType = RawResponse.class)
public ResponseEntity<RawResponse> health() {
    return ResponseEntity.ok(RawResponse.json(OK));
}
```

### Asynchronous Endpoints & Bounded Per-Key Admission

Protect downstream calls with declarative `@KeyAdmission` (no reflection, no blocking queue):

```java
@Bean
public LongKeyAdmission customerAdmission() {
    return new LongKeyAdmission(true, 1, 256);
}

@PostMapping("/customers/{customerId}/refresh")
@KeyAdmission(bean = "customerAdmission", key = "customerId")
public CompletionStage<ResponseEntity<RawResponse>> refresh(
        @PathVariable("customerId") long customerId) {
    return customerService.refreshAsync(customerId);
}
```

### Streaming Files & Packaged Static Assets

```java
@GetMapping("/files/{name}")
public FileResponse download(@PathVariable("name") String name) {
    return FileResponse.of(Path.of("/data/files", name), "application/octet-stream");
}

@GetMapping("/assets/app.js")
public FileResponse asset() {
    return FileResponse.packagedAsset("static/app.js", "application/javascript");
}
```

---

## Tuning Guide

Configuration precedence is strictly layered:
1. JVM `-D` system properties & uppercase `ENV_VARS` (highest)
2. External overlay file (`-Dreactor.config.file=/path/prod.properties`)
3. Classpath `src/main/resources/rust-spring.properties`
4. Built-in runtime profile defaults (lowest)

### Built-in Runtime Profiles

Select a baseline with `reactor.runtime.profile=<name>` and override only what you measure:

| Profile | Target Workload | JNI Workers | Rust I/O Threads | Max Connections | Response Pool (S / M / L) |
| --- | --- | ---: | ---: | ---: | --- |
| `micro-rest` | `1 CPU / 128 MiB` REST services | `1` | `1` | `512` | `8 / 2 / 0` |
| `micro-rest-plus` | `micro-rest` + heavy direct/producer JSON routes | `1` | `1` | `512` | `8 / 2 / 0` |
| `micro-dubbo` | Low-RSS REST + native Dubbo consumer | `1` | `1` | `512` | `8 / 2 / 0` |
| `low-rss` | Small multi-core (`2 CPU`) services | `2` | `2` | `1024` | `64 / 64 / 2` |
| `fast-start` | `low-rss` optimized for fastest cold start | `2` | `2` | `1024` | `64 / 64 / 2` |
| `ready-low-latency` | `low-rss` with JSON prewarm at startup | `2` | `2` | `1024` | `64 / 64 / 2` |
| `balanced-dubbo` | Multi-core REST + high-concurrency Dubbo (`tokio-demux`) | `16` | `2` | `1200` | `192 / 192 / 8` |
| `throughput` | Maximum RPS on multi-core hosts (HTTP/1 + HTTP/2) | auto (`0`) | auto (`0`) | `4096` | `512 / 512 / 32` |

### Recipe 1: Ultra-Low Memory Container (`1 CPU / 128 MiB`)

`src/main/resources/rust-spring.properties`:

```properties
server.port=8080
reactor.runtime.profile=micro-rest
reactor.rust.http.max-inflight-body-bytes=4194304
reactor.rust.http.max-inflight-response-bytes=8388608
reactor.rust.async.max-inflight=64
reactor.rust.async.response-timeout-ms=1500
```

Recommended OpenJ9 21 JVM flags:

```bash
java -XX:-UseJITServer -XX:ActiveProcessorCount=1 -Xms16m -Xmx64m \
     -Xtune:virtualized -jar app.jar
```

### Recipe 2: Balanced Production API (`2–4 CPU / 256–512 MiB`)

```properties
server.port=8080
reactor.runtime.profile=low-rss
reactor.rust.jni.workers=4
reactor.rust.runtime.worker-threads=2
reactor.rust.http.max-connections=2048
reactor.rust.async.max-inflight=256
reactor.rust.async.response-timeout-ms=2000
```

### Recipe 3: High-Throughput / Large JSON Payloads (`4+ CPU`)

```properties
server.port=8080
reactor.runtime.profile=throughput
reactor.rust.response-pool.small-capacity=256
reactor.rust.response-pool.medium-capacity=256
reactor.rust.response-pool.large-capacity=16
reactor.rust.json.writer-retain-max-bytes=131072
```

### Production Startup Gates (Optional)

Enable these fail-fast checks in production overlays to ensure zero reflection fallbacks at startup:

```properties
reactor.optimizer.fail-on-reflection-route-metadata=true
reactor.optimizer.fail-on-fallback=true
reactor.optimizer.fail-on-heavy-json-object-graph=true
```

> Selective request metadata transfer (`reactor.rust.request-metadata.selective-enabled`) is **enabled by default** in `4.10.1`, passing only the query and header fields each annotated handler declares.

---

## Ecosystem & Starters (`4.19.0`)

| Starter / Library | Version | Purpose |
| --- | --- | --- |
| `rust-java-starter-rest` | `4.19.0` | Core HTTP server, TLS 1.2/1.3 & mTLS, SSE streaming, YAML config, routing, JSON, DI |
| `rust-java-starter-security` | `4.19.0` | Native HS256 JWT, JCA RS256/ES256/Ed25519, dynamic JWKS rotation |
| `rust-java-starter-http-client` | `4.19.0` | Bounded native outbound HTTP/1.1 client, circuit breakers, OAuth2 M2M tokens |
| `rust-java-starter-kafka` | `4.19.0` | Isolated pure-Rust Kafka producer/consumer engine (`librust_kafka`) |
| `rust-java-starter-amqp` | `4.19.0` | Isolated pure-Rust AMQP 0-9-1 RabbitMQ client engine (`librust_amqp`) |
| `rust-java-starter-jobs` | `4.19.0` | Isolated pure-Rust persistent WAL/Cron/DLQ background job engine (`librust_jobs`) |
| `rust-java-starter-otlp` | `4.19.0` | Isolated pure-Rust OTLP/HTTP trace & metric exporter (`librust_otlp`) |
| `rust-java-jdbc` / `jdbc-codegen` | `4.19.0` | Explicit JDBC + compile-time `@JdbcRepository` & `@Transactional` |
| `rust-java-starter-websocket` | `4.19.0` | Bounded WebSocket transport & binary forwarding |
| `rust-java-starter-openapi` | `4.19.0` | Build-time OpenAPI generation |
| `rust-java-starter-tracing` | `4.19.0` | W3C trace propagation |
| `rust-java-starter-scheduler` | `4.19.0` | Bounded background scheduler with `@Scheduled(cron)` & timezone support |
| `rust-java-starter-cache-reader` / `writer` | `4.19.0` (`cache 0.17.0`) | Native Redis CQRS reader/writer ([java-rust-cache](https://github.com/esasmer-dou/java-rust-cache)) |
| `rust-java-starter-dubbo` | `4.19.0` (`dubbo 0.17.0`) | Native Dubbo consumer ([java-rust-dubbo](https://github.com/esasmer-dou/java-rust-dubbo)) |
| `java-rust-dubbo-spring-boot-starter` | `0.16.0` | Reflection-free Dubbo for Spring Boot 3 ([repo](https://github.com/esasmer-dou/java-rust-dubbo-spring-boot)) |
| `java-rust-glowroot-spring-boot-starter` | `0.11.0` | Low-RSS Glowroot telemetry ([repo](https://github.com/esasmer-dou/java-rust-glowroot-agent)) |

---

## Requirements

- **Java:** 21 LTS (Eclipse OpenJ9 / IBM Semeru or HotSpot)
- **Maven:** 3.9+
- **Platforms:** Linux x64 (GLIBC 2.17+), Linux ARM64, Windows x64, macOS Apple Silicon (ARM64)

## Documentation & Samples

- [Platform & Starters Guide](platform/README.md) · [Configuration Reference](docs/configuration.md) · [Operations Guide](docs/operations.md)
- [Observability Pack (Grafana, Alerts & SRE Runbook)](ops/observability/RUNBOOK.md) · [Stabilization Policy & Pilot Guide](SUPPORT.md)
- [Native Edge Cache & Rate Limit](NATIVE_EDGE.md) · [Native JWT Security](NATIVE_JWT.md) · [Troubleshooting](docs/troubleshooting.md)
- [Release Notes (v4.19.0)](docs/release-notes/v4.19.0.md) · [Spring Migration Skills](ops/migration-skills/README.md) · [Changelog](CHANGELOG.md)
- **Live Sample Projects:** [Cache Reader](https://github.com/esasmer-dou/rest-sample-cache-reader) · [Cache Writer](https://github.com/esasmer-dou/rest-sample-cache-writer) · [Dubbo Consumer](https://github.com/esasmer-dou/rest-sample-dubbo-consumer) · [Dubbo Provider](https://github.com/esasmer-dou/rest-sample-dubbo-provider)
