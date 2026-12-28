---
name: spring-to-reactor-verify
description: Verify a migrated Rust-Java application using AOT compile gates, side-by-side HTTP contract parity diffing, and OpenJ9 21 RSS/latency/RPS measurement.
---

# Migration Verification & Contract Parity Skill

1. Run compile-time AOT, contract, and ABI gates:
   ```bash
   mvn -B clean verify
   ```
   Confirm `reactor:doctor`, `reactor:verify-aot`, and `reactor:verify-native-abi` all pass with 0 reflection fallbacks.
2. Run side-by-side HTTP contract parity against the original Spring Boot service:
   ```bash
   python ops/migration-skills/scripts/parity_harness.py \
     --baseline http://127.0.0.1:8081 \
     --candidate http://127.0.0.1:8082 \
     --suite contract-suite.json
   ```
   Require 100% status-code and normalized JSON parity before traffic cutover.
3. Capture paired OpenJ9 21 RSS, cold-start, p99 latency, and RPS metrics under identical cgroup/CPU limits (`K-002`, `K-003`).
