# EmaTech Performans Testleri İçin JITServer

[English](README.md) | [Turkish](README.tr.md)

17 Kasım 2026 tarihli güncel kararla testler **JITServer olmadan, normal JVM JIT'iyle** çalışır.
Varsayılan istemci modu `local` olur. Sunucu Deployment'ı sıfır replikada tutulur.
JIT derlemesi kapatılmaz. `-Xnojit` veya `-Xint` eklemeyin.
A/B'nin iki kolu da normal JIT kullanır. Önceki uzak JIT sonuçları ayrı seridir.

Bu dosyalar isteğe bağlı **test altyapısını** korur. Uygulama bağımlılığı değildir.
OpenJ9 derleme işini ayrı poda taşır. İş mantığı Java'da kalır. K-001: Ana köprü JNI'dır.
JITServer bir Rust bileşeni değildir. OpenJ9'un uzak derleme servisidir.
Üretim uygulamalarının varsayılanları değişmez. Bu servise bağımlı hâle gelmezler.

## Kurun veya Kontrol Edin

```powershell
./scripts/performance/Install-EmaTechJitServer.ps1
./scripts/performance/Install-EmaTechJitServer.ps1 -VerifyOnly
```

Betik yalnız `rust-wp-20261030` içindeki kendi kaynaklarını değiştirir.
Namespace kimliğini kontrol eder. Diğer uygulamalara veya düğüm ayarlarına dokunmaz.
Varsayılan kurulum sunucuyu kapalı tutar ve ortak istemci başlatıcısını günceller.
Uzak derlemeye dönmek için yeniden açık karar ve ardından `-Mode remote-strict` gerekir.
Aşağıdaki bağlantı ve ayrı sunucu ölçümü açıklamaları yalnız bu isteğe bağlı mod içindir.

| Ayar | Değer | Amacı |
| --- | --- | --- |
| Adres | `perf-jitserver.rust-wp-20261030.svc.cluster.local:38400` | Yalnız küme içinden erişim |
| Ölçümler | Aynı servis, `38401` portu, `/metrics` yolu | Sunucunun maliyetini ayrıca görmek |
| Sunucu düğümü | `ema-k8s-worker-02` | worker-03 üzerindeki test uygulamasından ayrı tutmak |
| Sunucu bütçesi | İstek `100m / 128Mi`; sınır `1 CPU / 768Mi` | Kaynak kullanımını sınırlamak |
| JDK imajı | `deployment.yaml` içinde digest ile sabit | İstemci de aynı imajı kullanmalı |
| AOT önbelleği | İki tarafta kapalı | Test kolları arasında önbellek avantajını önlemek |
| Kopan istemci oturumu | 5 dakika; bellek baskısında 1 dakika | Kullanılmayan oturumları temizlemek |

CPU tek başına bu teste ayrılmaz. Sunucu tek replikadır. Yeniden başlarsa devam eden test
geçersiz olur. Bu kurulum üretim için yüksek erişilebilirlik tasarımı değildir.
Diskte kalıcı derleme önbelleği tutulmaz. NetworkPolicy, aynı namespace içindeki etiketli
istemcilere izin verir. Kuralların uygulanması kümenin ağ eklentisine bağlıdır.
Bu şifresiz test servisini küme dışına açmayın.

## Test Uygulamasını Bağlayın

Deployment ile aynı sabit imajı kullanın. Poda `reactor.dev/jitserver-client: "true"`
etiketini ekleyin. `JITSERVER_MODE`, `JITSERVER_ADDRESS` ve `JITSERVER_PORT`
değişkenlerini `perf-jitserver-client` ConfigMap'inden ayrı `configMapKeyRef` alanlarıyla alın.
`envFrom` kullanmayın; aynı ConfigMap başlatıcı dosyasını da içerir.
Aynı ConfigMap'i `/opt/perf-jitserver` dizinine salt okunur bağlayın.

```bash
bash /opt/perf-jitserver/run-java.sh -Xms16m -Xmx96m -Xss256k \
  -XX:ActiveProcessorCount=1 -cp /app/classes:/app/lib/* com.example.Application
```

