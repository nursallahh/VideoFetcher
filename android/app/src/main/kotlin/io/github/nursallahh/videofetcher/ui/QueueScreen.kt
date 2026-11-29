package io.github.nursallahh.videofetcher.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.store.JobRecord
import io.github.nursallahh.videofetcher.core.util.Format

/** B3 "Sıra": durumlar metinle (yalnızca renkle değil); sıralama için erişilebilir yukarı/aşağı düğmeleri. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueScreen(jobs: List<JobRecord>, settings: AppSettings, vm: MainViewModel, onOpen: (String, String?) -> Unit, onShare: (String, String?) -> Unit) {
    val remaining = jobs.filter { it.isActive || it.state == JobState.Paused }
    val left = remaining.sumOf { j -> ((j.totalBytes ?: j.candidate.sizeBytes ?: 0L) - j.downloadedBytes).coerceAtLeast(0) }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Sıra") },
            actions = {
                if (remaining.any { it.isActive }) TextButton(onClick = vm::pauseAll) { Text("Tümünü duraklat") }
                else if (remaining.isNotEmpty()) TextButton(onClick = vm::resumeAll) { Text("Tümünü sürdür") }
                if (jobs.any { it.state == JobState.Done || it.state == JobState.Cancelled }) TextButton(onClick = vm::clearFinished) { Text("Bitenleri temizle") }
            },
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${jobs.size} iş • kalan ${Format.bytes(left)} • 1 aynı anda", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            Checkbox(checked = settings.wifiOnly, onCheckedChange = { v -> vm.updateSettings { it.copy(wifiOnly = v) } })
            Text("Yalnızca Wi-Fi", style = MaterialTheme.typography.bodyMedium)
        }
        if (jobs.isEmpty()) {
            Text("Sıra boş. Bul sekmesinde bir video bulup sıraya ekleyin.", modifier = Modifier.padding(24.dp))
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(jobs, key = { _, j -> j.id }) { i, j -> JobRow(j, i, jobs.size, vm, onOpen, onShare) }
            item { Text("Sıra uygulama kapansa da korunur; açılınca yarım kalan işler kaldığı yerden sürer.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun JobRow(j: JobRecord, index: Int, count: Int, vm: MainViewModel, onOpen: (String, String?) -> Unit, onShare: (String, String?) -> Unit) {
    val st = LocalStatus.current
    val (label, color) = stateText(j, st.running, st.warn, st.ok, MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onSurfaceVariant)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, if (j.state == JobState.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column {
                    IconButton(onClick = { vm.move(j.id, -1) }, enabled = index > 0) { Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Yukarı taşı") }
                    IconButton(onClick = { vm.move(j.id, +1) }, enabled = index < count - 1) { Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Aşağı taşı") }
                }
                Column(Modifier.weight(1f)) {
                    Text(j.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    Text(j.qualityLabel + optionsSummary(j), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = color)
                }
            }
            if (j.isActive || j.state == JobState.Paused) {
                val f = j.fraction
                val desc = "İlerleme ${f?.let { "%" + (it * 100).toInt() } ?: "belirsiz"}"
                if (f == null && j.isActive) LinearProgressIndicator(Modifier.fillMaxWidth().semantics { contentDescription = desc })
                else LinearProgressIndicator(progress = { (f ?: 0.0).toFloat() }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = desc })
                if (j.downloadedBytes > 0) Text(Format.bytes(j.downloadedBytes) + (j.totalBytes?.let { " / " + Format.bytes(it) } ?: "") + " • " + j.message, style = MaterialTheme.typography.bodySmall)
            }
            j.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            j.savedLocation?.let { Text("Kaydedildi: $it", style = MaterialTheme.typography.bodySmall) }
            j.warnings.forEach { Text("ⓘ $it", style = MaterialTheme.typography.bodySmall) }
            val saved = j.savedUri
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    j.state in JobRecord.RUNNING || j.state == JobState.Queued -> {
                        OutlinedButton(onClick = { vm.pause(j.id) }) { Text("Duraklat") }
                        TextButton(onClick = { vm.cancel(j.id) }) { Text("İptal") }
                    }
                    j.state == JobState.Paused -> {
                        Button(onClick = { vm.resume(j.id) }) { Text("Sürdür") }
                        TextButton(onClick = { vm.cancel(j.id) }) { Text("İptal") }
                    }
                    j.state == JobState.Failed -> {
                        Button(onClick = { vm.resume(j.id) }) { Text("Yeniden dene") }
                        TextButton(onClick = { vm.remove(j.id) }) { Text("Kaldır") }
                    }
                    j.state == JobState.Done && saved != null -> {
                        Button(onClick = { onOpen(saved, j.mimeType) }) { Text("Oynat") }
                        OutlinedButton(onClick = { onShare(saved, j.mimeType) }) { Text("Paylaş") }
                        TextButton(onClick = { vm.remove(j.id) }) { Text("Kaldır") }
                    }
                    else -> TextButton(onClick = { vm.remove(j.id) }) { Text("Kaldır") }
                }
            }
        }
    }
}

private fun optionsSummary(j: JobRecord): String = buildString {
    j.options.trim?.let { append(" • ").append(Format.duration(it.startSeconds).ifBlank { "0:00" }).append("–").append(it.endSeconds?.let(Format::duration) ?: "son") }
    if (j.options.subtitle != null) append(" • altyazı")
    if (j.options.effect != io.github.nursallahh.videofetcher.core.model.VideoEffect.None) append(" • ").append(if (j.options.effect.name == "HdrToSdr") "HDR→SDR" else "Sinema")
}

private fun stateText(j: JobRecord, running: Color, warn: Color, ok: Color, err: Color, muted: Color): Pair<String, Color> = when (j.state) {
    JobState.Queued -> (if (j.message.isNotBlank() && j.message != "Sırada") "Sırada • ${j.message}" else "Sırada") to muted
    JobState.Preparing -> "Hazırlanıyor" to running
    JobState.Downloading -> (j.fraction?.let { "İndiriliyor %${(it * 100).toInt()}" } ?: "İndiriliyor") to running
    JobState.Merging -> "Birleştiriliyor" to running
    JobState.Saving -> "Kaydediliyor" to running
    JobState.Paused -> (if (j.userPaused) "Duraklatıldı" else j.message.ifBlank { "Bekliyor" }) + (j.fraction?.let { " %${(it * 100).toInt()}" } ?: "") to warn
    JobState.Done -> "Tamamlandı" + (j.totalBytes?.let { " • ${Format.bytes(it)}" } ?: "") to ok
    JobState.Failed -> "Başarısız" to err
    JobState.Cancelled -> "İptal edildi" to muted
}
