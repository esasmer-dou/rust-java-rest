# 4.21.0

## English

Eliminates eager JMX, DSL-JSON, JCA, Stream, regex, and AOT lambda class loading across core runtime and starters.

- **Lean Micro-REST Boot:** Lazy JMX/DSL-JSON/Metrics cut startup by 421 classes (-27.8%), zero JMX/SQL/regex, -5.0 MiB HWM.
- **Zero-Lambda AOT & Starters:** Zero `LambdaMetafactory` in generated factories/validators; -14.4 MiB HTTP, -11.9 MiB cache.
- **Ecosystem Alignment:** Aligns platform BOM and starters with cache 0.18.0, Dubbo 0.18.0, Spring Dubbo 0.17.0, agent 0.12.0.

---

## Türkçe

Çekirdek runtime ve starter modüllerinde gereksiz JMX, DSL-JSON, JCA, Stream, regex ve AOT lambda sınıf yükünü kaldırır.

- **Yalın Micro-REST Açılışı:** Lazy JMX/DSL-JSON/Metrics 421 sınıf (-%27,8) azaltır; sıfır JMX/SQL/regex, -5,0 MiB tepe RSS.
- **Sıfır-Lambda AOT ve Starter:** Üretilen sınıflarda sıfır `LambdaMetafactory`; HTTP -14,4 MiB, güvenlik cache -11,9 MiB RSS.
- **Ekosistem Hizalaması:** Platform BOM ve starter'lar cache 0.18.0, Dubbo 0.18.0, Spring Dubbo 0.17.0, agent 0.12.0 ile uyumlu.

---

# 4.20.0

## English

Eliminates JDK JSSE, JCA, Stream, lambda, and unused starter class loading across Security, JDBC codegen, and workers.

- **Native Security:** Rust `rustls` fetch and `ring` JWKS cut classes by 62% (-1,676), RSS by 26.2 MiB, and init 4.1x.
- **Zero-Lambda JDBC:** Generates direct JDBC/Tx code with zero lambdas (-23 lambda classes, +11.2% tx/s, -4.5 MiB RSS).
- **Lean Workers:** Removes Stream/regex init and excludes unused JSON/Jakarta JARs (-272 classes); `rust-spring v4.20.0`.

---

## Türkçe

Güvenlik, JDBC codegen ve worker modüllerinde JDK JSSE, JCA, Stream, lambda ve gereksiz starter sınıf yükünü kaldırır.

- **Native Güvenlik:** Rust `rustls` ve `ring` JWKS ile sınıf yükü %62 (-1.676), RSS 26,2 MiB düşer; açılış 4,1x hızlanır.
- **Sıfır-Lambda JDBC:** Doğrudan JDBC/Tx kodu üretir (-23 lambda sınıfı, +%11,2 tx/s, -4,5 MiB RSS bellek).
- **Yalın Worker'lar:** Stream/regex yükünü ve gereksiz JSON/Jakarta JAR'larını çıkarır (-272 sınıf); `rust-spring v4.20.0`.

---

# 4.19.0

## English

Cuts memory, latency, and JNI overhead across Kafka, AMQP, Jobs/WAL, OTLP, JDBC codegen, Security, SSE, and server TLS.

- **Messaging, Jobs & OTLP:** Bounded off-heap pools, string caches, group-commit WAL, async AMQP ack, and OTLP Keep-Alive.
- **JDBC & Security:** Ordinal mappers, `wasNull()`, batch writes, pooled tx, and `HttpURLConnection` (-27.5 MiB RSS).
- **Core TLS & SSE:** Single Hyper TLS path (-1.97 MiB plain-HTTP RSS delta), direct-buffer SSE, and `rust-spring v4.19.0`.

---

## Türkçe

Kafka, AMQP, Jobs/WAL, OTLP, JDBC codegen, güvenlik, SSE ve sunucu TLS yollarında bellek, gecikme ve JNI yükünü azaltır.

- **Mesajlaşma ve OTLP:** Off-heap havuzları, string cache, grup-commit WAL, asenkron AMQP ack ve OTLP Keep-Alive eklendi.
- **JDBC ve Güvenlik:** Ordinal erişim, `wasNull()`, toplu yazım, havuzlu tx ve `HttpURLConnection` geçişi (-27,5 MiB RSS).
- **Çekirdek TLS ve SSE:** Tekil Hyper TLS yolu (-1,97 MiB düz HTTP RSS farkı), direct buffer SSE ve `rust-spring v4.19.0`.

---

# 4.18.0

## English

Expands the platform to 24 packages with pure-Rust Kafka, AMQP, Jobs/WAL, OTLP starters, server TLS/SSE, and JDBC codegen.

- **Messaging & Jobs:** Adds isolated Rust Kafka, AMQP 0-9-1, and CRC32C WAL/Cron engines plus `@Scheduled(cron)` support.
- **Security, TLS & SSE:** Adds native TLS 1.2/1.3, mTLS, bounded SSE streaming, JWKS rotation, and OAuth2 M2M client auth.
- **Data, OTLP & Migration:** Adds compile-time `@JdbcRepository`/`@Transactional`, YAML config, Rust OTLP, and Spring migration tools.

---

## Türkçe

Platformu saf Rust Kafka, AMQP, Jobs/WAL, OTLP starter'ları, sunucu TLS/SSE ve JDBC codegen ile 24 pakete çıkarır.

- **Mesajlaşma ve İş Motoru:** İzole Rust Kafka, AMQP 0-9-1, CRC32C WAL/Cron motorları ve `@Scheduled(cron)` desteği eklendi.
- **Güvenlik, TLS ve Akış:** Native TLS 1.2/1.3, mTLS, sınırlı SSE akışı, JWKS rotasyonu ve OAuth2 M2M istemci doğrulaması eklendi.
- **Veri, OTLP ve Geçiş:** Derleme zamanı `@JdbcRepository`/`@Transactional`, YAML yapılandırma, Rust OTLP ve Spring geçiş araçları eklendi.

---

# 4.17.0

## English

Hardens Prometheus/OpenMetrics observability, per-request allocation gates, and clean-room release verification for 16 starters.

- **Observability:** Fixes Prometheus `# TYPE` headers and adds JVM GC pause, buffer pool, and Redis pool diagnostics.
- **Performance Budgets:** Enforces hot-path `bytes/req` allocation tests, `p99.9` tail latency, and OpenJ9 GC pause gates.
- **Release Gate & Native:** Adds a 46-artifact clean-room consumer gate and bundles `rust-spring v4.17.0` (ABI 29).

---

## Türkçe

16 starter ve çekirdekte Prometheus/OpenMetrics gözlemlenebilirliğini, istek başı allocation bütçelerini ve temiz release doğrulamasını ekler.

- **Gözlemlenebilirlik:** Prometheus `# TYPE` başlıkları düzeltildi; JVM GC duraklama, buffer ve Redis havuz metrikleri eklendi.
- **Performans Bütçeleri:** Hot-path `bytes/req` allocation testleri, `p99.9` gecikme ve OpenJ9 GC pause sınırları eklendi.
- **Release Kapısı ve Native:** 46 paketlik temiz tüketici kapısı eklendi ve `rust-spring v4.17.0` (ABI 29) paketlendi.

---

# 4.16.0

## English

Performance and memory release across validation, security, outbound HTTP, WebSocket, and JDBC for 16 starters.

- **Validation & Edge-JWT:** Cuts allocs for +7.47% POST DTO throughput (-2.16 MiB) and +5.30% Edge-JWT (-43.30 MiB peak).
- **HTTP & WebSocket:** Direct outbound HTTP gains +8%–13%; batched WebSocket broadcast hits 2.10x throughput (-53% CPU).
- **Startup & JDBC:** Cuts generated startup classes -31%, adds chunked JDBC batching, and bundles `rust-spring v4.16.0`.

---

## Türkçe

16 starter ve çekirdekte doğrulama, güvenlik, giden HTTP, WebSocket ve JDBC için hız ve bellek sürümüdür.

- **Doğrulama ve Edge-JWT:** Tahsisleri azaltıp POST DTO hızını +%7,47 (-2,16 MiB), Edge-JWT'yi +%5,30 (-43,30 MiB) artırdı.
- **HTTP ve WebSocket:** Doğrudan giden HTTP +%8–%13, toplu WebSocket yayını 2,10x hız ve -%53 CPU kazancı sağladı.
- **Başlangıç ve JDBC:** Üretilen başlangıç sınıfları %31 azaldı, parçalı JDBC batch eklendi; `rust-spring v4.16.0` paketlendi.

---

# 4.15.0

## English

Accelerates JSON serialization, WebSocket dispatch, outbound HTTP, JDBC, and guards across the core and 16 starters.

- **WebSocket & Outbound:** JNI workers boost WebSocket 3.44x (-70.1% latency); prepared HTTP adds +11.2% (-10.2% CPU).
- **JSON & JDBC:** Direct DTO lists (+15.9%, -17.3 MiB), zero-alloc guards (-39.4 MiB), upserts (+6.5%, -41.7% SQL).
- **Runtime Alignment:** Bundles `rust-spring` `4.15.0`; aligns starters, `cache`/`dubbo` `0.15.0`, `agent` `0.9.0` (ABI 29).

