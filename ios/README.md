# VideoFetcher iOS

Android 0.13.2'nin yerel Swift/SwiftUI portu.

```
ios/
  Package.swift                 VideoFetcherCore (yalnız Foundation; iOS/macOS/Windows/Linux'ta derlenir)
  Sources/VideoFetcherCore/     ayrıştırıcılar, indirme motoru, altyazı, intro, pipeline
  Tests/VideoFetcherCoreTests/  Android JUnit testlerinin 130'unun Swift karşılığı
  App/project.yml               XcodeGen projesi (uygulama + Share Extension)
  App/VideoFetcher/             SwiftUI uygulaması (WKWebView, AVFoundation, CryptoKit…)
  docs/01-ozellik-listesi.md    özellik listesi ve test durumu
.github/workflows/ios.yml       CI: macOS + Windows swift test, imzasız IPA
```

## Windows'ta geliştirme

Xcode yalnız macOS'ta çalıştığı için iş bölümü şöyle:

| İş | Nerede |
|---|---|
| Kod yazma | Windows — VS Code + "Swift" eklentisi (swiftlang.swift-vscode) |
| Core derleme + test | Windows'ta yerel: `swift build`, `swift test` |
| iOS uygulaması derleme | GitHub Actions (macOS runner) → `VideoFetcher-unsigned.ipa` |
| Telefona yükleme | Windows — Sideloadly |

### 1. Swift'i Windows'a kur

PowerShell (yönetici):

```powershell
winget install --id Microsoft.VisualStudio.2022.Community --exact --force --custom "--add Microsoft.VisualStudio.Component.Windows11SDK.22621 --add Microsoft.VisualStudio.Component.VC.Tools.x86.x64"
winget install --id Swift.Toolchain -e   # CI'da 6.3.3 kullanılıyor
```

Yeni bir terminal açıp `swift --version` ile kontrol et.

### 2. Core testlerini çalıştır

```powershell
cd VideoFetcher\ios
swift build
swift test -c release -Xswiftc -enable-testing
```

`-c release` şart değil ama ses eşitleme/giriş algılama testleri hata ayıklama derlemesinde çok yavaş (dakikalar) çalışır.
FFmpeg kurulu değilse (`winget install Gyan.FFmpeg`) medya testlerinin bir kısmı **atlanır** (skip), hata vermez.
CI'da 130 testin tamamı hem Windows'ta hem macOS'ta geçiyor.

### 3. IPA'yı GitHub Actions ile üret

1. `ios` dalını GitHub'a gönder (`git push -u origin ios`).
2. GitHub → **Actions → iOS** iş akışı otomatik çalışır.
3. Bitince **Artifacts** bölümünden `VideoFetcher-unsigned.ipa` indir.
4. Sürüm etiketi (`git tag ios-v0.13.2 && git push --tags`) atarsan IPA bir Release'e de eklenir.

### 4. Sideloadly ile iPhone'a yükle

1. https://sideloadly.io adresinden Sideloadly'yi kur. iTunes ve iCloud'un **Apple sitesinden indirilen (Microsoft Store olmayan)** sürümleri gerekir.
2. iPhone'u USB ile bağla, "Bu bilgisayara güven" de.
3. IPA'yı Sideloadly'ye sürükle, Apple ID'ni gir, **Start**.
4. iPhone: **Ayarlar → Genel → VPN ve Cihaz Yönetimi** → geliştirici profiline **Güven**.
5. iOS 16+: **Ayarlar → Gizlilik ve Güvenlik → Geliştirici Modu** açık olmalı.

Ücretsiz Apple ID ile uygulama **7 gün** geçerlidir; Sideloadly'de "Automatic refresh" açarsan Wi‑Fi üzerinden kendisi yeniler. Share Extension ayrı bir bundle olduğu için ücretsiz hesapta "3 uygulama" sınırından bir tane daha kullanır; sorun çıkarsa Sideloadly'de **Advanced → Remove app extensions** seçeneğini işaretle (link paylaşımı yerine pano yedeği çalışır).

## Mac'in varsa

```bash
brew install xcodegen
cd ios/App && xcodegen && open VideoFetcher.xcodeproj
```

## Bilinen farklar

`docs/01-ozellik-listesi.md` sonundaki "iOS'ta olmayan / farklı olanlar" bölümüne bak (yt-dlp yok, Chromecast yerine AirPlay, arka plan sınırları, 7 günlük imza).
