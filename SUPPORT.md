# Stabilization Policy, Support & Pilot Onboarding

[English](SUPPORT.md) | [Türkçe](SUPPORT.tr.md)

## Release Baseline & Stabilization Policy

The **`4.17.x` / `0.17.x` / `0.16.x` / `0.11.x`** train is the **Production Stabilization Baseline** across the Reactor Rust-Java ecosystem:

| Component | Baseline Line | Native JNI ABI | Release Cadence |
| --- | --- | ---: | --- |
| `rust-spring` / `rust-java-rest` (19 packages) | `4.17.x` | REST `29` | Patch fixes (`4.17.x`) |
| `java-rust-cache` | `0.17.x` | Redis `6` | Patch fixes (`0.17.x`) |
| `java-rust-dubbo` (3 packages) | `0.17.x` | Dubbo `7` | Patch fixes (`0.17.x`) |
| `java-rust-dubbo-spring-boot` (11 packages) | `0.16.x` | Spring Dubbo `3` | Patch fixes (`0.16.x`) |
| `java-rust-glowroot-agent` (12 packages) | `0.11.x` | Glowroot `6` | Patch fixes (`0.11.x`) |

### Engineering Freeze & Compatibility Guarantees
- **Performance micro-optimizations are frozen** on the `4.17.x` baseline; future changes are driven by field telemetry, security hardening, and bugfixes.
- **Zero breaking Java API or ABI changes** within a minor baseline line. JNI remains the permanent primary Java-to-Rust bridge.
- Every release must pass compile-time zero-panic lints (`unwrap_used`, `expect_used`, `panic`), parser fuzz corpus tests, per-request `bytes/req` allocation gates across all 5 Java libraries, and the 46-artifact clean-room `Test-EcosystemReleaseGate.ps1`.

---

## Pilot Service Onboarding Checklist

Use this 5-step checklist when migrating a pilot production service onto the `4.17.0` baseline:

1. **Pin aligned versions:** Set `rust-java-platform-parent` / `rust-java-platform-bom` to `4.17.0` (with `java-rust-cache` `0.17.0`, `java-rust-dubbo` `0.17.0`, `java-rust-dubbo-spring-boot` `0.16.0`, `java-rust-glowroot-agent` `0.11.0`).
2. **Apply OpenJ9 21 container flags:** Keep `-XX:-UseJITServer`, explicit `-Xmx` sized to container cgroup budget, and `-XX:ActiveProcessorCount` aligned with pod CPU limits.
3. **Import observability assets:** Load [ops/observability/grafana/](ops/observability/grafana/) dashboards and [ops/observability/prometheus/reactor-alerts.yml](ops/observability/prometheus/reactor-alerts.yml), and review [ops/observability/RUNBOOK.md](ops/observability/RUNBOOK.md).
4. **Verify baseline health before traffic cutover:**
   - `GET /metrics` parses cleanly under strict OpenMetrics 0.0.4.
   - `GET /diagnostics/memory` reports expected `gc` and native pool bounds.
   - `reactor_native_jni_panics_caught_total == 0` and `reactor_dubbo_native_jni_panics_caught_total == 0`.
   - JMX MBean `com.reactor.glowroot:type=NativeRuntime` is visible (when using Glowroot Agent).
5. **Canary & telemetry review:** Run 10% -> 50% -> 100% canary traffic while monitoring `p99.9`, GC pause ratio (`<= 5%`), and native pool occupancy (`< 85%`).