---

## Türkçe

Çekirdek kütüphane ve 16 platform paketinde JSON, WebSocket, giden HTTP, JDBC ve güvenlik yollarını hızlandırır.

- **WebSocket ve Giden:** JNI worker'lar WebSocket'i 3,44x (-%70,1 gecikme), hazır HTTP'yi +%11,2 (-%10,2 CPU) hızlandırdı.
- **JSON, Güvenlik, JDBC:** Doğrudan DTO listesi (+%15,9, -17,3 MiB), sıfır tahsisli guard (-39,4 MiB), upsert (+%6,5) eklendi.
- **Sürüm Hizalaması:** `rust-spring` `4.15.0` paketler; starter'lar, `cache`/`dubbo` `0.15.0` ve `agent` `0.9.0` ile uyumludur.

---

# 4.14.2

## English

Synchronizes packaged native binaries with `rust-spring` `4.14.2` and aligns the BOM, parent, and all 16 starters.

- **Native Runtime Update:** Bundles Win/Linux/macOS (GLIBC 2.17+) binaries with startup-only reclamation and fast counters.
- **Ecosystem Alignment:** Updates 16 packages to `4.14.2` (`cache`/`dubbo` `0.14.2`, `dubbo-sb` `0.13.0`, `agent` `0.8.0`).
- **ABI Continuity:** Preserves all Java APIs and JNI ABI contracts (`REST 29`, `Dubbo 7`, `Redis 6`, `Glowroot 6`).

---

## Türkçe

Paketli native binary dosyalarını `rust-spring` `4.14.2` ile eşitler ve BOM, parent ile 16 starter'ı hizalar.

- **Native Güncelleme:** Başlangıçta bellek iadesi ve hızlı sayaç içeren Win/Linux/macOS (GLIBC 2.17+) ikililerini paketler.
- **Ekosistem Hizalaması:** 16 paketi `4.14.2` yapar; `cache`/`dubbo` `0.14.2`, `dubbo-sb` `0.13.0`, `agent` `0.8.0` uyumlu.
- **ABI Sürekliliği:** Tüm Java API'leri ve JNI ABI sözleşmeleri (`REST 29`, `Dubbo 7`, `Redis 6`, `Glowroot 6`) korunur.

---

# 4.14.1

## English

Coordinated maintenance release updating packaged native binaries across all four platforms to `rust-spring` `4.14.1`.

- **Native Runtime Sync:** Refreshes Win/Linux/macOS (GLIBC 2.17+) binaries with leaner exporters and Linux reclamation.
- **Platform Alignment:** Aligns BOM, parent, and starters to `4.14.1` with `cache`/`dubbo` `0.14.1`, `dubbo-sb` `0.13.0`.
- **ABI Stability:** Preserves all Java APIs and native ABI contracts (`REST 29`, `Dubbo 7`, `Redis 6`, `Glowroot 6`).

---

## Türkçe

Dört platformdaki paketli native binary dosyalarını `rust-spring` `4.14.1` sürümüne güncelleyen bakım sürümüdür.

- **Native Eşitleme:** Küçük Glowroot exporter ve Linux bellek iadesi içeren Win/Linux/macOS (GLIBC 2.17+) ikililerini yeniler.
- **Platform Hizalaması:** BOM, parent ve starter'ları `4.14.1` ile `cache`/`dubbo` `0.14.1` ve `dubbo-sb` `0.13.0` ile eşitler.
- **ABI Kararlılığı:** Tüm Java API'leri ve native ABI sözleşmeleri (`REST 29`, `Dubbo 7`, `Redis 6`, `Glowroot 6`) korunur.

---

# 4.14.0

## English

Adds a dedicated HTTP/1.1 keep-alive engine, compact route tables, pipelined Redis reads, and leaner binary JNI dispatch.

- **HTTP/1.1 & Routing:** Zero-alloc HTTP/1.1 loop (HTTP/2 & WS fallback) yields +28.9%–39.1% RPS and -22.9%–28.6% CPU.
- **JNI & JIT:** Compact queues, binary envelopes, and DTO writers lift async +6.0%, cut JIT 28.3%, save 44.3 MiB.
- **Redis Alignment:** Pipelined Redis (+49.8% RPS, -56.5% p99) via `rust-spring` `4.14.0`; aligns `cache`/`dubbo` `0.14.0`.

---

## Türkçe

Özel HTTP/1.1 keep-alive motoru, kompakt rota tabloları, pipelined Redis okuma ve yalın binary JNI yönlendirmesi sunar.

- **HTTP/1.1 ve Rotalar:** Sıfır tahsisli HTTP/1.1 döngüsü (HTTP/2, WS destekli) +%28,9–%39,1 hız ve -%22,9–%28,6 CPU verdi.
- **JNI ve JIT:** Kompakt kuyruklar, binary zarflar ve DTO yazıcılar asenkronu +%6,0 hızlandırıp JIT'i %28,3 küçülttü.
- **Redis ve Ekosistem:** `rust-spring` `4.14.0` ile pipelined Redis (+%49,8 hız, -%56,5 p99) ve `cache`/`dubbo` `0.14.0` uyumu.

---

# 4.13.0

## English

Delivers major throughput, latency, and memory gains across Dubbo multiplexing, outbound HTTP, cache, and routing.

- **Dubbo & Transcoding:** Demux (`4`->`32`), persistent JNI, zero-alloc JSON yield +93.70% RPS, -25.69% p99, -48.35 MiB.
- **Cache & Outbound:** Lock-free cache and leaner outbound HTTP cut JIT 12.3%, adding +20.61% RPS and -18.32% p90.
- **Routing & Alignment:** Zero-alloc routing (+11.18% RPS, -12.04 MiB); aligns `cache`/`dubbo` `0.13.0` (ABIs intact).

---

## Türkçe

Dubbo çoklama, giden HTTP, kilitsiz cache yolları ve yönlendirmede yüksek hız, düşük gecikme ve bellek kazancı sağlar.

- **Dubbo ve JSON:** Bütçeler (`4`->`32`), kalıcı JNI ve sıfır tahsisli JSON +93,70% RPS, -25,69% p99, -48,35 MiB tepe verdi.
- **Cache ve Giden:** Kilitsiz cache ve yalın giden HTTP JIT'i %12,3 azaltıp +%20,61 RPS ve -%18,32 p90 gecikme sağladı.
- **Yönlendirme ve Uyum:** Sıfır tahsisli yönlendirme (+%11,18 RPS, -12,04 MiB); `cache`/`dubbo` `0.13.0` ile uyumludur.

---

# 4.12.0

## English

Introduces binary request envelopes, zero-copy async buffers, and leaner JIT paths to boost throughput and cut memory.

- **Binary Request Envelope:** Worker-local input buffers and ASCII byte parsing deliver +9.5% RPS and -8.8% CPU/req.
- **Async & JSON:** Zero-copy slicing, 4,096-slot table, and streamlined JSON cut tail latency 36.8% and peak 44.0 MiB.
- **Ecosystem Alignment:** Aligns `4.12.0` with `cache` `0.12.0` and `dubbo` `0.12.0`; JNI stays default with unchanged ABIs.

---

## Türkçe

Binary istek zarfları, sıfır kopyalı asenkron tamponlar ve yalın JIT yollarıyla hızı artırıp tepe bellek tüketimini düşürür.

- **Binary İstek Zarfı:** Worker'a özel giriş tamponları ve ASCII bayt ayrıştırma +%9,5 hız ve -%8,8 istek başı CPU verdi.
- **Asenkron ve JSON:** Sıfır kopyalı dilimleme, 4.096 yuvalı tablo ve sade JSON gecikmeyi %36,8, tepe belleği 44,0 MiB azalttı.
- **Ekosistem Hizalaması:** `4.12.0` sürümünü `cache` `0.12.0` ve `dubbo` `0.12.0` ile hizalar; JNI varsayılandır ve ABI değişmez.

---

# 4.11.0

## English

Adds reusable worker-local JNI output buffers and allocation cuts to lift REST throughput and lower OpenJ9 JIT overhead.

- **Reusable JNI Buffers:** 16 KiB direct buffers and zero-second-copy slices lift sync +3.52% RPS (-3.93% CPU, -0.98 MiB).
- **Zero-Alloc & JIT:** Lock-free closing, zero-clone headers, and leaner JIT IR yield +3.57% RPS, -6.42% p99, -12.32 MiB.
- **Ecosystem Alignment:** Aligns `4.11.0` with `cache`/`dubbo` `0.11.0`; JNI default (REST 29) with ABI-29 JAR fallback.

---

## Türkçe

Yeniden kullanılabilir worker bazlı JNI çıkış tamponları ve tahsis azaltımlarıyla REST hızını artırıp JIT yükünü düşürür.

