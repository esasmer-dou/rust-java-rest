# Gerçek Rust HTTP Motorunu Test Etme

[English](testing-runtime-boundary.md) | [Türkçe](testing-runtime-boundary.tr.md)

## Hangi Sunucuyu Test Ediyoruz?

Rust-Java REST, HTTP için Rust Hyper kullanır. Java handler'larına JNI ile ulaşır.
Tomcat, Spring MVC, Jetty, Undertow veya Servlet container gerekmez. Mapping
annotation'ları bu framework'e aittir; Spring annotation'ı değildir.

Üç ayrı doğrulama türünü birbirine karıştırmayın:

| Test | Neyi doğrular? | Neyi doğrulamaz? |
| --- | --- | --- |
| Generated codec / native Dubbo bileşeni | JSON doğruluğu, sınırlar ve yanıt sahipliği | HTTP RPS, HTTP p99 veya REST RSS |
| Paketlenmiş Rust-Java REST uygulaması | Gerçek Hyper rotası, JNI ve yanıt teslimi | Spring adaptörünün performansı |
| Açıkça seçilen Spring adaptörü uygulaması | İlgili Spring/container uyumluluğu | Saf REST performansı veya belleği |

JDK HTTP sunucusu veya geçici Tomcat sunucusu, Hyper yerine kullanılamaz.
Geçmiş RD-05 testlerinde bu sunucularla alınan ölçümler REST kabulüne dahil
değildir. Özgün dosyalar tanı geçmişi olarak korunur. Bu sonuçlardan REST için
gerileme, kazanç veya sürüm kabulü çıkarılmaz.

## Ölçülen Sürece Ne Girer?

Paketlenmiş uygulama JAR'ını ve çözülmüş **yalnız runtime bağımlılıklarını**
kullanın. Main sınıfını ve her JAR/native dosyasının SHA-256 değerini kaydedin.

Şu yöntemlerle ölçüm uygulaması başlatmayın:

- Maven deposundaki tüm JAR'ları classpath'e eklemek.
- Joker karakterli dizin veya aynı bağımlılığın birden çok sürümünü kullanmak.
- `target/test-classes`, Surefire, JUnit veya codegen JAR'ını uygulamaya eklemek.
- Hyper yerine Spring test context'i veya başka bir HTTP sunucusu kullanmak.
- A/B kollarında farklı JVM ayarları, JIT istisnaları veya kaynak sınırları seçmek.

Dağıtımdan önce açık JAR listesini depodaki kontrolle doğrulayın:

```powershell
$runtimeJars = @(
    'C:\artifacts\my-service.jar',
    'C:\artifacts\rust-java-rest-4.8.2-core-runtime.jar'
    # Çözülmüş runtime listesindeki her bağımlılığı açıkça ekleyin.
)
& .\scripts\verify-rest-measurement-classpath.ps1 `
    -Entry $runtimeJars -MainClass 'com.example.Application'
```

Bu örnek kontrolün girdilerini gösterir. Tam uygulama bağımlılık listesi değildir.
Kontrol yalnız ZIP kayıtlarını okur. Dizinleri, iç içe JAR'ları, farklı HTTP
motorlarını, test araçlarını ve annotation processor'ları reddeder. Uygulamanın main
sınıfı ve REST JNI köprüsü yalnız birer JAR'da bulunmalıdır. JAR hash'lerini verir.
Uygulamanın açıldığını veya doğru native dosyayı yüklediğini kanıtlamaz.
Yük göndermeden önce çalışan süreçte ikisini de doğrulayın.

Maven `verify` aşamasındaki `ArtifactLayoutVerifier`, ana ve core-runtime
JAR'larında farklı sunucu, test ve sample sınıflarını reddeder. Annotation
processor ayrı codegen paketinde kalır. Bu kontroller build sırasında çalışır.
Uygulamaya worker, bağımlılık veya istek başına ek iş getirmez.

## Hangi Test Bağımlılıkları Kalır?

JUnit gibi araçlar doğruluk testlerinde kalır. Ölçülen uygulamaya girmez.
İsteğe bağlı `rust-java-starter-test` bir test destek paketidir. Kullanılan
uygulamada Maven kapsamı `test` olmalıdır. Bu paketin JUnit API bağımlılığı
bilinçli bir tercihtir.

Dış HTTP istemcisinin birim testi yerel HTTP karşı sunucusu kullanabilir.
Dubbo uyumluluk testi resmi provider kullanabilir. Bunlar açıkça seçilmiş test
uçlarıdır; kabul verilen REST sunucusu değildir. Üretim paketine veya ölçülen
uygulamanın classpath'ine girmemelidir.

Ayrı Dubbo ve Glowroot ürünlerindeki Spring desteği korunur. Bu adaptörleri
silmek desteklenen işlevleri kaldırır. Container uyumluluk testleri saf
Rust-Java REST testlerinden ayrı değerlendirilir.

## Testler Nerede Çalışır?

Java/Rust derlemeleri, çalışma testleri ve yük testleri EmaTech'te yapılır.
Normal OpenJ9 JIT açıktır. `-XX:-UseJITServer` kullanılır. `-Xnojit` kullanılmaz.
Bir testi geçirmek için ürün varsayılanları değiştirilmez. PowerShell classpath
öz testi yalnız yapay ZIP dosyalarını inceler. Java, Rust veya yük aracı açmaz.

Yük aracını, provider'ı ve veritabanını ölçülen uygulama container'ının dışında
çalıştırın. Her birinin kaynak sınırını ayrı kaydedin. RSS, tepe RSS, container
belleği, hata sayısı, RPS ve p99 verilerini uygulamaya gözlemci thread eklemeden
toplayın. Başlangıç, ısınma ve kararlı yük evrelerini ayrı gösterin.

Değişiklikten sonra kapsamı sınırlı bir doğrulama yapın. Ortam kararsızsa sonucu
belirsiz olarak kaydedin. Testi tekrarlarken iş yükünü veya HTTP motorunu
değiştirmeyin. Doğruluk testinin geçmesi, performans kabulü anlamına gelmez.
