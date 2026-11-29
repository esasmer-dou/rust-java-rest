# Seçilmiş Düz JSON Yanıtları

[English](native-json-plan.md) | [Turkish](native-json-plan.tr.md)

K-001: JNI. Bu isteğe bağlı API'de iş kararlarını Java verir. Seçilmiş basit
değerler bir kez paketlenir. JSON'u framework çıkış tamponuna Rust yazar.
Varsayılan yol, üretilmiş Java writer'dır. Rehber mevcut kaynak geliştirmesini
anlatır. Eski bir native paketin bu export'ları içerdiği anlamına gelmez.

## Ne Zaman Seçilir?

`NativeJsonPlan`, sık çağrılan ve küçük, sabit, düz bir şeması olan rota içindir.
İç içe nesne, liste, map, ondalık veya kayan noktalı sayı için Java writer'ı
koruyun. Planı her istekte değil, başlangıçta bir kez kaydedin.

Önce Java writer ile başlayın. Seçili müşteri örneğinde native plan, Java
allocation'ını azalttı; fakat serialization hızını ve p99'u korumadı. Bu seçenek
genel bir hızlandırma değildir. Yalnız kendi rota karşılaştırmanız bellek ve
gecikme sınırlarını birlikte geçerse açın.

```java
import com.reactor.rust.json.NativeJsonPlan;

final class CustomerReply {
    private final NativeJsonPlan plan = NativeJsonPlan.register(
            new NativeJsonPlan.Field("id", NativeJsonPlan.Kind.LONG),
            new NativeJsonPlan.Field("name", NativeJsonPlan.Kind.STRING),
            new NativeJsonPlan.Field("active", NativeJsonPlan.Kind.BOOLEAN));

    NativeJsonPlan.Packed body(long id, String name, boolean active) {
        return plan.pack(values -> values
                .putLong(id).putString(name).putBoolean(active));
    }
}
```

Başlangıçta bir `CustomerReply` nesnesi oluşturun ve onu yeniden kullanın.
Handler içinde yeni nesne oluşturmayın. Önce doğrulama ve iş mantığı çalışır.
Sonra oluşan değerlerle `body(...)` çağrılır.
Paketleme callback'i bir kez çalışır. İçinde veritabanı çağrısı veya başka yan
etki bulunmamalıdır. Çıkış tamponu yetmezse aynı paket yeniden yazılır.
Java handler veya callback yeniden çalıştırılmaz.

Yanıtı framework'e döndürün. Paketi saklamayın veya yeniden kullanmayın.
`Packed` doğrudan döndürüldüğünde ek yanıt nesnesi oluşturmadan HTTP 200 JSON
üretilir. `ResponseEntity.ok(packed)` de paket sahipliğini korur. Özel durum kodu
veya header API'si gerekiyorsa `JsonProducerResponse.status(..., packed)` kullanın.
Bu seçim paket sahibini veya bellek sınırını kaldırmaz.
Paketlenmiş producer'ı HTTP yanıtı dışında kullanıyorsanız açıkça kapatın.
Tamamlanma, iptal ve yazım hatası sınırlı paketi serbest bırakır.
Rust, giriş ve çıkış tamponlarını çağrı sonrasında tutmaz.

`CompletionStage` yanıtında framework bu producer için direct çıkış tamponunu
kendisi seçer. Global direct-buffer ayarını açmanız gerekmez. Diğer producer'lar
yapılandırılmış tampon türünü kullanır. İki tür de mevcut
`reactor.rust.async.frame-pool-capacity` ve
`reactor.rust.async.frame-retain-max-bytes` sınırlarını paylaşır; ikinci bir havuz
açılmaz. Tampon büyütülürken handler yeniden çağrılmaz. Havuza dönen tamponlar
yeniden kullanım veya boşta temizlik için bellekte kalabilir. Paketin kapanması,
işletim sisteminin RSS değerini hemen düşüreceği anlamına gelmez.

## Senkron Cache Yazımı

HTTP yanıtı için `pack(...)` kullanın. Bu yolun owner nesnesi, framework çıkış
tamponunu büyütüp yeniden yazana kadar paketi tutabilir. `withPacket(producer,
consumer)` ise yalnız paketi callback dönmeden tüketen senkron API'ler içindir.

Uygulamanız güncel `java-rust-cache` snapshot API'sini de kullanıyorsa yukarıdaki
`CustomerReply` sınıfına şu metodu ekleyebilirsiniz:

```java
void appendTo(com.reactor.rust.cache.versioned.VersionedJsonSnapshot snapshot,
        long id, String name, boolean active) {
    snapshot.putByIdPlan(id, sink -> plan.withPacket(values -> values
            .putLong(id).putString(name).putBoolean(active), sink::append));
}
```

Doğrulama ve iş mantığı bu çağrıdan önce tamamlanmalıdır. Native sahipli snapshot
ve ek native plan-append yeteneği gerekir. Rust, tek korumalı JNI çağrısında JSON
üretir ve batch'e ekler. Paketin kendisi JSON değildir. HTTP body olarak dönmeyin.
Tam kullanım için ayrı namespace kullanan
[flat writer örneğine](../../rest-sample-cache-writer/docs/fused-flat-snapshot.tr.md) bakın.

