# Reactor Platform Observability & SRE Runbook

[English](RUNBOOK.md) | [Türkçe](RUNBOOK.tr.md)

Ready-to-import Grafana dashboards and Prometheus alert rules for the `4.17.x / 0.17.x / 0.16.x / 0.11.x` stabilization baseline.

## 2-Minute Setup

1. **Prometheus scrape:** Scrape `/metrics` on `rust-java-rest` services and `/actuator/prometheus` on Spring Boot Dubbo services (automatically active when `micrometer-registry-prometheus` is on the classpath).
2. **Prometheus alert rules:** Load `prometheus/reactor-alerts.yml` into your Prometheus `rule_files` or PrometheusRule CRD.
3. **Grafana dashboards:** Import both JSON files from `grafana/`:
   - `grafana/reactor-platform-overview.json` — HTTP, JNI queues, native pools, JVM GC, Redis, Plain Dubbo, Edge-JWT, WebSocket.
   - `grafana/reactor-dubbo-spring-boot.json` — Spring Boot Dubbo Micrometer `MeterBinder` metrics (41 series).
4. **Glowroot / JMX:** Read MBean `com.reactor.glowroot:type=NativeRuntime` for native RSS, retained pool bytes, JNI queue depth, and JNI panic counters.

---

## Alert Triage Guide

### 1. JNI Panic or Invalid Argument Alerts
- **Alerts:** `ReactorNativeJniPanicDetected`, `ReactorDubboJniPanicDetected`, `ReactorNativeJniInvalidArgsSpike`
- **Action:**
  1. Check container `stderr` for `[RUST][JNI] caught panic at FFI boundary: ...`.
  2. Snapshot `GET /diagnostics/memory` and correlate with the failing route/service method.
  3. Capture the offending payload shape (if safe/redacted) and add a regression test to `rust-spring/src/parser_fuzz_tests.rs` or `rust-dubbo-core/tests/parser_fuzz_corpus.rs`.

### 2. HTTP 5xx or `p99.9` Tail Latency Breach
- **Alerts:** `ReactorHttp5xxErrorRatioHigh`, `ReactorHttpP999LatencyHigh`
- **Action:**
  1. Split latency between `reactor_native_jni_queue_duration_p999_us` (queuing) and `reactor_native_http_request_duration_p999_us` (end-to-end).
  2. If queue latency is high, inspect JNI worker saturation and slow blocking Java handlers (SQL/outbound HTTP).
  3. If queue latency is low, inspect downstream latency (Redis, Dubbo, JDBC) or GC pauses.

### 3. JNI Queue or Pool Saturation
- **Alerts:** `ReactorJniQueueSaturationHigh`
- **Action:**
  1. Verify `reactor_native_jni_workers` vs pod CPU limit (`-XX:ActiveProcessorCount`).
  2. Check `reactor_native_route_admission_rejected_route_total` to identify which route is monopolizing workers.
  3. Scale replicas horizontally or isolate slow endpoints via route admission limits.

### 4. JVM GC Pause or Memory Drift
- **Alerts:** `ReactorJvmGcPauseBudgetExceeded`
- **Action:**
  1. Query `GET /diagnostics/memory` and compare `gc`, `jvm_buffer_pool_used_bytes`, and native staging/cache retained bytes.
  2. Confirm OpenJ9 flags match the production baseline (`-XX:-UseJITServer`, bounded `-Xmx`, `-Xgc:threads`).
  3. Check for accidental request-path allocations against the 5-library `bytes/req` budget gate.

### 5. Redis or Dubbo Transport Backpressure
- **Alerts:** `ReactorRedisPoolExhausted`, `ReactorPlainDubboPoolExhausted`, `ReactorDubboSpringBootWireBudgetHigh`, `ReactorDubboSpringBootTimeoutSpike`
- **Action:**
  1. Verify downstream Redis / Dubbo provider health and network reachability.
  2. Inspect `reactor_dubbo_native_provider_wire_bytes_used` vs `reactor_dubbo_native_provider_wire_bytes_limit` and `reactor_dubbo_native_provider_lane_rejected_total`.
  3. Tune connection pool / lane concurrency or provider wire budget only after confirming downstream capacity.

---

## Fast Rollback Checklist

All 5 JNI ABIs (`REST 29`, `Dubbo 7`, `Spring Dubbo 3`, `Redis 6`, `Glowroot 6`) are backward-compatible within the `4.17.x` baseline:
1. Revert the single BOM/parent version property in `pom.xml` (`4.17.0` -> previous verified tag) and redeploy.
2. Verify `/metrics` returns HTTP 200 and `reactor_native_jni_panics_caught_total == 0`.