- **Yeniden Kullanılabilir JNI:** 16 KiB doğrudan çıkış tamponları ve kopyasız dilimler senkronu +%3,52 artırdı (-%3,93 CPU).
- **Sıfır Tahsis, JIT:** Kilitsiz kapatma, klonsuz header ve yalın JIT IR ile +%3,57 RPS, -%6,42 p99, -12,32 MiB ısınma.
- **Ekosistem Hizalaması:** `4.11.0` sürümünü `cache`/`dubbo` `0.11.0` ile eşitler; JNI varsayılandır, ABI-29 fallback sunar.

---

# 4.10.1

## English

Delivers native JSON speedups, selective request metadata by default, and a test-ordering fix for planned 4.10.0 work.

- **JSON & Async:** Flat plans (+32% RPS, -9% p99) and batched UTF-16 (+8.9% RPS) speed JSON; saves ~2 MiB on 80 KiB.
- **Selective Metadata:** `selective-enabled` defaults to `true` (+2.3% RPS on GETs), keeping full metadata for guards.
- **Packaging & ABIs:** Fixes unpublished 4.10.0 test-order issue, aligns default native features, preserves REST 29 ABIs.

---

## Türkçe

Native JSON hızlandırmaları, varsayılan seçici metadata ve planlanan 4.10.0 kapsamıyla test sıralama düzeltmesini sunar.

- **Native JSON, Asenkron:** Düz planlar (+%32 RPS, -%9 p99) ve toplu UTF-16 (+%8,9 RPS) hızlandırır; 80 KiB'ta ~2 MiB korur.
- **Seçici Metadata:** `selective-enabled` varsayılan `true` oldu (+%2,3 RPS); guard ve ham handler'lar tam metadata korur.
- **Paketleme ve ABI:** Yayımlanmamış 4.10.0 test sıralama hatasını çözer, varsayılan özellikleri ve REST 29 ABI'sini korur.

---

# 4.9.0

## English

Introduces native multipart boundary scanning, zero-callback WebSocket binary forwarding, and packaged static routing.

- **Native Multipart Scan:** Reuses existing `MultipartFile` contracts and limits with native boundary scanning.
- **WebSocket & Static:** `WebSocketBinaryForwarder` for non-blocking binary frames; `@NativeStaticFileRoute` with gzip/ETag.
- **Platform Alignment:** Updates `rust-java-rest` and parent/BOM to `4.9.0`; JNI stays default with unchanged ABIs.

---

## Türkçe

Native multipart sınır taraması, callback'siz WebSocket binary yönlendirme ve derleme zamanı paketli statik rota sunar.

- **Native Multipart Tarama:** Mevcut `MultipartFile` sözleşmelerini ve boyut sınırlarını koruyarak native sınır taraması yapar.
- **WebSocket ve Statik:** Bloklamasız kareler için `WebSocketBinaryForwarder`; gzip/ETag için `@NativeStaticFileRoute` ekler.
- **Platform Hizalaması:** `rust-java-rest` ve parent/BOM'u `4.9.0`'a günceller; JNI varsayılandır ve ABI sözleşmeleri değişmez.

---

# 4.8.2

## English

Reduces per-response setup overhead and refines Dubbo completion queue ownership while preserving bounded memory.

- **Response & Dubbo:** `RawResponse.json(...)` skips header map alloc; Dubbo frees queue slots on dequeue, keeps permit.
- **Verified Soak:** Validated at +0.03%–6.55% RPS, 585/586 REST tests, and 30-min soak (17.4M reqs, 0 errors, 68.36 MiB).
- **ABI & Compatibility:** Align `4.8.2` with cache/Dubbo `0.9.2`; ABI contracts remain unchanged (REST 29, Dubbo 7).

---

## Türkçe

Sınırlı bellek garantilerini koruyarak yanıt başı kurulum yükünü azaltır ve Dubbo tamamlama kuyruğu sahipliğini iyileştirir.

- **Yanıt ve Dubbo:** `RawResponse.json(...)` harita tahsis etmez; Dubbo dequeue'da yuvayı bırakır, gövde iznini korur.
- **Yük Doğrulaması:** +%0,03–%6,55 RPS, 585/586 REST testi ve 30 dk soak testinde (17,4M istek, 0 hata, 68,36 MiB) doğrulandı.
- **ABI ve Uyumluluk:** `4.8.2` sürümünü cache/Dubbo `0.9.2` ile güncelleyin; ABI'ler (REST 29, Dubbo 7) değişmeden kalır.

---

# 4.8.1

## English

Resolves an ARM64 packaging manifest mismatch from 4.8.0 affecting Linux ARM64 and macOS ARM64 deployments.

- **ARM64 Manifest Fix:** Regenerates ARM64 manifests from packaged binaries so the loader accepts Linux/macOS ARM64 builds.
- **Strict Package Gate:** Enforces manifest checks across all JAR binaries and sidecars while keeping Win/Linux x64 intact.
- **Aligned Ecosystem:** Aligns REST `4.8.1`, cache/Dubbo `0.9.1`, Spring Dubbo `0.8.1` (timeouts), agent `0.7.1`.

---

## Türkçe

Linux ARM64 ve macOS ARM64 dağıtımlarını etkileyen 4.8.0 paketleme manifestosu uyuşmazlığını giderir.

- **ARM64 Manifesto Düzeltmesi:** ARM64 manifestolarını paketli binary'lerden yeniden üreterek yükleyici ret hatalarını çözer.
- **Sıkı Paket Kapısı:** Tüm JAR ikilileri ve ek dosyalarda manifesto kontrolü uygular; Win/Linux x64 baytlarını korur.
- **Hizalanmış Ekosistem:** REST `4.8.1`, cache/Dubbo `0.9.1`, Spring Dubbo `0.8.1` ve agent `0.7.1` ile ABI değişmeden uyumludur.

---

# 4.8.0

## English

Introduces opt-in native edge policies, JWT security, W3C context propagation, generated dispatch, and bounded JSON views.

- **Edge & Security:** Adds optional native edge policies, JWT authentication, and W3C propagation (all off by default).
- **Reflection-Free Dispatch:** Preserves Java business logic, generated request dispatch, and bounded native JSON views.
- **Access & Alignment:** Needs `read:packages`; aligns REST `4.8.0`, cache/Dubbo `0.9.0`, Spring Dubbo `0.8.0`, `0.7.1`.

---

## Türkçe

İsteğe bağlı native uç politikaları, JWT güvenliği, W3C bağlam yayılımı, üretilmiş dispatch ve sınırlı JSON görünümleri sunar.

- **Uç ve Güvenlik:** Varsayılan kapalı ve isteğe bağlı native edge politikaları, JWT doğrulaması ve W3C yayılımı ekler.
- **Yansımasız Yürütme:** Java iş mantığını, üretilmiş istek yönlendirmesini ve sınırlı native JSON görünümlerini korur.
- **Erişim ve Hizalama:** `read:packages` token gerektirir; REST `4.8.0`, cache/Dubbo `0.9.0`, Spring Dubbo `0.8.0` ile uyumludur.

---

# 4.7.1

## English

Streamlines micro-telemetry overhead, fixes early exporter cancellation ownership, and aligns cache starters to `0.8.1`.

- **Zero-Trace Telemetry:** Disabled telemetry starts no exporter; zero-capacity micro mode logs counts without sampler.
- **Clean Exporter Cleanup:** Cancelling isolated exporter before first poll releases native ownership cleanly on restarts.
- **Cache Alignment:** Aligns cache starters to `java-rust-cache` `0.8.1` and platform/REST to `4.7.1` with unchanged ABIs.

---

## Türkçe

Mikro telemetri yükünü sadeleştirir, erken exporter iptalindeki sahiplik sorununu çözer ve cache starter'ları `0.8.1` ile hizalar.

- **İzsiz Telemetri:** Telemetri kapalıyken exporter başlamaz; sıfır izli mikro mod sampler olmadan kesin sayım tutar.
- **Temiz Exporter Kapanışı:** İlk yoklamadan önce iptal edilen izole exporter, hızlı yeniden başlatmada sahipliği temiz bırakır.
- **Cache Hizalaması:** Cache starter'ları `java-rust-cache` `0.8.1` ve platform/REST'i `4.7.1` ile ABI değişmeden hizalar.

---

# 4.7.0

## English

Introduces zero-dependency `rust-java-jdbc`, unified sync/async error handling, build-time contract checks, and hardened JNI.

- **JDBC & Checks:** Adds `rust-java-jdbc:4.7.0` (tx, cursors, Postgres idempotency), `ErrorResponses`, and build checks.
- **Hardened JNI Callbacks:** Adds automatic HTTP 500 worker recovery, bounded async cancellation, and shared JSON headers.
- **Ecosystem Alignment:** Aligns `4.7.0` with `cache` `0.8.0` and `dubbo` `0.8.0`; all JNI ABIs remain unchanged.

---

## Türkçe

Bağımlılıksız `rust-java-jdbc`, birleşik senkron/asenkron hata yönetimi, derleme sözleşme kontrolü ve sertleştirilmiş JNI sunar.

