# Rust-Java Platform

[English](README.md) | [Türkçe](README.tr.md)

The platform modules provide one aligned Maven setup for all Rust-Java services (`4.10.1`, aligned with `java-rust-cache:0.10.0` and `java-rust-dubbo:0.10.0`).

---

## Quick Setup

Use `rust-java-platform-parent` for new services and add only the starters required by the process:

```xml
<parent>
  <groupId>com.reactor</groupId>
  <artifactId>rust-java-platform-parent</artifactId>
  <version>4.10.1</version>
</parent>

<artifactId>customer-api</artifactId>

<dependencies>
  <dependency>
    <groupId>com.reactor</groupId>
    <artifactId>rust-java-starter-rest</artifactId>
  </dependency>
</dependencies>
```

Verify generated metadata and native ABI alignment before packaging:

```bash
mvn clean verify
```

---

## Choose Your Starters

Add only what each process actually uses to keep classpath and RSS minimal:

| Starter | What It Adds |
| --- | --- |
| `rust-java-starter-rest` | Rust HTTP server + Java REST API |
| `rust-java-starter-security` | Native HS256 JWT + JCA RS256/ES256/Ed25519 ([guide](starter-security/README.md)) |
| `rust-java-starter-http-client` | Bounded native HTTP/1.1 client + circuit breakers ([guide](starter-http-client/README.md)) |
| `rust-java-starter-websocket` | Bounded WebSocket transport |
| `rust-java-starter-openapi` | Compile-time OpenAPI specification |
| `rust-java-starter-tracing` | W3C trace propagation ([guide](starter-tracing/README.md)) |
| `rust-java-starter-scheduler` | Bounded scheduled jobs |
| `rust-java-starter-dubbo` | REST + native Dubbo consumer (`0.10.0`) |
| `rust-java-starter-cache-reader` | REST + read-only native Redis client (`0.10.0`) |
| `rust-java-starter-cache-writer` | Write-only native Redis client (`0.10.0`, no REST server) |
| `rust-java-starter-test` | Test helpers (`<scope>test</scope>`) |

---

## Parent vs. BOM

| Choice | When to Use |
| --- | --- |
| `rust-java-platform-parent` | Recommended for new services — configures Java 21, versions, annotation processors, and verification gates automatically. |
| `rust-java-platform-bom` | Use when you must keep an existing corporate parent POM — aligns dependency versions only. |

## Build-Time Verification Gates

The parent configures the annotation processors on the compiler path (never packaged at runtime) and binds `rust-java-maven-plugin`:

- `reactor:doctor` — flags common dependency and configuration mistakes.
- `reactor:verify-aot` — verifies generated startup and route indexes.
- `reactor:verify-native-abi` — verifies Java and native ABI alignment before packaging.

See also: [AppCDS guide](maven-plugin/README-appcds.md) · [Main README](../README.md)
