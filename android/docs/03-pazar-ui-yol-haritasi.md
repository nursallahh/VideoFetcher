# Pazar Araştırması, UI Yönleri ve Özellik Yol Haritası

İnceleme tarihi: **2026-11-29**. Google Play verileri **Türkiye mağazasından (gl=TR, İngilizce arayüz)** alındı. Sayfalarda para birimi ya da fiyat aralığı gösterilmiyor. Ürünler cihazda kurulup **test edilmedi**. Her satırda bulgunun türü ayrı etiketleniyor:

- **[R]** resmî açıklama ya da mağaza sayfası
- **[Y]** kullanıcı yorumu ya da issue
- **[T]** bizim testimiz (yok)

Az sayıdaki yorum örneğinden pazar yüzdesi çıkarılmadı.

## 1. VideoFetcher'ın çözdüğü ihtiyaç (repo ve Android sürümünden)

Kullanıcı bir web sayfasında oynayan videoyu (HLS/DASH/MP4) yakalayıp **kayıpsız** tek bir MP4 olarak, reklamsız ve yerel olarak kaydetmek istiyor. DRM'li içerik bilinçli olarak dışarıda tutuluyor. Masaüstü sürümünde Türkçe dizi/film sitelerine özgü başlık temizleme ve altyazı arama da var. Rakipler bu ihtiyaca göre seçildi: tarayıcıda akış yakalayan indiriciler ve yt-dlp tabanlı bağlantı indiricileri.

## 2. Rakip tablosu