Paket alanı ihtiyaç oldukça ayrılır. En fazla 32 adet 16 KiB alan tutulur;
toplam direct paket kapasitesi 512 KiB'dir. Bu sınır toplam RSS değildir.
Java nesneleri, native batch ve diğer yanıt tamponları ayrı bellek kullanır.

Producer bir kez çalışır. `Values`, consumer başlamadan kapatılır. Consumer salt
okunur, little-endian direct görünüm alır. Başlangıç konumu sıfırdır; capacity ve
limit paket uzunluğuna eşittir. Paket, hata dahil consumer dönene kadar ödünç
tutulur. İki callback'in argümanlarını saklamayın veya başka thread'e vermeyin.
İç içe çağrı, aynı toplam sınır içinde ayrı paket alır. Hata sonrası callback
yeniden çalıştırılmaz. Salt okunur görünüm de saklanamaz: bu özellik, depolama
alanı yeniden kullanıldığında eski görünümün yeni veriyi okumasını engellemez.

Senkron yol her çağrı için bir `Packed` owner oluşturmaz. Consumer çağrısının
derleme sınırı, yalnız o çağrıya ödünç verilen pakete aittir. Farklı paketlerin
callback'leri ortak bir kilitte beklemez. Böylece producer ve consumer'ın büyük
bir JIT derleme grafiğine dönüşmesi sınırlandırılır. Paket sınırı ve hata kuralları
değişmez. Bu, her iş yükünde toplam RSS'in düşeceği anlamına gelmez.

Elinizde zaten bir `Packed` producer varsa `Packed.consumePacket` kullanılabilir.
Callback sırasında bu owner'ı yeniden çağırmayın veya kapatmayın. HTTP kapasite
retry davranışı değişmez. Owner nesnesini kaldırmak tek başına allocation veya
RSS kazancı kanıtlamaz. Paket görünümleri ve Rust'ın tuttuğu veri hâlâ bellek kullanır.

## Destek ve Sınırlar

Yan yana `STRING` alanları için `Values.putStrings(String[])` kullanabilirsiniz.
Mevcut dizideki değerler şema sırasıyla yazılır. Örneğin dizi bu iki değeri zaten
tutuyorsa `.putString(name).putString(segment)` yerine `.putStrings(fields)`
yazın. Dizideki null değerler JSON `null` olur. Bu API varargs kullanmaz.
Yalnız toplu aktarım için her satırda yeni bir dizi oluşturmayın.

Güncel native yetenek diziyi tek JNI çağrısında paketler. Eski uyumlu kütüphaneler
mevcut tekil String yolunu kullanır. İki yol da diziyi saklamaz. Senkron çağrı
bitene kadar diziyi değiştirmeyin. Yanlış alan türü, bozuk Unicode veya paket
sınırının aşılması yazıcıyı ilerletmeden hata verir. Kısmi snapshot yayımlanmaz.
Bu seçenek sınır geçişi sayısını azaltır. Paket boyutunu azaltmaz; daha düşük RSS
veya gecikme garantisi vermez.

| Seçim | Davranış |
| --- | --- |
| `INT`, `LONG`, `BOOLEAN`, `STRING`, `NULL` | Alan sırası ve verilen değerlerin tipi şemayla eşleşmelidir. |
| Boş olabilen metin | JSON `null` için `putString(null)` kullanın. Alan sırasını koruyun. |
| İç içe nesne, koleksiyon, ondalık ve kayan noktalı sayı | Bu plan desteklemez. Üretilmiş Java writer'ı kullanın. |
| Şema sınırı | En fazla 32 plan, plan başına 16 alan ve alan adı başına 128 UTF-8 byte. |
| Paket sınırı | Paket başına en fazla 16 KiB; bu API'de aynı anda en fazla 32 açık paket. |
| Kapasite dolması | Sınırsız ek tampon veya kuyruk oluşturmak yerine reddeder. |
| Native yeteneğin eksik olması | Plan kaydı başlangıçta açık hata verir. Codec sessizce değiştirilmez. |

Şemaya uydurmak için parasal ondalık değeri kayan noktalı sayıya çevirmeyin.
Tarih biçimini ve doğrulamayı Java'da tutun. Bozuk Unicode reddedilir;
sessizce değiştirilmez. Genel DTO serializer kullanılmaz. Buna rağmen küçük,
Java sahipli bir direct paket hazırlanır. Bu, sıfır allocation vaadi değildir.

## Örnek ve Geri Dönüş

Consumer örneğinde `handler/JsonResponseSupport.java`, yedi alanlı
`CustomerSummary` planını açıkça kaydeder. Native rota ayrı ve isteğe bağlıdır.
Mevcut DTO rotaları aynı JSON biçimini ve üretilmiş Java writer'ı korur.
Şema desteklenmiyorsa veya A/B testi RSS, RPS ve p99 sınırlarını korumuyorsa
normal Java rotasını kullanın. Yalnız heap allocation azalması, toplam process
belleğinin azaldığını kanıtlamaz.
