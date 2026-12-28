---
name: spring-to-reactor-assess
description: Assess any Spring Boot application for migration to Rust-Java Platform (4.18.0), producing a Green/Yellow/Red readiness report and Lane A (Hybrid) vs. Lane B (Full Transform) recommendation.
---

# Spring Boot to Rust-Java Assessment Skill

1. Run the deterministic scanner before modifying any code:
   ```bash
   python ops/migration-skills/scripts/assess_spring_project.py <spring-project-dir>
   ```
2. Review the **Readiness Score** and **Recommended Lane**:
   - **Lane A (Hybrid — keep Spring Boot 3):** Choose when the project relies heavily on JPA/Hibernate, AspectJ AOP, or stateful OAuth2/Servlet sessions. Swap only the heavy I/O planes:
     - Apache Dubbo -> `com.reactor:java-rust-dubbo-spring-boot-starter`
     - Glowroot Java agent -> `com.reactor:java-rust-glowroot-spring-boot-starter`
     - Jedis/Lettuce -> `com.reactor:java-rust-cache`
   - **Lane B (Full Transform — `rust-java-platform-parent:4.18.0`):** Choose when RED items are absent or refactored cleanly. Keep all business logic in Java 21 while replacing Tomcat/Netty/Spring MVC/Jackson reflection with compile-time codegen + Rust JNI engines.
3. Proceed in order: `spring-to-reactor-web` -> `spring-to-reactor-di-config` -> `spring-to-reactor-data` -> `spring-to-reactor-integrations` -> `spring-to-reactor-verify`.
