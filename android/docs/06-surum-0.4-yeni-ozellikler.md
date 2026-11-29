# VideoFetcher Android 0.4.0: yeni özellikler

| # | Özellik | Nerede | Doğrulama |
|---|---|---|---|
| 1 | Aynı anda 1–3 indirme (varsayılan 2) | `DownloadQueue.next(maxConcurrent)`, Ayarlar › İndirme | core testi ✓ |
| 3 | Uygulama kapalıyken devam: ağ gelince ve zamanlanan saatte | `ResumeWorker` (WorkManager, ağ koşullu, mümkünse ön plan bildirimiyle) | cihazda doğrulanmadı |
| 5 | Dizi bölümlerini toplu indirme | `core/util/Episodes`, sayfa bağlantıları (`MediaSniffer.onLinks`), görünmez tarayıcı + sessiz otomatik oynatma | bölüm bulma core testi ✓; sayfa açma cihazda doğrulanmadı |
| 6 | Hız sınırı ve zamanlama | `RateLimiter` + `ThrottledFetcher` (toplam hız); İndir ekranında saat simgesi (30 dk / 1 saat / 02:00 / saat seç) | hız sınırı ve zamanlama core testi ✓ |
| 7 | Küçük resim ve süre | Dosyalarım (API 29+ sistem küçük resmi, öncesinde ilk kare) | cihazda doğrulanmadı |
| 8 | Altyazıyı videoya yazma | `DownloadOptions.burnSubtitles`, Media3 `OverlayEffect` + `TextOverlay` (yeniden kodlar) | hat core testi ✓; Media3 cihazda doğrulanmadı |
| 9 | Şifreli kasa | `VaultRepository`: AES-256-GCM, anahtar Android Keystore'da, adlar da şifreli; parmak izi / ekran kilidiyle açılır, arka plana geçince kilitlenir | cihazda doğrulanmadı |
| 10 | Tablet / yatay düzen | ≥ 840 dp kalıcı sol menü; ≥ 720 dp bulunan videolar sağ panelde | cihazda doğrulanmadı |
| + | "Sonraki bölüm indirilsin mi?" | Bir bölüm bitince, internet varsa uygulama içi bildirim; Ayarlar'da Sor / Otomatik indir / Kapalı | — |

## Sınırlar

- Toplu indirme, videosu oynatınca ortaya çıkan sitelerde sessiz otomatik oynatmayı dener. Tıklama ya da giriş isteyen sitelerde bölüm "bulunamadı" olarak listelenir; o bölümü elle açmak gerekir.
- Kapalı uygulamada devam: Android 12+ arka planda ön plan bildirimine izin vermezse WorkManager'ın ~10 dakikalık süresi içinde ilerler ve kendini yeniden kurar.
- Kasa, telefonda ekran kilidi yoksa açılmaz. Uygulama kaldırılırsa kasadaki dosyalar da silinir (anahtar cihazdan çıkarılamaz).
- Altyazı yazma, Media3 1.5 overlay API'siyle yazıldı; bazı cihazlarda kodlayıcı desteğine bağlı olarak hata verebilir (hata açık mesajla gösterilir).
- `:core` 68/68 test. `:app` bu ortamda derlenmedi.
