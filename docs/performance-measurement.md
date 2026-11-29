[English](performance-measurement.md) | [Turkish](performance-measurement.tr.md)

# Performance Measurement

Use the same runtime and load conditions to compare a published baseline (A) with a candidate (B). A previous RD-06 check rejected the same binary twice, with RPS differences of +2.19% and −2.14%. It also mixed startup peaks with memory under load. The [historical audit](../scripts/performance/perfgate/MEASUREMENT_AUDIT.md) separates those findings from product regressions.

## Read the Metrics

| Metric | What it measures | Use |
|---|---|---|
| RPS | Completed HTTP 2xx responses per second in the 30-second, fixed-concurrency window | Gate |
| p99 | Corrected 99th-percentile latency in the 60-second, fixed-rate window | Gate |
| Steady RSS / anon | Median process RSS / app cgroup anonymous memory in the latency window | Gate |
| Load peak | Highest process RSS from the two load windows, with VmHWM reset before each | Gate |
| Post-idle anon | App cgroup anonymous memory after 60 seconds idle | Gate |
| Startup / lifetime peak | VmHWM at readiness / greatest observed VmHWM, including phases before resets | Report only |
| Post-idle RSS | Process RSS after 60 seconds idle | Report only |
| Errors | Measurement HTTP and socket errors; warmup errors shown separately | Gate in measurement only |

## Read the Decision

Each ABBA/BAAB block uses four fresh JVMs on one worker with identical CPU placement and limits. RPS and p99 use the log of the ratio of the two arm means. Memory uses their difference in MiB. Decisions use the **mean block effect** and its two-sided **95% Student-t interval**, with degrees of freedom equal to the number of valid blocks minus one. Ratios are transformed back from log space. The median and pooled p99 are descriptive. With at least ten blocks, the report also shows a percentile bootstrap interval for the mean; it does not decide acceptance.

| Metric | PASS | FAIL |
|---|---:|---:|
| RPS | Interval entirely at or above 0.98× | Upper bound below 0.98× |
| p99 | Interval entirely at or below 1.10× | Lower bound above 1.10× |
| Each gated memory metric | Interval entirely at or below +3 MiB | Lower bound above +3 MiB |

A crossing interval or fewer than three valid blocks is **INCONCLUSIVE**. The error check is inconclusive if the baseline has measurement errors, and fails if only the candidate has them. A warmup with no requests is reported as no data, not a 0% error rate. Runs with inconsistent identity, unavailable VmHWM reset, excessive load-tool throttling or missed load rate are excluded, not marked as regressions. A failed cell fails the matrix; otherwise an inconclusive cell prevents a matrix PASS. The A/A interval half-width estimates which changes this setup can resolve. The estimated number of blocks uses that width and assumes the same block spread. Individual intervals are not a joint 95% guarantee for a matrix or for repeated looks at it.

Example, not a live result:

| Metric | Mean | 95% CI | Decision |
|---|---:|---:|---|
| RPS | 1.005× | 0.991–1.019× | PASS |
| p99 | 1.070× | 1.033–1.107× | INCONCLUSIVE |
| Load peak | +0.5 MiB | −0.4 to +1.4 MiB | PASS |

## Run in Order

1. `plan --calibration`: review cells and duration. The full plan needs **9 h 19 min to 19 h 04 min** for measurement windows and pilots, before pod placement and readiness. Do not start above eight hours without owner approval.
2. `calibrate`: run A/A and known CPU/memory regressions in EmaTech with the [launcher and fixture](../scripts/performance/perfgate/README.md). Calibration must pass live before product comparison.
3. `run`: compare a baseline and candidate with the same limits, tooling and CPU placement. Keep normal OpenJ9 JIT on and JITServer off. Invalid placement prevents measurement.
4. `analyze`: examine the cell decisions, discarded runs and raw data. Preserve the recorded checksums. If still inconclusive at the approved block cap, report the uncertainty; do not loosen a threshold.

Historical rescoring requires live calibration and separate owner approval.
