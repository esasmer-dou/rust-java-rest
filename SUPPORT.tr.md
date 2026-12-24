# Stabilizasyon Politikası, Destek ve Pilot Geçiş Rehberi

[English](SUPPORT.md) | [Türkçe](SUPPORT.tr.md)

## Sürüm Tabanı ve Stabilizasyon Politikası

**`4.17.x` / `0.17.x` / `0.16.x` / `0.11.x`** sürüm treni, tüm Reactor Rust-Java ekosistemi için **Üretim Stabilizasyon Tabanıdır**:

| Bileşen | Stabilizasyon Hattı | Native JNI ABI | Sürüm Ritmi |
| --- | --- | ---: | --- |
| `rust-spring` / `rust-java-rest` (19 paket) | `4.17.x` | REST `29` | Yama sürümleri (`4.17.x`) |
| `java-rust-cache` | `0.17.x` | Redis `6` | Yama sürümleri (`0.17.x`) |
| `java-rust-dubbo` (3 paket) | `0.17.x` | Dubbo `7` | Yama sürümleri (`0.17.x`) |
| `java-rust-dubbo-spring-boot` (11 paket) | `0.16.x` | Spring Dubbo `3` | Yama sürümleri (`0.16.x`) |
| `java-rust-glowroot-agent` (12 paket) | `0.11.x` | Glowroot `6` | Yama sürümleri (`0.11.x`) |

### Mühendislik Dondurma ve Uyumluluk Garantileri
- `4.17.x` hattında **ek performans mikro-optimizasyonları dondurulmuştur**; yeni değişiklikler yalnızca saha telemetrisi, güvenlik sertleştirmesi ve hata düzeltmeleriyle alınır.
- Aynı minor hat içinde **sıfır kırıcı Java API veya ABI değişikliği** garantilenir. JNI kalıcı birincil köprü olarak korunur.
- Her sürüm derleme zamanı zero-panic lint'lerinden (`unwrap_used`, `expect_used`, `panic`), parser fuzz korpusundan, 5 Java kütüphanesinin `bytes/req` allocation kapılarından ve 46 paketlik boş `~/.m2` `Test-EcosystemReleaseGate.ps1` doğrulamasından geçer.

---

## Pilot Servis Geçiş Kontrol Listesi

Bir pilot servisi `4.17.0` hattına alırken şu 5 adımı izleyin:

1. **Hizalı sürümleri sabitleyin:** `rust-java-platform-parent` / `rust-java-platform-bom` sürümünü `4.17.0` yapın (`java-rust-cache` `0.17.0`, `java-rust-dubbo` `0.17.0`, `java-rust-dubbo-spring-boot` `0.16.0`, `java-rust-glowroot-agent` `0.11.0`).
2. **OpenJ9 21 container parametrelerini uygulayın:** `-XX:-UseJITServer`, cgroup bütçesine uygun `-Xmx` ve pod CPU limitiyle hizalı `-XX:ActiveProcessorCount` kullanın.
3. **Gözlemlenebilirlik paketini içe aktarın:** [ops/observability/grafana/](ops/observability/grafana/) panolarını ve [ops/observability/prometheus/reactor-alerts.yml](ops/observability/prometheus/reactor-alerts.yml) alarmlarını yükleyip [ops/observability/RUNBOOK.tr.md](ops/observability/RUNBOOK.tr.md) rehberini ekiple paylaşın.
4. **Trafik açmadan önce temel kontrolleri doğrulayın:**
   - `GET /metrics` çıktısı strict OpenMetrics 0.0.4 ile hatasız okunuyor.
   - `GET /diagnostics/memory` çıktısı `gc` ve native havuz sınırlarını beklenen değerlerde gösteriyor.
   - `reactor_native_jni_panics_caught_total == 0` ve `reactor_dubbo_native_jni_panics_caught_total == 0`.
   - Glowroot Agent kullanılıyorsa `com.reactor.glowroot:type=NativeRuntime` JMX MBean'i görünür durumda.
5. **Kademeli trafik geçişi (Canary):** `%10 → %50 → %100` trafik artışı boyunca `p99.9`, GC süre payı (`<= %5`) ve native havuz doluluğunu (`< %85`) izleyin.