Argümanları dizi olarak aktarın. `eval` kullanmayın. Başlatmadan önce `JAVA_TOOL_OPTIONS`,
`JDK_JAVA_OPTIONS` ve `_JAVA_OPTIONS` değişkenlerini temizleyin. JVM ayarlarını açıkça verin.
Varsayılan `local` modu `-XX:-UseJITServer` ekler. Normal JVM JIT derlemesi çalışır.
İsteğe bağlı `remote-strict` modu JITServer'ı zorunlu tutar. Yerel eşzamanlı derlemeyi kapatır.
`RequireJITServer` yalnız test içindir. Üretim ayarlarına doğrudan kopyalamayın.
`local-calibration`, eski başlatıcılarla uyum için yerel JIT modunun diğer adıdır.

## Sonuçları Nasıl Okuyacağız?

Eski ve yeni kod aynı başlatıcıyı, JDK'yı ve önbellek ayarını kullanır.
Kaynak ve native dosya hash'lerini kaydedin. Sunucu pod kimliğini, yeniden başlama sayısını,
istemci komutunu, bağlantı loglarını ve sunucunun sunduğu ölçümleri saklayın.
Portun açık olması yetmez. Uzak derlemenin gerçekleştiği doğrulanmalıdır.
Bu JDK sürümü bağlantı, etkin thread, CPU ve kullanılabilir bellek ölçümleri sunar.
Ayrı bir derleme sayacı sunmaz. Bu nedenle sıkı istemci modu, çalışan uygulama ve
istemci/sunucu bağlantı logları birlikte kontrol edilir.
Sunucu yeniden başlarsa veya imaj değişirse karşılaştırmayı tekrarlayın.
Eski yerel JIT sonucu ile yeni uzak JIT sonucunu doğrudan ürün kazancı diye sunmayın.
Ölçüm betiğini `-Phase after` ve `-Phase idle` ile de çalıştırın. Betik smaps, container
belleği/CPU, sayaçlar, loglar ve istemci ayarlarını kaydeder. Çekirdekte `memory.peak`
yoksa sıfır yazmaz; kullanılamadığını belirtir. Başlangıç/bitiş kaydı, aralıktaki tepeyi ölçmez.
Başlatıcının 18 sözleşme kontrolü `test-launcher.sh` içindedir. Bu testleri EmaTech'te çalıştırın.

| Ölçüm | Anlamı |
| --- | --- |
| Uygulama RSS / anon / tepe bellek | İstemci JVM ve Rust belleği |
| JITServer RSS / container belleği / CPU | Ayrı poda taşınan derleme maliyeti |
| Toplam container belleği | Gerçek dağıtım maliyeti; diğer container'ları da ayrıca ekleyin |
| Başarılı 200 RPS, p99 ve hata | Derleme ağı etkisi dâhil uygulama performansı |

Bu kurulum toplam küme belleğinin mutlaka azalacağı anlamına gelmez.
Tek küçük uygulama için ayrı JITServer toplam maliyeti artırabilir.
Birden fazla istemci aynı sunucuyu paylaşınca maliyet bölüşülür.
İstemcide derlenmiş kod, Java heap'i ve GC yine bulunur.

## Java ve Rust Görevleri

Doğrulama, iş kararı, transaction ve açık DTO dönüşümleri Java'da kalır.
Sınırlı I/O, istek eşleme, tampon sahipliği, byte taşıma, geri basınç ve uygun açık
serileştirme planları Rust'ta çalışır. JNI geçişlerini toplu çağrı ve sahipli native
taşıyıcılarla azaltırız. FFM'e geçmeyiz. İş kurallarını Rust'a taşımayız.
Önceki başarısız optimizasyon adaylarını bu kurulumla varsayılan yapmayız.

Kaynaklar: OpenJ9 [JITServer](https://eclipse-openj9.github.io/openj9-docs/jitserver/),
[ayar rehberi](https://eclipse.dev/openj9/docs/jitserver_tuning/),
[yalnız test için RequireJITServer](https://eclipse.dev/openj9/docs/xxrequirejitserver/).
