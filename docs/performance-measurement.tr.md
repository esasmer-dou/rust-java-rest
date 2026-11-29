[English](performance-measurement.md) | [Turkish](performance-measurement.tr.md)

# Performans Ölçümü

Yayımlanmış sürümü (A) ve adayı (B) aynı çalışma ve yük koşullarında karşılaştırın. Önceki bir RD-06 kontrolünde aynı ikili iki kez reddedildi. RPS farkları +%2,19 ve −%2,14 oldu. Eski yöntem açılış tepesini yük altındaki bellekle aynı karara kattı. [Geçmiş ölçüm denetimi](../scripts/performance/perfgate/MEASUREMENT_AUDIT.tr.md) bu bulguları ürün gerilemelerinden ayırır.

## Metrikleri Okuyun

| Metrik | Ne ölçer? | Kullanım |
|---|---|---|
| RPS | 30 saniyelik sabit eşzamanlılık penceresinde saniyede tamamlanan HTTP 2xx yanıtı | Kabul |
| p99 | 60 saniyelik sabit hızlı pencerede düzeltilmiş yüzde 99 gecikmesi | Kabul |
| Kararlı RSS / anon | Gecikme penceresinde süreç RSS'inin / uygulama cgroup anonim belleğinin medyanı | Kabul |
| Yük tepesi | Her yük penceresinde sıfırlanan VmHWM ile ölçülen iki pencerenin en yüksek süreç RSS'i | Kabul |
| Boşta anon | 60 saniye boşta kaldıktan sonraki uygulama cgroup anonim belleği | Kabul |
| Açılış / yaşam döngüsü tepesi | Hazır olma anındaki VmHWM / sıfırlama öncesindeki fazlar dahil görülen en yüksek VmHWM | Yalnız rapor |
| Boşta RSS | 60 saniye boşta kaldıktan sonraki süreç RSS'i | Yalnız rapor |
| Hatalar | Ölçümdeki HTTP ve bağlantı hataları. Isınma hataları ayrı gösterilir. | Yalnız ölçümde kabul |

## Kararı Okuyun

Her ABBA/BAAB bloğu aynı worker'da ve aynı CPU yerleşimi ile limitlerde dört yeni JVM kullanır. RPS ve p99 için iki kol ortalamasının oranı logaritmik ölçekte hesaplanır. Bellek için MiB cinsinden fark alınır. Kararda **blok etkilerinin ortalaması** ve iki taraflı **%95 Student-t güven aralığı** kullanılır. Serbestlik derecesi geçerli blok sayısının bir eksiğidir. Oranlar logaritmik ölçekten geri çevrilir. Medyan ve birleştirilmiş p99 yalnız bilgi amaçlıdır. En az on blok varsa ortalamanın bootstrap yüzdelik aralığı da raporlanır; kararı etkilemez.

| Metrik | PASS | FAIL |
|---|---:|---:|
| RPS | Aralığın tamamı 0,98× veya üstünde | Üst sınır 0,98× altında |
| p99 | Aralığın tamamı 1,10× veya altında | Alt sınır 1,10× üstünde |
| Kabuldeki her bellek metriği | Aralığın tamamı +3 MiB veya altında | Alt sınır +3 MiB üstünde |

Aralık eşiği kesiyorsa veya geçerli blok sayısı üçün altındaysa sonuç **INCONCLUSIVE**, yani belirsizdir. A kolunda ölçüm hatası varsa hata kontrolü belirsizdir. Yalnız B kolunda ölçüm hatası varsa hata kontrolü FAIL olur. Isınmada hiç istek yoksa hata oranı %0 değil, veri yok olarak raporlanır. Kimliği farklı, VmHWM sıfırlaması yapılamayan, yük aracı fazla kısıtlanan veya hedef yükü yakalayamayan koşular ürün gerilemesi sayılmaz; analizden çıkarılır. Bir hücre FAIL ise tüm matris FAIL olur. FAIL yoksa belirsiz bir hücre matrisin PASS olmasını engeller. A/A güven aralığının yarı genişliği ölçülebilecek farkı gösterir. Blok sayısı tahmini, farkların aynı ölçüde dağılacağını varsayar. Hücrelerin ayrı güven aralıkları matrisin veya tekrar tekrar karar vermenin tamamı için ortak %95 güvence değildir.

Bu tablo yalnız örnektir; canlı ölçüm değildir:

| Metrik | Ortalama | %95 Güven Aralığı | Karar |
|---|---:|---:|---|
| RPS | 1,005× | 0,991–1,019× | PASS |
| p99 | 1,070× | 1,033–1,107× | INCONCLUSIVE |
| Yük tepesi | +0,5 MiB | −0,4 ile +1,4 MiB | PASS |

## Sırayla Çalıştırın

1. `plan --calibration`: hücreleri ve süreyi inceleyin. Tam plan, pod yerleşimi ve hazır olma süresi hariç **9 sa. 19 dk. ile 19 sa. 04 dk.** sürer. Sekiz saati aşan planı proje sahibi onaylamadan başlatmayın.
2. `calibrate`: [başlatıcı ve test setiyle](../scripts/performance/perfgate/README.tr.md) EmaTech'te A/A ve bilinen CPU/bellek gerilemelerini ölçün. Ürün karşılaştırmasından önce canlı kalibrasyon geçmelidir.
3. `run`: yayımlanmış sürümü ve adayı aynı limitlerle, aynı araçlarla ve aynı CPU yerleşiminde ölçün. Normal OpenJ9 JIT açık, JITServer kapalı kalır. Yerleşim doğrulanmazsa ölçüm başlamaz.
4. `analyze`: hücre kararlarını, dışlanan koşuları ve ham veriyi inceleyin. Dosya özetlerini saklayın. İzin verilen blok sayısına rağmen sonuç belirsizse belirsizliği raporlayın; eşiği gevşetmeyin.

Geçmiş adayları yeniden puanlamak için canlı kalibrasyon ve ayrıca proje sahibi onayı gerekir.
