# Response Buffer Sahipliği

[English](response-pool-ownership.md) | [Turkish](response-pool-ownership.tr.md)

## Havuzda Ne Tutulur?

Response pool, yeniden kullanılacak bellek alanlarını tutar. Endpoint'in hazır
yanıtını cache'lemez. Buffer havuza dönerken mantıksal uzunluğu sıfırlanır. Sonraki
yanıt kendi içeriğini yazar. Ayrılmış kapasiteyi korumak, yeni trafik geldiğinde
tekrar bellek ayırma ihtiyacını azaltır.

HTTP aktarımı bitmediyse yanıt gövdesi buffer'ı kullanmaya devam edebilir.
Klonlanmış gövde referansları aynı sahipliği paylaşır. Son referans bırakılmadan
buffer serbest bırakılmaz. Bağlantı kopması ve normal tamamlanma aynı kurala uyar.
Byte rezervasyonu da son aktarım sahibine kadar korunur.

## Büyük Java Yanıtları

Güncel kaynak kodda, en az 16 KiB olan havuzlu Java yanıtının buffer'ını bir gövde
sahibi tutar. Dıştaki sahiplik katmanı, eş zamanlı yanıt byte rezervasyonunu bu
gövdeye bağlar. Bütçe yalnız içerik uzunluğunu değil, tutulan buffer kapasitesini
kapsar. Gövdeyi klonlamak buffer'ı kopyalamaz ve rezervasyonu bırakmaz. Son
referans bırakıldığında önce buffer havuza döner veya serbest bırakılır.
Ardından byte rezervasyonu bırakılır.

Bir denemede bu iki sahiplik katmanı birleştirildi. Doğruluk testleri geçti,
ancak bellek ve performans kontrolleri birlikte geçmedi. Aday geri alındı;
varsayılan kaynak akışında veya yayımlanan bir optimizasyonda yer almıyor.
Handler kodunuz, küçük yanıtlar, dosya akışları ve native response handle yolları
değişmedi. Yeni property gerekmez. Daha az sahiplik katmanı, tek başına daha
düşük RSS veya daha iyi latency kanıtı değildir.

## Boşta Bellek Temizliği Neyi Değiştirir?

Bu politika `reactor.rust.native-trim.*` değerleriyle ayarlanır. Ayrıntılar
[production runtime rehberindedir](production-runtime.md#idle-native-trim).
Allocator temizliği request handler içinde çalıştırılmaz.

Kaynak kodda trim, mevcut havuzlu HTTP gövdelerinin neslini de kapatır. Gönderilmekte
olan yanıt geçerli kalır. Son referansı bırakıldığında buffer havuza dönmek yerine
serbest bırakılır. Trim sonrasında oluşturulan gövdeler havuzu normal kullanır.
Endpoint veya handler kodunu değiştirmeniz gerekmez.

Trim ile buffer dönüşü aynı anda gerçekleşirse sınırlı kuyruk temizliği daha yeni
buffer'ları da bırakabilir. Bu yüzden retain sayısı, eş zamanlı trafikte garanti
edilen asgari buffer sayısı değildir. Havuzu sıcak tutmak için hedeflenen sayıdır.
Havuza genel bir kilit eklenmez. Bu kural havuzlu HTTP gövdelerini kapsar. Worker'ın
o anda kullandığı başka bir buffer'ı geçersiz kılmaz. JNI hazırlık buffer'larının
sözleşmesini değiştirmez.

Buffer'ın serbest bırakılması, RSS'in hemen aynı miktarda düşmesini garanti etmez.
Allocator, aktif yanıtlar, JVM belleği ve eşlenmiş kütüphaneler de RSS'i etkiler.
Trim sayacı, aynı miktarda RSS kazanıldığını göstermez. Process RSS ve anon
değerlerini yük öncesinde, yük sonrasında ve boşta bekledikten sonra karşılaştırın.

## Havuz Metrikleri Nasıl Okunur?

| Metrik örneği | Anlamı |
| --- | --- |
| `reactor_native_response_pool_medium_len` | Medium kuyruğunda hazır bekleyen buffer sayısıdır. Gönderimi süren gövdeler bu sayıya dahil değildir. |
| `reactor_native_response_pool_medium_capacity` | Kuyruğun en fazla kaç buffer tutabileceğidir. Byte miktarı değildir. |
| `reactor_native_response_pool_medium_retained_bytes` | Kuyruktaki buffer sayısı ile medium sınıf kapasitesinin çarpımıdır. Üst sınır tahminidir. Gerçek RSS veya buffer kapasitelerinin tam toplamı değildir. |

Aynı metrik son ekleri `small`, `large` ve `huge` için de bulunur. Örneğin gerçek
kapasitesi 20 KiB olan tek bir medium buffer, sınıf üst sınırı nedeniyle 64 KiB
olarak raporlanabilir. Bu tahmini RSS'e eklemeyin. Bellekteki ilgili sayfalar
zaten process belleğine dahildir.
