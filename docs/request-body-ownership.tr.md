# İstek Gövdesinin Sahipliği

[English](request-body-ownership.md) | [Turkish](request-body-ownership.tr.md)

K-001: JNI. REST ABI 29 değişmez. Bu rehber mevcut kaynak geliştirmesini anlatır.
Async native gövdeyi ödünç tutan yeni bir lease mekanizması eklenmemiştir.

## Hangi Tipi Seçmeliyim?

| Handler girdisi | Gövde nerede kalır? | Ne zaman seçilir? |
| --- | --- | --- |
| Senkron `ByteBuffer` | Native bellekte, yalnız çağrı boyunca ödünç. Salt okunurdur. | Veriyi aynı çağrıda okuyup bitirecekseniz. |
| `byte[]` | Java sahipli tek kopya. | Gövdeyi saklayacaksanız veya başka işe aktaracaksanız. |
| Record DTO | Mevcut DSL-JSON yolu ile Java nesnesine çevrilir. | Alan doğrulaması ve iş mantığı gerekiyorsa. |
| Varsayılan `CompletionStage` handler | JNI worker önce Java `byte[]` oluşturur. `ByteBuffer` bu diziyi ek payload kopyası olmadan sarar. | İş başka bir callback'te tamamlanacaksa. |

Senkron native `ByteBuffer` yalnız dispatch ve aynı çağrıdaki response yazımı
boyunca geçerlidir. `duplicate()` veya `slice()` ömrünü uzatmaz. Referansı bir
alana, sonraki callback'e veya çağrıdan uzun yaşayan producer'a koymayın.

## Senkron Girdiyi Saklamak Gerekiyorsa

`@RequestBody(maxRetainedBytes = 32768) ByteBuffer body` kullanın. Bu pozitif
sınır yalnız `ByteBuffer` içindir. Native girdi, iş metodu çağrılmadan önce bir
kez Java sahipli, salt okunur belleğe kopyalanır. Zaten Java sahipli async girdi
yeniden kullanılır. Varsayılan senkron yol için ek kopya oluşmaz.

Binding sınırı, Java kopyası ve handler çağrısından önce kontrol edilir. Mevcut
async HTTP yolunda ilk JNI dizi tahsisi daha önce yapılmıştır; bu annotation o
tahsisi sınırlamaz. Sınır aşılırsa mevcut
400 yanıtı verilir. Bu ayar `@MaxRequestBodySize` ve global transport sınırını
değiştirmez. Transport sınırı aşılırsa 413 davranışı korunur. Route admission ve
transport limitleri kabul edilen istekleri ve tek gövde boyutunu sınırlar; HTTP
timeout sonrası uygulama callback'lerinde tutulan Java belleğini sınırlamaz.
Bu işler ayrıca sınırlı uygulama admission/iptal sözleşmesi gerektirir.

Bir Java çağıran heap girişine kendi `byte[]` dizisini veriyorsa sahipliği
aktarır. Sonrasında diziyi değiştirmemelidir. Salt okunur görünüm, başka bir
referanstan yapılan yazmayı engellemez.

## Yazım ve İptal Kuralları

Çıkış `ByteBuffer`'ını yalnız ilgili writer çağrısında kullanın. Tampon küçükse
producer farklı bir tamponla yeniden çağrılabilir. Girdiyi tutun, çıkış tamponunu
tutmayın. Framework mevcut response nesnesini yeniden yazar; Java iş metodunu
yeniden çalıştırmaz.

Sahiplik kopyası işin otomatik iptal edildiği anlamına gelmez. İşin deadline ve
iptal davranışı uygulama ve route sözleşmesinde kalır. Native uzunluk negatifse,
kapasiteyi aşıyorsa veya null pointer ile çelişiyorsa sessiz kesme yapılmaz.
Mevcut boş gövde, JSON, UTF-8 ve DTO validation kuralları korunur. Ham `byte[]`
ve `ByteBuffer` girdileri JSON'a çevrilmez.

Eski V5 ham input/output ABI'sinde iki tampon da yalnız senkron çağrı boyunca
ödünçtür. Bu retention ayarı o ABI'ye uygulanmaz. Framework çıkış tamponu alan
async handler başlangıçta reddedilmeye devam eder.

## Async Direct Binding Güvenlik Kontrolü

