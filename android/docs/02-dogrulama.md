# Derleme ve Doğrulama Sonuçları

Tarih: 2026-11-29 · Ortam: Linux x86-64 bulut çalışma alanı, OpenJDK 21.0.13, Gradle 8.14.3 (yerel), Kotlin 2.0.21 (Gradle'a gömülü derleyici), ffmpeg/ffprobe (yerel).
**Ortam kısıtları:** Android SDK, emülatör ve fiziksel cihaz yok. Paket/bağımlılık indirme kapalı (Google Maven'a erişim yok).

> **0.2 güncellemesi:** `:core` testleri 59/59 geçti (F1–F12 testleri dahil; ham çıktı `docs/test-output-core.txt`). `:app` 0.2 katmanı yine derlenemedi. Ayrıntı ve eksikler `docs/04-surum-0.2-degisiklikler-ve-eksikler.md` dosyasında.
>
> **0.1 özeti:** Platformdan bağımsız indirme çekirdeği (`:core`) **derlendi ve gerçek HTTP + gerçek medya ile 34/34 testten geçti.** Android uygulama modülü (`:app`) **yazıldı ama bu ortamda derlenemedi, APK üretilemedi, cihazda çalıştırılamadı.** Derleme geçti demek cihazda indirmenin doğrulandığı anlamına gelmez; bu iki sonuç aşağıda ayrı raporlanıyor.

## 1. Gradle bağımlılık çözümleme ve derleme

| Adım | Sonuç | Ayrıntı |
|---|---|---|
| `settings.gradle.kts` + `libs.versions.toml` ayrıştırma | Geçti | Gradle 8.14.3, betikleri plugin çözümleme aşamasına kadar okudu |
| Plugin/bağımlılık çözümleme (`gradle --offline help`) | **Çalıştırılamadı** | `Plugin [id: 'com.android.application', version: '8.7.3'] was not found`. Ortamda Google Maven'a erişim yok |
| `:core` Kotlin derlemesi (gömülü kotlinc 2.0.21, JVM 17 hedefi) | Geçti | Uyarısız |
| `:core` test derlemesi + JUnit 4.13.2 | Geçti | |
| `:app` derlemesi, `lintDebug`, `assembleDebug` | **Çalıştırılamadı** | Android SDK (`android.jar`, aapt2, d8) yok. Kod; modüller arası smart-cast, API düzeyi koruması ve lint `MissingPermission` kurallarına göre elle gözden geçirildi. **Derleyici doğrulaması değildir.** |

## 2. Testler (`:core`)

Remuxer olarak testte ffmpeg `-c copy` kullanıldı. Android'de bunun yerini `MediaMuxerRemuxer` alıyor ve o sınıf burada test edilemedi. Test medyası ffmpeg ile üretildi: 12 sn, 640x360 H.264 + 48 kHz AAC; HLS TS/fMP4/BYTERANGE varyantları ve tek dosyalı DASH.

`senaryo | beklenen | gözlenen | cihaz/API | sonuç`

| Senaryo | Beklenen | Gözlenen | Cihaz/API | Sonuç |
|---|---|---|---|---|
| Doğrudan dosya, range destekli sunucu (9 MB) | Paralel parçalarla bayt bayt aynı dosya | SHA-256 eşit, ≥4 range isteği, `.part` kalmadı, ilerleme %100 | JVM 21 | Geçti |
| Range'i yok sayan sunucu (Accept-Ranges der, 200 döner) | Bozulmadan tek bağlantıya düşmeli (TB-3) | SHA-256 eşit | JVM 21 | Geçti |
| Range desteği olmayan sunucu | Tek akış, bayt bazlı ve hep artan ilerleme | SHA-256 eşit, ilerleme monoton | JVM 21 | Geçti |
| HEAD'i 405 ile reddeden sunucu | `bytes=0-0` ile range ve toplam boyut tespiti (TB-8) | `supportsRange=true`, boyut doğru | JVM 21 | Geçti |
| Bağlantı parça ortasında kopuyor (ilk deneme) | Yeniden deneme, doğru dosya | SHA-256 eşit (~10 sn: 5 sn okuma zaman aşımı × kopan bağlantılar) | JVM 21 | Geçti |
| 404 | `NotFound` hatası, iş klasörü silinir | Öyle | JVM 21 | Geçti |
| Yetersiz depolama | İndirme başlamadan `Storage` hatası | Öyle, `.part` yok | JVM 21 | Geçti |
| İndirme sırasında iptal | `CancellationException`, ara dosyalar silinir | İş klasörü silindi | JVM 21 | Geçti |
| HTTP 302 yönlendirme | İzlenir | Dosya indi | JVM 21 | Geçti |
| HLS master + ayrı ses grubu (TS) | 640x360 varyant, ~12 sn süre, ses+video MP4 | ffprobe: h264 + aac, süre 11–13 sn, `hasAudio=true` | JVM 21 + ffmpeg | Geçti |
| HLS, segmentlerin başında sahte PNG başlığı | Başlıklar atlanır, oynatılabilir MP4 | 2 iz, ~12 sn | JVM 21 + ffmpeg | Geçti |
| HLS fMP4 (init + .m4s) | Oynatılabilir MP4 | 2 iz, ~12 sn | JVM 21 + ffmpeg | Geçti |
| HLS tek dosya + `#EXT-X-BYTERANGE` | Doğru boyutta MP4 (TB-14) | 2 iz, ~12 sn, kaynaktan <1,5× | JVM 21 + ffmpeg | Geçti |
| HLS segment indirmesi ortada kesiliyor | Yeniden deneme, tam çıktı | ~12 sn | JVM 21 + ffmpeg | Geçti |
| HLS AES-128 | `Protected` / `Drm`, indirme yok | Öyle | JVM 21 | Geçti |
| DASH tek dosya video + ses | Mux edilmiş MP4 | 2 iz, ~12 sn | JVM 21 + ffmpeg | Geçti |
| `.php` uzantılı gerçek MP4, HTML sayfa, geçersiz metin | Sırasıyla DirectFile, WebPage, InvalidInput | Öyle | JVM 21 | Geçti |
| Doğrudan MP4 uçtan uca (analiz → indirme) | Bayt bayt aynı, `video/mp4` | SHA-256 eşit | JVM 21 | Geçti |
| Parser birim testleri (C# testlerinin 5 karşılığı + 11 ek) | Masaüstüyle aynı sonuçlar + yeni korumalar | 16/16 | JVM 21 | Geçti |

**Mutasyon kontrolü:** Masaüstündeki TB-3 davranışı (200 yanıtını parça ofsetine yazma) geçici olarak geri eklendi. "Range'i yok sayan sunucu" testi SHA-256 uyuşmazlığıyla **kaldı**. Kod geri alındı. Bu, testin gerçek hatayı yakaladığını gösteriyor.

Komut (bu ortamda): gömülü kotlinc ile derleme + JUnit; ham çıktı `docs/test-output-core.txt`. Android Studio'da: `./gradlew :core:test`.

## 3. Cihaz ve emülatör testleri

| Senaryo | Beklenen | Gözlenen | Cihaz/API | Sonuç |
|---|---|---|---|---|
| Debug APK kurulumu ve açılış | Ana ekran açılır | — | — | Çalıştırılamadı (SDK/cihaz yok) |
| HLS bağlantısı → İncele → İndir → Aç | Filmler/VideoFetcher'da oynatılabilir MP4 | — | — | Çalıştırılamadı |
| MediaMuxer ile TS → MP4 ve ayrı ses mux | Ses ve görüntü senkron | — | — | Çalıştırılamadı |
| Tarayıcıda sayfa → akış yakalama | "N video bulundu" | — | — | Çalıştırılamadı |
| Arka plana alma, ekran döndürme, art arda "İndir" | İş sürer, tek iş eklenir ("zaten sırada") | Mantık kodda var (`DownloadCoordinator.enqueue` tekilleştirme, `configChanges`) | — | Çalıştırılamadı |
| Bildirim izni reddi (API 33+) | İndirme sürer, bildirim yok | — | — | Çalıştırılamadı |
| API 26–28 depolama izni | İzin istenir, reddedilirse açıklama | — | — | Çalıştırılamadı |
| Küçük ekran, büyük yazı, koyu tema, TalkBack | Taşma yok, etiketler okunur | — | — | Çalıştırılamadı |
| İkinci API düzeyi | — | — | — | Çalıştırılamadı |

### Cihazda doğrulamak için önerilen sıra (kendi makinenizde)

1. `./gradlew :core:test :app:lintDebug :app:assembleDebug`
2. API 35 ve API 28 emülatörü (Pixel 5 ve küçük ekran için Nexus 4 profili) ya da fiziksel cihaz.
3. Herkese açık, indirme izni olan test akışları:
   - Apple'ın örnek HLS'i: `https://devstreaming-cdn.apple.com/videos/streaming/examples/img_bipbop_adv_example_ts/master.m3u8` (TS, ayrı ses grubu)
   - Doğrudan MP4: Blender Foundation'ın CC-BY açık filmleri (ör. "Big Buck Bunny")
4. Her senaryo için yukarıdaki tabloyu doldurun ve ana akıştan ekran görüntüsü alın (`adb exec-out screencap -p > shot.png`).

Bu ortamda ekran görüntüsü üretilemedi.
