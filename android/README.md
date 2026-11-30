# VideoFetcher for Android (v0.2.0-android)

Masaüstü VideoFetcher'ın (WinUI 3) Android sürümü. 0.2 ile UI B "Kontrol" ve F1–F12 eklendi. Değişiklikler ve **doğrulanmamış / eksik kısımlar**: [`docs/04-surum-0.2-degisiklikler-ve-eksikler.md`](docs/04-surum-0.2-degisiklikler-ve-eksikler.md). Ayrıntılı inceleme ve plan: [`docs/01-repo-inceleme-ve-plan.md`](docs/01-repo-inceleme-ve-plan.md) · Test sonuçları: [`docs/02-dogrulama.md`](docs/02-dogrulama.md) · Pazar, UI ve yol haritası: [`docs/03-pazar-ui-yol-haritasi.md`](docs/03-pazar-ui-yol-haritasi.md)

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
| Debug APK (lite, MIT) | `./gradlew :app:assembleLiteDebug` | `gradlew.bat :app:assembleLiteDebug` |
| Debug APK (full, yt-dlp, GPL-3.0) | `./gradlew :app:assembleFullDebug` | `gradlew.bat :app:assembleFullDebug` |
| Lint | `./gradlew :app:lintLiteDebug` | `gradlew.bat :app:lintLiteDebug` |
| Bağlı cihaza kur | `./gradlew :app:installLiteDebug` | `gradlew.bat :app:installLiteDebug` |

Debug APK yolu: `android/app/build/outputs/apk/lite/debug/app-lite-debug.apk` (paket adı `io.github.nursallahh.videofetcher.debug`). `full` flavor yt-dlp içerir, GPL-3.0'dır ve Google Play'e uygun değildir.

`:core:test` içindeki medya testleri `ffmpeg` ve `ffprobe` PATH'te varsa çalışır, yoksa atlanır (Assume).

## Telefona kurulum

1. Telefonda **Ayarlar → Telefon hakkında → Yapım numarası**'na 7 kez dokunun, ardından **Geliştirici seçenekleri → USB hata ayıklama**'yı açın.
2. USB ile bağlayın, `adb devices` ile cihazı görün ve `./gradlew :app:installDebug` çalıştırın. Alternatif: Android Studio'da ▶ Run.
3. ya da APK'yı telefona kopyalayın, **Bilinmeyen kaynaklardan yükleme** iznini verip dosyaya dokunun.

## Kullanım

1. **Bul** sekmesinde bir sayfa ya da `.m3u8`/`.mpd`/video bağlantısı yazıp **Tara**'ya dokunun. Başka bir uygulamadan **Paylaş → VideoFetcher** ile de gönderebilirsiniz.
2. Sayfada videoyu oynatın. Bulunan akışlar listede onay kutularıyla görünür. **Seçenekler**'den kalite, yalnızca ses, kırpma, altyazı, efekt, kayıt yeri ve dosya adı ayarlanır.
3. **Seçilenleri sıraya ekle** ya da **Şimdi indir**. **Sıra** sekmesinde duraklatma, sürdürme, yeniden deneme, sıralama ve Yalnızca Wi-Fi seçenekleri var. Sıra, uygulama kapansa da korunur.
4. Videolar **Filmler/VideoFetcher**, sesler **Müzik/VideoFetcher**, altyazılar **Download/VideoFetcher** klasörüne gider (ya da Ayarlar'da seçilen klasöre). **Dosyalar** sekmesinden oynatabilir, paylaşabilir ve silebilirsiniz.

## Mimari

```
android/
├── core/   saf Kotlin/JVM: HLS/DASH parser, alaka puanı, paralel range indirici,
│           HLS segment indirici + birleştirici, indirme hattı (Remuxer arayüzü)
│           + DASH SegmentTemplate/Timeline, devam (.part.state), kalıcı sıra, ayarlar, altyazı
└── app/    Android: Compose UI B (Bul/Sıra/Dosyalar + Seçenekler/Ayarlar), MainViewModel,
            DownloadCoordinator (kalıcı sıra, Wi-Fi/ağ izleme), DownloadService (foreground, dataSync),
            MediaMuxerRemuxer (kayıpsız mux + kırpma), Media3VideoProcessor (HDR→SDR, sinema),
            MediaStoreSaver (+SAF), MediaSniffer (WebView), extractor/ (lite: yok, full: yt-dlp)
```

Veri akışı: `FindScreen` → `MainViewModel.scan()` → `CandidateResolver` → `OptionsScreen` → `DownloadCoordinator.enqueue()` → `queue.json` → `DownloadPipeline.run()` → (`VideoProcessor`) → `MediaStoreSaver.save()` → `QueueScreen` "Oynat".

## Bu sürümde olmayanlar

Binge modu, harici altyazı arama (OpenSubtitles), altyazı gömme, canlı/çok periyotlu DASH. Ayrıntılar `docs/04` §5'te.
