package io.github.nursallahh.videofetcher.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.nursallahh.videofetcher.core.model.VideoEffect
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.core.util.Relevance

/**
 * B2 "Gelişmiş seçenekler": kalite ızgarası, ön ayar, kayıt yeri, dosya adı, altyazı (F4), zaman aralığı (F9),
 * görüntü efekti (F12). "Sıraya ekle" ya da "Şimdi indir" (sıranın başına).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun OptionsScreen(ui: UiState, settings: AppSettings, vm: MainViewModel, onPickTree: () -> Unit) {
    BackHandler { vm.closeOverlay() }
    val c = ui.draftCandidate
    val d = ui.draft
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            navigationIcon = { IconButton(onClick = vm::closeOverlay) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Geri") } },
            title = {
                Column {
                    Text(c?.title ?: ui.pageTitle ?: "Seçenekler", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    c?.let { Text(listOfNotNull(it.protocol.name.uppercase(), Format.duration(it.durationSeconds).ifBlank { null }).joinToString(" • "), style = MaterialTheme.typography.bodySmall) }
                }
            },
        )
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Section("KALİTE")
            FlowRow(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ui.all.filter { it.unsupportedReason == null }.forEach { q ->
                    val sel = q.id == d.qualityId
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (sel) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        border = androidx.compose.foundation.BorderStroke(if (sel) 2.dp else 1.dp, if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
                        modifier = Modifier.widthIn(min = 104.dp).heightIn(min = 64.dp).selectable(selected = sel, role = Role.RadioButton, onClick = { vm.editDraft { it.copy(qualityId = q.id) } }),
                    ) {
                        Column(Modifier.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(if (q.audioOnly) "Ses" else Relevance.qualityLabel(q.resolution, q.url, q.protocol.name).substringBefore(' '), fontWeight = FontWeight.Bold)
                            Text(q.sizeBytes?.let { "~" + Format.bytes(it) } ?: q.protocol.name, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            Text("Ön ayar: ${settings.preset.label} (Wi-Fi), ${settings.mobilePreset.label} (mobil veri)", style = MaterialTheme.typography.bodySmall)

            HorizontalDivider()
            Section("KAYIT")
            SettingRow("Kaydetme yeri", settings.saveTreeLabel ?: "Filmler/VideoFetcher (ses: Müzik/VideoFetcher)") { TextButton(onClick = onPickTree) { Text("Değiştir") } }
            OutlinedTextField(
                value = settings.fileNameTemplate, onValueChange = { v -> vm.updateSettings { it.copy(fileNameTemplate = v) } },
                label = { Text("Dosya adı şablonu") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text("{başlık} {kalite} {tarih} {saat} {site}") },
            )

            HorizontalDivider()
            Section("ALTYAZI")
            val subs = (c?.subtitles.orEmpty() + ui.subtitles).distinctBy { it.url }
            if (subs.isEmpty()) Text("Bu akış için altyazı bulunmadı.", style = MaterialTheme.typography.bodyMedium)
            else Column(Modifier.selectableGroup()) {
                RadioLine("Altyazı kaydetme", d.subtitleUrl == null) { vm.editDraft { it.copy(subtitleUrl = null) } }
                subs.forEach { s -> RadioLine("${s.name} (${s.language}) → .srt olarak kaydet", d.subtitleUrl == s.url) { vm.editDraft { it.copy(subtitleUrl = s.url) } } }
            }

            HorizontalDivider()
            Section("ZAMAN ARALIĞI")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(d.trimStart, { v -> vm.editDraft { it.copy(trimStart = v) } }, label = { Text("Başlangıç") }, placeholder = { Text("0:00") },
                    singleLine = true, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(d.trimEnd, { v -> vm.editDraft { it.copy(trimEnd = v) } }, label = { Text("Bitiş") }, placeholder = { Text(c?.durationSeconds?.takeIf { it > 0 }?.let(Format::duration) ?: "sona kadar") },
                    singleLine = true, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
            Text("Boş bırakılırsa videonun tamamı indirilir. Kesim kayıpsızdır ve anahtar kareden başlar.", style = MaterialTheme.typography.bodySmall)

            if (c?.audioOnly != true) {
                HorizontalDivider()
                Section("GÖRÜNTÜ")
                Column(Modifier.selectableGroup()) {
                    RadioLine("Orijinal (kayıpsız, hızlı)", d.effect == VideoEffect.None) { vm.editDraft { it.copy(effect = VideoEffect.None) } }
                    RadioLine("HDR → SDR (yeniden kodlar, Android 10+)", d.effect == VideoEffect.HdrToSdr) { vm.editDraft { it.copy(effect = VideoEffect.HdrToSdr) } }
                    RadioLine("Sinema iyileştirme: kontrast + doygunluk (yeniden kodlar)", d.effect == VideoEffect.Cinema) { vm.editDraft { it.copy(effect = VideoEffect.Cinema) } }
                }
                if (d.effect != VideoEffect.None) Text("Yeniden kodlama uzun sürebilir ve pil tüketir.", style = MaterialTheme.typography.bodySmall, color = LocalStatus.current.warn)
            }
            d.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        Surface(tonalElevation = 2.dp) {
            Row(Modifier.fillMaxWidth().padding(16.dp).navigationBarsPadding(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { vm.submitOptions(now = false) }, enabled = c != null, modifier = Modifier.weight(1f).height(52.dp)) { Text("Sıraya ekle") }
                Button(onClick = { vm.submitOptions(now = true) }, enabled = c != null, modifier = Modifier.weight(1f).height(52.dp)) { Text("Şimdi indir") }
            }
        }
    }
}

@Composable
fun Section(title: String) = Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
fun RadioLine(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = null)
        Text(label, modifier = Modifier.padding(start = 8.dp))
    }
}

@Composable
fun SettingRow(title: String, value: String, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing()
    }
}
