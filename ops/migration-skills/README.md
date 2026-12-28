# Spring Boot -> Rust-Java Platform Migration Skill Pack

Modular agent skills and deterministic migration tools for converting Spring Boot 3 services to **Rust-Java Platform (`4.18.0`)** while keeping business logic in Java 21 and moving network/background I/O to bounded Rust JNI engines (`K-001`).

## Included Deterministic Scripts

| Script | Purpose |
|---|---|
| `scripts/assess_spring_project.py` | Scans any Spring Boot project and produces a Green/Yellow/Red readiness report + Lane A / Lane B recommendation |
| `scripts/spring_codemod.py` | Mechanical Java import & annotation transformer (dry-run by default; `--apply` to write) |
| `scripts/parity_harness.py` | Side-by-side HTTP status & normalized JSON contract diff runner (Spring Boot baseline vs. Rust-Java candidate) |

## Included Modular Skills (`SKILL.md`)

1. `skills/spring-to-reactor-assess/SKILL.md` — Compatibility triage & lane selection
2. `skills/spring-to-reactor-web/SKILL.md` — Controllers, validation, SSE, TLS, middleware
3. `skills/spring-to-reactor-di-config/SKILL.md` — Parent POM, YAML/properties config, runtime profiles, AOT gates
4. `skills/spring-to-reactor-data/SKILL.md` — Compile-time `@JdbcRepository` & `@Transactional`
5. `skills/spring-to-reactor-integrations/SKILL.md` — Kafka, AMQP, Jobs/Cron, Redis, Dubbo, JWKS/OAuth2, OTLP
6. `skills/spring-to-reactor-verify/SKILL.md` — AOT checks, HTTP contract parity, OpenJ9 21 benchmarking
