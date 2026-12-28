---
name: spring-to-reactor-data
description: Migrate Spring JdbcTemplate, JPA/Hibernate repositories, and @Transactional services to compile-time zero-reflection @JdbcRepository and @Transactional in rust-java-jdbc (4.18.0).
---

# Spring Data / JDBC to Rust-Java Compile-Time JDBC Skill

1. Add `com.reactor:rust-java-jdbc` (`rust-java-jdbc-codegen` is wired automatically via `rust-java-platform-parent:4.18.0`).
2. Replace `JdbcTemplate` or simple `JpaRepository` interfaces with `@JdbcRepository`:
   - Declare explicit SQL with `@Query("SELECT ... WHERE id = :id")` and `@Param("id")`.
   - Mark DML queries with `@Modifying`.
   - Use Java `record` row types — `JdbcRepositoryProcessor` validates every `:param` at compile time and emits direct ordinal-bound `ResultSet` mappers with zero reflection.
3. Replace `org.springframework.transaction.annotation.Transactional` with `com.reactor.rust.jdbc.Transactional` (or explicit `JdbcTransactions.execute(...)`):
   - Ensure `@Transactional` classes and methods are non-final/non-private; `JdbcRepositoryProcessor` generates a zero-proxy `_Transactional` subclass at compile time.
4. Remove `spring-boot-starter-data-jpa`, Hibernate, and ByteBuddy dependencies to reclaim 60-120 MiB RSS immediately.
