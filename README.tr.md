# Rust-Java REST

[English](README.md) | [Türkçe](README.tr.md)

[![Sürüm](https://img.shields.io/badge/release-4.21.0-blue.svg)](https://github.com/esasmer-dou/rust-java-rest/releases/tag/v4.21.0)
[![Java](https://img.shields.io/badge/Java-21-orange.svg)](https://adoptium.net/)
[![Native Motor](https://img.shields.io/badge/engine-Rust%20Hyper%20%2B%20JNI-green.svg)](https://github.com/esasmer-dou/rust-spring)
[![Lisans: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](https://opensource.org/licenses/MIT)

**Rust/Hyper native I/O katmanı üzerine kurulu, reflection kullanmayan hafif Java 21 REST framework'ü.**

Handler, servis ve iş mantığınızı alışkın olduğunuz sade Java koduyla yazın; TCP bağlantılarını, HTTP ayrıştırmayı, dosya akışını, WebSocket iletişimini ve bellek sınırlı backpressure yönetimini Rust tarafı JNI üzerinden üstlensin.

---

## Neden Rust-Java REST?

- **İş mantığı Java'da kalır:** Controller, servis, record, doğrulama, JDBC ve RPC çağrıları standart Java 21 olarak yazılır.
- **Ağ ve I/O Rust'ta çalışır:** Hyper/Tokio; soket yönetimini, HTTP çerçevelemeyi, multipart taramayı, dosya akışını ve tampon limitlerini yönetir.
- **Derleme zamanı kod üretimi:** Rotalar, DI bağlama, JSON codec'leri ve parametre çözümleme derleme sırasında üretilir — sıcak yolda classpath taraması veya reflection yoktur.
- **Varsayılan olarak düşük bellek:** Yerleşik çalışma profilleri (`micro-rest`, `low-rss`, `balanced-dubbo`, `throughput`) sayesinde `1 CPU / 128 MiB` konteynerlarda bile öngörülebilir RSS elde edilir.
- **Modüler Starter yapısı:** REST, WebSocket, Güvenlik (JWT), OpenAPI, Outbound HTTP, Tracing, Scheduler, Redis Cache ve Dubbo için ayrı starter'lar bulunur.

---

## Hızlı Başlangıç (5 Dakika)

### 1. GitHub Packages Erişimini Ayarlayın

`~/.m2/settings.xml` dosyanıza `read:packages` yetkili kişisel erişim anahtarınızı ekleyin:

```xml
<settings>
  <servers>
    <server>
      <id>github</id>
      <username>GITHUB_KULLANICI_ADINIZ</username>
      <password>${env.GITHUB_PACKAGES_TOKEN}</password>
    </server>
  </servers>
</settings>
```

### 2. `pom.xml` Dosyasını Oluşturun

`rust-java-platform-parent` kullanın ve yalnızca ihtiyacınız olan starter'ları ekleyin:

```xml
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>

  <parent>
    <groupId>com.reactor</groupId>
    <artifactId>rust-java-platform-parent</artifactId>
    <version>4.21.0</version>
  </parent>

  <groupId>com.example</groupId>
  <artifactId>hello-api</artifactId>
  <version>1.0.0</version>

  <repositories>
    <repository>
      <id>github</id>
      <url>https://maven.pkg.github.com/esasmer-dou/rust-java-rest</url>
    </repository>
  </repositories>

  <dependencies>
    <dependency>
      <groupId>com.reactor</groupId>
      <artifactId>rust-java-starter-rest</artifactId>
    </dependency>
  </dependencies>
</project>
```

> **Not:** Linux x64, Windows x64, Linux ARM64 ve macOS ARM64 native kütüphaneleri paketle birlikte gelir. Elle DLL/SO kurulumu gerekmez.

### 3. İlk Handler ve Başlatıcıyı Yazın

```java
package com.example;

import com.dslplatform.json.CompiledJson;
import com.reactor.rust.annotations.GetMapping;
import com.reactor.rust.annotations.PathVariable;
import com.reactor.rust.annotations.RestController;
import com.reactor.rust.app.RestApplication;

@CompiledJson
public record Greeting(long id, String message) {}

@RestController
public final class HelloHandler {

    @GetMapping("/api/hello/{id}")
    public Greeting hello(@PathVariable("id") long id) {
        return new Greeting(id, "Rust-Java REST'ten merhaba");
    }

    public static void main(String[] args) {
        RestApplication.run(HelloHandler.class);
    }
}
```

### 4. Derleyin ve Çalıştırın

```bash
mvn clean package
java -jar target/hello-api-1.0.0.jar
```

`curl` ile doğrulayın:

```bash
curl http://127.0.0.1:8080/api/hello/42
# {"id":42,"message":"Rust-Java REST'ten merhaba"}
```

---

## Temel Kullanım Örnekleri

### Hazır JSON Yanıtları (`RawResponse`)

Elinizde zaten UTF-8 JSON baytları varsa (örneğin cache'ten veya sabit yanıttan) `RawResponse.json(byte[])` kullanın:

```java
private static final byte[] OK = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);

@GetMapping(value = "/app/health", responseType = RawResponse.class)
public ResponseEntity<RawResponse> health() {
    return ResponseEntity.ok(RawResponse.json(OK));
}
```

### Asenkron Endpoint ve Anahtar Bazlı Kapasite Koruma (`@KeyAdmission`)

Alt servislere giden eşzamanlı çağrıları deklaratif `@KeyAdmission` ile sınırlandırın:

```java
@Bean
public LongKeyAdmission customerAdmission() {
    return new LongKeyAdmission(true, 1, 256);
}

@PostMapping("/customers/{customerId}/refresh")
@KeyAdmission(bean = "customerAdmission", key = "customerId")
public CompletionStage<ResponseEntity<RawResponse>> refresh(
        @PathVariable("customerId") long customerId) {
    return customerService.refreshAsync(customerId);
}
```

### Dosya Akışı ve Paketli Statik Dosyalar

```java
@GetMapping("/files/{name}")
public FileResponse download(@PathVariable("name") String name) {
    return FileResponse.of(Path.of("/data/files", name), "application/octet-stream");
}

@GetMapping("/assets/app.js")
public FileResponse asset() {
    return FileResponse.packagedAsset("static/app.js", "application/javascript");
}
```

---

## Tuning (Performans & Bellek Ayar) Rehberi

Ayar öncelik sırası açıktır:
1. JVM `-D` sistem özellikleri ve büyük harfli ortam değişkenleri (`ENV_VARS`) — en yüksek öncelik
2. Harici yapılandırma dosyası (`-Dreactor.config.file=/path/prod.properties`)
3. Classpath üzerindeki `src/main/resources/rust-spring.properties`
4. Seçili çalışma profili varsayılanları

### Hazır Çalışma Profilleri

`reactor.runtime.profile=<profil>` ile tabanı seçin, yalnızca ölçüm sonucuna göre tek tek ayar değiştirin:

| Profil | Hedef Kullanım | JNI Worker | Rust I/O Thread | Maks. Bağlantı | Yanıt Havuzu (S / M / L) |
| --- | --- | ---: | ---: | ---: | --- |
| `micro-rest` | `1 CPU / 128 MiB` REST servisleri | `1` | `1` | `512` | `8 / 2 / 0` |
| `micro-rest-plus` | `micro-rest` + yoğun direct/producer JSON rotaları | `1` | `1` | `512` | `8 / 2 / 0` |
| `micro-dubbo` | Düşük RSS'li REST + native Dubbo consumer | `1` | `1` | `512` | `8 / 2 / 0` |
| `low-rss` | Küçük çok çekirdekli (`2 CPU`) servisler | `2` | `2` | `1024` | `64 / 64 / 2` |
| `fast-start` | En hızlı soğuk açılış için `low-rss` | `2` | `2` | `1024` | `64 / 64 / 2` |
| `ready-low-latency` | Açılışta JSON ön ısıtmalı `low-rss` | `2` | `2` | `1024` | `64 / 64 / 2` |
| `balanced-dubbo` | Çok çekirdekli REST + yüksek eşzamanlı Dubbo (`tokio-demux`) | `16` | `2` | `1200` | `192 / 192 / 8` |
| `throughput` | Çok çekirdekli sunucularda maksimum RPS (HTTP/1 + HTTP/2) | otomatik (`0`) | otomatik (`0`) | `4096` | `512 / 512 / 32` |

### Reçete 1: Çok Düşük Bellekli Konteyner (`1 CPU / 128 MiB`)

`src/main/resources/rust-spring.properties`:

```properties
server.port=8080
reactor.runtime.profile=micro-rest
reactor.rust.http.max-inflight-body-bytes=4194304
reactor.rust.http.max-inflight-response-bytes=8388608
reactor.rust.async.max-inflight=64
reactor.rust.async.response-timeout-ms=1500
```

Önerilen OpenJ9 21 JVM bayrakları:

```bash
java -XX:-UseJITServer -XX:ActiveProcessorCount=1 -Xms16m -Xmx64m \
     -Xtune:virtualized -jar app.jar
```

### Reçete 2: Dengeli Üretim API'si (`2–4 CPU / 256–512 MiB`)

```properties
server.port=8080
reactor.runtime.profile=low-rss
reactor.rust.jni.workers=4
reactor.rust.runtime.worker-threads=2
reactor.rust.http.max-connections=2048
reactor.rust.async.max-inflight=256
reactor.rust.async.response-timeout-ms=2000
```

### Reçete 3: Yüksek Throughput / Büyük JSON Yanıtları (`4+ CPU`)

```properties
server.port=8080
reactor.runtime.profile=throughput
reactor.rust.response-pool.small-capacity=256
reactor.rust.response-pool.medium-capacity=256
reactor.rust.response-pool.large-capacity=16
reactor.rust.json.writer-retain-max-bytes=131072
```

### Üretim Açılış Kapıları (İsteğe Bağlı)

Üretimde reflection fallback olmamasını garanti etmek için şu açılış kontrollerini açabilirsiniz:

```properties
reactor.optimizer.fail-on-reflection-route-metadata=true
reactor.optimizer.fail-on-fallback=true
reactor.optimizer.fail-on-heavy-json-object-graph=true
```

> Seçici istek metadata aktarımı (`reactor.rust.request-metadata.selective-enabled`) `4.10.1` itibarıyla **varsayılan olarak açıktır**; handler'ın yalnızca tanımladığı query/header alanları aktarılır.

---

## Ekosistem ve Starter Modülleri (`4.21.0`)

| Starter / Kütüphane | Sürüm | Görevi |
| --- | --- | --- |
| `rust-java-starter-rest` | `4.21.0` | Çekirdek HTTP sunucusu, TLS 1.2/1.3 & mTLS, SSE akışı, YAML config, routing, JSON, DI |
| `rust-java-starter-security` | `4.21.0` | Native HS256 JWT, JCA RS256/ES256/Ed25519 ve dinamik JWKS rotasyonu |
| `rust-java-starter-http-client` | `4.21.0` | Sınırlı native outbound HTTP/1.1 istemcisi, circuit breaker ve OAuth2 M2M token |
| `rust-java-starter-kafka` | `4.21.0` | İzole saf Rust Kafka producer/consumer motoru (`librust_kafka`) |
| `rust-java-starter-amqp` | `4.21.0` | İzole saf Rust AMQP 0-9-1 RabbitMQ istemci motoru (`librust_amqp`) |
| `rust-java-starter-jobs` | `4.21.0` | İzole saf Rust kalıcı WAL/Cron/DLQ arka plan iş motoru (`librust_jobs`) |
| `rust-java-starter-otlp` | `4.21.0` | İzole saf Rust OTLP/HTTP trace ve metrik exporter'ı (`librust_otlp`) |
| `rust-java-jdbc` / `jdbc-codegen` | `4.21.0` | Explicit JDBC + derleme zamanı `@JdbcRepository` ve `@Transactional` |
| `rust-java-starter-websocket` | `4.21.0` | Sınırlı WebSocket aktarımı ve binary forwarding |
| `rust-java-starter-openapi` | `4.21.0` | Derleme zamanı OpenAPI üretimi |
| `rust-java-starter-tracing` | `4.21.0` | W3C trace yayılımı |
| `rust-java-starter-scheduler` | `4.21.0` | `@Scheduled(cron)` ve saat dilimi destekli sınırlı zamanlayıcı |
| `rust-java-starter-cache-reader` / `writer` | `4.21.0` (`cache 0.18.0`) | Native Redis CQRS okuyucu/yazıcı ([java-rust-cache](https://github.com/esasmer-dou/java-rust-cache)) |
| `rust-java-starter-dubbo` | `4.21.0` (`dubbo 0.18.0`) | Native Dubbo consumer ([java-rust-dubbo](https://github.com/esasmer-dou/java-rust-dubbo)) |
| `java-rust-dubbo-spring-boot-starter` | `0.17.0` | Spring Boot 3 için reflection-free Dubbo ([repo](https://github.com/esasmer-dou/java-rust-dubbo-spring-boot)) |
| `java-rust-glowroot-spring-boot-starter` | `0.12.0` | Düşük RSS'li Glowroot telemetri ([repo](https://github.com/esasmer-dou/java-rust-glowroot-agent)) |

---

## Gereksinimler

- **Java:** 21 LTS (Eclipse OpenJ9 / IBM Semeru veya HotSpot)
- **Maven:** 3.9+
- **Platformlar:** Linux x64 (GLIBC 2.17+), Linux ARM64, Windows x64, macOS Apple Silicon (ARM64)

## Dokümantasyon ve Örnek Projeler

- [Platform ve Starter Rehberi](platform/README.tr.md) · [Yapılandırma Referansı](docs/configuration.tr.md) · [Operasyon Rehberi](docs/operations.tr.md)
- [Gözlemlenebilirlik Paketi (Grafana, Alarmlar ve SRE Runbook)](ops/observability/RUNBOOK.tr.md) · [Stabilizasyon Politikası ve Pilot Rehberi](SUPPORT.tr.md)
- [Native Edge Cache ve Rate Limit](NATIVE_EDGE.tr.md) · [Native JWT Güvenliği](NATIVE_JWT.tr.md) · [Sorun Giderme](docs/troubleshooting.tr.md)
- [Sürüm Notları (v4.21.0)](docs/release-notes/v4.21.0.md) · [Spring Geçiş Araçları](ops/migration-skills/README.md) · [Değişiklik Kaydı](CHANGELOG.md)
- **Çalışır Örnek Projeler:** [Cache Reader](https://github.com/esasmer-dou/rest-sample-cache-reader) · [Cache Writer](https://github.com/esasmer-dou/rest-sample-cache-writer) · [Dubbo Consumer](https://github.com/esasmer-dou/rest-sample-dubbo-consumer) · [Dubbo Provider](https://github.com/esasmer-dou/rest-sample-dubbo-provider)
