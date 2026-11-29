# Testing The Actual Rust HTTP Runtime

[English](testing-runtime-boundary.md) | [Turkish](testing-runtime-boundary.tr.md)

## Which Server Is Tested?

Rust-Java REST uses Rust Hyper for HTTP and JNI for Java handlers. It does not
need Tomcat, Spring MVC, Jetty, Undertow or a Servlet container. Its mapping
annotations belong to this framework, not Spring.

Keep three kinds of evidence separate:

| Test | What it proves | What it does not prove |
| --- | --- | --- |
| Generated codec / native Dubbo component | JSON correctness, limits and response ownership | HTTP throughput, HTTP latency or REST RSS |
| Packaged Rust-Java REST application | Real Hyper routing, JNI dispatch and response delivery | Spring adapter performance |
| Explicit Spring adapter application | Compatibility with that Spring/container combination | Pure REST performance or memory |

A JDK HTTP server or a temporary Tomcat server is not a replacement for Hyper.
Historical RD-05 surrogate-server measurements are excluded from REST acceptance.
Keep their original files as diagnostic history; do not use them to claim a REST
regression, a REST improvement or a release PASS.

## Keep The Measured Process Clean

Use the packaged application JAR and an explicit, resolved **runtime-only**
dependency list. Record the main class and every JAR/native SHA-256.

Do not start a measured application with:

- Every JAR under the Maven repository.
- A wildcard dependency directory or multiple versions of the same artifact.
- `target/test-classes`, Surefire, JUnit or a code generator on its classpath.
- A Spring test context or another HTTP server standing in for Hyper.
- An A/B-only JIT exclusion, different JVM flags or different resource limits.

Before deployment, validate the explicit JAR list with the repository guard:

```powershell
$runtimeJars = @(
    'C:\artifacts\my-service.jar',
    'C:\artifacts\rust-java-rest-4.8.2-core-runtime.jar'
    # Add every dependency from the resolved runtime list explicitly.
)
& .\scripts\verify-rest-measurement-classpath.ps1 `
    -Entry $runtimeJars -MainClass 'com.example.Application'
```

This example shows the guard's inputs, not a complete application dependency
list. The guard reads ZIP metadata only. It rejects directories, nested JARs,
foreign HTTP engines, test libraries and annotation processors. It requires
exactly one application main and one REST JNI bridge. It outputs JAR hashes.
It does not prove that the application started or loaded the expected native
binary. Verify both from the deployed process before sending load.

The Maven `verify` phase also runs `ArtifactLayoutVerifier`. It rejects foreign
server, test and sample classes in the main and core-runtime JARs, and keeps the
annotation processor in the separate codegen artifact. These are build-time
checks; they add no application worker, dependency or per-request work.

## Valid Test Dependencies

JUnit and similar tools belong to correctness tests, not the measured application.
The optional `rust-java-starter-test` is a test support artifact; applications
that select it must use Maven `test` scope. Its JUnit API dependency is intentional.

An outbound HTTP client may need a local HTTP peer in a unit test. A Dubbo
compatibility test may need an official provider. These are explicit peers, not
the REST server being qualified. They must not enter the production artifact or
the measured application's classpath.

Spring support in the separate Dubbo and Glowroot products remains intentional.
Removing those adapters would remove supported functionality. Their container
compatibility tests are separate from pure Rust-Java REST tests.

## Where Tests Run

Java/Rust builds, runtime tests and load tests run on EmaTech. Use normal OpenJ9
JIT with `-XX:-UseJITServer`. Do not use `-Xnojit` or change product defaults to
make a test pass. The PowerShell classpath self-test only inspects synthetic ZIP
files; it does not start Java, Rust or a load generator.

Run the load generator, provider and databases outside the measured application
container. Record their separate resource limits. Collect application RSS, peak
RSS, container memory, errors, RPS and p99 without adding an observer thread to
the application. Keep startup, warmup and steady-state phases explicit.

Use a bounded targeted run after a change. If the environment is unstable, record
the result as inconclusive rather than repeatedly changing the workload or
substituting a different server. Functional PASS is not performance PASS.
