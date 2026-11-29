# Native Paket Uyumluluğu

[English](native-availability.md) | [Turkish](native-availability.tr.md)

## Hangi Dosyayı Kullanmalıyım?

REST 4.8.0 ve cache 0.9.0, aynı temiz kaynak sürümünden derlenmiş native dosyalar içerir.
Kaynak: `3418671b5010afb5dc049897f2a7287dc6a58daf`; derleme: `40834723168`.

| Platform | Paket içindeki dosya | Doğrulama sınırı |
| --- | --- | --- |
| Linux x64 | SO; GLIBC 2.17 ve sonrası | Çalışma testleri EmaTech'te yapılır |
| Windows x64 | DLL; Visual Studio gerektirmeyen çapraz derleme | Bu yayında yeni Windows çalışma testi yok |
| Linux ARM64 | SO; GLIBC 2.17 ve sonrası | Temiz derleme; ARM çalışma testi yok |
| macOS ARM64 | dylib; macOS 11 ve sonrası | Temiz derleme; ARM çalışma testi yok |

Yayımlanmış 4.8.0 bu ARM64 binary'lerini içerir; ancak eski platform sidecar'ları
nedeniyle provenance kontrolü dosyaları reddeder. Yeni
4.8.1 yaması yalnız metadata'yı düzeltir; binary'leri yeniden derlemez ve ARM çalışma
kanıtı eklemez (`runtime.verified=false`). [4.8.1 notlarına](release-notes/v4.8.1.tr.md) bakın.


Bağımsız agent paketi yalnız Linux x64 ve Windows x64 içerir. REST/cache ile kullanıldığında eşleşen runtime içindeki exporter kullanılır; ikinci bir motor açılmaz.

Normal runtime; WebSocket, Dubbo, Redis, Glowroot, edge cache, JWT, dış HTTP ve shared slab desteğiyle derlenir.
Özelliğin dosyada bulunması onu etkinleştirmez. Java iş kuralları değişmez.
Sözleşmeler REST 29, Dubbo 7, Redis 6 ve Glowroot 6 olarak kalır. Ayrı Spring Dubbo sözleşmesi 3'tür.

OpenJ9 için varsayılan yol JNI'dır. FFM ayrı, isteğe bağlı HotSpot Java 21 modülüdür.
FFM dosyasını varsayılan native dosyanın yerine koymayın.

## REST + Redis Adayı

Kaynak kodda, açık seçimle derlenen bir `rest-redis` adayı da vardır. Bu aday
REST ve Redis JNI desteğini korur. Dubbo, Glowroot, WebSocket, dış HTTP,
shared-slab, edge cache ve edge JWT desteğini içermez. Yalnız bu ek özelliklere ihtiyaç duymayan
uygulamalar için düşünün. Normal runtime'ın yerine kendiliğinden geçmez.
ABI numarası tek başına hangi özelliklerin bulunduğunu göstermez.

Maven Doctor ve ABI kontrolleri, classifier ile manifest bilgisini birlikte
doğrular. Native derleme, dosyayı yüklemeden gerekli ve bulunmaması gereken JNI
export'larını denetler. Bu kontroller dört platformda çalışma veya daha düşük
RSS kanıtı değildir. Normal tam paket varsayılan kalır; aday ayrıca seçilir.
Tam native dosyayı yalnız adını değiştirerek `rest-redis` yapmayın.

Örneğin yalnız HTTP sunan ve Redis'ten okuyan bir uygulama bu adayı deneyebilir.
Dubbo consumer veya Glowroot exporter kullanan uygulama normal paketi kullanmaya
devam etmelidir.

### İki Maven Classifier'ını Birlikte Seçin

Aşağıdaki REST `4.8.2` ve cache `0.9.2`, kaynak ağaçtaki sürümlerdir; yeni
yayımlanmış sürüm duyurusu değildir. Doğrulanmış dağıtımla paketlenen eşleşen aday
JAR'ları kullanın. Cache-reader starter kullanan uygulamada mevcut starter bağımlılığını
düzenleyip iki classifier bağımlılığını ekleyin; ikinci bir starter eklemeyin:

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

Doğrudan normal runtime bağımlılıklarını kaldırın; diğer transitif yollardan
gelenleri de dışlayın. Classifier'sız veya `core-runtime` full JAR'larını
`rest-redis` ile karıştırmayın. Platform parent/compiler ayarını koruyun: REST ve
cache `codegen` classifier'ları yalnız `annotationProcessorPaths` üzerinde kalır,
runtime classpath'e eklenmez. Processor classifier'ını `rest-redis` yapmayın.

Kütüphanenin `native-rest-redis` üretici profili aday JAR'ı ek artifact olarak
üretir; uygulamanın bağımlılığını seçmez. `reactor.native.rest-redis.dir` için
doğrulanmış dağıtımın mutlak yolunu kullanın: REST için `rest/native`, cache
için `cache/native`.