Compiled resolver mevcut startup `MethodMetadata.isAsync` bilgisini kullanır.
`CompletionStage` metoda boş olmayan direct `ByteBuffer` bağlanırken
`maxRetainedBytes > 0` seçilmemişse iş metodu çağrılmadan hata verilir. Pozitif
değer, sınırlandırılmış Java sahipli kopyayı seçer; native async lease açmaz.
Bu hata bozuk istek değil, lifetime/yapılandırma hatasıdır:
`IllegalStateException`, HTTP 500. Zorunlu boş gövde, geçersiz uzunluk ve sınır
aşımı mevcut 400 davranışını korur. İsteğe bağlı boş gövde null kalır.
Async DTO aynı direct çağrıda çözülür; `byte[]` Java sahipli kopya olur.

Bu kontrol Java direct-entry çağıranlarını korur. Tek başına native HTTP dispatch'i
değiştirmez, ilk JNI kopyasını kaldırmaz. Normal async heap yolunda varsayılan buffer yazılabilir,
retained buffer salt okunurdur; ikisi de mevcut Java dizisini yeniden kullanır.
Java sahipli belleğe lease/close eklenmez. Future iptali, aynı gövdeyi okuyan
bağımsız uygulama callback'lerini durdurmaz.

## Opt-In Scoped DTO Decode

`@RequestBody(scopedNativeDecode = true) MyRequest body` yalnız tek somut
uygulama DTO gövdesi alan, `CompletionStage` döndüren handler içindir. Dizi,
buffer, stream, scalar/JDK tipi, soyut/interface tipi ve senkron handler codegen
veya başlangıçta reddedilir. Varsayılanlar ve uygulamanın mevcut iç içe akışları
değişmez.

Normal route kaydından sonra bağımsız `nativeScopedDtoDecodeVersion` capability'si
başlangıçta bir kez sorgulanır. Capability 1 varsa yalnız guard içermeyen opt-in
handler kimlikleri sunucu başlamadan kaydedilir. Eski native kütüphanede daha
istek gelmeden eski heap yolu seçilir. Destekli kütüphanede kayıt hatası başlangıcı
durdurur. Decode veya iş hatasında heap yoluyla tekrar çağrı yapılmaz. REST ABI 29
değişmez.

Native callback mevcut gövde sahibini yalnız ilk senkron dispatch boyunca tutar.
DSL-JSON decode ve doğrulama, iş metodu çağrılmadan biter. Özel input stream,
parse hatası dahil `finally` içinde native buffer referansını bırakır. Future'a
yalnız Java sahipli DTO taşınır. DSL-JSON yine Java scratch belleği ve DTO alanları
oluşturur; bu sıfır kopyalı parsing veya ölçülmüş allocation/RSS kazancı değildir.

Scoped dispatch, ödünç girdiyi doğrudan bu decoder'a verir. Decoder, çağrıya özel
mutlak okuma konumu tutar. Normal okumada yeni buffer görünümü oluşturmaz. Yalnız
bildirilen uzunluk çağıranın mevcut limitini aşıyorsa özel bir görünüm gerekir.
Çağıranın position, limit ve mark değerleri değişmez. Yazılabilir ve salt okunur
native girdiler aynı sınır kontrollerinden geçer. Ortak parser stream veya yeni
bir thread-local buffer eklenmez. Bu seçeneği kendi endpoint'inizde bellek ve
latency testinden geçirmediyseniz varsayılan heap binding ile devam edin.

JNI gövde dizisinin kalkması, bütün kopyaların kalkması değildir. Mevcut DSL-JSON
2.0.2 stream okuyucusu girdiyi 4 KiB Java çalışma buffer'ına kopyalar. Büyük gövdede
bu buffer tekrar doldurulur. Heap yolu ise JNI'ın oluşturduğu diziyi doğrudan
okur. Stream doldurma ve tarama işi, daha az bellek kullanırken RPS'i düşürebilir.
Bu nedenle p99 ve RSS yanında RPS'i de karşılaştırın. Gövde boyutuna bakıp bu
seçeneği otomatik olarak heap yoluna çeviren bir eşik yoktur.

4 KiB çalışma buffer'ı, parser'ın toplam bellek sınırı değildir. DTO alanları ve
DSL-JSON karakter belleği ayrıca yer kaplar. Buffer'ı büyütmek veya havuz eklemek
ayrı bellek bütçesi ve performans kontrolü gerektirir. Bu seçenek bunları gizlice
açmaz. JNI gövde dizisini kaldırmaktan çok RPS'e önem veriyorsanız ilgili rotada
`scopedNativeDecode` seçeneğini belirtmeyin.

