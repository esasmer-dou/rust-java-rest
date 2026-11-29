# Rust-Java Platform

[English](README.md) | [Türkçe](README.tr.md)

Platform modülleri tüm Rust-Java servisleri için tek ve hizalı bir Maven kurulumu sunar (`4.10.1`, `java-rust-cache:0.10.0` ve `java-rust-dubbo:0.10.0` ile uyumlu).

---

## Hızlı Kurulum

Yeni servisler için `rust-java-platform-parent` kullanın ve yalnızca o sürecin ihtiyaç duyduğu starter'ları ekleyin:

```xml
<parent>
  <groupId>com.reactor</groupId>
  <artifactId>rust-java-platform-parent</artifactId>
  <version>4.10.1</version>
</parent>

<artifactId>customer-api</artifactId>

<dependencies>
  <dependency>
    <groupId>com.reactor</groupId>
    <artifactId>rust-java-starter-rest</artifactId>
  </dependency>
</dependencies>
```

Paketleme öncesi üretilen metadata ve native ABI uyumunu doğrulayın:

```bash
mvn clean verify
```

---

## Starter Seçimi

Classpath ve RSS boyutunu küçük tutmak için yalnızca kullandığınız starter'ları ekleyin:

| Starter | Sağladığı Yetenek |
| --- | --- |
| `rust-java-starter-rest` | Rust HTTP sunucusu + Java REST API |
| `rust-java-starter-security` | Native HS256 JWT + JCA RS256/ES256/Ed25519 ([rehber](starter-security/README.tr.md)) |
| `rust-java-starter-http-client` | Sınırlı native HTTP/1.1 istemcisi + circuit breaker ([rehber](starter-http-client/README.tr.md)) |
| `rust-java-starter-websocket` | Sınırlı WebSocket aktarımı |
| `rust-java-starter-openapi` | Derleme zamanı OpenAPI üretimi |
| `rust-java-starter-tracing` | W3C trace yayılımı ([rehber](starter-tracing/README.tr.md)) |
| `rust-java-starter-scheduler` | Sınırlı zamanlanmış görevler |
| `rust-java-starter-dubbo` | REST + native Dubbo consumer (`0.10.0`) |
| `rust-java-starter-cache-reader` | REST + salt-okunur native Redis istemcisi (`0.10.0`) |
| `rust-java-starter-cache-writer` | Yalnız-yazma native Redis istemcisi (`0.10.0`, REST sunucusu içermez) |
| `rust-java-starter-test` | Test yardımcıları (`<scope>test</scope>`) |

---

## Parent mı, BOM mu?

| Seçenek | Ne Zaman Kullanılır? |
| --- | --- |
| `rust-java-platform-parent` | Yeni servisler için önerilir — Java 21, sürümler, annotation processor'lar ve doğrulama kapılarını otomatik ayarlar. |
| `rust-java-platform-bom` | Mevcut kurumsal parent POM değiştirilemiyorsa kullanılır — yalnızca bağımlılık sürümlerini hizalar. |

## Derleme Zamanı Kapıları

Parent, annotation processor'ları yalnızca derleme yolunda tutar (çalışma zamanına paketlemez) ve `rust-java-maven-plugin` görevlerini bağlar:

- `reactor:doctor` — sık yapılan bağımlılık ve yapılandırma hatalarını yakalar.
- `reactor:verify-aot` — üretilen başlangıç ve rota indekslerini doğrular.
- `reactor:verify-native-abi` — paketleme öncesi Java ve native ABI uyumunu kontrol eder.

Ayrıca bkz: [AppCDS rehberi](maven-plugin/README-appcds.tr.md) · [Ana README](../README.tr.md)
