# VideoFetcher iOS — Özellik Listesi ve Test Durumu

Kaynak: `android` dalı, sürüm **0.13.2** (commit `740859c`). iOS portu: `ios` dalı, `ios/` klasörü.

Durum sütunu:
- **A ✅** — Android'de JUnit testi geçti (130/130)
- **S ✅** — Swift karşılık testi GitHub Actions'ta hem macOS hem Windows'ta geçti (130/130, ffmpeg'li medya testleri dahil, hiçbiri atlanmadı)
- **UI** — Uygulama katmanında; derleniyor (imzasız IPA üretiliyor), otomatik testi yok, cihazda elle denenir

## Test sonucu (CI)

| Ortam | Derleyici | Sonuç |
|---|---|---|
| Android core (JUnit, yerel) | Kotlin | 130/130 |
| macOS 15 (Intel) `swift test -c release` | Swift (Xcode) | 130/130 |
| Windows Server `swift test -c release` | Swift 6.3.3 | 130/130 |
| iOS uygulaması `xcodebuild` (iphoneos, imzasız) | Xcode (macos-latest) | BUILD SUCCEEDED → `VideoFetcher-unsigned.ipa` |

Port sırasında testlerin bulduğu ve düzeltilen sorunlar:
- Paralel indirmede ilerleme yayınları eşzamanlı gelince sırası bozulabiliyordu (bayt sayacı geri gidiyordu) → yayın kilit altında yapılıyor.
- Giriş eşlemesi, boşluk toleransı yüzünden girişten önceki konuşmaya ~10 sn taşabiliyordu → uçlarda 2 sn'lik yoğunluk penceresiyle kırpma eklendi.
- Paylaş uzantısı uzantıya kapalı API kullanıyordu (Xcode reddetti) → yalnız uzantı API'si.
- Yeni iOS SDK'sındaki `StreamProtocol` adıyla çakışma → uygulamada nitelikli ad.

## 1. Algılama ve ayrıştırma (core)

| # | Özellik | Android | iOS karşılığı | Test |
|---|---|---|---|---|
| 1 | Tarayıcıda medya isteği yakalama (sniffer) | WebView JS + `shouldInterceptRequest` | WKWebView user script `sniffer.js` + `vf` message handler | UI |
| 2 | Medya sınıflandırma (HLS/DASH/MP4/altyazı/reklam) | `MediaClassifier` | `MediaClassifier.swift` | A ✅ S ✅ |
| 3 | HLS master/media playlist ayrıştırma, varyant/ses/altyazı grupları | `HlsParser` | `HlsParser.swift` | A ✅ S ✅ |
| 4 | DASH MPD ayrıştırma (SegmentTemplate/List/Base) | `DashParser` | `DashParser.swift` + taşınabilir `Xml` | A ✅ S ✅ |
| 5 | Aday çözümleme, kaynak yarışı (en hızlı CDN) | `CandidateResolver`, `SourceRace` | aynı adlarla | A ✅ S ✅ |
| 6 | Bölüm/sezon tanıma, dosya adı üretimi, çevrimiçi ad iyileştirme | `Episodes`, `MediaNamer` | aynı | A ✅ S ✅ |
| 7 | Etiketler (çözünürlük/bitrate/dil) | `Labels` | aynı | A ✅ S ✅ |

## 2. İndirme motoru

| # | Özellik | Android | iOS | Test |
|---|---|---|---|---|
| 8 | Çok kanallı Range indirme, devam ettirme | `RangeDownloader` | `RangeDownloader.swift` (URLSession delegate, backpressure) | A ✅ S ✅ |
| 9 | Uyarlanabilir paralellik (AdaptiveGate), takılma algılama | `AdaptiveGate` | aynı | A ✅ S ✅ |
| 10 | HLS segment indirme, yeniden deneme | `HlsSegmentDownloader` | aynı | A ✅ S ✅ |
| 11 | Segment birleştirme, monoton ilerleme | `SegmentMerger`, `MonotonicProgress` | aynı | A ✅ S ✅ |
| 12 | Hız sınırı (throttle), boş alan kontrolü | `Throttle` | aynı | A ✅ S ✅ |
| 13 | CDN simülasyonu (403/429/yavaş sunucu) | test | `CdnSimTests` | A ✅ S ✅ |
| 14 | İndirme kuyruğu, kalıcı iş kayıtları | `DownloadQueue`, `JobRecord` | aynı + `DownloadCoordinator` | A ✅ S ✅ |
| 15 | Arka planda indirme | Foreground service | `beginBackgroundTask` + `BGProcessingTask`, ön plana dönünce devam | UI |
| 16 | Ağ türüne göre (yalnız Wi‑Fi) | ConnectivityManager | `NWPathMonitor` | UI |

## 3. Medya işleme

| # | Özellik | Android | iOS | Test |
|---|---|---|---|---|
| 17 | Hızlı MP4 (TS → MP4 remux, yeniden kodlama yok) | `TsToMp4` | saf Swift `TsToMp4.swift` (AVFoundation .ts açamaz) | A ✅ S ✅ (ffprobe ile doğrulama, yoksa skip) |
| 18 | MP4'e altyazı gömme (mov_text) | `Mp4SubtitleEmbedder` | aynı | A ✅ S ✅ |
| 19 | HLS kırpma (başlangıç/bitiş) | `HlsTrim` | aynı | A ✅ S ✅ |
| 20 | Küçültme (shrink planı) | `ShrinkPlan` + Media3 Transformer | `ShrinkPlan` + `AVAssetReader/Writer` | A ✅ S ✅ / UI |
| 21 | Altyazıyı videoya yakma | Transformer overlay | AVVideoComposition + CoreAnimation | UI |
| 22 | Galeriye kaydetme | MediaStore | `PHPhotoLibrary` | UI |

## 4. Altyazı

| # | Özellik | Android | iOS | Test |
|---|---|---|---|---|
| 23 | SRT/VTT/ASS ayrıştırma ve dönüştürme | `Subtitles` | aynı | A ✅ S ✅ |
| 24 | Dil tahmini | `SubtitleLang`, `SubtitleGuesser` | aynı | A ✅ S ✅ |
| 25 | Çevrimiçi altyazı arama | `OnlineSubtitles` | aynı | A ✅ S ✅ |
| 26 | Altyazı senkron (ses ile hizalama) | `SubtitleSync` | aynı | A ✅ S ✅ |
| 27 | Altyazı çözümleyici (gömülü/harici/çevrimiçi öncelik) | `SubtitleResolver` | aynı | A ✅ S ✅ |

## 5. Giriş (intro) atlama — 0.12/0.13

| # | Özellik | Android | iOS | Test |
|---|---|---|---|---|
| 28 | Ses parmak izi | `AudioFingerprint` | aynı | A ✅ S ✅ |
| 29 | Bölümler arası ortak intro bulma | `IntroDetector`, `EpisodePrints` | aynı + `IntroAnalyzer` actor | A ✅ S ✅ |
| 30 | Atlama noktaları, kaynaklar (site/tahmin) | `SkipPoints`, `SkipSources` | aynı | A ✅ S ✅ |
| 31 | Oynatıcıda "Girişi atla" düğmesi | Media3 | AVPlayer `PlayerView` | UI |

## 6. Uygulama / arayüz

| # | Özellik | Android | iOS | Test |
|---|---|---|---|---|
| 32 | Dahili tarayıcı, sekmeler, geçmiş, yer imleri | Compose + WebView | SwiftUI + WKWebView, `BrowserStore` | A ✅ (store) / UI |
| 33 | Reklam engelleme | istek filtresi | `WKContentRuleList` | UI |
| 34 | Ses düzeyi hafızası (site başına) | `VolumeMemory` | aynı | UI |
| 35 | Paylaş menüsünden link alma | Intent filter | Share Extension → `videofetcher://` + pano yedeği | UI |
| 36 | Oynatıcı, kaldığı yerden devam, hız | Media3 | AVKit, `PlaybackStore` | UI |
| 37 | Ekran yansıtma | Chromecast | **AirPlay** (`AVRoutePickerView`) | UI |
| 38 | Kasa (gizli klasör) | şifreli depolama + biyometri | CryptoKit AES‑GCM + Keychain `.userPresence` + Face ID | UI |
| 39 | Bildirimler | NotificationManager | `UNUserNotificationCenter` | UI |
| 40 | Dosyalar | uygulama klasörü | `Documents/VideoFetcher` (Dosyalar uygulamasında görünür) | UI |
| 41 | Ayarlar (kalite, kanal, Wi‑Fi, dil…) | `AppSettings` | aynı + `SettingsStore` | A ✅ S ✅ |

## iOS'ta olmayan / farklı olanlar

- **yt-dlp (full flavor)**: iOS'ta Python/harici ikili çalıştırılamaz; yalnızca yerleşik çözümleyici var.
- **Chromecast → AirPlay.** Google Cast SDK eklenebilir ama ücretsiz imzada sorun çıkarabilir.
- **Arka plan**: iOS uzun süreli arka plan indirmeye izin vermez; ~30 sn + sistemin verdiği BGProcessingTask süresi, sonra ön plana dönünce devam eder.
- **Dağıtım**: App Store'a uygun değil → imzasız IPA + Sideloadly. Ücretsiz Apple ID ile **7 günde bir yeniden imzalama** gerekir.
