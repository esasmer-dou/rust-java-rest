# EmaTech Performance JITServer

[English](README.md) | [Turkish](README.tr.md)

As of November 17, 2026, tests use **normal JVM JIT without JITServer**.
The default client mode is `local`; the server Deployment has zero replicas.
This does not disable JIT compilation. Do not add `-Xnojit` or `-Xint`.
Both A/B arms must use local JIT. Previous remote-JIT runs remain a separate series.

The files below retain optional **test infrastructure**, not an application dependency.
It offloads OpenJ9 compilation. Java business logic stays in Java. K-001: JNI stays primary.
JITServer is OpenJ9's remote compilation service, not a Rust component.
Production applications do not require this service and their defaults do not change.

## Install Or Verify

```powershell
./scripts/performance/Install-EmaTechJitServer.ps1
./scripts/performance/Install-EmaTechJitServer.ps1 -VerifyOnly
```

The installer only changes its owned resources in `rust-wp-20261030`.
It checks the namespace UID and never changes other applications or node configuration.
The default installation keeps the server stopped and updates the shared client launcher.
Remote compilation requires a new explicit decision, then `-Mode remote-strict`.
The connection and server-accounting instructions below apply only to that optional mode.

| Setting | Value | Reason |
| --- | --- | --- |
| Address | `perf-jitserver.rust-wp-20261030.svc.cluster.local:38400` | Internal ClusterIP only |
| Metrics | Same service, port `38401`, path `/metrics` | Observe server cost separately |
| Server node | `ema-k8s-worker-02` | Separate from benchmark apps on worker-03 |
| Server budget | Request `100m / 128Mi`; limit `1 CPU / 768Mi` | Bounded, not reserved/exclusive CPU |
| JDK image | Digest pinned in `deployment.yaml` | Clients must use the identical image |
| AOT cache | Disabled on both ends | No cross-arm cached compilation advantage |
| Old disconnected clients | 5 minutes; 1 minute under low memory | Bounded idle session retention |

The test server is single-replica. Restarting it invalidates any active strict test.
This is not a production availability topology. There is no persistent disk compilation cache.
The NetworkPolicy permits labelled same-namespace clients; enforcement depends on the cluster CNI.
Do not expose this unencrypted test service outside the cluster.

## Connect A Test Application

Use the same immutable image as the Deployment. Add pod label
`reactor.dev/jitserver-client: "true"`. Import `JITSERVER_MODE`, `JITSERVER_ADDRESS`
and `JITSERVER_PORT` through individual `configMapKeyRef` entries from ConfigMap
`perf-jitserver-client`. Do not use `envFrom`: this ConfigMap also contains the launcher file.
Mount the same ConfigMap read-only at `/opt/perf-jitserver`.
Start the application through the shared launcher:

```bash
bash /opt/perf-jitserver/run-java.sh -Xms16m -Xmx96m -Xss256k \
  -XX:ActiveProcessorCount=1 -cp /app/classes:/app/lib/* com.example.Application
```

Pass arguments as an array. Do not use `eval`. Clear `JAVA_TOOL_OPTIONS`,
`JDK_JAVA_OPTIONS` and `_JAVA_OPTIONS` before launch; pass explicit application JVM options.
The default `local` mode supplies `-XX:-UseJITServer` and uses normal JVM JIT.
The optional `remote-strict` mode requires JITServer and disables local synchronous compilation.
`RequireJITServer` is a **test-only** failure detector. Never copy it into production blindly.
`local-calibration` remains a compatibility alias for local JIT.

## Evidence Rules

Run both baseline and candidate through the same launcher, pinned JDK and AOT settings.
Record source/native hashes, server pod UID/restart count, client command, connection logs,
and server metrics before/after. Require successful remote compilation, not only a ready TCP port.
This JDK exposes connected clients, active threads, CPU and available memory, not a compilation
counter. Verify strict client mode, application execution and both client/server connection logs
together; do not report a counter that the server does not provide.
Invalidate a comparison if the server restarts or changes image. Do not compare old local-JIT
numbers directly with a new remote-JIT candidate and call that a product improvement.
Use the snapshot command with `-Phase after` and `-Phase idle` too. It records process smaps,
cgroup memory/CPU, metrics, logs and client configuration. A missing kernel `memory.peak`
is recorded as unavailable, never as zero. Before/after snapshots are not interval peak sampling.
The shared launcher also has 18 shell contract checks in `test-launcher.sh`; run them on EmaTech.

Keep these measurements separate:

| Measurement | What it tells you |
| --- | --- |
| Application RSS / anon / peak | Client JVM and Rust footprint |
| JITServer RSS / container memory / CPU | Offloaded compilation cost |
| Combined container memory | Actual deployment cost; include other containers separately |
| Useful 200 RPS, p99, errors | Application performance, including compilation network effects |

This configuration does not promise a net cluster-memory reduction. One small app may cost more
in total with a dedicated JITServer. A shared server can amortize compilation across clients.
JITServer does not eliminate the client's compiled code cache, Java heap or GC.

## Java And Rust Ownership

Java keeps validation, business decisions, transactions and explicit DTO mapping.
Rust owns bounded I/O, request multiplexing, buffer lifetime, byte transfer, backpressure,
and eligible explicit serialization plans. Reduce JNI crossings through batching/owned handles,
not through FFM or moving business rules. Existing failed optimization candidates stay opt-in
or reverted until their own correctness and performance evidence passes.

References: OpenJ9 [JITServer](https://eclipse-openj9.github.io/openj9-docs/jitserver/),
[tuning](https://eclipse.dev/openj9/docs/jitserver_tuning/),
[test-only RequireJITServer](https://eclipse.dev/openj9/docs/xxrequirejitserver/).
