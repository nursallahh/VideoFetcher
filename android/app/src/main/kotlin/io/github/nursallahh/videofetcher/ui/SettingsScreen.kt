package io.github.nursallahh.videofetcher.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.store.NextEpisodeMode
import io.github.nursallahh.videofetcher.core.util.FileNameTemplate
import io.github.nursallahh.videofetcher.core.util.QualityPreset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(settings: AppSettings, vm: MainViewModel, extractorName: String?, onPickTree: () -> Unit, onClearTree: () -> Unit) {
    BackHandler { vm.closeOverlay() }
    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        VfHeader("Ayarlar", navIcon = VfIcons.Back, navLabel = "Geri", onNav = vm::closeOverlay)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Section("KALİTE ÖN AYARI")
            Text("Wi-Fi'de", color = Vf.Text, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            Column(Modifier.selectableGroup()) {
                QualityPreset.entries.forEach { p -> RadioLine(p.label, settings.preset == p) { vm.updateSettings { it.copy(preset = p) } } }
            }
            Text("Mobil veride", color = Vf.Text, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            Column(Modifier.selectableGroup()) {
                QualityPreset.entries.filter { it != QualityPreset.Ask }.forEach { p -> RadioLine(p.label, settings.mobilePreset == p) { vm.updateSettings { it.copy(mobilePreset = p) } } }
            }
            VfDivider()
            Section("İNDİRME")
            SettingRow("Aynı anda indirme", "Sıradaki işlerden en çok bu kadarı birlikte iner") {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (1..3).forEach { n -> VfChip("$n", { vm.updateSettings { it.copy(maxConcurrent = n) } }, active = settings.maxConcurrent == n) }
                }
            }
            Text("Hız sınırı (tüm indirmeler toplamı)", color = Vf.Text, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(0 to "Sınırsız", 512 to "512 KB/s", 1024 to "1 MB/s", 2048 to "2 MB/s", 5120 to "5 MB/s", 10240 to "10 MB/s").forEach { (k, label) ->
                    VfChip(label, { vm.updateSettings { it.copy(speedLimitKBps = k) } }, active = settings.speedLimitKBps == k)
                }
            }
            Text("Bir bölüm bitince sonraki bölüm", color = Vf.Text, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            Column(Modifier.selectableGroup()) {
                NextEpisodeMode.entries.forEach { m -> RadioLine(m.label + if (m == NextEpisodeMode.Ask) " (uygulama içinde sorar)" else "", settings.nextEpisode == m) { vm.updateSettings { it.copy(nextEpisode = m) } } }
            }
            VfDivider()
            Section("AĞ")
            SettingRow("Yalnızca Wi-Fi'de indir", "Mobil veride işler \"Wi-Fi bekleniyor\" durumunda bekler") {
                VfSwitch(settings.wifiOnly) { v -> vm.updateSettings { it.copy(wifiOnly = v) } }
            }
            SettingRow("Ağ gelince otomatik yeniden dene", "Bağlantı koptuğu için duran işler kaldığı yerden sürer") {
                VfSwitch(settings.autoRetryOnNetwork) { v -> vm.updateSettings { it.copy(autoRetryOnNetwork = v) } }
            }
            SettingRow("Reklam alan adlarını engelle", "Gömülü tarayıcıda bilinen reklam sunucuları yüklenmez") {
                VfSwitch(settings.adBlock) { v -> vm.updateSettings { it.copy(adBlock = v) } }
            }
            VfDivider()
            Section("KAYIT")
            SettingRow("Kaydetme yeri", settings.saveTreeLabel ?: "Filmler/VideoFetcher (ses: Müzik, altyazı: İndirilenler)") {
                VfButton("Seç", onPickTree, kind = BtnKind.Outline, height = 40.dp)
            }
            if (settings.saveTreeUri != null) TextButton(onClick = onClearTree) { Text("Varsayılan klasöre dön") }
            OutlinedTextField(
                value = settings.fileNameTemplate, onValueChange = { v -> vm.updateSettings { it.copy(fileNameTemplate = v) } },
                label = { Text("Dosya adı şablonu") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text("Alanlar: {başlık} {kalite} {tarih} {saat} {site}") },
            )
            TextButton(onClick = { vm.updateSettings { it.copy(fileNameTemplate = FileNameTemplate.DEFAULT) } }) { Text("Şablonu sıfırla") }
            SettingRow("Dizi ve film adını internetten doğrula", "TVmaze ve IMDb ile resmî ad, yıl ve bölüm adı eklenir") {
                VfSwitch(settings.onlineNames) { v -> vm.updateSettings { it.copy(onlineNames = v) } }
            }
            SettingRow("Dizileri klasörlere ayır", "Dizi Adı / Sezon 01 / Dizi Adı - S01E07 [1080p].mp4") {
                VfSwitch(settings.seriesFolders) { v -> vm.updateSettings { it.copy(seriesFolders = v) } }
            }
            SettingRow("Panodaki bağlantıları algıla", "Bir video bağlantısı kopyalayıp uygulamaya dönünce \"İndir\" önerilir") {
                VfSwitch(settings.clipboardWatch) { v -> vm.updateSettings { it.copy(clipboardWatch = v) } }
            }
            SettingRow("Yüksek sese karşı koruma", "Telefon sesi çok yüksekken video başlarsa ses biraz kısılır; oynatıcıda ani patlama/müzik sesleri bastırılır") {
                VfSwitch(settings.volumeGuard) { v -> vm.updateSettings { it.copy(volumeGuard = v) } }
            }
            SettingRow("Sitelerdeki ses ayarını hatırla", "Bir sitenin oynatıcısında sesi kıstıysanız, uygulama yeniden açıldığında da aynı düzeyde başlar") {
                VfSwitch(settings.rememberSiteVolume) { v -> vm.updateSettings { it.copy(rememberSiteVolume = v) } }
            }
            SettingRow("Girişi otomatik atla", "Kapalıyken dizilerde giriş başlayınca \"Giriş atlansın mı?\" diye sorulur") {
                VfSwitch(settings.autoSkipIntro) { v -> vm.updateSettings { it.copy(autoSkipIntro = v) } }
            }
            SettingRow("Altyazı yoksa internetten bul", "Sayfada ve videonun içinde altyazı yoksa OpenSubtitles ve Podnapisi'de (anahtar girilirse SubDL ve Wyzie'de de) aranır") {
                VfSwitch(settings.onlineSubtitles) { v -> vm.updateSettings { it.copy(onlineSubtitles = v) } }
            }
            // İsteğe bağlı kendi anahtarları: SubDL (Subscene arşivi, geniş Türkçe kapsamı) ve Wyzie Subs (çok kaynaklı).
            OutlinedTextField(
                value = settings.subdlKey, onValueChange = { v -> vm.updateSettings { it.copy(subdlKey = v.trim()) } },
                label = { Text("SubDL API anahtarı (isteğe bağlı)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                supportingText = { Text("Ücretsiz: subdl.com → hesap → API") },
            )
            OutlinedTextField(
                value = settings.wyzieKey, onValueChange = { v -> vm.updateSettings { it.copy(wyzieKey = v.trim()) } },
                label = { Text("Wyzie Subs anahtarı (isteğe bağlı)") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                supportingText = { Text("Ücretsiz: sub.wyzie.io/redeem") },
            )
            Text("Varsayılan altyazı", color = Vf.Text, fontSize = 15.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val cur = if (!settings.saveSubtitles) null else io.github.nursallahh.videofetcher.core.util.SubtitleLang.normalize(settings.preferredSubtitleLanguage).takeIf { it == "en" } ?: "tr"
                listOf(null to "Yok", "tr" to "Türkçe", "en" to "İngilizce").forEach { (code, label) ->
                    VfChip(label, { vm.updateSettings { s -> if (code == null) s.copy(saveSubtitles = false) else s.copy(saveSubtitles = true, preferredSubtitleLanguage = code) } },
                        Modifier.weight(1f), active = cur == code)
                }
            }
            Text("Hızlı indirmede ve toplu eklemede bu dil aranır ve videonun içine eklenir.", color = Vf.Muted, fontSize = 12.sp)
            VfDivider()
            Section("SÜRÜM")
            Text(if (extractorName != null) "Full sürüm: $extractorName ile sayfa çözümleme açık (GPL-3.0 bileşen içerir)." else "Lite sürüm: yt-dlp içermez.", color = Vf.TextSoft)
        }
    }
}
