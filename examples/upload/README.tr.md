# Bounded Upload Örneği

[English](README.md) | [Türkçe](README.tr.md)

Tek bir buffered multipart request alır. Dosya metadata bilgisini producer JSON olarak döner. Route
üzerinde istek başına `8 MiB` gövde sınırı vardır. Bu örnek, eşzamanlı isteklerin toplamı için
`reactor.rust.http.max-inflight-body-bytes=10485760` (`10 MiB`) kullanır.
Yaklaşık `576 KiB` boyutundaki 16 form bu bütçeye sığar. `8 MiB` boyutundaki 16 form sığmaz.
Toplam sınır dolduğunda yeni yüklemeler `503 request_body_backpressure` yanıtı alabilir.

```powershell
mvn -f ../pom.xml -pl upload exec:java `
  "-Dexec.mainClass=com.reactor.examples.upload.UploadApplication"

curl.exe -X POST http://localhost:8082/api/v1/files `
  -F "file=@README.md"
```

Beklenen response biçimi:

```json
{"field":"file","fileName":"README.md","contentType":"application/octet-stream","size":1234}
```

`contentType` ve `size` yüklenen dosyaya göre değişir. `file` parçası olmayan request `400` döner.

Bu biçimi sınırlı ve küçük upload için kullanın. Multipart parse işleminden önce request body Java
tarafında `byte[]` olur. Büyük medya veya çok büyük dosya için streaming/native upload yolu tasarlayın
ya da doğrudan object storage kullanın. In-flight byte bütçesi ve concurrency gate olmadan limiti
artırmayın.

Büyük dosya streaming ve normal CRUD örnekleri için [örnekler dizinine](../README.tr.md) dönün.