- **JDBC ve Kontroller:** `rust-java-jdbc:4.7.0` (tx, imleç, Postgres idempotency), `ErrorResponses` ve sözleşme denetimi eklendi.
- **Güçlü JNI Callback:** Otomatik HTTP 500 worker kurtarma, sınırlı asenkron iptal temizliği ve ortak JSON başlıkları sağlandı.
- **Ekosistem Hizalaması:** `4.7.0` sürümünü `cache` `0.8.0` ve `dubbo` `0.8.0` ile hizalar; tüm JNI ABI sözleşmeleri korunur.

---

# 4.6.3

## English

Delivers platform dependency alignment and unified four-platform native binary packaging validated on Java 21.

- **Platform Alignment:** Syncs Maven deps, annotation processors, and four-platform binaries with no default telemetry.
- **Java 21 Access:** Verified on Java 21 with ABI checks (CI ARM64, x64 runtime); GitHub Packages needs `read:packages`.
- **ABI Continuity:** Updates Maven/parent to `4.6.3` alongside matching packaged natives; ABIs remain unchanged.

---

## Türkçe

Java 21 ile doğrulanan platform bağımlılık hizalamasını ve dört platformlu birleşik native binary paketlemesini sunar.

- **Platform Hizalaması:** Reflection veya varsayılan telemetri eklemeden Maven bağımlılıkları, processor ve binary'leri eşitler.
- **Java 21, Erişim:** Java 21'de ABI kontrolleriyle doğrulandı; GitHub Packages indirmesi için `read:packages` token gerekir.
- **ABI Sürekliliği:** Maven ve parent'ı `4.6.3` sürümüne eşleşen native paketlerle günceller; mevcut ABI sözleşmeleri değişmez.

---

# 4.6.2

## English

Prevents aggregate telemetry interval loss when Glowroot Central closes retained HTTP/2 connections at its 20-minute limit.

- **Connection Reliability:** Standalone rotates at 15 min with ACK-safe retries; embedded opens only on export windows.
- **Memory & Diagnostics:** Keeps unacked batches bounded in native memory; exposes `/diagnostics/glowroot` and `/metrics`.
- **ABI & Compatibility:** Ships `4.6.2` (REST 29, Glowroot 6) with `agent:0.5.3` for Linux x64 (`glibc 2.17+`) and Windows.

---

## Türkçe

Glowroot Central'ın 20 dakikalık sınırda HTTP/2 bağlantılarını kapatması sırasında toplu telemetri aralığı kaybını önler.

- **Bağlantı Güvenliği:** Bağımsız mod 15 dk'da rotasyon ve ACK güvenli retry yapar; gömülü mod yalnız export'ta bağlanır.
- **Bellek ve Tanılama:** Onaylanmamış yığınlar native bellekte sınırlı kalır; `/diagnostics/glowroot` ve `/metrics` sunulur.
- **ABI ve Uyumluluk:** Linux x64 (`glibc 2.17+`) ve Windows için Java API değişikliği olmadan `4.6.2` ve `agent:0.5.3` sunar.

---

# 4.6.1

## English

Delivers bounded Spring trace details and live JVM diagnostics for Glowroot Central without modifying Java application code.

- **Diagnostic Tracing:** Captures HTTP method, status, Spring/Dubbo timings, thread counters, and stacks without payloads.
- **Live JVM Control:** Supports thread dumps, OpenJ9 heap dumps/histograms, Force GC, and MBeans while excluding env vars.
- **ABI & Compatibility:** Ships `4.6.1` (REST 29, Glowroot 6) and `glowroot-spring-boot-starter:0.5.2`; rejects old natives.

---

## Türkçe

Mevcut Java uygulama kodunu değiştirmeden Glowroot Central için sınırlı Spring izleri ve canlı JVM tanılaması sunar.

- **Tanısal İzleme:** Gövde saklamadan HTTP yöntemi, durum, Spring/Dubbo süreleri, thread sayaçları ve hata yığınlarını toplar.
- **Canlı JVM Yönetimi:** İzole stream'de thread dump, OpenJ9 heap dump, Force GC ve MBean destekler; env'leri dışlar.
- **ABI ve Uyumluluk:** `4.6.1` (REST 29, Glowroot 6) ve `glowroot-spring-boot-starter:0.5.2` sunar; eski ikilileri reddeder.

---

# 4.6.0

## English

Integrates bounded HTTP telemetry into Glowroot Central's `Web` transaction views without Java handler or annotation changes.

- **Accurate Aggregates:** Average, percentile, throughput, and error metrics reflect exact totals, mapping `/orders/{id}`.
- **Bounded Cost:** Controls trace overhead via `http.sample-rate` and `trace.capacity=0`, capping routes at limit.
- **ABI & Compatibility:** Ships `4.6.0` (REST 29, Glowroot 4) aligned with `cache:0.7.6`, rejecting ABI 3 binaries.

---

## Türkçe

Java handler veya annotation değişikliği olmadan sınırlı HTTP telemetrisini Glowroot Central `Web` ekranlarına entegre eder.

- **Doğru Toplam Metrikler:** Örneklemeden bağımsız kesin istek toplamlarını yansıtır ve `/orders/{id}` yolunu `/*` eşler.
- **Sınırlı Maliyet:** `http.sample-rate` ve `trace.capacity=0` ile izi denetler, aşırı yolları `<route-limit-exceeded>` tutar.
- **ABI ve Uyumluluk:** `cache:0.7.6` ile hizalı `4.6.0` (REST 29, Glowroot 4) sunar; başlangıçta ABI 3 ikililerini reddeder.

---

# 4.5.6

## English

Aligns the platform parent, BOM, starters, and companion artifacts on `4.5.6` without altering Java code or runtime behavior.

- **Platform Alignment:** Syncs parent, BOM, starters, and generator to `4.5.6` with `cache:0.7.5`, `dubbo:0.7.3`, `0.4.2`.
- **Lean Runtime Surface:** Keeps code generators on the compiler path so apps pull only explicitly declared starters.
- **ABI & Compatibility:** Ships `4.5.6` with unchanged ABIs (REST 29, Dubbo 7, Redis 6, Glowroot 3) and `4.5.5` binaries.

---

## Türkçe

Java uygulama kodunu veya çalışma zamanı davranışını değiştirmeden platform parent, BOM ve starter'ları `4.5.6`'da hizalar.

- **Platform Hizalaması:** Parent, BOM, starter ve generator'ı `4.5.6` ile `cache:0.7.5`, `dubbo:0.7.3`, örnek `0.4.2`'ye eşitler.
- **Yalın Çalışma Zamanı:** Kod üreticileri derleme yolunda tutar; uygulamalar yalnızca bildirilen starter'ları çeker.
- **ABI ve Uyumluluk:** Değişmeyen ABI'lerle (REST 29, Dubbo 7, Redis 6, Glowroot 3) `4.5.6` ve `4.5.5` eşdeğeri ikilileri sunar.

---

# 4.5.5

## English

Refines native Glowroot collector addressing and Windows process-thread telemetry without changing Java application code.

- **Direct Addressing:** Routes literal IPv4 and IPv6 Glowroot collector addresses straight to the exporter, skipping DNS.
- **Windows Thread Metrics:** Reads accurate OS process thread counts via Windows API without adding Java monitoring threads.
- **ABI & Compatibility:** Ships `4.5.5` (REST 29, Dubbo 7, Redis 6, Glowroot 3) with `agent:0.4.0` and SHA-256 binaries.

---

## Türkçe

Java uygulama kodunu değiştirmeden native Glowroot collector adreslemesini ve Windows thread telemetrisini iyileştirir.

- **Doğrudan Adresleme:** Literal IPv4 ve IPv6 Glowroot collector adreslerini DNS çözümünü atlayarak exporter'a yönlendirir.
- **Windows Thread Metrikleri:** Java izleme thread'i eklemeden Windows OS API üzerinden gerçek süreç thread sayısını okur.
- **ABI ve Uyumluluk:** `4.5.5` (REST 29, Dubbo 7, Redis 6, Glowroot 3) ve `agent:0.4.0` ile SHA-256 doğrulamalı ikililer sunar.

---

# 4.5.4

## English

Optimizes the native HTTP telemetry hot path for services using bounded Glowroot telemetry with zero Java code changes.

- **Fast-Path Exit:** Unsampled successful requests with slow tracing off exit the native telemetry path in one check.
- **Startup Precomputation:** Precomputes power-of-two sampling shift at startup while keeping periodic and `5xx` counts.
- **ABI & Compatibility:** Ships `4.5.4` with unchanged ABIs (REST 29, Dubbo 7, Redis 6, Glowroot 3) and verified binaries.

---

## Türkçe

Sınırlı Glowroot telemetrisi kullanan servislerde Java kodu değiştirmeden native HTTP telemetri sıcak yolunu optimize eder.

