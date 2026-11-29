# Native Package Compatibility

[English](native-availability.md) | [Turkish](native-availability.tr.md)

## Choose The Matching Native File

REST 4.8.0 and cache 0.9.0 contain clean, same-source native builds.
Source: `3418671b5010afb5dc049897f2a7287dc6a58daf`; build: `40834723168`.

| Platform | Packaged file | Evidence boundary |
| --- | --- | --- |
| Linux x64 | SO; GLIBC 2.17 or later | Runtime checks run on EmaTech |
| Windows x64 | DLL; cross-compiled without Visual Studio | No new Windows runtime certification |
| Linux ARM64 | SO; GLIBC 2.17 or later | Clean compilation; no ARM runtime certification |
| macOS ARM64 | dylib; macOS 11 or later | Clean compilation; no ARM runtime certification |

Published 4.8.0 contains these ARM64 bytes but stale platform sidecars, so the
provenance check rejects them. The 4.8.1 patch corrects
metadata only; it does not rebuild the binaries or add ARM runtime evidence
(`runtime.verified=false`). See [4.8.1 notes](release-notes/v4.8.1.md).

Standalone agent packages contain Linux x64 and Windows x64 only. With REST/cache, the coordinated runtime owns the exporter; a second engine is not loaded.

The ordinary runtime enables WebSocket, Dubbo, Redis, Glowroot, edge cache, JWT, outbound HTTP and shared slab at build time.
Availability does not activate an optional feature or move business rules out of Java.
Contracts remain REST 29, Dubbo 7, Redis 6 and Glowroot 6; separate Spring Dubbo remains ABI 3.

OpenJ9 uses JNI by default. FFM is a separate opt-in HotSpot Java 21 module.
Never replace the default packaged binary with the FFM binary implicitly.

## REST + Redis Candidate

The source tree also contains an explicit `rest-redis` build candidate. It keeps
REST and Redis JNI support and omits Dubbo, Glowroot, WebSocket, outbound HTTP,
shared-slab, edge-cache and edge-JWT support. Choose it only for an application that needs none
of those omitted features. It is not an automatic replacement for the ordinary
runtime, and an ABI number alone does not establish feature availability.

The Maven Doctor and ABI checks validate the classifier and manifest together.
The native build checks required and forbidden JNI exports without loading the
library. These checks do not establish four-platform runtime compatibility or
lower RSS. The ordinary full artifact remains the default; candidate use is opt-in.
Never relabel a full native file as `rest-redis`.

For example, a REST application that reads Redis and does not use the omitted
features is a candidate. A Dubbo consumer or an application with the Glowroot
exporter still needs the ordinary artifact.

### Select Both Maven Classifiers

The source versions below are REST `4.8.2` and cache `0.9.2`, not new published
versions. Use matching candidate JARs packaged from the verified distribution. For a
cache-reader starter application, amend the existing starter dependency and add
both classified dependencies; do not add a second copy of the starter:

```xml
<dependencies>
  <dependency>
    <groupId>com.reactor</groupId>
    <artifactId>rust-java-starter-cache-reader</artifactId>
    <version>4.8.2</version>
    <exclusions>
      <exclusion><groupId>com.reactor</groupId><artifactId>rust-java-rest</artifactId></exclusion>
      <exclusion><groupId>com.reactor</groupId><artifactId>java-rust-cache</artifactId></exclusion>
    </exclusions>
  </dependency>
  <dependency>
    <groupId>com.reactor</groupId>
    <artifactId>rust-java-rest</artifactId>
    <version>4.8.2</version>
    <classifier>rest-redis</classifier>
  </dependency>
  <dependency>
    <groupId>com.reactor</groupId>
    <artifactId>java-rust-cache</artifactId>
    <version>0.9.2</version>
    <classifier>rest-redis</classifier>
  </dependency>
</dependencies>
```