Request guard içeren rotalar mevcut Java sahipli gövde yolunda kalır. Guard,
gövdeyi async tamamlama boyunca saklayabilir. Guard ile Java scoped girişinin
doğrudan çağrılması durumunda da decode ve iş çağrısından önce heap kopyası
alınır. Ham async `ByteBuffer` için yukarıdaki güvenlik kontrolü devam eder.
İptal ve timeout mevcut response tamamlama mekanizmasını kullanır. Bu yol
retained native istek lease'i oluşturmadığından iptalde böyle bir lease bırakılmaz.

## İç İçe Çağrılarda Parametre Kaynakları

Path, query ve header değerleri o çağrıya aittir. Aynı anahtar bu üç kaynakta
ayrı tutulur. Örneğin `/customers/7?id=9` ve `id: outer` header'ı için path
değeri `7`, query değeri `9`, header değeri `outer` olur.

Özel doğrulayıcı veya decoder, parametreler henüz çözülürken başka bir route
çağırabilir. İç çağrı ayrı parametre haritaları kullanır. Başarılı olması veya
hata vermesi dış isteğin değerlerini temizlemez. Normal çağrı, thread'e ait
belleği yeniden kullanır. İç çağrının haritaları bu havuzda saklanmaz.
İlk dispatch bittiğinde haritalar temizlenir. Parametre ve iş hatalarında da
bu temizlik yapılır. Async iş, havuzdaki haritaları değil çözülen değerleri tutar.

Annotation veya ayar değiştirmeniz gerekmez. Kural; sync, direct, async ve
scoped DTO girişlerinde geçerlidir. Exact ve generated invoker aynı davranır.
Native girdinin ömrü değişmez. Scoped decode varsayılan olarak açılmaz.

## Native Kopyanın Sınırı

`rust-spring/src/jni_workers.rs`, `start_java_async_handler_with_env` içinde
Java dizisini oluşturur, sonra `NativeBridge.handleRustAsyncRequest` çağrılır.
`execute_jni_async_start`, `JniAsyncStartWork.body` sahibini yalnız ilk JNI
callback'i boyunca tutar. Bekleyen HTTP response registry'si request-body lease
değildir. HTTP timeout veya registry'den silme, Java callback'lerini ve kaçmış
`duplicate()`/`slice()` görünümlerini geçersizleştirmez.

Bu, varsayılan ve eski capability davranışıdır. Scoped ilk DTO decode, ham girdiyi
keyfi async iş boyunca ödünç vermez. Gerçek retained-native yol ayrıca bağımsız
sınırlı body owner ve buffer'ı
lease dışına kaçıramayan okuma scope'ları gerektirir. HTTP future'ın bitmesi/iptali
bütün okuyucuların durduğunu kanıtlamaz. Timeout/iptalde raw buffer belleğini
bırakmak güvensizdir; keyfi kullanıcı future'larını süresiz beklemek bounded lease
ömrü sağlamaz. Retained native async-borrow flag'i veya performans kazancı
iddiası yoktur.

## Çalışan Örnekte Ne Değişir?

Dubbo consumer sample'ın command rotaları async `byte[]` veya
`CreateCustomerCommand` kullanır. Bunlar zaten Java sahipli yoldadır. İmza
değiştirmeleri gerekmez. `maxRetainedBytes`, senkron native girdiyi çağrı dışına
taşımak içindir; scoped DTO opt-in ise yalnız ilk decode kopyasını hedefler.
Daha az heap allocation, tek başına daha
düşük toplam RSS kanıtı değildir.

`AsyncRequestBodyOwnershipTest` sekiz yeni Java kaynak testi ekler: direct güvenlik
kontrolü, iptal sonrası bağımsız okuma, tek late completion, iş metodunu tekrar
çağırmadan producer kapasite retry, retention sınırı, eski dizi sahipliği,
boş/geçersiz uzunluk ve UTF-8 decode/hata eşliği. 2 Kasım 2026 EmaTech/OpenJ9 21
çalıştırmasında sekizi de geçti. Mevcut binding/completion/codegen testleriyle
toplam 35 PASS, sıfır fail/skip. İzole fixture native-v13/ABI 29 kullandı; native
HTTP borrow veya retained-native cleanup kanıtı değildir. Yerelde yalnız derleme
yapıldı.