- **Hızlı Çıkış:** Yavaş izleme kapalıyken örneklenmeyen başarılı istekler tek kompakt denetimle telemetri yolundan çıkar.
- **Ön Hesaplı Örnekleme:** İkinin kuvveti örnekleme kaydırmasını başlangıçta hesaplayıp periyodik kapsam ve `5xx` sayımını korur.
- **ABI ve Uyumluluk:** Değişmeyen ABI'lerle (REST 29, Dubbo 7, Redis 6, Glowroot 3) `4.5.4` ve doğrulanmış ikilileri sunar.

---

# 4.5.3

## English

Reduces native per-request telemetry overhead and isolates exporter scheduling from HTTP processing with no Java changes.

- **Compact Request Guard:** Packs state into 32 bits (guard shrunk from 32 to <=24 B) and streamlines `5xx`/sampling paths.
- **Low-Priority Export:** Runs isolated exporter outside HTTP executor at lowest OS priority (`SCHED_BATCH` 19 / `LOWEST`).
- **ABI & Compatibility:** Ships `4.5.3` with unchanged ABIs (REST 29, Dubbo 7, Redis 6, Glowroot 3) and verified binaries.

---

## Türkçe

Java uygulama kodunu değiştirmeden native istek başı telemetri yükünü azaltır ve exporter zamanlamasını HTTP'den yalıtır.

- **Kompakt İstek Koruması:** Durumu 32 bite sığdırıp korumayı 32'den <=24 B'a indirir, `5xx` sayımıyla örneklemeyi sadeleştirir.
- **Düşük Öncelikli Export:** İzole exporter'ı HTTP executor dışında düşük OS önceliğiyle (`SCHED_BATCH` 19) çalıştırır.
- **ABI ve Uyumluluk:** Değişmeyen ABI'lerle (REST 29, Dubbo 7, Redis 6, Glowroot 3) `4.5.3` ve doğrulanmış ikililer sunar.

---

# 4.5.2

## English

Prevents idle telemetry connections from competing with HTTP request capacity while preserving Java application code.

- **On-Demand Connections:** Embedded REST probes collector at startup, releases it, and opens HTTP/2 only on export windows.
- **Isolated Footprint:** Keeps exporter on one lower-priority `256 KiB` native thread; standalone reuses one connection.
- **ABI & Compatibility:** Ships `4.5.2` with unchanged ABIs (REST 29, Dubbo 7, Redis 6, Glowroot 3) and verified binaries.

---

## Türkçe

Java uygulama kodunu koruyarak boşta bekleyen telemetri bağlantılarının HTTP istek kapasitesiyle rekabet etmesini önler.

- **İsteğe Bağlı Bağlantı:** Gömülü REST başlangıçta collector yoklamasını bırakır ve yalnız export penceresinde HTTP/2 açar.
- **İzole Ayak İzi:** Exporter'ı düşük öncelikli `256 KiB` native thread'de tutar; bağımsız ajan tek bağlantıyı yeniden kullanır.
- **ABI ve Uyumluluk:** Değişmeyen ABI'lerle (REST 29, Dubbo 7, Redis 6, Glowroot 3) `4.5.2` ve doğrulanmış ikilileri sunar.

---

# 4.5.1

## English

Improves CPU isolation for bounded Glowroot telemetry, keeping HTTP traffic prioritized on constrained hosts.

- **Pre-Warmed Setup:** Opens bounded collector connection before first interval so 1-vCPU apps avoid handshake spikes.
- **Traffic-First Scheduling:** Runs exporter at lower OS priority; telemetry stays off by default with zero threads/sockets.
- **ABI & Compatibility:** Ships `4.5.1` with unchanged ABIs (REST 29, Dubbo 7, Redis 6, Glowroot 3) and verified binaries.

---

## Türkçe

Sınırlı Glowroot telemetrisinde CPU yalıtımını iyileştirerek kısıtlı kaynaklı ortamlarda HTTP trafiğini öncelikli tutar.

- **Ön Hazırlıklı Kurulum:** Sınırlı collector bağlantısını ilk aralıktan önce kurarak tek vCPU'da kurulum sıçramasını önler.
- **Trafik Önceliği:** İzole exporter'ı düşük OS önceliğinde çalıştırır; telemetri varsayılan kapalıdır ve kaynak ayırmaz.
- **ABI ve Uyumluluk:** Değişmeyen ABI'lerle (REST 29, Dubbo 7, Redis 6, Glowroot 3) `4.5.1` ve doğrulanmış ikilileri sunar.

---

# 4.5.0

## English

Introduces bounded runtime-switchable Glowroot telemetry profiles while preserving compatibility with the Java REST model.

- **Dynamic Profiles:** Start with `micro`, switch to `jvm`, `sql`, `full`, or `diagnostic`, restore via `GlowrootTelemetry`.
- **Zero-Weaving Diagnostics:** Collects JVM/GC gauges, SQL timings, and stacks on an isolated `256 KiB` thread (no Netty).
- **ABI & Compatibility:** Ships `4.5.0` (Glowroot 3), compatible with `4.4.1`; not interchangeable with `4.4.x` / `0.2.x`.

---

## Türkçe

Java REST modeliyle kaynak uyumluluğunu koruyarak çalışma zamanında değiştirilebilen sınırlı Glowroot profilleri sunar.

- **Dinamik Profiller:** `micro` ile başlayıp `jvm`, `sql`, `full` veya `diagnostic`'e geçin, `GlowrootTelemetry` ile dönün.
- **Weaving Olmadan Tanılama:** Bytecode dokuması veya Netty olmadan `256 KiB` thread'de JVM/GC, SQL ve hata yığını verisi toplar.
- **ABI ve Uyumluluk:** `4.4.1` ile uyumlu `4.5.0` (Glowroot ABI 3) sunar; `4.4.x` veya `agent:0.2.x` ile karıştırılmamalıdır.

---

# 4.4.1

## English

Strengthens native artifact provenance and startup verification without altering the Java programming model or hot path.

- **Full Provenance Contract:** Aligns native metadata and Maven provenance manifest with SHA-256 hashes and full revisions.
- **Startup Verification:** Validates packaged Windows and Linux native libraries against the provenance contract on startup.
- **ABI & Compatibility:** Ships `4.4.1` with unchanged ABIs (REST 28, Dubbo 7, Redis 6, Glowroot 1) and matched binaries.

---

## Türkçe

Java programlama modelini veya HTTP sıcak yolunu değiştirmeden native bileşen provenance ve başlangıç kontrolünü artırır.

- **Tam Provenance Sözleşmesi:** Native derleme metadata'sını ve Maven manifestosunu SHA-256 özetleri ve tam revizyonla hizalar.
- **Başlangıç Doğrulaması:** Paketli Windows ve Linux native kütüphanelerini sunucu başlamadan tam sözleşmeye göre doğrular.
- **ABI ve Uyumluluk:** Değişmeyen ABI'lerle (REST 28, Dubbo 7, Redis 6, Glowroot 1) `4.4.1` ve sürüme özel ikililer sunar.

---

# 4.4.0

## English

Introduces an optional, low-overhead native telemetry plane for Glowroot Central without Java changes or plugins.

- **Bounded Telemetry:** `micro` exports HTTP, Dubbo/Redis timings, RSS, threads, `/diagnostics/glowroot`, Prometheus.
- **Modular Delivery:** Off by default with zero overhead; ships `agent:0.2.0` and `glowroot-spring-boot-starter:0.2.0`.
- **ABI & Compatibility:** Advances REST ABI to `28` (Dubbo 7, Redis 6, Glowroot 1) with `4.4.0`, `cache/dubbo:0.7.2`.

---

## Türkçe

Java uygulama mantığını değiştirmeden veya eklenti gerektirmeden Glowroot Central için isteğe bağlı native telemetri sunar.

- **Sınırlı Telemetri:** `micro` profili HTTP, Dubbo/Redis, RSS, thread sayısı, `/diagnostics/glowroot` ve Prometheus aktarır.
- **Modüler Dağıtım:** Varsayılan kapalı ve sıfır yüklüdür; bağımsız `agent:0.2.0` ve `glowroot-spring-boot-starter:0.2.0` sağlar.
- **ABI ve Uyumluluk:** REST ABI `28`'e çıkar (Dubbo 7, Redis 6, Glowroot 1); `4.4.0`, `cache:0.7.2`, `dubbo:0.7.2` uyumludur.

---

# 4.3.0

## English

Improves startup time, generated route throughput, and memory efficiency while keeping logic in Java and HTTP in Rust.

- **Opt-In Direct JSON:** Retains `@Response` while adding `@GenerateDirectJsonWriter` for hot DTOs with build-time checks.
- **Startup & Throughput:** Supports OpenJ9 SCC images, cuts startup state, yields +2.6–3.0% RPS, -2.0–4.1% p99, -3.3% ready.
- **ABI & Compatibility:** Aligns `4.3.0` parent/REST with `dubbo:0.7.1`, `cache:0.7.1`, and sample `0.4.1` on REST ABI `26`.

---

## Türkçe

