# VideoFetcher → Android: Repo İncelemesi ve Taşıma Planı

İnceleme tarihi: 2026-11-29 · Başlangıç commit'i: `f20010a22f3a693e6b1bd42ff064a2c98b40bf81` (main, "Release v1.8.0 with top-bar update notification pill") · Çalışma dalı: `android-port` (main'den açıldı, çalışma alanında önceden yapılmış değişiklik yoktu).

## 1. Repo yapısı

- **Branch'ler:** yalnızca `main` (uzakta da yalnızca `origin/main`). Android dalı, modülü ya da Android ile ilgili kod **yok**.
- **Tag'ler:** `v1.7.2 … v1.7.7`, `v1.8.0`. Release sayfası ve issue listesi bu oturumda okunamadı (GitHub API erişimi bu oturuma verilmedi, web sayfası hız sınırına takıldı). Tag'ler klon üzerinden doğrulandı.
- **Commit geçmişi:** 12 commit, 2026-11-19 ile 2026-11-29 arasında. Hepsi Windows uygulaması üzerine.
- **Lisans:** MIT.
- **CI:** `.github/workflows/ci.yml`, `windows-latest` üzerinde `dotnet test` çalıştırıyor. `release.yml`, `v*` tag'inde self-contained win-x64 paketi ve eklenti ZIP'i yayınlıyor.
- **Platform:** .NET 10, WinUI 3 (Windows App SDK 2.7), WebView2, harici `yt-dlp.exe` / `ffmpeg.exe` / `ffprobe.exe`. Ayrıca Chrome/Edge MV3 eklentisi var (README'ye göre "In Development").

### Üretilmiş dosyalar ve üçüncü taraf ikilileri (repoya commit'lenmiş)

`.gitignore` `bin/`, `obj/` ve `artifacts/` klasörlerini dışlıyor, buna rağmen **287 üretilmiş dosya** repoda duruyor:

| Konum | Dosya sayısı | Not |
|---|---|---|
| `tests/VideoFetcher.UnitTests/bin` + `obj` | 219 | xUnit/TestPlatform DLL'leri, `testhost.exe`, yerelleştirme kaynakları |
| `src/VideoFetcher.Core/bin` + `obj` | 38 | Derleme çıktıları |
| `src/VideoFetcher.Infrastructure/bin` + `obj` | 24 | Derleme çıktıları |
| `artifacts/release/` | 6 | `VideoFetcher-win-x64.zip` (104 KB). İçinde yalnızca `VideoFetcher.Core.dll` ve iki abstraction DLL'i var, **uygulama exe'si yok**. Bu, eksik ve yanıltıcı bir paket. |

Bu dosyalar Android çalışmasına dahil edilmedi. Temizliği ayrı bir iş olarak öneriyorum (bkz. §4, TB-1).

## 2. Kaynak dosya envanteri

`dosya yolu | görevi | bağlı olduğu bileşenler | Android karşılığı`

| Dosya | Görevi | Bağımlılıklar | Android karşılığı |
|---|---|---|---|
| `src/VideoFetcher.Core/Models/MediaModels.cs` | Akış adayı, HLS segmenti, ilerleme ve iş durumu modelleri | — | `core/.../model/Models.kt` (birebir port; `JobState`'e `Cancelled` eklendi) |
| `Core/Interfaces/IServices.cs` | HLS parser, planlayıcı, indirici, dönüştürücü arayüzleri | Models | `core` içinde sınıflar ve `Remuxer` arayüzü |
| `Core/Interfaces/IIteration1Services.cs` | DASH parser, yt-dlp köprüsü, yüksek hızlı indirici arayüzleri | Models | DASH: port edildi. yt-dlp: **v1'de yok** (bkz. §5) |
| `Core/Interfaces/IIteration2Services.cs` | QR aktarım, bildirim, kütüphane arayüzleri | — | Bildirim: foreground service bildirimi. Kütüphane: MediaStore sorgusu. QR aktarım: anlamsız (dosya zaten telefonda) |
| `Core/Interfaces/ISubtitleService.cs` | Altyazı arama ve indirme arayüzü | — | v1'de yok (bkz. §5) |
| `Core/Services/HlsManifestParser.cs` | m3u8 master/media ayrıştırma, AES tespiti, ayrı ses ve altyazı grupları | Regex | `core/.../hls/HlsParser.kt` (port + BYTERANGE/SAMPLE-AES koruması) |
| `Core/Services/DashManifestParser.cs` | MPD ayrıştırma, ContentProtection (DRM) tespiti | XDocument | `core/.../dash/DashParser.kt` (port + tek dosya/segmentli ayrımı, XXE kapalı) |
| `Core/Services/ConversionPlanner.cs` | ffmpeg argüman planı (remux ya da transcode) | — | Gerek yok. Android'de yalnızca kayıpsız remux var (MediaMuxer) |
| `Infrastructure/DependencyInjection/ServiceCollectionExtensions.cs` | DI kaydı, HTTP/2-3 HttpClient (128 bağlantı) | MS DI | `AppGraph` (elle kurulan tekil nesneler) |
| `Infrastructure/Download/HighSpeedDownloadManager.cs` | 32→64 kanallı AIMD paralel range indirici, HLS segment indirici, TS sync temizleme ve ikili birleştirme | HttpClient | `core/.../download/RangeDownloader.kt`, `HlsSegmentDownloader.kt`, `SegmentMerger.kt` (port + hata düzeltmeleri, mobil için 2→8 kanal) |
| `Infrastructure/Download/ParallelSegmentDownloader.cs` | Eski 8 kanallı indirici. **DI'da kayıtlı değil, kullanılmıyor (ölü kod)** | — | Taşınmadı |
| `Infrastructure/Extractors/YtDlpExtractorBridge.cs` | `yt-dlp.exe` ile sayfa tarama ve indirme | Process, yt-dlp.exe, ffmpeg.exe | v1'de yok (bkz. §5) |
| `Infrastructure/Bootstrap/ToolBootstrapService.cs` | yt-dlp/ffmpeg exe'lerini `%LocalAppData%`'ya indirme, haftalık `yt-dlp -U` | HttpClient, ZipFile, Process | Gerek yok. Android'de harici exe çalıştırılmıyor |
| `Infrastructure/Media/FfmpegConversionEngine.cs` | Remux, ayrı ses+video mux, AAC düzeltme, HDR→SDR, sinema iyileştirme, kırpma, altyazı gömme, ffprobe sorguları | ffmpeg.exe, ffprobe.exe | Remux ve mux: `app/.../media/MediaMuxerRemuxer.kt` (MediaExtractor + MediaMuxer). Diğerleri v1'de yok |
| `Infrastructure/Library/InMemoryAndJsonLibraryService.cs` | JSON kütüphane indeksi | — | DI'da kayıtlı ama **UI kullanmıyor**. UI klasörü doğrudan tarıyor. Android: MediaStore sorgusu |
| `Infrastructure/Notifications/WindowsToastNotificationService.cs` | Bildirim taslağı (yalnızca log yazıyor, gerçek toast yok) | ILogger | İndirme bildirimi (foreground service) |
| `Infrastructure/Subtitles/OpenSubtitlesService.cs` | IMDb/TVmaze ID çözümleme, OpenSubtitles XML-RPC (VLSub kullanıcı ajanı taklidiyle), Stremio, Podnapisi | HttpClient | v1'de yok (bkz. §5, TB-7) |
| `Infrastructure/Transfer/KestrelQrTransferService.cs` | Telefona Wi-Fi üzerinden dosya aktarımı (Kestrel) | ASP.NET Core | Gerek yok. Paylaşım için Android "Paylaş" menüsü kullanılıyor |
| `src/VideoFetcher.App/App.xaml(.cs)` | Uygulama girişi, DI kurulumu, WebView2 argümanları | WinUI | `MainActivity`, `VideoFetcherApp` |
| `App/MainWindow.xaml` | Sekmeli tarayıcı, adres çubuğu, yer imi/geçmiş/kütüphane flyout'ları, yüzen indirme paneli (HUD) | WinUI | Compose ekranları: `HomeScreen`, `BrowserScreen`, `LibraryScreen` |
| `App/MainWindow.xaml.cs` (1333 satır) | Tüm UI mantığı, aday toplama, alaka skoru, indirme hattı, kuyruk, kütüphane, güncelleme | Tüm servisler | `MainViewModel`, `DownloadEngine` (core), `DownloadService` |
| `App/Sniffing/WebView2CdpSniffer.cs` | Enjekte JS (fetch/XHR/video/track kancaları, EME tespiti) ve `WebResourceResponseReceived` ile medya yakalama | WebView2 | `app/.../browser/MediaSniffer.kt` (WebView + `shouldInterceptRequest` + JS köprüsü) |
| `App/VideoFetcher.App.csproj`, `app.manifest`, `Assets/*` | Proje, manifest, ikonlar | — | `app/build.gradle.kts`, `AndroidManifest.xml`, adaptive icon |
| `tests/VideoFetcher.UnitTests/*.cs` (2 dosya, 7 test) | HLS, DASH, yt-dlp JSON, planlayıcı, TS sync testleri | xUnit | `core/src/test` içinde Kotlin karşılıkları ve ek testler |
| `extensions/chrome-mv3/*` (6 dosya) | MV3 eklentisi: webRequest ile yakalama, popup, saf JS TS→MP4 transmuxer | Chrome API | Android'e taşınmıyor. `ts2mp4.js` mantığının yerini MediaMuxer alıyor |
| `scripts/install.ps1`, `scripts/package-release.ps1` | Windows kurulumu ve paketleme | PowerShell | `./gradlew assembleDebug` |
| `.github/workflows/*.yml` | Windows CI | Actions | Öneri: Android CI işi (henüz eklenmedi, kapsam dışı) |

## 3. Uygulamanın gerçekte nasıl çalıştığı

**Çalıştırma denemesi:** Bu ortam Linux. WinUI 3 + WebView2 uygulaması çalıştırılamadı, `dotnet` da kurulu değil, bu yüzden mevcut testler de koşturulamadı. Aşağıdaki akış **koddan izlenmiştir**, çalıştırılarak doğrulanmamıştır.

### Uçtan uca akış (bağlantıdan dosyaya)

1. **Giriş bir URL değil, bir web sayfası.** Kullanıcı `AddressBox`'a adres ya da arama metni yazar (`MainWindow.xaml.cs:1301 OnAddressKeyDown`). Nokta içeren ve boşluk içermeyen metin URL sayılır, gerisi Google aramasına gider. Sayfa gömülü WebView2 sekmesinde açılır. **Doğrudan bir `.m3u8`/`.mp4` URL'si verilirse de aynı yoldan geçer**: WebView o adrese gider, sniffer yanıtı yakalar.
2. **Yakalama** (`WebView2CdpSniffer.AttachAsync`):
   - Her belgeye enjekte edilen JS: `fetch`/XHR yanıtlarında `#EXTM3U`, `<MPD` ve `WEBVTT` arar; `<video>`/`<source>`/`<track>` öğelerini MutationObserver ile tarar; `requestMediaKeySystemAccess` çağrılırsa DRM bildirir.
   - `WebResourceResponseReceived`: URL/MIME eşleşmesi, ardından ilk 1 KB'ta magic byte kontrolü (`ftyp`, EBML).
   - İzin verilen başlıklar (`Referer`, `Origin`, `User-Agent`, `Cookie`, `Authorization`…) ve WebView çerezleri adayla birlikte saklanır (`BuildSafeHeadersAsync`).
3. **Analiz** (`OnMediaDetected`, satır 556): HLS ise manifest çekilir ve `HlsManifestParser` çalışır. `#EXT-X-KEY` NONE dışında bir değerse "DRM" kabul edilip engellenir (AES-128 dahil). Master playlist'te her varyant ayrı aday olur. Süre ilk varyanttan hesaplanır, ayrı ses grubu `SeparateAudioUrl`'e yazılır. DASH'te ContentProtection varsa engellenir, her video Representation bir aday olur.
4. **Kalite seçenekleri** manifestten gelir. `CalculateRelevance` (satır 677) süre, çözünürlük, bant genişliği ve reklam kalıplarına göre 0–100 arası puan verir. 40 ve üstü "birincil", altı "diğer" listesine düşer. Etiketler `FormatQualityLabel` ile üretilir, tahmini boyut süre × bant genişliğinden hesaplanır.
5. **İndirme** (`ExecuteDownloadJobAsync`, satır 808):
   - HLS: media playlist alınır. HTTP başarısız olursa WebView içinden `fetch` ile denenir (`FetchTextWithWebViewFallbackAsync`). Segmentler `HighSpeedDownloadManager.DownloadHlsSegmentsAsync` ile 32→64 kanalda `%TEMP%\vf_xxx\seg_00000.ts` dosyalarına iner, ikili olarak `combined_stream.{ts|mp4|aac}` dosyasında birleştirilir (sahte PNG başlıkları atlanır). Ardından ffmpeg remux edilir. Ayrı ses varsa o da indirilip mux edilir. Ses çıkmazsa sekmedeki diğer HLS akışları ses için denenir, en son yt-dlp'ye düşülür.
   - DASH: **doğrudan `yt-dlp.exe`'ye devredilir** (satır 968–972).
   - Doğrudan dosya: `DownloadDirectRangeParallelAsync` (HEAD ile range desteği yoklanır, 2/4/8 MB parçalar), ardından ffprobe ile ses kodeği AAC değilse AAC'ye çevrilir.
   - Son işlem: isteğe bağlı kırpma (`-ss/-to -c copy`), HDR→SDR ya da sinema iyileştirme (yeniden kodlama), seçilmişse altyazı indirip `mov_text` olarak gömme.
6. **İlerleme:** `IProgress<DownloadProgress>` → UI. `_maxProgressPct` ile değer yalnızca artar. Ses akışının ilerlemesi video ilerlemesini geriye çekmesin diye ikinci aşamada sıfırlanıyor.
7. **Kayıt:** `%USERPROFILE%\Videos\VideoFetcher\{başlık}_{çözünürlük}{_Trim|_Cinema|_SDR}{_TR-Sub}_{HHmmss}.mp4`. Geçici klasörler silinir.
8. **Kuyruk:** Bellek içi `Queue`. Uygulama kapanınca kaybolur. İşler sırayla yürür.
9. **Kütüphane:** Videos klasöründeki son 40 `.mp4` listelenir; oynat, sil ve klasörü aç işlemleri var.

### README / kod / doğrulama karşılaştırması

| İddia (README) | Kodda | Doğrulandı mı | Fark |
|---|---|---|---|
| HTTP/2 & HTTP/3 | HTTP/2 isteniyor (`RequestVersionOrHigher`); `EnableMultipleHttp3Connections` var ama HTTP/3 için `DefaultRequestVersion` 3.0 değil | Hayır (çalıştırılamadı) | HTTP/3 fiilen etkin görünmüyor |
| 64 kanal adaptif indirme | Var (`AdaptiveChannelGate`) | Kod düzeyinde | — |
| DRM korumalı içeriği engelleme | Var. HLS AES-128 de DRM sayılıp engelleniyor | Kod düzeyinde | AES-128 teknik olarak DRM değil, ama engelleme davranışı korundu |
| DASH indirme | Yalnızca yt-dlp üzerinden | — | Kendi DASH segment indiricisi yok |
| Altyazı gömme | Var (`EmbedSoftSubtitleAsync`) | — | — |
| Kuyruk, kırpma, binge modu | Var (bellek içi kuyruk) | — | Kalıcı değil |
| İlk açılışta izinle araç kurulumu | Dialog var. **Ancak `App.OnLaunched` (`App.xaml.cs:48`) diyalogdan önce `EnsureToolsReadyAsync`'i çağırıyor.** yt-dlp yoksa bu çağrı izin beklemeden tüm araçları indirir | — | README ile çelişiyor (TB-2) |
| Bildirimler | `WindowsToastNotificationService` yalnızca log yazıyor | — | Gerçek bildirim yok |
| Ses çıkarma, devam ettirme, toplu indirme | **Yok** | — | README de iddia etmiyor |

### Masaüstüne bağlı noktalar

- **Harici çalıştırılabilirler:** `yt-dlp.exe`, `ffmpeg.exe`, `ffprobe.exe` (`YtDlpExtractorBridge`, `FfmpegConversionEngine`, `ToolBootstrapService`); `powershell.exe` ile kendi kendini güncelleme (`MainWindow.xaml.cs:156,185`); `explorer.exe` (satır 1331).
- **Sabit yollar:** `%LocalAppData%\VideoFetcher\tools`, `%LocalAppData%\Microsoft\WinGet\Links`, `SpecialFolder.MyVideos`, `Path.GetTempPath()`.
- **Platforma özel UI:** WinUI 3 XAML, WebView2 `CoreWebView2` olayları, `Windows.ApplicationModel.DataTransfer.Clipboard`.
- **GPU kodlayıcılar:** NVENC/QSV/AMF.
- **Servis anahtarı:** yok. OpenSubtitles XML-RPC isteklerinde başka bir istemcinin (VLSub) kullanıcı ajanı kullanılıyor (TB-7).

## 4. Teknik borç ve hatalar (öncelik sırasıyla)

| ID | Dosya:satır | Sorun | Etki | Android'de |
|---|---|---|---|---|
| TB-3 | `HighSpeedDownloadManager.cs:255-262` | Range isteğine sunucu `200` + tam gövde dönerse `EnsureSuccessStatusCode` kabul ediyor ve tüm dosya parçanın ofsetine yazılıyor | **Bozuk dosya**, başarılı görünür | Düzeltildi: `206` ve `Content-Range` zorunlu, parça boyu doğrulanıyor |
| TB-4 | `HighSpeedDownloadManager.cs:70` | Paralel indirme doğrudan nihai `dl.mp4`'ye `FileMode.Create` ile yazıyor, boyut önceden ayrılıyor | Yarım dosya tam boyutlu görünür | `.part` dosyası, ardından doğrulama ve yeniden adlandırma |
| TB-5 | `HighSpeedDownloadManager.cs:130-137` | Segment dosyası mevcutsa yeniden kullanılıyor. Önceki denemeden yarım kalmış segment kontrolsüz birleştirilir. Klasör her seferinde yeni GUID olduğu için şu an pratikte tetiklenmiyor, ama tasarım riskli | Bozuk birleştirme | Segment önce `.part`'a yazılıyor, tamamlanınca adı değişiyor. Yalnızca tamamlanmışlar yeniden kullanılıyor |
| TB-6 | `YtDlpExtractorBridge.cs:86-87, 167-176`; `FfmpegConversionEngine` | stdout ile stderr ardışık okunuyor. stderr tamponu dolarsa süreç kilitlenebilir | Takılan indirme | Android'de süreç yok |
| TB-8 | `HighSpeedDownloadManager.cs:228-233` | HEAD'i reddeden (405/403) sunucularda range desteği "yok" sayılıyor, durum kodu kontrol edilmiyor | Yavaş indirme ya da hata | HEAD başarısızsa `Range: bytes=0-0` GET ile yoklama |
| TB-9 | `MainWindow.xaml.cs:833,1052` | Dosya adı yalnızca saat (`HHmmss`) ile benzersizleşiyor, `File.Move(..., overwrite: true)` | Aynı saniyede ya da ertesi gün aynı saatte **mevcut dosyanın üzerine yazılır** | Çakışmada `(2)` eki; MediaStore'a güvenli ekleme |
| TB-10 | `MainWindow.xaml.cs:1058` | Teknik günlükte tam URL (sorgu parametreleri, token'lar) gösteriliyor ve kopyalanabiliyor | Gizli parametre sızıntısı | Loglarda sorgu kısmı maskeleniyor (`UrlRedactor`) |
| TB-2 | `App.xaml.cs:48` | İzin diyalogundan önce araç indirmesi başlıyor | Kullanıcı onayı atlanıyor | Yok |
| TB-11 | `MainWindow.xaml.cs:440-445, 1089-1094` | Kuyruk ve binge, `ExecuteDownloadJobAsync`'i özyinelemeli çağırıyor. Durum yalnızca bellekte. `_downloadCts` her işte değişiyor | Kuyruk uygulama kapanınca kaybolur | v1: tek bir yürütücü, sıralı kuyruk (bellekte) |
| TB-12 | `HighSpeedDownloadManager.cs:53` | Tek akış dalında ilerleme hiç raporlanmıyor, yalnızca bitişte %100 | Belirsiz ilerleme | Bayt bazlı ilerleme; boyut bilinmiyorsa belirsiz gösterge |
| TB-13 | `ParallelSegmentDownloader.cs` | Kullanılmayan sınıf | Bakım yükü | Taşınmadı |
| TB-1 | repo kökü | 287 üretilmiş dosya ve eksik release ZIP'i commit'lenmiş | Repo şişkinliği, yanıltıcı paket | Ayrı temizlik önerisi (bu dalda dokunulmadı) |
| TB-7 | `OpenSubtitlesService.cs:15,164,261` | Başka bir istemcinin (VLSub) User-Agent'ı taklit edilerek OpenSubtitles API'si kullanılıyor | Hizmet şartlarına aykırılık ve engellenme riski; mağaza yayınında sorun | Taşınmadı. Kendi API anahtarıyla resmî REST API'si önerilecek (ücretli/kotalı olabilir → ayrı karar) |
| TB-14 | `HlsManifestParser.cs` | `#EXT-X-BYTERANGE` desteklenmiyor. Aynı URL'den byte-range segmentler tam dosya olarak tekrar tekrar iner | Devasa ve bozuk çıktı | Parser BYTERANGE'i tespit ediyor, akış "desteklenmiyor" diye işaretleniyor |

## 5. Android teknoloji kararları

- **Dil ve UI: Kotlin + Jetpack Compose (Material 3).** Repoda Android UI yok; yeni projede Compose, Google'ın varsayılanı ve tek dosyada durum ile UI'ı izlenebilir kılıyor. XML/View'u gerektiren bir miras yok. Çapraz platform (.NET MAUI) değerlendirildi: Core/Infrastructure kodunun **değerli kısmı ffmpeg/yt-dlp süreçleri**, MAUI'de de çalışmaz. Geriye kalan saf C# mantığı (~400 satır parser) Kotlin'e taşımaktan daha pahalı bir çalışma zamanı getirir.
- **Modüller:**
  - `:core`: saf Kotlin/JVM. Parser, alaka skoru, dosya adı, paralel indirici, HLS segment indirici, birleştirici, indirme hattı. Android'e bağımlı değil, bu yüzden JVM'de test edilebilir.
  - `:app`: Android. Compose UI, ViewModel, foreground service, MediaMuxer remuxer, MediaStore kaydı, WebView sniffer.
- **Medya birleştirme: platformun `MediaExtractor` + `MediaMuxer` sınıfları (ek bağımlılık yok).** Karşılaştırma:

  | Seçenek | APK etkisi | Lisans | Bakım | Karar |
  |---|---|---|---|---|
  | MediaExtractor + MediaMuxer | 0 | Platform | Platform | **Seçildi**: kayıpsız TS/fMP4 → MP4 ve ayrı video+ses mux |
  | Media3 Transformer | ~2–4 MB | Apache-2.0 | Aktif | Yedek. Yeniden kodlama (HDR→SDR, sinema modu) gerekirse |
  | FFmpegKit | 30–60 MB / ABI | LGPL/GPL | Proje Ocak 2025'te emekliye ayrıldı, ikililer kaldırıldı | Reddedildi |
  | youtubedl-android (yt-dlp + Python) | ~30 MB+ | GPL-3.0 (sarmalayıcı) | Topluluk | v1'de yok. Lisans etkisi ve Play politikası ayrı bir karar gerektiriyor |

  MediaMuxer kodek kısıtları: MP4'te H.264/H.265/AV1 video ve AAC ses. VP9/Opus MP4'e yazılamaz, WebM çıktı gerekir. Bu durumda kullanıcıya açık hata gösteriliyor.
- **Arka plan:** `DownloadService` (foreground service, `foregroundServiceType="dataSync"`). İş kullanıcı tarafından başlatılıyor ve süresi belli değil. Android 14+ tip bildirimi zorunlu. Android 15'te dataSync için 24 saatte 6 saat sınırı var: `onTimeout` iptal edip "zaman aşımı" hatası yazıyor. WorkManager değerlendirildi: 10 dakika sınırını aşmak için yine foreground gerekiyor ve UI'a canlı ilerleme aktarmak dolaylı. `DownloadManager` (sistem) HLS birleştiremediği için yetersiz.
- **Depolama:** API 29+ MediaStore `Movies/VideoFetcher` (izin yok, `IS_PENDING` ile). API 26–28: `WRITE_EXTERNAL_STORAGE` (`maxSdkVersion=28`) ve genel Movies klasörü + MediaScanner. Geçici dosyalar `cacheDir/work/{jobId}` altında.
- **SDK:** `minSdk 26`, `targetSdk 35`, `compileSdk 35`, AGP 8.7.3, Kotlin 2.0.21, Gradle 8.14.3 (wrapper), JDK 17 (21 de çalışır).
- **Ağ:** `HttpURLConnection` (ek bağımlılık yok, JVM ve Android'de aynı). HTTP/2 yok, bu yüzden paralellik bağlantı sayısıyla sağlanıyor: mobilde 2→8 kanal (64 kanal pil ve CDN hız sınırı açısından mobil için uygun değil).

## 6. İşlev tablosu

| İşlev | Mevcut davranış ve dayanağı | Android yaklaşımı | Test senaryosu | Engel veya bağımlılık |
|---|---|---|---|---|
| Sayfada medya yakalama | WebView2 + JS kancaları + yanıt olayları (`WebView2CdpSniffer.cs`) | Android WebView, aynı JS kancaları (`addJavascriptInterface`), `shouldInterceptRequest` ile URL/başlık yakalama, magic byte için hafif GET | Örnek HLS sayfası açılır, aday listesi dolar | WebView yanıt gövdesini vermiyor, URL/MIME + JS kancası yeterli. Cihazda doğrulanmadı |
| Doğrudan bağlantı analizi | Adres çubuğu → WebView → sniffer | Ana ekranda bağlantı alanı: `.m3u8`/`.mpd`/video URL'si doğrudan analiz edilir, sayfa URL'si tarayıcıda açılır | m3u8 URL'si → kalite listesi | — |
| HLS master/varyant seçimi | `HlsManifestParser` | `HlsParser` (port) | JVM birim testi | — |
| HLS indirme + birleştirme | 32→64 kanal, TS sync temizleme | `HlsSegmentDownloader` (2→8 kanal) + `SegmentMerger` | JVM uçtan uca (yerel HTTP sunucusu, ffmpeg ile üretilmiş gerçek HLS) | — |
| TS/fMP4 → MP4 remux | ffmpeg `-c copy` | `MediaMuxerRemuxer` | Cihazda | **Burada derlenmedi/çalıştırılmadı** (Android SDK yok) |
| Ayrı ses akışı mux | ffmpeg iki giriş | MediaMuxer iki extractor | Cihazda | Aynı |
| DASH | Parser + yt-dlp | Tek dosyalı (BaseURL) Representation'lar doğrudan indirilip mux ediliyor; SegmentTemplate/SegmentList "desteklenmiyor" mesajı veriyor | JVM birim testi | Segmentli DASH için ileride segment indirici gerekir |
| DRM/AES engeli | EME kancası, ContentProtection, EXT-X-KEY | Aynı. Ek olarak SAMPLE-AES | Birim testi | — (aşma yok) |
| Doğrudan dosya paralel indirme | Range + AIMD | `RangeDownloader` (206 doğrulaması, `.part`) | Yerel sunucu: range'li, range'siz, 200 dönen yalancı range sunucusu | — |
| Kalite etiketi ve alaka puanı | `CalculateRelevance`, `FormatQualityLabel` | Port | Birim testi | — |
| İlerleme / iptal | `IProgress`, `CancellationToken` | `StateFlow`, coroutine iptali, bildirim | Yerel sunucuda iptal | — |
| Kuyruk | Bellek içi, sıralı | Bellek içi, sıralı (servis yaşadığı sürece) | Yerel: iki iş sırayla | Kalıcı kuyruk = yeni özellik (yol haritası) |
| Kütüphane (listele/oynat/sil) | Videos klasörü, son 40 mp4 | MediaStore sorgusu, `ACTION_VIEW`, paylaş, sil (API 30+ silme onayı) | Cihazda | — |
| Reklam alan adı engeli | 14 alan adı, `WebResourceRequested` | Aynı liste, `shouldInterceptRequest` boş yanıt | Cihazda | — |
| Ses kodeği uyumluluğu (AAC'ye çevirme) | ffprobe + ffmpeg | MediaMuxer desteklemiyorsa açık hata. Yeniden kodlama yok | — | Transcode = Media3 Transformer (yol haritası) |
| Kırpma, HDR→SDR, sinema iyileştirme | ffmpeg filtreleri | **v1'de yok** | — | Media3 Transformer gerekir. Efor orta |
| Altyazı (site içi yakalama, harici arama, gömme) | Sniffer + OpenSubtitles/Podnapisi + mov_text | **v1'de yok** | — | MediaMuxer altyazı izini desteklemiyor; harici arama TB-7 nedeniyle yeniden tasarım ister |
| yt-dlp ile tarama | `yt-dlp.exe --dump-single-json` | **v1'de yok** | — | Python gömme + GPL + Play politikası: ayrı karar |
| Çoklu sekme, yer imleri, geçmiş | WinUI sekme şeridi, JSON durum dosyası | v1: tek tarayıcı ekranı. Sekme/yer imi/geçmiş yok | — | Düşük öncelik. Yol haritasına alındı |
| Binge modu | Süresi 10 dakikadan uzun ilk akışı otomatik indirme | v1'de yok | — | Kuyruk kalıcılığına bağlı |
| QR aktarım | Kestrel | Gerek yok (dosya zaten telefonda; Paylaş menüsü var) | — | — |
| Uygulama güncelleme | GitHub API + PowerShell | v1'de yok | — | Mağaza dışı dağıtım kararı |

## 7. Uygulama sırası ve "tamam" ölçütleri

1. **Proje kurulumu:** `android/` kökünde `settings.gradle.kts`, `:core`, `:app`, Gradle Wrapper. *Tamam:* Android Studio `android/` klasörünü açar; `./gradlew :core:test` ve `:app:assembleDebug` görevleri tanımlıdır.
2. **İlk gerçek indirme (core):** Yerel HTTP sunucusundan gerçek MP4 ve gerçek HLS (ffmpeg ile üretilmiş) indirilir. *Tamam:* Çıktı dosyasının boyutu ve SHA-256'sı kaynakla eşleşir; HLS çıktısını ffprobe geçerli video+ses olarak okur.
3. **Mevcut işlevlerin taşınması:** Parser, alaka skoru, sniffer, remux, MediaStore, servis, UI. *Tamam:* C# testlerinin Kotlin karşılıkları geçer; UI'daki her kontrol gerçek bir işleve bağlıdır.
4. **Hata senaryoları:** 404, 200 dönen yalancı range, bağlantı kopması ve yeniden deneme, iptal, boş/hatalı bağlantı, DRM, Türkçe karakterli ve geçersiz dosya adları, yer yetersizliği. *Tamam:* Her biri için JVM testi ya da açık kullanıcı mesajı; başarısız iş asla "tamamlandı" görünmez ve `.part` dosyaları silinir.
5. **Cihazda doğrulama:** debug APK kurulumu, gerçek indirme, dosyayı açma. *Tamam:* Ekran görüntüleri ve test tablosu. **Bu ortamda yapılamıyor** (SDK, emülatör ve paket indirme yok). Adımlar teslimat bölümünde.
6. **Teslimat:** `android-port` dalı, git bundle/patch, çalıştırma talimatları.