Scoped DTO kapsamı ayrıca `ScopedDtoDecodeTest`, `ScopedDtoInputStreamTest`,
`ReactorSwitchDispatchProcessorTest` içindeki generated startup senaryoları ve
eski/yeni capability kütüphanelerini ayrı JVM'lerde kullanan
`ScopedDtoDecodeHttpTest` ile izlenir. Kaynağın hazır veya derlenmiş olması runtime
PASS değildir. Son EmaTech/OpenJ9 21 çalıştırmasında 49 unit ve iki gerçek HTTP
testi geçti: 51 PASS, sıfır fail/skip. Gerçek JNI sayaçları v16'da 0 scoped/10 heap,
v17'de 7 scoped/3 heap oldu; iki çalıştırma da yedi generated route kullandı.
Guard ve varsayılan yollar heap kaldı. Saklanan parser referansları başarı ve
hatada native referansını bıraktı; iptal/timeout iş metodunu tekrar çalıştırmadı.
Kanıtlar `.tmp/rust-heavy-20261101` altındaki `P07-scoped-current.md` ve
`evidence-p07-scoped-java-v17.tar.gz` içindedir. Tarihsel 35 testlik sonuçtan
ayrıdır; performans kazancı iddiası değildir.

Dispatch içindeki gereksiz view kaldırıldıktan sonra ayrı bir EmaTech/OpenJ9 koşusu
yapıldı. `ScopedDtoDecodeTest` ve `ScopedDtoInputStreamTest` içindeki 15 test geçti;
atlanan test olmadı. Cursor/limit/mark değerleri, salt okunur girdi, hatalı girdiden
sonra toparlanma ve iç içe storage kullanımı doğrulandı. Bu dar koşu HTTP capability
testlerinin yerine geçmez; RPS veya RSS kabulü değildir. Varsayılan binding değişmedi.

Güncel mutlak indeksli adaptör, EmaTech/OpenJ9 21 üzerinde 40 testten geçti:
sekiz parametre kaynağı, 12 scoped DTO ve 20 input-stream testi. Hata veya
atlanan test olmadı. Heap, direct ve salt okunur girdi; UTF-8; çağıranın
position/limit/mark değerleri; bozuk girdi ve kapanış sonrası erişim denetlendi.
Toplu okumada dizi sınırları, dosya sonu kontrolünden önce doğrulanır.
Sıfır uzunluklu okuma, girdi sonunda da sıfır döner. Dispatch bittikten sonra
her okuma `IOException` üretir. Kapanan stream, ödünç native buffer referansını
tutmaz. Yeni kontroller tekli ve toplu okumayı birlikte sınar. Türkçe ve emoji
içeren girdilerle buffer'ın birden çok kez doldurulması da denetlenir. Özel
görünümün limiti genişletildiğinde çağıranın durumu korunur. Saklanan okuyucunun
native referansını başarıda ve hatada bıraktığı doğrulanır.

Son dar EmaTech koşusunda iki decoder kolunda da 45 test geçti. Hata, atlanan
veya iptal edilen test yok. Ek kontroller 4095/4096/4097 byte ve 60 KiB girdiyi
sınar. Kayıtlı array elemanı okuyucuları, boş array, JSON null ve bozuk array
sonrası toparlanma doğrulanır. İç route çağrısının dış çağrıdaki path/query/header
değerlerini bozmaması da denetlenir.
Tanımlanan girdi uzunluğu, önceki istekten kalan buffer verisinin okunmasını
engeller. Uzun girdi, bozuk girdi ve kısa girdi sırası birlikte denetlenir.

Bu kontroller özel parser adaptörünü korur. Retained-native lease oluşturmaz
ve scoped decode'u varsayılan yapmaz. DSL-JSON, stream verisini kendi okuma
buffer'ına kopyalamaya devam eder. İlk JNI dizi kopyasını kaldırmak; daha düşük
RSS, daha yüksek RPS veya daha düşük p99 garantisi değildir. Stream ve array
API'leri aynı ThreadLocal reader'ı yeniden kullanır. Her istek için yeni bir
4 KiB reader buffer'ı oluşturulmaz. Deneysel decoder değişiklikleri toplam
performans sınırlarını geçmediği için kaldırıldı. Mevcut stream decoder ve
üretim varsayılanları korundu. İşlevsel sonuç,
performans kabulü değildir. Yerelde runtime testi çalıştırılmadı.
