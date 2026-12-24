# Reactor Platform Gözlemlenebilirlik ve SRE Runbook

[English](RUNBOOK.md) | [Türkçe](RUNBOOK.tr.md)

`4.17.x / 0.17.x / 0.16.x / 0.11.x` stabilizasyon hattı için içe aktarmaya hazır Grafana panoları ve Prometheus alarm kuralları.

## 2 Dakikada Kurulum

1. **Prometheus scrape:** `rust-java-rest` servislerinden `/metrics`, Spring Boot Dubbo servislerinden `/actuator/prometheus` uç noktasını toplayın (`micrometer-registry-prometheus` classpath'teyken otomatik açılır).
2. **Prometheus alarmları:** `prometheus/reactor-alerts.yml` dosyasını Prometheus `rule_files` veya Kubernetes `PrometheusRule` kaynağınıza ekleyin.
3. **Grafana panoları:** `grafana/` altındaki iki JSON dosyasını Grafana'ya import edin:
   - `grafana/reactor-platform-overview.json` — HTTP, JNI kuyrukları, native havuzlar, JVM GC, Redis, Plain Dubbo, Edge-JWT ve WebSocket.
   - `grafana/reactor-dubbo-spring-boot.json` — Spring Boot Dubbo Micrometer `MeterBinder` metrikleri (41 seri).
4. **Glowroot / JMX:** Native RSS, havuz belleği, JNI kuyruk derinliği ve JNI panic sayaçları için `com.reactor.glowroot:type=NativeRuntime` MBean'ini izleyin.

---

## Alarm Müdahale Rehberi

### 1. JNI Panic veya Geçersiz Argüman Alarmları
- **Alarmlar:** `ReactorNativeJniPanicDetected`, `ReactorDubboJniPanicDetected`, `ReactorNativeJniInvalidArgsSpike`
- **Adımlar:**
  1. Container `stderr` loglarında `[RUST][JNI] caught panic at FFI boundary: ...` satırını inceleyin.
  2. `GET /diagnostics/memory` çıktısını alıp hata veren rota veya servis metoduyla eşleştirin.
  3. Sorunlu girdi kalıbını (hassas veriden arındırarak) `rust-spring/src/parser_fuzz_tests.rs` veya `rust-dubbo-core/tests/parser_fuzz_corpus.rs` test korpusuna ekleyin.

### 2. HTTP 5xx veya `p99.9` Kuyruk Gecikmesi İhlali
- **Alarmlar:** `ReactorHttp5xxErrorRatioHigh`, `ReactorHttpP999LatencyHigh`
- **Adımlar:**
  1. `reactor_native_jni_queue_duration_p999_us` (kuyruk beklemesi) ile `reactor_native_http_request_duration_p999_us` (uçtan uca) değerlerini karşılaştırın.
  2. Kuyruk gecikmesi yüksekse JNI worker doluluğunu ve bloklayan Java handler'larını (SQL / giden HTTP) kontrol edin.
  3. Kuyruk gecikmesi düşükse downstream servisleri (Redis, Dubbo, JDBC) veya JVM GC duraklamalarını inceleyin.

### 3. JNI Kuyruk veya Havuz Doygunluğu
- **Alarmlar:** `ReactorJniQueueSaturationHigh`
- **Adımlar:**
  1. `reactor_native_jni_workers` değerini pod CPU limiti (`-XX:ActiveProcessorCount`) ile doğrulayın.
  2. Hangi rotanın worker'ları doldurduğunu görmek için `reactor_native_route_admission_rejected_route_total` metriğine bakın.
  3. Yatay ölçekleme yapın veya yavaş uç noktaları rota admission limitleriyle izole edin.

### 4. JVM GC Duraklaması veya Bellek Kayması
- **Alarmlar:** `ReactorJvmGcPauseBudgetExceeded`
- **Adımlar:**
  1. `GET /diagnostics/memory` üzerinden `gc`, `jvm_buffer_pool_used_bytes` ve native staging/cache baytlarını karşılaştırın.
  2. OpenJ9 üretim parametrelerinin (`-XX:-UseJITServer`, sınırlı `-Xmx`, `-Xgc:threads`) korunduğunu doğrulayın.
  3. Sıcak yolda istenmeyen yeni allocation olup olmadığını 5 kütüphanelik `bytes/req` bütçe kapısıyla kontrol edin.

### 5. Redis veya Dubbo Aktarım Backpressure
- **Alarmlar:** `ReactorRedisPoolExhausted`, `ReactorPlainDubboPoolExhausted`, `ReactorDubboSpringBootWireBudgetHigh`, `ReactorDubboSpringBootTimeoutSpike`
- **Adımlar:**
  1. Downstream Redis / Dubbo provider sağlığını ve ağ erişimini doğrulayın.
  2. `reactor_dubbo_native_provider_wire_bytes_used` / `limit` oranını ve `reactor_dubbo_native_provider_lane_rejected_total` sayacını inceleyin.
  3. Bağlantı havuzu, lane eşzamanlılığı veya wire bütçesini yalnızca downstream kapasiteyi doğruladıktan sonra artırın.

---

## Hızlı Geri Alma (Rollback) Kontrol Listesi

Tüm 5 JNI ABI sözleşmesi (`REST 29`, `Dubbo 7`, `Spring Dubbo 3`, `Redis 6`, `Glowroot 6`) `4.17.x` hattında geriye dönük uyumludur:
1. `pom.xml` içindeki BOM/parent sürüm özelliğini önceki doğrulanmış sürüme çekip yeniden dağıtın.
2. `/metrics` uç noktasının HTTP 200 döndüğünü ve `reactor_native_jni_panics_caught_total == 0` olduğunu doğrulayın.
