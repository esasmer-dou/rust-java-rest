---
name: spring-to-reactor-web
description: Transform Spring Web MVC controllers, validation, global exception handlers, SSE streaming, TLS, and filters to Rust-Java REST (4.18.0) with zero runtime reflection.
---

# Spring Web MVC to Rust-Java REST Skill

1. Run the deterministic mechanical codemod first (dry-run, then `--apply`):
   ```bash
   python ops/migration-skills/scripts/spring_codemod.py <project>/src/main/java --apply
   ```
2. Apply semantic web transformations:
   - Replace `SpringApplication.run(App.class, args)` with `RestApplication.run(App.class, args)`.
   - Annotate JSON request/response DTO records/POJOs with `@com.dslplatform.json.CompiledJson` (and `@GenerateDirectJsonWriter` for hot read DTOs); translate `@JsonProperty` -> `@com.dslplatform.json.JsonAttribute(name = "...")`.
   - Convert `OncePerRequestFilter` / `HandlerInterceptor` to `com.reactor.rust.middleware.Middleware`.
   - Keep `SseEmitter` streaming endpoints using `com.reactor.rust.http.SseEmitter.open()`.
   - Map `server.ssl.*` properties to `reactor.rust.tls.{enabled,cert-path,key-path,client-ca-path,require-client-auth}`.
   - Never introduce `jakarta.servlet.*` dependencies.
