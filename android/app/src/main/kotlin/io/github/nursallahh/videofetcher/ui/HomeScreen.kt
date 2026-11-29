package io.github.nursallahh.videofetcher.ui

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.core.util.Relevance
import io.github.nursallahh.videofetcher.download.DownloadJob

/**
 * Ana akış tek ekranda, yukarıdan aşağı: 1) bağlantı  2) seçenekler  3) indir  4) ilerleme ve dosya.
 * Masaüstündeki adres çubuğu + yüzen HUD'un mobil karşılığı.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    ui: UiState,
    jobs: List<DownloadJob>,
    vm: MainViewModel,
    onDownload: () -> Unit,
    onOpen: (Uri, String?) -> Unit,
    onShare: (Uri, String?) -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(ui.message) { ui.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() } }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("VideoFetcher") },
                actions = {
                    TextButton(onClick = vm::openLibrary) {
                        Icon(Icons.AutoMirrored.Filled.List, contentDescription = null); Spacer(Modifier.width(6.dp)); Text("İndirilenler")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(pad).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { LinkCard(ui, vm) }
            if (ui.analyzing) item { LoadingRow("Bağlantı inceleniyor…") }
            ui.error?.let { err -> item { NoticeCard(Icons.Filled.Warning, "İncelenemedi", err, isError = true) } }
            ui.protectedSystem?.let { sys -> item { NoticeCard(Icons.Filled.Lock, "Korumalı içerik — indirilemez", "Bu video DRM ya da şifreleme ($sys) ile korunuyor. VideoFetcher korumalı içeriği indirmez.", isError = true) } }
            if (ui.hasResults) item { OptionsCard(ui, vm, onDownload) }
            if (!ui.analyzing && !ui.hasResults && ui.error == null && ui.protectedSystem == null && jobs.isEmpty()) item { EmptyHint() }
            if (jobs.isNotEmpty()) item { Text("İndirmeler", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp)) }
            items(jobs, key = { it.id }) { job -> JobCard(job, vm, onOpen, onShare) }
        }
    }
}

@Composable
private fun LinkCard(ui: UiState, vm: MainViewModel) {
    val clipboard = LocalClipboardManager.current
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = ui.link,
                onValueChange = vm::onLinkChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Video ya da sayfa bağlantısı") },
                placeholder = { Text("https://…/video.m3u8") },
                singleLine = true,
                isError = ui.error != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { vm.analyze() }),
                trailingIcon = {
                    if (ui.link.isNotEmpty()) IconButton(onClick = { vm.onLinkChange("") }) { Icon(Icons.Filled.Clear, contentDescription = "Bağlantıyı temizle") }
                    else TextButton(onClick = { clipboard.getText()?.text?.let(vm::onLinkChange) }) { Text("Yapıştır") }
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = vm::analyze, enabled = !ui.analyzing, modifier = Modifier.weight(1f)) { Text("İncele") }
                OutlinedButton(onClick = { vm.openBrowser() }, modifier = Modifier.weight(1f)) { Text("Tarayıcıda aç") }
            }
        }
    }
}

@Composable
private fun EmptyHint() {
    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Nasıl çalışır?", style = MaterialTheme.typography.titleSmall)
        Text("• Doğrudan bir .m3u8, .mpd ya da video bağlantısı yapıştırıp İncele'ye dokunun.", style = MaterialTheme.typography.bodyMedium)
        Text("• Bağlantı bir web sayfasıysa tarayıcıda açılır; videoyu oynatın, bulunan akışlar burada listelenir.", style = MaterialTheme.typography.bodyMedium)
        Text("• DRM ya da şifreyle korunan içerik indirilmez.", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun LoadingRow(text: String) {
    Column(Modifier.fillMaxWidth().semantics { contentDescription = text }) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Spacer(Modifier.height(6.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
fun NoticeCard(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String, isError: Boolean) {
    Card(colors = CardDefaults.cardColors(containerColor = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant)) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, contentDescription = null, tint = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold, color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
fun OptionsCard(ui: UiState, vm: MainViewModel, onDownload: () -> Unit) {
    var showOther by rememberSaveable { mutableStateOf(false) }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(ui.title ?: "Video", style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("Kalite seçin", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ui.primary.forEach { CandidateRow(it, it.id == ui.selectedId) { vm.select(it.id) } }
            if (ui.other.isNotEmpty()) {
                TextButton(onClick = { showOther = !showOther }) { Text(if (showOther) "Düşük alakalı akışları gizle" else "Diğer / düşük alakalı akışlar (${ui.other.size})") }
                if (showOther) ui.other.forEach { CandidateRow(it, it.id == ui.selectedId) { vm.select(it.id) } }
            }
            ui.warnings.forEach { Text("ⓘ $it", style = MaterialTheme.typography.bodySmall) }
            val sel = ui.selected
            sel?.unsupportedReason?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Spacer(Modifier.height(4.dp))
            Button(onClick = onDownload, enabled = sel != null && sel.unsupportedReason == null, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(if (sel == null) "Bir kalite seçin" else "İndir • ${Relevance.qualityLabel(sel.resolution, sel.url, sel.protocol.name)}")
            }
        }
    }
}

@Composable
private fun CandidateRow(c: MediaCandidate, selected: Boolean, onClick: () -> Unit) {
    val label = Relevance.qualityLabel(c.resolution, c.url, c.protocol.name)
    val details = listOfNotNull(
        c.protocol.name.uppercase().replace("DIRECTFILE", "Dosya"),
        Format.duration(c.durationSeconds).ifBlank { null },
        c.bandwidthBps?.let { String.format(java.util.Locale.ROOT, "%.1f Mbps", it / 1_000_000.0) },
        c.sizeBytes?.let { (if (c.durationSeconds > 0) "~" else "") + Format.bytes(it) },
        "Alaka %${c.relevanceScore}",
    ).joinToString(" • ")
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, onClick = onClick, role = Role.RadioButton).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(label, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
            Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            c.unsupportedReason?.let { Text("Desteklenmiyor", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
fun JobCard(job: DownloadJob, vm: MainViewModel, onOpen: (Uri, String?) -> Unit, onShare: (Uri, String?) -> Unit) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (icon, tint) = when (job.state) {
                    JobState.Done -> Icons.Filled.CheckCircle to MaterialTheme.colorScheme.tertiary
                    JobState.Failed -> Icons.Filled.Warning to MaterialTheme.colorScheme.error
                    else -> Icons.Filled.Info to MaterialTheme.colorScheme.secondary
                }
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(job.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    Text("${job.qualityLabel} • ${stateLabel(job)}", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (job.isActive) {
                val f = job.fraction
                if (f == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else LinearProgressIndicator(progress = { f.toFloat() }, modifier = Modifier.fillMaxWidth())
                val bytes = if (job.downloadedBytes > 0) " • ${Format.bytes(job.downloadedBytes)}" + (job.totalBytes?.let { " / ${Format.bytes(it)}" } ?: "") else ""
                Text(job.message + bytes, style = MaterialTheme.typography.bodySmall)
            }
            job.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            job.savedLocation?.let { Text("Kaydedildi: $it", style = MaterialTheme.typography.bodySmall) }
            job.warnings.forEach { Text("ⓘ $it", style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    job.isActive -> OutlinedButton(onClick = { vm.cancel(job.id) }) { Text("İptal") }
                    job.state == JobState.Done && job.savedUri != null -> {
                        Button(onClick = { onOpen(job.savedUri, job.mimeType) }) { Text("Aç") }
                        OutlinedButton(onClick = { onShare(job.savedUri, job.mimeType) }) { Text("Paylaş") }
                        TextButton(onClick = { vm.dismiss(job.id) }) { Text("Kaldır") }
                    }
                    else -> {
                        Button(onClick = { vm.retry(job.id) }) { Text("Yeniden dene") }
                        TextButton(onClick = { vm.dismiss(job.id) }) { Text("Kaldır") }
                    }
                }
            }
        }
    }
}

private fun stateLabel(job: DownloadJob): String = when (job.state) {
    JobState.Queued -> "Sırada"
    JobState.Preparing -> "Hazırlanıyor"
    JobState.Downloading -> job.fraction?.let { "İndiriliyor %${(it * 100).toInt()}" } ?: "İndiriliyor"
    JobState.Merging -> "Birleştiriliyor"
    JobState.Saving -> "Kaydediliyor"
    JobState.Done -> "Tamamlandı" + (job.totalBytes?.let { " • ${Format.bytes(it)}" } ?: "")
    JobState.Failed -> "Başarısız"
    JobState.Cancelled -> "İptal edildi"
}
