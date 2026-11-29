# Üretilmiş Dispatch

[English](generated-dispatch.md) | [Türkçe](generated-dispatch.tr.md)

İlk kez REST 4.8.0 ile yayımlanmıştır. Uygun annotation'lı handler'ların çağrılma
biçimini değiştirir; Java API'sini, istek sözleşmesini veya native ABI'yi değiştirmez.

## Derleme Zamanında Seçim

| Processor seçeneği | Davranış |
| --- | --- |
| Seçenek yok veya `-Areactor.codegen.dispatch=auto` | Varsayılan. Uygun metotlarda switch kullanır; diğerlerinde uyarı verip mevcut üretilmiş doğrudan çağrı adapter'ını korur. |
| `-Areactor.codegen.dispatch=switch` | Katı seçim. Desteklenmeyen metot veya tablo taşması derleme hatasıdır. |
| `-Areactor.codegen.dispatch=legacy` | Önceki üretilmiş route adapter'larını ve exception-handler lambda'larını korur. |

Diğer değerler derleme hatasıdır. Seçim her istekte değil, annotation processing
sırasında yapılır. Başlangıçta JVM property'si vermek derlenmiş sınıfları
değiştirmez. Mod değiştirirken temiz derleme gerekir.

## Uyumluluk Ve Sınırlar

Switch için kayıtlı component veya `@Bean` sahibi gerekir: public, somut ve
generic olmayan sınıf; public, static olmayan, generic olmayan metotlar ve dış
tipleri/generic argümanları dahil public erişilebilir parametre tipleri.
Normal parametrelerde desteklenen istek binding'lerinden tam biri bulunmalıdır.

Path, query ve header değerleri aynı adı kullansalar da birbirinden bağımsızdır.
`/orders/7?id=9` isteğinde `@PathVariable("id")`, `7`; `@RequestParam("id")`, `9`
değerini alır. Bu değerler eksik `@HeaderParam("id")` yerine geçmez. Zorunlu
parametre eksikse hata döner. Query için tanımlanan varsayılanın yerine path
değeri kullanılmaz. Header, `required = true` verilmedikçe isteğe bağlıdır.
Varsayılanı olmayan eksik String header, `null` olur. Aynı kurallar async ve
direct-buffer handler'larında da geçerlidir. Annotation veya handler imzasını
değiştirmeniz gerekmez.

`auto` modunda package-private sahipler, metotlar, parametre tipleri ve hata
handler'ları mevcut paket-yerel generated factory'lerini korur. Package-private
`@Bean` dönüş tipleri de buna dahildir. Kayıt, koşullar ve yaşam döngüsü taşınmaz;
aynı uygulamadaki uygun public metotlar yine switch kullanabilir. Kayıtsız
sahiplere veya önceden geçersiz imzalara yeni destek eklenmez. Uyarıları hata
sayan derlemelerde gerektiğinde açıkça `legacy` seçin.

Rotalarda parametre sayısı 0..8, her parametre sayısı için en fazla 256 switch
kaydı ve ayrı olarak en fazla 256 exception-handler metodu desteklenir. ID'ler ve
sıralama deterministiktir. `auto`, taşan kayıtları üretilmiş legacy çağrıda tutar;
katı `switch` reddeder. `legacy`, mevcut sekiz parametre sınırını kaldırmaz.
Bu sınırlar bağlantı veya eşzamanlılık sınırı değil, üretilen tablo sınırlarıdır.

Üretilen her `RouteN` adapter'ında switch ve doğrudan handler çağrısı `invokeN`
metodunun içindedir; başka dispatcher'a yönlendiren bir ara metot yoktur.
Özelleşmiş `invokeInt`, `invokeLong`, `invokeBoolean`, `invokeDouble` ve
`invokeShort` metotları da kendi switch'lerini içerir. Mevcut binding ve
direct-buffer/scalar yolları değişmez; `@DirectQueryInt` / `@DirectPathInt`
runtime-direct MethodHandle çağrıları da korunur. Adapter üretilmesi bu çağrıları
başka yola taşımaz. Framework buffer'ını ödünç alan async handler'lar desteklenmez.

## Eksik Değerler Ve Tipli Varsayılanlar

Güncel kaynakta derleyici, query, header ve cookie varsayılanlarını çok
parametreli ve async metotlarda da kontrol eder. Kontrol her HTTP isteğinde
değil, derleme sırasında yapılır. İsteğe bağlı primitive parametre için bir
varsayılan verin. Eksik değeri `null` olarak almak istiyorsanız boxed tip kullanın:

```java
@GetMapping("/orders")
public String orders(
        @RequestParam(value = "page", defaultValue = "1") int page,
        @HeaderParam("X-Tenant-Id") Long tenant,
        @CookieValue(value = "preview", defaultValue = "false") boolean preview) {
    return "page=" + page + ", tenant=" + tenant + ", preview=" + preview;
}
```