İş mantığını Java'da ve HTTP aktarımını Rust'ta tutarak başlangıç süresini, rota hızını ve bellek verimliliğini iyileştirir.

- **Doğrudan JSON Yazıcı:** `@Response` yolunu korurken sıcak DTO'lar için derleme doğrulamalı `@GenerateDirectJsonWriter` sunar.
- **Başlangıç ve Hız:** OpenJ9 SCC imajlarını destekler; +%2,6–3,0 RPS, -%2,0–4,1 p99 ve %3,3 daha hızlı hazır olma sağlar.
- **ABI ve Uyumluluk:** `4.3.0` parent/REST'i `dubbo:0.7.1`, `cache:0.7.1` ve örnek `0.4.1` ile REST ABI `26`'da hizalar.

---

# 4.2.0

## English

Delivers a declarative platform setup with focused starters and build-time codegen while keeping HTTP in Rust and logic in Java.

- **Parent & Starters:** Adds `rust-java-platform-parent:4.2.0`, BOM, opt-in starters (REST, WS, OpenAPI), and generator.
- **Zero-Reflection Execution:** Adds `HttpResponse<T>`, `ProblemDetail`, generated HTTP clients, and immutable route lookup.
- **ABI & Compatibility:** Aligns `4.2.0` (REST 26, rejects 24) with `dubbo:0.7.0`, `cache:0.7.0`, `0.4.0`, x64 natives.

---

## Türkçe

HTTP'yi Rust'ta ve iş mantığını Java'da tutarak odaklı starter'lar ve derleme zamanı kod üretimiyle platform kurulumu sunar.

- **Parent ve Starter'lar:** `rust-java-platform-parent:4.2.0`, BOM, isteğe bağlı starter'lar (REST, WS, OpenAPI) ekler.
- **Yansımasız Yürütme:** `HttpResponse<T>`, `ProblemDetail`, üretilen HTTP istemcileri ve değişmez native rota araması sunar.
- **ABI ve Uyumluluk:** `4.2.0` (REST 26, 24 reddedilir) ile `dubbo:0.7.0`, `cache:0.7.0`, örnek `0.4.0` ve x64 ikili uyumu.

---

# 4.1.0

## English

Streamlines declarative Java service setup via `@ReactorApplication` and `@RestController` with Java logic and Rust HTTP.

- **Build-Time Codegen:** Generates constructor factories and route invokers (`@Bean`, `@Primary`) with zero reflection.
- **Admission & Scaffolding:** Adds `LongKeyAdmission` and templates for REST, cache reader/writer, and Dubbo services.
- **ABI & Compatibility:** Ships `4.1.0` aligned with `dubbo:0.6.0` and `cache:0.6.0` on REST 24, Dubbo 7, and Redis 6.

---

## Türkçe

Java iş mantığı ve Rust HTTP ile `@ReactorApplication` ve `@RestController` üzerinden bildirimsel servis kurulumunu sadeleştirir.

- **Derleme Kod Üretimi:** `@Bean` ve `@Primary` desteğiyle yapıcı fabrikalar ve rota çağırıcıları üreterek reflection'ı kaldırır.
- **Kabul ve Şablonlar:** `LongKeyAdmission` ile REST, cache reader/writer ve Dubbo proje oluşturucu şablonları ekler.
- **ABI ve Uyumluluk:** `4.1.0` sürümünü `dubbo:0.6.0` ve `cache:0.6.0` ile REST 24, Dubbo 7 ve Redis 6 üzerinde sunar.

---

# 4.0.0

## English

Introduces declarative build-time application wiring and generated serialization while keeping Java logic separate from Rust.

- **Build-Time Generation:** Compile-only `codegen` artifact builds component/route/property indexes, JSON, and JDBC mappers.
- **Declarative Runtime:** Adds profile plans, health components, `RequestValueMap`, and `RestApplication.run/start`.
- **ABI & Compatibility:** Aligns `4.0.0` with `cache:0.5.0`, `dubbo:0.5.0`, sample `0.3.0`; REST 24, Dubbo 7, Redis 6 stay.

---

## Türkçe

Java iş mantığını Rust HTTP katmanından ayrı tutarak derleme zamanı uygulama bağlama ve üretilmiş serileştirme sunar.

- **Derleme Kod Üretimi:** Yalnız derleme zamanlı `codegen` paketi bileşen, rota, JSON yazıcı ve JDBC eşleyicileri üretir.
- **Bildirimsel Çalışma:** Profil planları, sağlık bileşenleri, `RequestValueMap` ve `RestApplication.run/start` ekler.
- **ABI ve Uyumluluk:** `4.0.0`'ı `cache:0.5.0`, `dubbo:0.5.0` ve örnek `0.3.0` ile hizalar; REST 24, Dubbo 7, Redis 6 korunur.

---

# 3.4.1

## English

Refreshes packaged native binaries to strengthen Dubbo connection safety while keeping Java REST handlers and APIs unchanged.

- **Dubbo Resilience:** Expires idle native Dubbo connections and validates pooled sockets before reuse to stop stale errors.
- **Provenance & Checks:** Enforces clean-source provenance and SHA-256 checks across Win/Linux x64 with `24/7/6` ABI checks.
- **ABI & Compatibility:** Pairs `3.4.1` with `dubbo:0.4.1` and `cache:0.4.1` on REST ABI 24, Dubbo ABI 7, and Redis ABI 6.

---

## Türkçe

Java REST handler ve API'lerini değiştirmeden Dubbo bağlantı güvenliğini artıran güncel native çalışma zamanını sunar.

- **Dubbo Dayanıklılığı:** Boştaki native Dubbo bağlantılarını zaman aşımına uğratır ve havuz soketlerini önceden doğrular.
- **Provenance ve Kontrol:** Win/Linux x64 ikililerinde kaynak kanıtı, SHA-256 kontrolleri ve `24/7/6` ABI doğrulaması uygular.
- **ABI ve Uyumluluk:** `3.4.1` sürümünü `dubbo:0.4.1` ve `cache:0.4.1` ile REST 24, Dubbo 7 ve Redis 6 ABI'lerinde eşleştirir.

---

# 3.4.0

## English

Cuts native and Java memory retained after traffic bursts via bounded response-frame pooling while keeping compatibility.

- **Bounded Frame Pooling:** Replaces thread-local async frames with process-wide pool, shrinks maps, splits path/query.
- **Measured Gains:** Cuts OpenJ9 cgroup memory 53.00 to 46.93 MiB (anon 40.52), lifts c64 4,395 to 5,573 RPS (41.09 ms p99).
- **ABI & Compatibility:** Pairs `3.4.0` with `dubbo:0.4.0` and `cache:0.4.0` on REST 24, Dubbo 6, and Redis 6 with DLL/SO.

---

## Türkçe

Mevcut REST handler uyumluluğunu koruyarak trafik patlamaları sonrası tutulan belleği sınırlı çerçeve havuzuyla azaltır.

- **Sınırlı Çerçeve Havuzu:** Thread bazlı asenkron çerçeveleri süreç geneli sınırlı havuzla değiştirir, haritaları küçültür.
- **Ölçülen Kazanç:** OpenJ9 cgroup belleğini 53,00'dan 46,93 MiB'a düşürdü; c64'ü 4.395'ten 5.573 RPS'ye (41,09 ms p99) çıkardı.
- **ABI ve Uyumluluk:** `3.4.0` sürümünü `dubbo:0.4.0` ve `cache:0.4.0` ile REST 24, Dubbo 6 ve Redis 6 üzerinde DLL/SO ile sunar.

---

# 3.3.1

## English

Streamlines application startup with compact module-based launchers while preserving full compatibility with handlers.

- **Compact Launchers:** Adds `RestApplication.run(Module...)`, `runStandard(Module...)`, and async counterparts for startup.
- **Deterministic Cleanup:** Guarantees reverse-order closing of `context.manage(...)` resources and DSL-JSON record setup.
- **ABI & Compatibility:** Source-compatible with existing REST APIs; ABIs stay unchanged at REST 23, Dubbo 5, Redis 5.

---

## Türkçe

Mevcut handler ve başlatıcı API'leriyle tam uyumluluğu koruyarak modül tabanlı sade uygulama başlatma yöntemleri sunar.

- **Sade Başlatıcılar:** Özlü başlatma ve gömülü testler için `RestApplication.run(Module...)`, `runStandard(Module...)` sunar.
- **Deterministik Temizlik:** `context.manage(...)` kaynaklarını ters sırada kapatır ve iç içe örnekleri DSL-JSON'a kaydeder.
- **ABI ve Uyumluluk:** Mevcut REST annotation ve builder'larıyla uyumludur; REST 23, Dubbo 5 ve Redis 5 ABI'leri korunur.

---

# 3.3.0

## English

Introduces declarative module startup and moves runnable examples out of the production core artifact to keep images lean.

- **Module Lifecycle:** Adds `RestApplication.Module`, `ModuleContext` reverse cleanup, `standardRuntimeFeatures()`, JSON.
- **Lean Packaging:** Moves samples to `rust-java-rest-sample` and hardens routing, binding, WebSocket, and provenance.
- **ABI & Compatibility:** Preserves existing REST signatures and updates REST ABI to `23` alongside Dubbo `5` and Redis `5`.

