---
name: spring-to-reactor-di-config
description: Migrate Spring Boot Maven POM, compile-time DI wiring, YAML/properties configuration, and runtime footprint profiles to Rust-Java Platform (4.18.0).
---

# Spring DI, POM & Configuration Migration Skill

1. Switch parent POM to `com.reactor:rust-java-platform-parent:4.18.0` and select only required starters (`rust-java-starter-rest`, `starter-security`, `starter-http-client`, `starter-scheduler`, `starter-jobs`, `starter-kafka`, `starter-amqp`, `starter-otlp`, `starter-cache-reader/writer`, `starter-dubbo`, `starter-openapi`).
2. Configuration:
   - Existing `application.yml` / `rust-spring.yml` files load natively via zero-dependency `YamlPropertiesParser` (supporting `---` multi-profile blocks) OR can be stored as `rust-spring.properties`.
   - Choose a measured baseline profile: `reactor.runtime.profile=micro-rest` (`1 CPU / 128 MiB`), `low-rss` (`2 CPU`), `balanced-dubbo`, or `throughput`.
   - Enable fail-fast zero-reflection gates in production overlays:
     - `reactor.optimizer.fail-on-reflection-route-metadata=true`
     - `reactor.optimizer.fail-on-fallback=true`
3. Replace `@Value("${...}")` with `@RustProperty` or `@ConfigurationProperties`. Prefer constructor injection on `@Service` / `@Component` classes.