Hiç değer gönderilmezse örnek sırasıyla `1`, `null` ve `false` alır.
Primitive `int` için `required=false` yazıp varsayılan vermemek derleme hatasıdır.
Bu durumda `Integer` kullanın veya varsayılan ekleyin. Sayı sınırını aşan ya da
sayıya çevrilemeyen varsayılanlar da derleme hatasıdır. Boolean varsayılanı
`true` veya `false` olmalıdır. `double` varsayılanı sonlu sayı olmalıdır.
Kurallar hem `legacy` hem `switch` üretiminde geçerlidir. İstekte açıkça boş
veya hatalı sayı gönderilirse varsayılan kullanılmaz; metot çalışmadan 400 döner.

## Yalnız Gereken İstek Alanlarını Aktarma

Güncel kaynak, annotation'lı metodun kullandığı query ve header alanlarını JNI
geçişinden önce Rust'ta seçebilir. Değerleri Java bağlar ve doğrular. İş kodunuz
Java'da kalır. Yeni annotation, executor, istek önbelleği veya native ABI gerekmez.

Seçici aktarım **varsayılan olarak açıktır** (28.11.2026 eşli ölçüm: 16 bağlantıda
RPS +%2,3, 64 bağlantıda nötr, yanıtlar birebir aynı). Aynı kaynaktan derlenmiş Java ve
native runtime gerekir. Tam aktarıma dönmek için kapatıp yeniden başlatın:

```sh
java -Dreactor.rust.request-metadata.selective-enabled=false -jar application.jar
```

Aynı anahtarı `rust-spring.properties` içinde de kullanabilirsiniz. Ayar yalnız rota
kaydında okunur; her istekte property aranmaz.

Yukarıdaki `/orders` örneği `page`, `X-Tenant-Id` ve `Cookie` başlığını kullanır.
Metodun kullanmadığı düz query anahtarını veya başlığı Java String'ine kopyalamak
gerekmez. Cookie başlığı bütün olarak korunur; cookie değerleri yeniden yazılmaz.
Bu yol, istemcinin kullanılmayan büyük alanlar gönderdiği durumlar için uygundur.
Java payload'ını, değer dönüşümünü veya primitive boxing maliyetini kaldırmaz.

| Rota veya girdi | Davranış |
| --- | --- |
| Alanları belli annotation'lı metot | Tanımlanan query anahtarları ve başlıklar seçilir. |
| Request guard, ham handler veya tüm alanları kullanan eski handler | Mevcut API'nin ihtiyaç duyduğu alanlar tam aktarılır. Guard, metotta tanımlanmamış query ve başlıkları da okuyabilir. |
| Anahtarında yüzde kodlaması veya `+` olan query | Ham anahtar-değer çifti korunur. Çözümleme ve doğrulama Java'nın mevcut kurallarını kullanır. |
| Tekrarlanan anahtar, boş değer veya eksik zorunlu değer | Son query değerini kullanma ve HTTP 400 doğrulaması dahil mevcut kurallar korunur. |
| Eksik veya sınırı aşan başlangıç planı | İstek kırpılmaz; ilgili kaynağın alanları tam aktarılır. |

Seçim planı, rota kaydedilirken bir kez oluşturulur. Her kaynak için en fazla
64 alan adı ve toplam 8.192 byte alan adı tutulur. Bunlar HTTP istek boyutunu
değil, başlangıç planını sınırlar. Eski native dosya yeni Java ipuçlarını kullanmaz.
Yeni native dosya da eski rota tanımında ipucu yoksa tam aktarımı korur.
Yeni yolu denemek için aynı kaynaktan derlenmiş runtime gerekir. Bu önizleme için
paketlenmiş DLL/SO dosyaları ve yayımlanmış sürümler henüz güncellenmedi.

Bu adım yeni bir çoklu primitive slot ABI'si getirmez. Her iş yükünde RPS veya RSS
kazancı vaat etmez. Mevcut direct primitive yolları ve Java metot API'si korunur.

Belleği karşılaştırırken başlangıcı ve ısınmayı da ölçün. Yalnız kararlı trafik
değerine bakmayın. OpenJ9, sık çağrılan Java metodunu derlerken geçici native
bellek kullanabilir. Java'ya daha az veri aktarmak, tepe RSS'in de düşeceğini
garanti etmez. Tepe RSS ve p99'u birlikte kontrol edin. Kendi endpoint'inizde
gerileme varsa önizlemeyi kapalı tutun. Bu özellik için JIT'i kapatmanız gerekmez;
JIT'i kapatmak önerilmez.

## Maven Kullanımı

Platform parent'ı `reactor.codegen.dispatch` değerini varsayılan olarak `auto`
seçer ve annotation processor'a iletir. Uygulama dizininde bir mod seçin:

```sh
mvn -B -ntp -DskipTests -Dreactor.codegen.dispatch=auto clean package
mvn -B -ntp -DskipTests -Dreactor.codegen.dispatch=switch clean package
mvn -B -ntp -DskipTests -Dreactor.codegen.dispatch=legacy clean package
```

Uygulama veya profil compiler argümanı ekliyorsa parent seçeneklerini değiştirmek
yerine listeye ekleyin. Örneğin `maven-compiler-plugin` içinde:

```xml
<configuration>
  <compilerArgs combine.children="append">
    <arg>-parameters</arg>
  </compilerArgs>
</configuration>
```

`compilerArgs` tanımlayan her profilde aynı birleştirme kuralını uygulayın.
Platform parent'ı kullanılmıyorsa `-Areactor.codegen.dispatch=...` seçeneğini
mevcut compiler ayarınızdan iletin; tek başına Maven property'si processor
seçeneği değildir. Derleyicinin `Generated dispatch mode=...` notu switch/legacy
rota ve hata handler sayılarını gösterir. Gerçek çağrılar üretilen kaynakta görülür.

## Runtime Ve Doğrulama Kapsamı

OpenJ9 aynı önceden derlenmiş Java adapter'larını çalıştırır. Üretilmiş istek
yoluna reflection ile çağrı, dynamic proxy veya runtime yeniden derleme eklenmez.
Mevcut başlangıç incelemesi ve runtime-direct MethodHandle yolları kaldırılmaz.
Guard, async tamamlanma, status/header, yanıt sahipliği ve yaşam döngüsü mevcut
davranışını korur. Java API'leri ve REST29 / Dubbo7 / SpringDubbo3 / Redis6 /
Glowroot6 değişmez.

### Ölçülen Reader Kapsamı

2026-10-27 tarihinde `phase79-dc6e245883e69cefe9e6` kaynağı, tanımlanan
EmaTech/OpenJ9 reader matrisini geçti: beş taze süreç çifti, c64/c256 altında
small/raw/heavy altı hücre, gövdesi birebir doğrulanan 19.816.245 ısınma/ölçüm
yanıtı ve ayrıca 100 HTTP sözleşme kontrolü; hata sıfır. Gerçek cache-reader
detay, segment ve generated health rotaları ölçüldü; müşteri numarası binding'i
ve eksik müşteri için beklenen 404 de doğrulandı. HTTP, public ingress yerine
pod loopback kullandı. Eksik karşıt ölçüm sırası eklendikten sonra ilk başarısız
hücreler dahil beş çiftin tamamı korundu ve değerlendirmeye alındı.

İki kol da 1 CPU / 128 MiB, `0,3` affinity, kapalı L1, veritabanı olmadan
önceden doldurulmuş Redis ve her kol/hücre için 15 saniye ısınma / 8 saniye ölçüm
kullandı. **Yalnız benchmark reçetesi:** `cache-read` ve `cache-read-point`
admission kuyruk süresi iki kolda da 125 ms; eşzamanlılık sınırları aynı 64/128.
Üretim varsayılanları değiştirilmedi; sonuç, varsayılan 25 ms reçetesinin kabulü
değildir. Kabul, beş çiftin hücre bazlı eşlenmiş medyanlarıyla hesaplandı:
RPS >= 0,98, p99 <= 1,10, RSS/container farkı <= +3 MiB ve sıfır hata.

| Hücre | RPS oranı | p99 oranı | RSS farkı MiB | Container farkı MiB |
| --- | ---: | ---: | ---: | ---: |
| small c64 | 1,026040 | 1,027248 | -0,795 | -0,369 |
| small c256 | 1,036327 | 1,029094 | -0,801 | -0,428 |
| raw c64 | 0,998793 | 0,992910 | -0,598 | -0,223 |
| raw c256 | 0,991837 | 1,003699 | -0,703 | -0,277 |
| heavy c64 | 1,025231 | 0,991344 | -2,230 | -2,086 |
| heavy c256 | 0,989412 | 1,021405 | -0,488 | -0,910 |

Ayrı HotSpot kontrolünde aynı JVM'de önce 532.480 byte pozitif sayaç kalibrasyonu
yapıldı; ardından primitive invoker için iki modda da 100.000 çağrıda 0 byte
ölçüldü. OpenJ9 tahsisat metodunun abort sonucu PASS sayılmadı; bu kanıt, tam
HTTP isteğinin sıfır tahsisat yaptığı anlamına gelmez. Önceki FAIL kayıtları
korunur. Bu sınırlı sonuçlar evrensel hızlanma, consumer performansı, public ağ,
uzun süreli kararlılık, diğer platformlar veya tam üretim/yayım kabulü değildir.
Bu ölçüm kaydı kaynak-önizleme dönemine aittir. Özellik artık 4.8.0 ile
yayımlanmıştır; yayım yukarıdaki sınırlı ölçümü tam üretim veya kullanıcı kabulüne çevirmez.