Eşleşen aday JAR'ları denerken kullanılacak yetenekleri başlangıçta belirtin:

```sh
java -Dreactor.native.capabilities=http,redis -jar application.jar
```

Bu özellik Maven artifact'ini veya classifier'ını seçmez; başlangıçtaki yetenek
seçimini belirler. Normal native dosyayı küçültmez, JAR'ları değiştirmez ve Redis
bağlantısını ayarlamaz. Otomatik ek yetenek seçiminin
yerine geçer. Bu adayla Glowroot kapalı kalmalıdır. Glowroot'u açmak için o desteği
içeren dosya gerekir. İstenen yetenek dosyada yoksa başlangıç açık bir hatayla
durur. Sistem sessizce başka bir dosyaya geçmez.

### Doğrulanmış Kanıt ve Sınırlar

16 Kasım 2026 tarihli temiz Native Build CI çalışması `43840542141`,
`0fa06147cdf488025f2be320f2714ecdca5bf04d` revision'ında dört çapraz derlemeyi
`compile_only=true` ile geçti: Linux x64, Linux ARM64, Windows x64 ve macOS ARM64. Yalnız derleme
(compile-only) kanıtı olan `rest-redis-distribution`, ayrı `rest/native` ve
`cache/native` dizinlerini içerir. Linux adaylarında GLIBC alt sınırı `2.17` kalır.

Gerçek Maven classifier kapısı da geçti: Maven'in çözdüğü REST ve cache
`rest-redis` JAR'larının ikisinde de dört platformun paket provenance kontrolleri
geçti. Bu, paketleme ve bağımlılık çözümleme kanıtıdır; dört platform runtime
kabulü değildir. Üretici metadata'sı `runtime.verified=false` olarak kalır.

Runtime kanıtı yalnız Linux x64 içindir: yeni dar ve tam native dosyalar gerçek
JAR'lardan yüklendi, REST ve cache tarafından ortak kullanıldı. Export kontrolü
Redis pinli yanıt, ertelenmiş yanıt ve kilit yenilemeyi de kapsar. Windows veya
ARM64 runtime kabulü, yeni release ya da yeni sürümlerin yayımlandığı iddia edilmez.
Linux x64 sample/Redis A/B testi üç çiftle tamamlandı. Yük RSS'i 5,46-10,23 MiB
azaldı. Tüm bellek ve p99 sınırları geçti. Ancak 12 RPS karşılaştırmasının 6'sı
0,98x alt sınırını geçemedi. Bu nedenle toplam performans kabulü açık kaldı.
Tam paket varsayılan kalır. Sonuç yalnız ölçülen iş yükü içindir; genel hız
garantisi veya dört platformda çalışma onayı değildir.

## Başlangıç Kontrolleri

Yükleyici önce seçilen dosyanın kendi JAR'ındaki platform kaydını okur.
Bu kayıt yoksa aynı JAR'ın kök kaydına bakar. Geçersiz kayıt, hash veya ABI eşleşmezse başlangıç durur.
REST kaynak sürümü de doğrulanır. Kontroller başlangıçta yapılır; her istekte tekrarlanmaz.
Eski DLL/SO ile yeni JAR'ı karıştırmayın. Derleme kanıtı tüm platformlarda performans garantisi değildir.

## ARM64 Çalışmasını EmaTech'te Doğrulayın

Gerçek ARM64 donanımı kullanın. Çapraz derleme veya QEMU duman testi, üretim çalışma kanıtı değildir.
`rust-spring` içindeki `arm64-runtime-qualification.yml` iş akışı, EmaTech üzerinde
`ARM64` ve `native-hardware` etiketlerini taşıyan bir doğrulama makinesi gerektirir.

Operatör önce incelenmiş `plan.json` dosyasını `ARM64_QUALIFICATION_PLAN_ROOT` altına yerleştirir.
Plan; gerçek binary dosyalarını, hash değerlerini, mevcut doğrulayıcı komutlarını ve karşılaştırmalı ölçümleri tanımlar.
Bu makinedeki `rust-spring` dizininden çalıştırın:

```sh
python3 scripts/qualify-arm64-runtime.py --platform linux-aarch64 \
  --plan-root /opt/ematech/arm64 --plan plan.json --output /tmp/arm64-proof
```

Gerçek macOS ARM64 makinesinde `--platform osx-aarch64` kullanın. Rapor, kullanılan JVM'i ayrıca kaydeder.
Bu sonuç OpenJ9 üretim kanıtı sayılmaz. Doğrulama; paket kaynağını, beş ABI sözleşmesini,
edge özelliklerini, HTTPS'i, slab güvenliğini ve kaynak tüketimindeki değişimi kapsar. Eksik kanıt varsa işlem geçmez.
Betik platform kayıtlarını değiştirmez ve `runtime.verified=true` yazmaz. Bu değişiklik için tam rapor ayrıca incelenir.