---

## Türkçe

Üretim paketlerini yalın tutmak için bildirimsel modül başlatma sunar ve örnek sınıfları çekirdek paketten ayırır.

- **Modül Yaşam Döngüsü:** `RestApplication.Module`, `ModuleContext` ters temizlik, `standardRuntimeFeatures()`, `JsonResponses`.
- **Yalın Paketleme:** Örnekleri `rust-java-rest-sample`'a taşır; rota, bağlama, WebSocket ve provenance'ı güçlendirir.
- **ABI ve Uyumluluk:** Mevcut REST imzalarını korur; paketli DLL/SO'da REST ABI'sini `23`'e günceller (Dubbo 5, Redis 5).

---

# 3.2.7

## English

Adds ordered external configuration file overlays to simplify environment-specific tuning without changing native ABIs.

- **Config Overlays:** Supports `reactor.config.file` and `REACTOR_CONFIG_FILE` to apply external config files in sequence.
- **Override Precedence:** Treats overlay keys as explicit settings so runtime profiles do not overwrite env-specific tuning.
- **ABI & Compatibility:** Preserves full compatibility with existing ABIs, Java REST APIs, and `rust-spring.properties`.

---

## Türkçe

Native çalışma zamanı ABI'sini değiştirmeden ortama özel üretim ayarları için sıralı harici yapılandırma katmanı desteği ekler.

- **Yapılandırma Katmanları:** `reactor.config.file` ve `REACTOR_CONFIG_FILE` ile harici config dosyalarını sırayla uygular.
- **Öncelik Kuralı:** Katman anahtarlarını açık ayar kabul ederek çalışma zamanı profillerinin ortam ayarlarını ezmesini önler.
- **ABI ve Uyumluluk:** Mevcut ABI'ler, Java REST API'leri ve tek dosyalı `rust-spring.properties` kurulumlarıyla tam uyumludur.

---

# 3.2.6

## English

Introduces the additive `RestApplication` bootstrap API to remove repetitive HTTP startup boilerplate while keeping routes clear.

- **Bootstrap API:** Centralizes server startup, runtime profiles, route scanning, and shutdown hooks in `RestApplication`.
- **Non-Breaking Adoption:** Keeps `NativeBridge.startHttpServer(...)` manual startup functional with no migration needed.
- **ABI & Compatibility:** Aligns `3.2.6` with `cache:0.2.2` and `dubbo:0.2.1` without requiring a native DLL/SO rebuild.

---

## Türkçe

Handler kaydını açık tutarak tekrarlayan HTTP başlatma kodlarını kaldıran eklemeli `RestApplication` başlatma API'sini sunar.

- **Başlatma API'si:** Sunucu başlatma, profil, rota tarama ve shutdown hook'u `RestApplication.builder()` altında toplar.
- **Kesintisiz Geçiş:** Mevcut `NativeBridge.startHttpServer(...)` ile manuel başlatmayı korur ve zorunlu değişiklik gerektirmez.
- **ABI ve Uyumluluk:** `3.2.6` sürümünü `cache:0.2.2` ve `dubbo:0.2.1` ile hizalar; native DLL/SO yeniden derlemesi gerektirmez.

---

# 3.2.5

## English

Refreshes packaged Windows and Linux native binaries to align with current Dubbo and Redis libraries with no Java changes.

- **Dubbo Runtime Sync:** Updates Windows and Linux binaries so `java-rust-dubbo:0.2.0` uses native Dubbo handles directly.
- **Redis Continuity:** Retains Redis ABI `3` support for `java-rust-cache:0.2.1` Cluster and Sentinel without Java changes.
- **Aligned Stack:** Deploy `3.2.5` together with `java-rust-cache:0.2.1` and `java-rust-dubbo:0.2.0` for matching natives.

---

## Türkçe

Java uygulama kodunu değiştirmeden güncel Dubbo ve Redis kütüphaneleriyle hizalamak üzere Windows ve Linux binary dosyalarını yeniler.

- **Dubbo Eşitlemesi:** `java-rust-dubbo:0.2.0` servislerinin native Dubbo yanıt tutamaçlarını kullanması için ikilileri yeniler.
- **Redis Sürekliliği:** Java kodunu değiştirmeden `java-rust-cache:0.2.1` Cluster ve Sentinel için Redis ABI `3` desteğini korur.
- **Uyumlu Yığın:** Native paketlerin uyumlu çalışması için `3.2.5`, `java-rust-cache:0.2.1` ve `java-rust-dubbo:0.2.0` önerilir.

---

# 3.2.4

## English

Upgrades native Redis support to ABI `3` for faster Sentinel master failover detection while keeping the Java REST model intact.

- **Sentinel Refresh:** Adds `sentinel.master-check-ms` support so `cache:0.2.1` refreshes Sentinel masters independently.
- **Fail-Fast ABI Check:** Keeps Cluster ABI `2` compatibility while requiring Redis ABI `3` for Sentinel refresh at startup.
- **Aligned Artifacts:** Pairs `3.2.4` with `java-rust-cache:0.2.1` and ships matching Windows and Linux native binaries.

---

## Türkçe

Java REST modelini koruyarak daha hızlı Sentinel master devralma algılaması için native Redis desteğini ABI `3`'e yükseltir.

- **Sentinel Yenilemesi:** `cache:0.2.1` için Cluster aralığından bağımsız `sentinel.master-check-ms` desteğini ekler.
- **Erken ABI Denetimi:** Cluster'da ABI `2` korunurken Sentinel failover yenilemesinde Redis ABI `3` gerekir, erken hata verir.
- **Uyumlu Paketler:** `3.2.4` sürümünü `java-rust-cache:0.2.1` ile eşleştirir ve uyumlu Windows ile Linux ikililerini sunar.

---

# 3.2.3

## English

Aligns native Redis ABI support for Cluster and Sentinel topologies and sets a `manylinux2014` / `glibc 2.17` Linux baseline.

- **Redis Topology Safety:** Delivers Redis ABI for `cache:0.2.0` with explicit routing and validation for Sentinel/Cluster.
- **Portable Linux SO:** Builds Linux `.so` on `manylinux2014`/`glibc 2.17` (`GLIBC_2.14` max symbol) for older images.
- **ABI & Compatibility:** Pairs `3.2.3` with `java-rust-cache:0.2.0` while keeping Java handlers, records, and REST intact.

---

## Türkçe

Cluster ve Sentinel topolojileri için native Redis ABI desteğini hizalar ve `manylinux2014` / `glibc 2.17` Linux tabanını sunar.

- **Redis Topolojisi:** `cache:0.2.0` için gereken Redis ABI ile Sentinel ve Cluster modlarında açık yönlendirme sağlar.
- **Taşınabilir Linux SO:** Eski CentOS/UBI imajları için Linux `.so`yu `manylinux2014`/`glibc 2.17` (`GLIBC_2.14`) ile derler.
- **ABI ve Uyumluluk:** `3.2.3` sürümünü `java-rust-cache:0.2.0` ile eşleştirir ve Java handler, record ve REST kurallarını korur.

---

# 3.2.2

## English

Enhances production route diagnostics, low-allocation JSON paths, and anonymous memory visibility across Java REST apps.

- **Low-Alloc Routing:** Separates `@BenchmarkOnlyRoute`, adds `@DirectQueryInt` diagnostics, `JsonBodyProducer`, admission.
- **Memory & Trim:** Reports anon memory breakdown; opt-in `native-trim.*` reclaims ~18 MiB anon and 17.5 MiB RSS after idle.
- **Artifacts & Profiles:** Ships standard, `core-runtime`, and `sample` JARs with Win/Linux x64 natives across profiles.

---

## Türkçe

Java programlama modelini koruyarak üretim rota tanılaması, düşük tahsisli JSON yolları ve anonim bellek görünürlüğü sunar.

- **Düşük Tahsisli Rotalar:** `@BenchmarkOnlyRoute` ayrımı, `@DirectQueryInt`, `JsonBodyProducer` ve rota kabul kontrolü ekler.
- **Bellek ve Kırpma:** Detaylı anonim bellek raporu sunar; isteğe bağlı `native-trim.*` ~18 MiB anon ve 17,5 MiB RSS geri alır.
- **Paket ve Profiller:** `micro-rest`, `micro-rest-plus`, `micro-dubbo` uyumlu standard, `core-runtime` ve `sample` JAR sunar.

---

# 3.2.1

## English

Production packaging and config-precedence patch keeping Java unchanged while Rust handles HTTP, memory, files, and WS.

- **Clean Production JARs:** `default` and `core-runtime` JARs exclude sample/benchmark classes (`sample` kept for demos).
- **Config Precedence:** Profiles like `micro-rest` no longer overwrite `rust-spring.properties`; `-D` and env vars stay top.
- **ABI & Compatibility:** Bundles `3.2.1` with Win x64 DLL, Linux x64 SO, `SHA256SUMS`, and startup native ABI checks.

