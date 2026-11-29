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
            SettingRow("Altyazıyı otomatik kaydet", "Toplu eklemede tercih edilen dilde altyazı varsa .srt olarak kaydedilir") {
                VfSwitch(settings.saveSubtitles) { v -> vm.updateSettings { it.copy(saveSubtitles = v) } }
            }
            OutlinedTextField(
                value = settings.preferredSubtitleLanguage, onValueChange = { v -> vm.updateSettings { it.copy(preferredSubtitleLanguage = v.take(8)) } },
                label = { Text("Tercih edilen altyazı dili") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            VfDivider()
            Section("SÜRÜM")
            Text(if (extractorName != null) "Full sürüm: $extractorName ile sayfa çözümleme açık (GPL-3.0 bileşen içerir)." else "Lite sürüm: yt-dlp içermez.", color = Vf.TextSoft)
        }
    }
}