Remove direct ordinary runtime dependencies and exclude them on any other
transitive path too. Do not mix unclassified or `core-runtime` full JARs with
`rest-redis`. Keep the platform parent/compiler configuration: REST and cache
`codegen` classifiers stay on `annotationProcessorPaths`, not the runtime
classpath; do not change processor classifiers to `rest-redis`.

The library's `native-rest-redis` producer profile attaches the candidate JAR;
it does not select an application's dependency. It reads
`reactor.native.rest-redis.dir`: use the verified distribution's absolute
`rest/native` directory for REST and `cache/native` for cache.

When testing matching candidate JARs, declare the selected capabilities at startup:

```sh
java -Dreactor.native.capabilities=http,redis -jar application.jar
```

This property does not choose a Maven artifact or classifier. It selects startup
capabilities, not Redis connections, and does not shrink or replace the JARs.
It replaces automatic
optional-capability selection. Keep Glowroot disabled with this candidate; enabling
it requires a binary that includes Glowroot. A requested capability missing from
the selected file fails startup; it does not silently fall back to another file.

### Verified Evidence And Limits

On November 16, 2026, clean Native Build CI run `43840542141` at revision
`0fa06147cdf488025f2be320f2714ecdca5bf04d` passed all four cross-builds:
Linux x64, Linux ARM64, Windows x64 and macOS ARM64 with `compile_only=true`. Its
`rest-redis-distribution` contains separate `rest/native` and `cache/native`
overlays; Linux candidates retain the GLIBC `2.17` floor.

The actual Maven classifier gate has also passed: both resolved REST and cache
`rest-redis` JARs passed packaged provenance checks for all four platforms.
This is packaging and dependency-resolution evidence, not four-platform runtime
qualification. Producer metadata remains `runtime.verified=false`.

Runtime evidence is limited to Linux x64: fresh narrow and full libraries were
loaded from actual JARs and shared between REST and cache. The export gate also
covers Redis pinned responses, deferred responses and lease renewal. No Windows
or ARM64 runtime acceptance, new release or publication of new versions is claimed.
The Linux x64 sample/Redis A/B ran three pairs. Load RSS fell by 5.46-10.23 MiB
and all memory and p99 gates passed. However, six of twelve RPS comparisons
failed the 0.98x minimum, so overall performance acceptance remains open.
Keep the full package as the default. These results apply to this workload;
they are not a general throughput guarantee or four-platform runtime approval.

## Startup Checks

The loader first reads the selected binary's platform sidecar in its owning JAR.
Only an absent sidecar permits the root manifest in that same JAR. Invalid metadata, hash or ABI fails startup.
REST also verifies its source revision. Checks run at startup, not on each request.
Do not mix old DLL/SO files with new JARs. Compilation evidence is not a cross-platform performance guarantee.

## Qualify ARM64 On EmaTech

Use real ARM64 hardware. A cross-build or QEMU smoke test does not qualify a production runtime.
The `rust-spring` workflow `arm64-runtime-qualification.yml` requires an EmaTech
self-hosted runner with the `ARM64` and `native-hardware` labels.

An operator first stages a reviewed `plan.json` under `ARM64_QUALIFICATION_PLAN_ROOT`.
The plan identifies the actual binaries, hashes, existing verifier commands and paired performance measurements.
Run it from the `rust-spring` checkout on that runner:

```sh
python3 scripts/qualify-arm64-runtime.py --platform linux-aarch64 \
  --plan-root /opt/ematech/arm64 --plan plan.json --output /tmp/arm64-proof
```

Use `--platform osx-aarch64` on a real macOS ARM64 runner. The receipt records its JVM separately;
it is not OpenJ9 production proof. The runner checks packaged provenance, all five ABI handshakes,
edge features, HTTPS, slab safety and resource regression. Missing evidence fails qualification.
The script never edits sidecars or marks `runtime.verified=true`. That change requires review of a complete receipt.
