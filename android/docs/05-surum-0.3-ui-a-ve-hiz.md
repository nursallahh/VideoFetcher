# VideoFetcher Android 0.3.0: UI A "Kızıl Sahne" ve indirme hızı

Tasarım tuvali: [VideoFetcher Android — Yeni UI Yönleri](https://claude.ai/artifact/4JXB82ZLzdkvA3RQdymbvJ). Bu sürümde A yönü uygulandı: A1 Tara, A2 sol menü, A3 indirme seçimi, A4 yönetim paneli.

## Kullanıcı geri bildirimi (0.2, gerçek cihaz) ve yapılanlar

| Geri bildirim | Neden | 0.3'te |
|---|---|---|
| Üstteki bar kullanışsız, ekranda büyük boşluk | Durum çubuğu payı iki kez uygulanıyordu (Scaffold + TopAppBar) | Pay yalnızca kökte bir kez uygulanıyor; araç çubuğu tek satır (menü · adres · sekmeler) |
| Yönetim kısmı ekranı küçültüyor | Alt gezinme + sekme şeridi + liste aynı ekrandaydı | Sol menü (açılır/kapanır), tarayıcı tam ekran; bulunan videolar alttan kayan panelde |
| İsimler doğru değil | "Otomatik (DIRECTFILE)", "Alaka %55", "Altyazı (und) (und)" | `core/util/Labels.kt`: "1080p · MP4 · 389,7 MB"; çözünürlüğü bilinmeyenler boyuta göre Yüksek/Orta/Düşük; altyazı "Türkçe" ya da "Altyazı 2" |
| İndirme seçenekleri bozuk | Seçenekler uzun bir form idi | Oynatıcı düzeni: önizleme üstünde kalite menüsü, zaman çubuğunda kırpma tutamaçları, çipler (altyazı, görüntü, kayıt yeri) |
| İndirme çok yavaş | `AdaptiveGate` 4 bağlantıyla başlıyor, en fazla 8'e çıkabiliyordu; büyük parçalar 2,5 sn'den uzun sürdüğü için **hiç artmıyordu** | 16 bağlantıyla başlar, her 3 başarılı parçada +2, en fazla 32; 429/503'te yarıya iner. HttpURLConnection havuzu 5 → 32 |
| Geçişler sert, düğmeler düz | — | Menü, panel ve ekran geçişleri 240–420 ms yumuşak eğriyle; düğmelerde hafif gölge, basınca küçülme |

## Hız beklentisi

Sunucu her bağlantıyı ayrı ayrı sınırlıyorsa (çoğu video CDN'i), toplam hız bağlantı sayısıyla yaklaşık doğru orantılı artar: 0.2 pratikte 4 bağlantıda kalıyordu, 0.3 kısa sürede 16'ya, sunucu kaldırırsa 32'ye çıkar (en iyi durumda ~4–8 kat). Hızın tavanını yine de sunucu ve internet bağlantısı belirler; kullanıcı başına toplam hız sınırı koyan sitelerde fark küçük olur. Bu ortamda gerçek bir CDN'e karşı ölçüm yapılamadı.

## Doğrulama

- `:core`: 63/63 test (yeni: ad etiketleri, bağlantı artışı; paralel testlerdeki eşzamanlı liste hatası `CopyOnWriteArrayList` ile giderildi).
- `:app`: bu ortamda derlenemedi (Android SDK yok). Sözdizimi hatası yok; Android/Compose API kullanımı elle gözden geçirildi.

## Bilinen sınırlamalar

- Önizleme kutusu videoyu oynatmaz; sayfadaki oynatıcı tarayıcıda çalışır.
- "Aynı anda" indirme sayısı hâlâ 1; hız iyileştirmesi tek indirmenin bağlantı sayısında.
- Uygulama her zaman koyu temada açılır.