---

## Türkçe

Java modelini koruyarak HTTP, bellek, dosya ve WebSocket'i Rust'ta yöneten üretim paketleme ve yapılandırma önceliği yamasıdır.

- **Temiz Üretim JAR'ları:** `default` ve `core-runtime` JAR'ları RSS kirliliğini önlemek için örnek/benchmark sınıflarını dışlar.
- **Yapılandırma Önceliği:** `micro-rest` profilleri artık `rust-spring.properties` ayarlarını ezmez; `-D` ve env önceliklidir.
- **ABI ve Uyumluluk:** `3.2.1` ile Win x64 DLL, Linux x64 SO, `SHA256SUMS` ve başlangıç native ABI doğrulamasını paketler.

---

# 3.2.0

## English

Delivers seven runtime profiles, route-level overload protection, and allocation-free JSON paths with a compact footprint.

- **Profiles & JSON:** Adds 7 profiles (`micro-rest`, `low-rss`, etc.), `@RouteAdmission` 503 guard, `JsonProducerResponse`.
- **Throughput & RSS:** At c512, achieves 9,153 RPS (115.83 ms p99, 68.75 MiB RSS) Small JSON and 9,659 RPS (68.56 MiB) Raw.
- **ABI & Artifacts:** Targets native ABI `20`, bundling Win x64 DLL, Linux x64 SO, and `SHA256SUMS` for `3.2.0`.

---

## Türkçe

Yedi çalışma zamanı profili, rota düzeyinde aşırı yük koruması ve kompakt bellekle tahsissiz JSON yolları sunar.

- **Profiller ve JSON:** 7 profil rehberi, `@RouteAdmission` 503 koruması, `JsonProducerResponse` ve `@DirectQueryInt` ekler.
- **Kapasite ve RSS:** c512'de Small JSON'da 9.153 RPS (115,83 ms p99, 68,75 MiB) ve Raw JSON'da 9.659 RPS (68,56 MiB) sağlar.
- **ABI ve Paketler:** Native ABI `20` hedefler; `3.2.0` için Win x64 DLL, Linux x64 SO ve `SHA256SUMS` içerir.

---

# 3.1.0

## English

Introduces bounded low-RSS file streaming, granular benchmark reporting, and end-to-end UTF-8 coverage with Java app code.

- **Low-RSS Streaming:** Adds `@NativeStaticFileRoute` for Rust-served `FileResponse` routes with chunk and stream limits.
- **Performance & UTF-8:** Covers UTF-8 across payloads/params; `low-rss` at c1000 hits 13,897 RPS (11.54x, 94 MiB).
- **ABI & Artifacts:** Requires native ABI `19` and includes Win x64 (`rust_hyper-windows-x64.dll`) and Linux x64 SO.

---

## Türkçe

Uygulama kodunu Java'da tutarak düşük RSS dosya akışı, ayrıntılı benchmark raporlaması ve uçtan uca UTF-8 desteği sunar.

- **Düşük RSS Akışı:** Rust tarafından sunulan `FileResponse` rotaları için sınırlı bellekli `@NativeStaticFileRoute` ekler.
- **Performans ve UTF-8:** Tüm parametre/gövdelerde UTF-8 kapsar; `low-rss` c1000'de `candidates` için 13.897 RPS (94 MiB) verir.
- **ABI ve Paketler:** Native ABI `19` gerektirir; Win x64 (`rust_hyper-windows-x64.dll`) ve Linux x64 SO ikililerini içerir.

---

# 3.0.2

## English

Maintenance release replacing debug native binaries with release builds, halving footprint while keeping `v3.0.0` features.

- **Halved Binary Size:** Release builds shrink `rust_hyper.dll` (2.1 to 1.0 MB) and `librust_hyper.so` (2.6 to 1.3 MB).
- **Retained Capabilities:** Keeps `@WebSocket` rooms, virtual-thread `CompletableFuture`, `@StaticFiles`, and 28 MB memory.
- **Package Distribution:** Published as `com.reactor:rust-java-rest:3.0.2` for Win/Linux x64 via GitHub Packages.

---

## Türkçe

Debug native ikililerini release derlemeleriyle değiştirerek dosya boyutunu yarıya indiren ve `v3.0.0` özelliklerini koruyan sürümdür.

- **Yarılanan Boyut:** Release derlemeleriyle `rust_hyper.dll` 2,1'den 1,0 MB'a, `librust_hyper.so` 2,6'dan 1,3 MB'a küçüldü.
- **Korunan Özellikler:** `@WebSocket` odaları, virtual-thread `CompletableFuture`, `@StaticFiles` ve 28 MB bellek korunur.
- **Paket Dağıtımı:** GitHub Packages'ta Windows x64 ve Linux x64 için `com.reactor:rust-java-rest:3.0.2` olarak yayımlandı.

---

# 3.0.0

## English

Major release delivering ultra-low latency and near-zero allocations with WebSocket rooms, virtual threads, and static files.

- **WebSocket & Async:** Adds `@WebSocket` rooms, Java 21+ virtual-thread `CompletableFuture`, and `@StaticFiles` with MIME.
- **Zero-Alloc & Latency:** 40x faster metadata (~5 ns) cuts allocs to ~0 B; `GET /health` drops 33–40% at 28.99 MB memory.
- **Backward Compatible:** Ships `com.reactor:rust-java-rest:3.0.0` with zero breaking changes from `v2.0.0` (Java 21+).

---

## Türkçe

WebSocket odaları, virtual thread asenkron handler'lar ve statik dosya sunumuyla ultra düşük gecikme ve sıfıra yakın tahsis sunar.

- **WebSocket ve Asenkron:** `@WebSocket` odaları, Java 21+ virtual-thread `CompletableFuture` ve `@StaticFiles` eklendi.
- **Sıfır Tahsis:** 40x hızlı metadata (~5 ns) tahsisi ~0 B'a indirdi; `GET /health` %33–40 hızlandı (28,99 MB bellek).
- **Geriye Dönük Uyum:** `com.reactor:rust-java-rest:3.0.0`, `v2.0.0` ile tam uyumludur (virtual thread için Java 21+ gerekir).

---

# 2.0.0

## English

Introduces a zero-overhead Dependency Injection container for `rust-java-rest` with Spring-style lifecycle and no reflection.

- **Annotation DI:** Adds `@Component`, `@Service`, `@Bean`, `@Autowired`, `@Primary`, `@Qualifier` with O(1) (~0.4 µs).
- **Measured Performance:** Hits 3,626 RPS (+326% vs Spring Boot) and 26.81 ms latency (-78%) at c100 with 27 MB (-71%).
- **Release Artifacts:** Published as `com.reactor:rust-java-rest:2.0.0` and `ghcr.io/esasmer-dou/rust-java-rest:2.0.0`.

---

## Türkçe

`rust-java-rest` için çalışma zamanı reflection kullanmayan sıfır ek yüklü bir Dependency Injection (DI) konteyneri sunar.

- **Annotation Tabanlı DI:** O(1) erişimli (~0,4 µs) `@Component`, `@Service`, `@Bean`, `@Autowired`, `@Primary`, `@Qualifier`.
- **Ölçülen Performans:** 100 bağlantıda 3.626 RPS (Spring Boot'a göre +%326), 26,81 ms gecikme (-%78) ve 27 MB (-%71) sağladı.
- **Sürüm Paketleri:** `com.reactor:rust-java-rest:2.0.0` ve `ghcr.io/esasmer-dou/rust-java-rest:2.0.0` (74 MB) olarak yayımlandı.

---

# 1.0.0

## English

Initial release of Rust-Java REST, pairing a Rust Hyper HTTP server with Java handlers for ultra-low latency and low memory.

- **Routing & Validation:** Adds `@RequestMapping`/`@GetMapping`, parameter binding, `ResponseEntity<T>`, `@Valid` checks.
- **Zero-Reflection JSON:** Compile-time DSL-JSON 2.0.2 achieves 3,257 RPS (2.8x vs Spring Boot), 33 ms, and 27 MB (-71%).
- **Release Artifacts:** Supports Linux/Windows x64 with Java 21+ and Maven 3.8+ via Maven and GHCR `1.0.0` packages.

---

## Türkçe

Rust Hyper HTTP sunucusunu Java handler'larıyla birleştirerek ultra düşük gecikme ve düşük bellek sunan ilk sürümdür.

- **Yönlendirme ve Doğrulama:** `@RequestMapping`/`@GetMapping`, parametre bağlama, `ResponseEntity<T>` ve `@Valid` eklendi.
- **Yansımasız JSON:** Derleme zamanı DSL-JSON 2.0.2 ile 3.257 RPS (Spring Boot'tan 2,8x), 33 ms gecikme ve 27 MB (-%71) sağlandı.
- **Sürüm Paketleri:** Linux/Windows x64'te Java 21+ ve Maven 3.8+ gerektirir; Maven ve GHCR `1.0.0` olarak yayımlandı.