| Ürün | Hedef kullanıcı | Temel akış ve kaynak desteği | Ayırt edici özellik | Fiyat/reklam | Tekrarlanan sorun | Kaynak |
|---|---|---|---|---|---|---|
| **1DM: Browser & Video Download** | Her şeyi tek uygulamadan indirmek isteyen genel kullanıcı | Gömülü tarayıcı videoyu algılar, indirme simgesine dokunulur. m3u8 ve MP-DASH destekli [R] | 16 parçalı indirme, duraklat/sürdür, uygulama kapatılsa da devam, torrent [R]. YouTube'u hizmet şartları nedeniyle desteklemiyor [R] | Reklam içeriyor [R]. 4,2 puan, ~599 bin değerlendirme, 50 Mn+ indirme | Reklamların tıklamadan uygulama ya da sekme açması [Y] | play.google.com/store/apps/details?id=idm.internet.download.manager (TR) |
| **All Video Downloader (InShot)** | Sosyal medya videosu kaydeden geniş kitle | Tarayıcı + oynatıcı, arka planda ve aynı anda birden çok indirme [R] | Duraklat/sürdür/yeniden dene, parolalı klasör [R] | Reklam ve uygulama içi satın alma [R]. 4,7 puan, ~1,09 Mn değerlendirme, 100 Mn+ | Uzun ve kapanmayan reklamlar; son dönemde "artık çalışmıyor" yorumu [Y] | play.google.com/store/apps/details?id=all.video.downloader.allvideodownloader (TR) |
| **SuperX Video Downloader** | Gizliliğe önem veren, F-Droid kullanan kullanıcı | Gömülü tarayıcı; HLS, DASH, MP4 ve canlı yayın; .mp4 çıktı [R] | Cihaz içi işleme, çerez, proxy/DoH. Geliştiriciye göre reklam ve izleyici yok [R]. GPL-3.0. v0.9.2.1 (25 Kasım 2026), Android 7+ | Ücretsiz | Açılışta çalışma ve uyandırma kilidi izinleri (pil/gizlilik) [R: izin listesi] | f-droid.org/en/packages/com.myAllVideoBrowser |
| **Seal** | yt-dlp'nin desteklediği sitelerden bağlantıyla indiren ileri kullanıcı | Bağlantıyı yapıştır, format seç; yt-dlp + aria2c [R] | Oynatma listesi, altyazı gömme, özel komut şablonları; Material You [R]. GPL-3.0, F-Droid 1.13.1 (6 Ocak 2026), ~28,4 bin GitHub yıldızı | Ücretsiz (Play'de yok) | YouTube 403 / "bot olmadığınızı doğrulayın" hataları [Y: issue #2413, #2543] | github.com/JunkFood02/Seal |
| **YTDLnis** | Seal ile aynı, daha çok ayar isteyen kullanıcı | yt-dlp ile 1000+ site [R] | Oynatma listesi düzenleme, komut modu; IzzyOnDroid v1.9.1.1 (19 Ekim 2026), GPL-3.0 [R] | Ücretsiz (Play'de yok) | Resmî sorun giderme sayfası şunları listeliyor: sırada takılan indirme (sistem uygulamayı öldürüyor), sonda başarısız olma ya da dosyanın eksik çıkması, sessiz video ya da yanlış ses dili, paylaş menüsünde görünmeme [R] | github.com/deniscerri/ytdlnis · ytdlnis.org/docs/guides/troubleshooting/common-issues |
| **FetchV** (masaüstü karşılaştırma) | Masaüstü tarayıcıda m3u8 kaydeden kullanıcı | Chrome uzantısı; m3u8/HLS [R] | 800 bin kullanıcı, 4,8 puan (12,1 bin), Firefox for Android'de de var [R] | — | — | chromewebstore.google.com (FetchV) · addons.mozilla.org/firefox/addon/fetchv |
| **HLS Downloader** (masaüstü karşılaştırma) | Aynı | Firefox uzantısı | Açık kaynak | Ücretsiz | Akış algılayamama, donma, indirme sırasında 3–4 GB RAM, iptal/temizle/kayıt yeri seçeneği olmaması [Y] | addons.mozilla.org/firefox/addon/hls-downloader/reviews |

**Play politikası (yayın stratejisini etkiliyor).** Google Play fikri mülkiyet politikası, ihlali teşvik eden ya da kolaylaştıran uygulamaları yasaklıyor. Cihaz ve ağ kötüye kullanımı politikası da Play dışından yürütülebilir kod (dex/.so) indirmeyi yasaklıyor; yorumlayıcı/VM için istisna var. Masaüstündeki yt-dlp/ffmpeg exe indirme modeli Android'de Play'e uygun değil. yt-dlp tabanlı Seal ve YTDLnis Play dışında (GitHub/F-Droid/IzzyOnDroid) dağıtılıyor. Mağaza yayını ayrı bir karar; ilk adım olarak GitHub Releases ve F-Droid uygun görünüyor.

## 3. Soruların cevapları

1. **Tercih ettiren işlevler.** Sayfada videoyu güvenilir şekilde algılamak (1DM, InShot, SuperX'in ana akışı). Duraklat/sürdür ve uygulama kapanınca kaldığı yerden devam (1DM ve InShot bunu öne çıkarıyor). Arka planda ve aynı anda indirme. Reklamsız deneyim (açık kaynak rakiplerin ana vaadi). Ses/altyazı seçimi (Seal, YTDLnis).
2. **Birden çok üründe tekrar eden sorunlar (gerçekten görülenler):**
   - **Reklam rahatsızlığı:** 1DM ve InShot yorumları [Y].
   - **Algılayamama / çalışmama:** HLS Downloader ve InShot yorumları [Y].
   - **Takılma / sistemin öldürmesi:** HLS Downloader yorumu ve YTDLnis dokümanı.
   - **Sonda başarısız olma, dosyanın kaybolması, sessiz video:** YTDLnis dokümanı.
   - **İptal ve kayıt yeri seçeneği olmaması:** HLS Downloader yorumu.
   - **"Kesintide başa dönme" ve "karmaşık ilk kullanım":** bu araştırmada doğrudan yorumla desteklenen örnek **bulunamadı**. 1DM'in "uygulama öldürülse de devam" vaadi bu ihtiyaca işaret ediyor, ama bu bir çıkarım.
3. **VideoFetcher'ın karşıladıkları ve gerçekçi boşluklar.**
   - *Karşılanan:* sayfada HLS/DASH/MP4 yakalama, kalite seçimi, ayrı sesi kayıpsız birleştirme (sessiz video sorununa doğrudan cevap), DRM engeli, reklamsızlık, MediaStore'a görünür kayıt, açık hata mesajları, iptal, parça bazlı yeniden deneme.
   - *Gerçekçi boşluklar:* paylaş menüsünden alma, kalıcı sıra ve duraklat/sürdür, yalnızca ses, segmentli DASH, site içi altyazıyı kaydetme. Mimari bunlara hazır: segment dosyaları `.seg` olarak korunuyor ve `DownloadCoordinator` tek yerde.
4. **İlk hedef kullanıcı.** Reklamsız ve gizlilik odaklı bir araç arayan, açık HLS/DASH akışı olan sitelerden (eğitim platformları, kendi yayınları, arşivciler) kayıpsız MP4 isteyen, APK/F-Droid kurmaya alışık Android kullanıcısı. Dayanaklar: (a) Play'deki rakiplerde en belirgin şikâyet reklam; (b) benzer açık kaynak araçlar Play dışında dağıtılıyor ve aktif kalıyor; (c) repo zaten DRM'yi reddeden, reklamsız ve kayıpsız bir tasarımda; (d) masaüstündeki Türkçe başlık temizleme ve arayüz Türkçe konuşan kitleyi gösteriyor.
5. **Bütçe kısıtlıysa en değerli üç iyileştirme:** (1) Paylaş menüsünden bağlantı alma, (2) kalıcı sıra + duraklat/sürdür + ağ gelince devam, (3) yalnızca ses (M4A). Gerekçe ve akışlar §6'da.

## 4. İki UI yönü

Tasarım tuvali: [VideoFetcher Android — İki UI Yönü](https://claude.ai/artifact/6rGWfBFqsHsmdpfkvUF19T) (6 telefon ekranı, 390×844; her ekranda açık/koyu tema anahtarı var). Turuncu **YENİ ÖZELLİK** etiketi, mevcut Android v1'de olmayan önerileri işaretliyor.

### Yön A — Hızlı ve sade
- **Kullanıcı ve akış:** Ara sıra tek bir videoyu indiren kişi. Bağlantı → İncele → kalite → İndir.
- **Ekranlar:** A1 ana ekran (hatalı bağlantı örneği), A2 alt panelde kalite seçimi (önerilen etiketi, desteklenmeyen seçenek gerekçesiyle), A3 indirmeler (devam eden, tamamlanan, başarısız).
- **Geçişler:** Ana eylem alt bölgede ve tam genişlikte (tek elle başparmak erişimi). Kalite, ayrı bir ekran yerine alt panelde açılıyor. Tamamlanan dosyada Oynat / Paylaş / Klasörü aç.
- **Görsel dil:** Inter; zemin #F6F8FB / koyu #07090F; vurgu deniz yeşili #0F766E / koyu #5EEAD4 (masaüstü zümrüt paletinin erişilebilir tonu). Kartlar 14–18 px köşe, 12–20 px boşluk.
- **Durumlar:** Hata ikon + başlık + sonraki adımı söyleyen metinle gösteriliyor, yalnızca renkle değil (`role="alert"`). İlerleme yüzde, bayt ve kalan süreyle veriliyor; başarı ve başarısızlık hem ikon hem metinle ayrılıyor.
- **Erişilebilirlik:** Dokunma alanları ≥44 px. Metin kontrastı 4,5:1 hedefli. Etiketli `input`, gerçek `button`/radio. Büyük yazı için satırlar sarabiliyor ve sabit yükseklikli metin kutusu yok.
- **Mevcut UI'dan farkı ve efor:**
  - `HomeScreen.kt`: bağlantı kartı üstte, eylemler altta sabit.
  - `OptionsCard`: `ModalBottomSheet` içine taşınıyor.
  - İş kartları ayrı bir "İndirmeler" ekranına alınıyor.
  - **Küçük–orta, ~2–3 gün** (yeni özellikler hariç).

### Yön B — Kontrol
- **Kullanıcı ve akış:** Bir sayfada birden çok akışla ya da bölümle çalışan ve ayar isteyen kişi. Bul → seç → sıraya ekle → sırayı yönet.
- **Ekranlar:** B1 Bul (adres + Tara, sayfa önizlemesi, alaka puanlı akış listesi; reklam akışı düşük alakayla gösteriliyor), B2 gelişmiş seçenekler (kalite ızgarası, ön ayar, kayıt yeri, dosya adı şablonu, altyazı, zaman aralığı), B3 sıra (sürükle-bırak, duraklatıldı / Wi-Fi bekleniyor / başarısız / tamamlandı durumları).
- **Geçişler:** Alt gezinme (Bul / Sıra / Dosyalar). Çoklu seçimle toplu sıraya ekleme.
- **Görsel dil:** Başlıklarda Space Grotesk, gövdede Inter; vurgu mavi #1D4ED8 / koyu #60A5FA, yeni özellikler turuncu (mavi/turuncu, renk körlüğünde de ayırt edilir). Daha yoğun satırlar (60 px).
- **Erişilebilirlik:** Alt gezinmede `aria-current`, `progressbar` değerleri, durumlar metinle. Sıralama için sürükleme tutamacının yanında erişilebilir "yukarı/aşağı taşı" eylemi eklenmeli (taslakta gösterilmedi).
- **Mevcut UI'dan farkı ve efor:**
  - Yeni gezinme yapısı ve `QueueScreen`.
  - `BrowserScreen` alt paneli listeye dönüşüyor.
  - `CandidateBook` çoklu seçim alıyor.
  - **Orta, ~1–1,5 hafta.** Ayrıca F5, F7 ve F8 özelliklerine bağlı.

**Hangi sorunları çözüyor:** A, "karmaşık ilk kullanım" ve "dosyayı bulamama" riskine karşı tek yollu bir akış ve görünür kayıt konumu sunuyor. B, yorumlarda görülen "iptal / temizle / kayıt yeri yok" ve "takılan sıra" şikâyetlerine sıra ekranı ve durum metinleriyle cevap veriyor.

## 5. Özellik yol haritası

Her öneri mevcut Android v1'e karşı kontrol edildi. v1'de düzeltilen hatalar (TB-3 … TB-14) burada yeni özellik olarak sunulmuyor.

| ID | Özellik | Çözdüğü sorun ve kanıt | Android'de uygulanışı | Efor | Bağımlılık/maliyet | Kabul kriteri |
|---|---|---|---|---|---|---|
| **F1** | Paylaş menüsünden bağlantı alma | Kopyala-yapıştır adımı; YTDLnis dokümanında "paylaş menüsünde görünmüyor" sorunu [R] | `ACTION_SEND` text/plain intent filtresi → `MainViewModel.onLinkChange + analyze()` | Küçük: tek intent filtresi ve metinden URL ayıklama | Yok | Chrome'dan "Paylaş → VideoFetcher" ile analiz kendiliğinden başlar; metinde birden çok URL varsa ilki seçilir |
| **F2** | Yalnızca ses (M4A) | Rakiplerde ses çıkarma standart (Seal, YTDLnis) [R] | Ayrı ses akışı varsa yalnızca onu indir; yoksa `MediaMuxerRemuxer` yalnızca ses izini yazar | Küçük: mevcut mux kodu tek izle çalışıyor | Yok | 1080p+ses bir HLS'ten oynatılabilir .m4a çıkar; ses izi yoksa seçenek gösterilmez |
| **F3** | Ağ gelince otomatik yeniden deneme | Kesinti sonrası manuel yeniden başlatma; 1DM'in "devam" vaadi [R] | `ConnectivityManager.NetworkCallback`; başarısız işler `retry()`. Tamamlanan `.seg` dosyaları için iş klasörü korunur | Küçük–orta: hata durumunda iş klasörünü silmeme kuralı değişir | F5 ile birlikte daha güçlü | Uçak modu aç/kapa sonrası iş, tamamlanan parçaları yeniden indirmeden biter |
| **F4** | Site içi altyazıyı .srt/.vtt olarak kaydetme | Masaüstünde var; Android v1'de yok | `SnifferScript` `<track>` + `.vtt` yakalama portu; video ile aynı adla MediaStore Downloads'a | Küçük: sniffer kodu masaüstünde hazır | MediaMuxer altyazı gömmüyor, bu yüzden yan dosya | HLS `#EXT-X-MEDIA:TYPE=SUBTITLES` olan akışta "Altyazıyı kaydet" çalışır |
| **F5** | Kalıcı sıra + duraklat/sürdür | Takılan ya da kaybolan sıra [R: YTDLnis], uygulama öldürülünce devam [R: 1DM] | İş listesi JSON/Room'da; `.part`/`.seg` dosyaları `filesDir/work`'te kalır; HLS'te tamamlanmış segment, doğrudan dosyada gerçek byte-range devam (`Range: bytes=N-`, `If-Range`) | Orta: kalıcılık, devam doğrulaması, temizlik politikası | Depolama kullanımı artar | Uygulama zorla kapatılıp açılınca sıra ve %ilerleme korunur; devam eden dosyanın SHA'sı tek seferde indirilenle aynıdır |
| **F6** | Segmentli DASH (SegmentTemplate/Timeline) | v1'de "desteklenmiyor" olarak işaretli; masaüstü yt-dlp'ye devrediyordu | `DashParser` şablon genişletme → `HlsSegmentDownloader` benzeri indirici → fMP4 birleştirme | Orta–büyük: Timeline, `$Number$/$Time$`, çok periyot | Test için gerçek MPD örnekleri | DASH-IF test vektörlerinden en az 3 akış oynatılabilir MP4 olur |
| **F7** | Kalite ön ayarları (Wi-Fi/mobil) | Her indirmede seçim yapma | DataStore ayarı; `CandidateResolver` sonrası otomatik seçim | Küçük–orta | F1 ile hızlı akış | Ön ayar 720p iken tek dokunuşla 720p indirilir; seçenek yoksa en yakın alt kalite |
| **F8** | Kayıt yeri (SAF) + dosya adı şablonu | "Kayıt yeri seçeneği yok" yorumu [Y: HLS Downloader] | `ACTION_OPEN_DOCUMENT_TREE` + kalıcı URI izni; `FileNames.buildOutputName` şablonu | Orta: SAF yazımı ve izin kaybı durumu | Yok | Seçilen klasöre yazılır; izin geri alınırsa açık hata ve varsayılana dönüş |
| **F9** | Zaman aralığı kırpma | Masaüstünde var | MediaExtractor `seekTo` + muxer (anahtar kareden kayıpsız) ya da Media3 Transformer | Orta (belirsiz: kare doğruluğu isteniyorsa yeniden kodlama) | Media3 ~2–4 MB | 00:01:00–00:02:00 seçimi ±1 anahtar kare hassasiyetinde çıktı verir |
| **F10** | Çoklu sekme, yer imleri, geçmiş | Masaüstü eşliği | `BrowserScreen` sekme modeli + DataStore | Orta | Yok | 3 sekme arasında geçişte akış listeleri karışmaz |
| **F11** | yt-dlp ile tarama | Masaüstünde var; Seal/YTDLnis'in temel gücü | youtubedl-android | Büyük | GPL-3.0 sarmalayıcı, APK +30 MB, Play politika riski, YouTube 403/bot doğrulaması [Y] | — (ayrı ürün kararı) |
| **F12** | HDR→SDR, sinema iyileştirme | Masaüstünde var | Media3 Transformer + efekt | Büyük | Pil ve süre | Değeri mobilde düşük; önerilmiyor |

**Sıralama (kanıt × değer ÷ efor):**
- **Hızlı kazanımlar:** F1, F2, F3, F4
- **Sonraki sürüm:** F5, F7, F8, F6
- **Daha sonra değerlendirilecek:** F9, F10, F11, F12

## 6. En güçlü üç önerinin akışı ve koda etkisi

**F1 — Paylaş menüsü.** Kullanıcı Chrome'da videonun olduğu sayfada Paylaş → VideoFetcher'a dokunur. Uygulama ana ekranda bağlantı dolmuş ve "İnceleniyor…" durumunda açılır. Sayfa ise tarayıcı ekranı açılır.
- *Kod:* `AndroidManifest.xml`'e intent filtresi. `MainActivity.onCreate/onNewIntent` `EXTRA_TEXT`'ten URL ayıklar (`MediaClassifier.normalizeUserInput`).
- *Durum:* `UiState.link` içinde. Uygulama kapanıp açılırsa intent yeniden işlenmez (bir kez tüketilir).

**F5 — Kalıcı sıra + duraklat/sürdür (F3 ile).** Kullanıcı B3'teki gibi her işte Duraklat/Sürdür görür. Uygulama ya da telefon kapanıp açılınca sıra aynı sırayla, yüzdesiyle geri gelir ve Wi-Fi gelince devam eder.
- *Kod:* `DownloadCoordinator` `_jobs` listesini `filesDir/queue.json`'a yazar (ya da Room). `runJob` iş klasörünü `cacheDir` yerine `filesDir/work/{id}`'de tutar ve başarısızlıkta silmez. `HlsSegmentDownloader` zaten tamamlanmış `.seg`'leri atlıyor. `RangeDownloader` için `.part` + parça bitmap'i (`.ranges` dosyası) ve `If-Range`/ETag doğrulaması eklenir. `DownloadService` uygulama açılışında bekleyen iş varsa yeniden başlatılır.
- *Beklenti:* İptal edilen iş dosyalarını siler; duraklatılan iş saklar. 7 günden eski duraklatılmış işler kullanıcıya sorularak temizlenir.

**F2 — Yalnızca ses.** Kalite listesinde "Yalnızca ses (M4A)" satırı (A2). Seçilirse indirme küçük ve hızlı biter; dosya Müzik/VideoFetcher'a kaydedilir.
- *Kod:* `CandidateResolver` ses grubu varsa ek bir aday üretir (`protocol=Hls`, `audioOnly=true`). `DownloadPipeline` yalnızca ses segmentlerini indirir. `MediaMuxerRemuxer` video izi olmadan yazar (`audio/mp4` MIME). `MediaStoreSaver` `MediaStore.Audio` koleksiyonunu kullanır.
- *Test:* JVM'de ffmpeg remuxer ile ses-only çıktı (ffprobe tek aac izi), cihazda MediaMuxer.
