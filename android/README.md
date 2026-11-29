# VideoFetcher for Android (v0.1.0-android)

Masaüstü VideoFetcher'ın (WinUI 3) mevcut işlevlerinin Android'e taşınmış ilk sürümü. Ayrıntılı inceleme ve plan: [`docs/01-repo-inceleme-ve-plan.md`](docs/01-repo-inceleme-ve-plan.md) · Test sonuçları: [`docs/02-dogrulama.md`](docs/02-dogrulama.md) · Pazar, UI ve yol haritası: [`docs/03-pazar-ui-yol-haritasi.md`](docs/03-pazar-ui-yol-haritasi.md)

## Android Studio'da açma

- **Açılacak klasör:** repo içindeki `android/` (repo kökü değil).
- **Çalıştırılacak modül / yapılandırma:** `app`.
- **Gereksinimler:**
  - Android Studio Ladybug (2024.2) veya daha yeni. Gömülü JBR 17/21 yeterli.
  - Android SDK Platform 35 ve Build-Tools 35 (Studio ilk senkronizasyonda önerir).
  - İnternet: ilk senkronizasyonda Gradle 8.14.3, AGP 8.7.3, Kotlin 2.0.21 ve AndroidX bağımlılıkları indirilir.
- **Yerel ayar:** `local.properties` repoya eklenmez. Android Studio `sdk.dir=…` satırını kendisi yazar. Komut satırında `ANDROID_HOME` ortam değişkenini ayarlayın ya da bu dosyayı elle oluşturun.

## Komutlar

| İşlem | macOS / Linux | Windows |
|---|---|---|
| Çekirdek testleri | `./gradlew :core:test` | `gradlew.bat :core:test` |
| Debug APK | `./gradlew :app:assembleDebug` | `gradlew.bat :app:assembleDebug` |
| Lint | `./gradlew :app:lintDebug` | `gradlew.bat :app:lintDebug` |
| Bağlı cihaza kur | `./gradlew :app:installDebug` | `gradlew.bat :app:installDebug` |

Debug APK yolu: `android/app/build/outputs/apk/debug/app-debug.apk` (paket adı `io.github.nursallahh.videofetcher.debug`).

`:core:test` içindeki medya testleri `ffmpeg` ve `ffprobe` PATH'te varsa çalışır, yoksa atlanır (Assume).

## Telefona kurulum

1. Telefonda **Ayarlar → Telefon hakkında → Yapım numarası**'na 7 kez dokunun, ardından **Geliştirici seçenekleri → USB hata ayıklama**'yı açın.
2. USB ile bağlayın, `adb devices` ile cihazı görün ve `./gradlew :app:installDebug` çalıştırın. Alternatif: Android Studio'da ▶ Run.
3. ya da APK'yı telefona kopyalayın, **Bilinmeyen kaynaklardan yükleme** iznini verip dosyaya dokunun.

## Kullanım

1. Ana ekrana bir `.m3u8`, `.mpd` ya da video bağlantısı yapıştırıp **İncele**'ye dokunun. Bağlantı bir web sayfasıysa uygulama kendi tarayıcısında açar.
2. Tarayıcıda videoyu oynatın. Bulunan akışlar sağ altta "N video bulundu" olarak görünür.
3. Kaliteyi seçip **İndir**'e dokunun. İlerleme hem ekranda hem bildirimde görünür ve iptal edilebilir.
4. Tamamlanan dosya **Filmler/VideoFetcher** klasörüne kaydedilir. **Aç** / **Paylaş** düğmeleriyle ya da **İndirilenler** ekranından erişebilirsiniz.

## Mimari

```
android/
├── core/   saf Kotlin/JVM: HLS/DASH parser, alaka puanı, paralel range indirici,
│           HLS segment indirici + birleştirici, indirme hattı (Remuxer arayüzü)
└── app/    Android: Compose UI (Home/Browser/Library), MainViewModel,
            DownloadCoordinator (sıralı kuyruk, StateFlow), DownloadService (foreground, dataSync),
            MediaMuxerRemuxer (kayıpsız TS/fMP4 → MP4), MediaStoreSaver, MediaSniffer (WebView)
```

Veri akışı: `HomeScreen` → `MainViewModel.analyze()` → `CandidateResolver` → `UiState.primary/other` → `MainViewModel.download()` → `DownloadCoordinator.enqueue()` → `DownloadPipeline.run()` → `MediaStoreSaver.save()` → `DownloadJob(Done, savedUri)` → `JobCard` "Aç".

## Bu sürümde olmayanlar (masaüstünde var)

yt-dlp ile tarama, altyazı arama ve gömme, kırpma, HDR→SDR ve sinema iyileştirme, segmentli DASH (SegmentTemplate), çoklu sekme, yer imleri ve geçmiş, binge modu. Gerekçeler plan dokümanının §6 bölümünde.
