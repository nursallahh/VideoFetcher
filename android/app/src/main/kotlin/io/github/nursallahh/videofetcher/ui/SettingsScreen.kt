package io.github.nursallahh.videofetcher.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import io.github.nursallahh.videofetcher.core.util.FileNameTemplate
import io.github.nursallahh.videofetcher.core.util.QualityPreset

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(settings: AppSettings, vm: MainViewModel, extractorName: String?, onPickTree: () -> Unit, onClearTree: () -> Unit) {
    BackHandler { vm.closeOverlay() }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            navigationIcon = { IconButton(onClick = vm::closeOverlay) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Geri") } },
            title = { Text("Ayarlar") },
        )
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Section("KALİTE ÖN AYARI")
            Text("Wi-Fi'de", style = MaterialTheme.typography.titleSmall)
            Column(Modifier.selectableGroup()) {
                QualityPreset.entries.forEach { p -> RadioLine(p.label, settings.preset == p) { vm.updateSettings { it.copy(preset = p) } } }
            }
            Text("Mobil veride", style = MaterialTheme.typography.titleSmall)
            Column(Modifier.selectableGroup()) {
                QualityPreset.entries.filter { it != QualityPreset.Ask }.forEach { p -> RadioLine(p.label, settings.mobilePreset == p) { vm.updateSettings { it.copy(mobilePreset = p) } } }
            }
            HorizontalDivider()
            Section("AĞ")
            SettingRow("Yalnızca Wi-Fi'de indir", "Mobil veride işler \"Wi-Fi bekleniyor\" durumunda bekler") {
                Switch(checked = settings.wifiOnly, onCheckedChange = { v -> vm.updateSettings { it.copy(wifiOnly = v) } })
            }
            SettingRow("Ağ gelince otomatik yeniden dene", "Bağlantı koptuğu için duran işler kaldığı yerden sürer") {
                Switch(checked = settings.autoRetryOnNetwork, onCheckedChange = { v -> vm.updateSettings { it.copy(autoRetryOnNetwork = v) } })
            }
            SettingRow("Reklam alan adlarını engelle", "Gömülü tarayıcıda bilinen reklam sunucuları yüklenmez") {
                Switch(checked = settings.adBlock, onCheckedChange = { v -> vm.updateSettings { it.copy(adBlock = v) } })
            }
            HorizontalDivider()
            Section("KAYIT")
            SettingRow("Kaydetme yeri", settings.saveTreeLabel ?: "Filmler/VideoFetcher (ses: Müzik, altyazı: İndirilenler)") {
                TextButton(onClick = onPickTree) { Text("Seç") }
            }
            if (settings.saveTreeUri != null) TextButton(onClick = onClearTree) { Text("Varsayılan klasöre dön") }
            OutlinedTextField(
                value = settings.fileNameTemplate, onValueChange = { v -> vm.updateSettings { it.copy(fileNameTemplate = v) } },
                label = { Text("Dosya adı şablonu") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text("Alanlar: {başlık} {kalite} {tarih} {saat} {site}") },
            )
            TextButton(onClick = { vm.updateSettings { it.copy(fileNameTemplate = FileNameTemplate.DEFAULT) } }) { Text("Şablonu sıfırla") }
            SettingRow("Altyazıyı otomatik kaydet", "Toplu eklemede tercih edilen dilde altyazı varsa .srt olarak kaydedilir") {
                Switch(checked = settings.saveSubtitles, onCheckedChange = { v -> vm.updateSettings { it.copy(saveSubtitles = v) } })
            }
            OutlinedTextField(
                value = settings.preferredSubtitleLanguage, onValueChange = { v -> vm.updateSettings { it.copy(preferredSubtitleLanguage = v.take(8)) } },
                label = { Text("Tercih edilen altyazı dili") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            HorizontalDivider()
            Section("SÜRÜM")
            Text(if (extractorName != null) "Full sürüm: $extractorName ile sayfa çözümleme açık (GPL-3.0 bileşen içerir)." else "Lite sürüm: yt-dlp içermez.", style = MaterialTheme.typography.bodyMedium)
        }
    }
}
