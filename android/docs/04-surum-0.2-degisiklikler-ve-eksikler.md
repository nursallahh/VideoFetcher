# VideoFetcher Android 0.2.0: UI B, F1–F12, masaüstü düzeltmeleri ve kalan eksikler

> **Durum özeti:** `:core` 59/59 testten geçti. Testler JVM'de, gerçek HTTP sunucusu ve ffmpeg ile üretilmiş gerçek medya üzerinde koştu. **Android `:app` katmanı bu ortamda derlenemedi:** Android SDK yok ve Gradle eklentileri çevrimdışı çözülemiyor. Bu yüzden APK üretilmedi, lint çalışmadı ve cihazda test yapılmadı. Masaüstü C# düzeltmeleri de derlenmedi (.NET/WinUI yok). Aşağıdaki "doğrulandı" ifadeleri yalnızca `:core` için geçerli.

## 1. Dallar ve commit'ler

| Dal | Taban | İçerik |
|---|---|---|
| `fix/desktop-bugs` | `main` (`f20010a`) | Masaüstü (C#) hata düzeltmeleri, tek commit |
| `android-port` | `main` | Android taşıma (0.1), `fix/desktop-bugs` birleştirmesi, 0.2 çekirdek özellikleri, 0.2 UI B + Android katmanı |

Ana dala push yapılmadı ve PR açılmadı.

## 2. UI B "Kontrol"

- **Alt gezinme:** Bul / Sıra (n) / Dosyalar.
- **Bul:**
  - Üst çubukta reklam engelleme çipi ve menü: yer imi, yer imleri, geçmiş, yenile, yt-dlp ile tara, ayarlar.
  - Adres çubuğu ve **Tara** düğmesi.
  - Sekme çipleri.
  - Gömülü tarayıcı.
  - Onay kutulu akış listesi. **Seçenekler** ile kalite, kayıt yeri, ad şablonu, altyazı, kırpma ve efekt ayarlanır. **Seçilenleri sıraya ekle (n)** toplu ekleme yapar.
- **Sıra:**
  - Tümünü duraklat / sürdür, Yalnızca Wi-Fi, Bitenleri temizle.
  - Her işin durumu metinle yazılır; renk tek başına bilgi taşımaz.
  - İlerleme çubuğu, ekran okuyucu için açıklamalı.
  - Sıralama sürükleme yerine **erişilebilir Yukarı/Aşağı düğmeleriyle** yapılır.
  - Duruma göre Duraklat / Sürdür / Yeniden dene / İptal / Kaldır / Oynat / Paylaş.
- **Dosyalar:** video ve ses birlikte listelenir; Oynat, Paylaş, Sil. Android 11+ cihazlarda gerekirse sistemin silme onayı gösterilir.
- **Ayarlar:**
  - Varsayılan kalite ön ayarı (Wi-Fi ve mobil ayrı).
  - Yalnızca Wi-Fi.
  - Ağ gelince otomatik devam.
  - Kayıt klasörü (SAF).
  - Dosya adı şablonu.
  - Altyazı kaydetme ve tercih edilen dil.
  - Reklam engelleme.
- **Tema:** mavi vurgu (#1D4ED8, koyuda #60A5FA). Dinamik renk kapalı; açık ve koyu tema var.

## 3. Özellikler

| No | Özellik | Nerede | `:core` testi |
|---|---|---|---|
| F1 | Paylaş menüsü / "Birlikte aç" ile bağlantı alma | `LinkExtractor`, `MainActivity.handleIntent`, manifest SEND/VIEW | ✓ |
| F2 | Yalnızca ses (M4A) | `CandidateResolver.audioOnlyFrom`, `Remuxer(audioOnly)` | ✓ (HLS + DASH) |
| F3 | Ağ gelince otomatik devam | `NetworkMonitor`, `DownloadQueue.requeueNetworkFailures` | Kuyruk mantığı ✓, Android geri çağrısı ✗ |
| F4 | Altyazı (.vtt/.srt → .srt yan dosya) | `MediaSniffer.onSubtitle`, HLS SUBTITLES, `SubtitleFetcher` | ✓ (X-TIMESTAMP-MAP dahil; bozuk altyazı indirmeyi düşürmüyor) |
| F5 | Kalıcı sıra, duraklat/sürdür, kaldığı yerden devam | `DownloadQueue`, `queue.json`, `RangeDownloader` `.part.state` + If-Range | ✓ (paralel, tek akış, değişmiş dosya, HLS) |
| F6 | Segmentli DASH (Template/Timeline/Number/List) | `DashParser`, `DownloadPipeline` | ✓ |
| F7 | Kalite ön ayarları (Wi-Fi / mobil) | `QualityPreset.pick`, `AppSettings` | ✓ |
| F8 | Kayıt yeri (SAF) + dosya adı şablonu | `MediaStoreSaver.saveToTree`, `FileNameTemplate` | Şablon ✓, SAF ✗ |
| F9 | Zaman aralığı kırpma | `HlsTrim`, `MediaMuxerRemuxer(trim)` | HLS seçimi ve ffmpeg ✓, MediaMuxer ✗ |
| F10 | Çoklu sekme, yer imleri, geçmiş | `BrowserStore`, `BrowserRepository` | ✓ |
| F11 | yt-dlp ile tarama | `full` flavor: `YtDlpExtractor` (youtubedl-android 0.17.4) | ✗ |
| F12 | HDR→SDR, sinema iyileştirme | `Media3VideoProcessor` (Transformer 1.5.1) | Hat entegrasyonu ffmpeg ile ✓, Media3 ✗ |

Öneriler de uygulandı:

- erişilebilir sıralama düğmeleri;
- "Şimdi indir", seçilen işi sıranın başına alır;
- yinelenen ekleme engellenir;
- Cookie ve Authorization başlıkları diske yazılmaz;
- SAF izni kaybolursa dosya varsayılan klasöre kaydedilir ve kullanıcı uyarılır;
- Android 12+ ön plan servisi kısıtı (`ForegroundServiceStartNotAllowedException`) yakalanır.

## 4. Masaüstü (C#) düzeltmeleri, `fix/desktop-bugs`

| No | Düzeltme |
|---|---|
| TB-1 | Commit'lenmiş bin/obj/artifacts kaldırıldı |
| TB-2 | Araçlar izin diyalogundan önce indirilmiyor |
| TB-3 | Range isteğine 200 dönen sunucuda tek akışa geri dönülüyor; 206 ve Content-Range zorunlu |
| TB-4 | Paralel indirme `.part`'a yazıyor; boyut doğrulanınca yeniden adlandırılıyor |
| TB-5 | Segmentler `.part` üzerinden yazılıyor |
| TB-6 | yt-dlp stdout ve stderr eşzamanlı okunuyor |
| TB-7 | VLSub kullanıcı ajanı taklidi kaldırıldı; `VIDEOFETCHER_OPENSUBTITLES_UA` yoksa OpenSubtitles XML-RPC atlanıyor |
| TB-8 | HEAD reddedilirse `Range: 0-0` GET ile yoklanıyor |
| TB-9 | Var olan dosyanın üzerine yazılmıyor, `(2)` eki ekleniyor |
| TB-10 | Günlükte ve hata mesajlarında URL sorgusu maskeleniyor |
| TB-12 | Tek akışta ilerleme raporlanıyor ve eksik inme denetleniyor |
| TB-13 | Kullanılmayan `ParallelSegmentDownloader` silindi |
| TB-14 | `#EXT-X-BYTERANGE` ve MAP BYTERANGE destekleniyor |
| Ek | `AVERAGE-BANDWIDTH` yanlış eşleşmesi düzeltildi, `#EXT-X-SESSION-KEY` ile DRM tespiti eklendi, `ec-3` tanınıyor; xUnit testleri eklendi |

## 5. Eksik ve doğrulanmamış kısımlar

### Yapılmadı ya da doğrulanamadı

1. **Android uygulaması derlenmedi.** APK yok, lint yok, cihaz veya emülatör testi yok. İlk adım: `./gradlew :core:test :app:lintDebug :app:assembleLiteDebug`. Derleme hatası çıkarsa en olası yerler aşağıdaki 2. ve 3. madde.
2. **youtubedl-android API alan adları doğrulanmadı.** `VideoFormat` için url, vcodec, acodec, width, height, tbr, httpHeaders kullanıldı. `full` flavor bu yüzden derlenmeyebilir; `lite` bundan etkilenmez.
3. **Media3 Transformer kullanımı derlenmedi** (HDR tone-map sabiti, `HslAdjustment`, `Contrast`). Çalışma zamanında cihaz codec desteği de belirleyici.
4. **MediaMuxer kırpma:** anahtar kare hassasiyetinde ve yalnızca cihazda test edilebilir.
5. **Masaüstü C# değişiklikleri derlenmedi ve çalıştırılmadı.** `dotnet build` ve `dotnet test` gerekli.
6. **TB-11** (MainWindow'daki özyinelemeli kuyruk) düzeltilmedi; WinUI'de yeniden yapılandırma gerektiriyor.

### Bilinen sınırlamalar

7. **Sekmeler tek bir WebView'i paylaşıyor.** Sekme değişince sayfa yeniden yüklenir; sekme başına geri geçmişi yok.
8. **Çerezler kalıcı değil** (bilinçli güvenlik seçimi). Oturum isteyen bir siteden yarım kalan iş, uygulama yeniden başladıktan sonra 401/403 alabilir. Bu durumda sayfayı yeniden açıp tekrar eklemek gerekir.
9. **Android 12+ arka plan kısıtı:** ağ geri geldiğinde, uygulama arka plandaysa ön plan servisi başlatılamıyor. İş uygulama açılınca kaldığı yerden sürüyor. Tam arka plan devamı için WorkManager geçişi ayrı bir iş.
10. **`full` flavor GPL-3.0.** Lisans ve APK boyutu (+30 MB) yüzünden Google Play için uygun değil. Varsayılan `lite` flavor MIT.
11. **DASH:** çok periyotlu yayınlarda yalnızca ilk periyot indiriliyor ve kullanıcı uyarılıyor. Canlı (dynamic) MPD desteklenmiyor.
12. **Devam hassasiyeti** paralel indirmede 2 MB'lık parçalar; yarım parça yeniden iniyor. Weak ETag ile If-Range yapılmıyor ve dosya baştan iniyor.
13. **Altyazı videoya gömülmüyor;** MediaMuxer desteklemediği için ayrı `.srt` dosyası olarak kaydediliyor. Harici altyazı arama (OpenSubtitles) Android'e taşınmadı; resmî API anahtarı gerektiriyor, bu da ayrı bir karar.
14. **Space Grotesk/Inter fontları paketlenmedi;** sistem fontu kullanılıyor.
15. **"Birlikte aç" filtresinde BROWSABLE yok.** Uygulama varsayılan tarayıcı olmaya çalışmıyor, yalnızca açık seçimde görünüyor.
16. **"Dosyalar" sekmesi** yalnızca uygulamanın MediaStore'a eklediği dosyaları listeliyor. SAF ile seçilen klasöre kaydedilen dosyalar, o oturumdaki Sıra kartlarından açılabiliyor.
17. **Paket simgesi:** "Dosyalar" sekmesi `material-icons-core` içindeki ✓ (Done) simgesini kullanıyor. Klasör simgesi için `material-icons-extended` eklenmedi (APK boyutu).
18. **Binge modu** (masaüstünde bir sonraki bölüme otomatik geçiş) taşınmadı.

## 6. Önerilen sonraki adımlar

1. Android Studio'da `lite` derlemesi, lint ve gerçek cihazda §3 kabul ölçütleriyle uçtan uca deneme.
2. `full` flavor derleme hatalarının giderilmesi (youtubedl-android sürüm notlarıyla).
3. WorkManager ile arka planda devam.
4. Sekme başına WebView (bellek sınırıyla birlikte).
