package io.github.nursallahh.videofetcher.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.core.model.VideoEffect
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.store.JobRecord
import io.github.nursallahh.videofetcher.core.util.Format

private enum class DlTab(val label: String) { Active("Aktif"), Waiting("Sırada"), Finished("Biten") }

private fun JobRecord.tab(): DlTab = when (state) {
    JobState.Preparing, JobState.Downloading, JobState.Merging, JobState.Saving -> DlTab.Active
    JobState.Queued, JobState.Paused, JobState.Failed -> DlTab.Waiting
    JobState.Done, JobState.Cancelled -> DlTab.Finished
}

private val connRe = Regex("""(\d+) bağlantı""")

/** A4 yönetim paneli: toplam hız, özet kutular, Aktif / Sırada / Biten. */
@Composable
fun DownloadsScreen(
    jobs: List<JobRecord>,
    speeds: Map<String, Long>,
    history: List<Long>,
    settings: AppSettings,
    vm: MainViewModel,
    onOpenDrawer: () -> Unit,
    onOpen: (String, String?) -> Unit,
    onShare: (String, String?) -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(DlTab.Active) }
    val byTab = jobs.groupBy { it.tab() }
    val active = byTab[DlTab.Active].orEmpty()
    val waiting = byTab[DlTab.Waiting].orEmpty()
    val finished = byTab[DlTab.Finished].orEmpty()
    val total = speeds.values.sum()
    val connections = active.sumOf { connRe.find(it.message)?.groupValues?.get(1)?.toIntOrNull() ?: 1 }
    val remaining = (active + waiting.filter { it.state != JobState.Failed }).sumOf { j -> ((j.totalBytes ?: j.candidate.sizeBytes ?: 0L) - j.downloadedBytes).coerceAtLeast(0) }
    val eta = if (total > 0 && remaining > 0) Format.duration(remaining.toDouble() / total).ifBlank { "<1 sn" } else "—"
    val anyRunning = jobs.any { it.isActive }

    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        VfHeader("İndirmeler", onNav = onOpenDrawer) {
            if (anyRunning) VfButton("Tümünü duraklat", vm::pauseAll, kind = BtnKind.Outline, height = 40.dp)
            else if (waiting.any { it.state == JobState.Paused }) VfButton("Tümünü sürdür", vm::resumeAll, kind = BtnKind.Outline, height = 40.dp)
        }

        // Hız sınırı açıksa (ör. yanlışlıkla 512 KB/s seçildiyse) görünür uyarı + tek dokunuşla kaldırma.
        if (settings.speedLimitKBps > 0) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface2).padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Hız sınırı açık: ${if (settings.speedLimitKBps >= 1024) "${settings.speedLimitKBps / 1024} MB/s" else "${settings.speedLimitKBps} KB/s"}",
                    color = Vf.Warn, fontSize = 13.sp, modifier = Modifier.weight(1f))
                VfButton("Kaldır", { vm.updateSettings { it.copy(speedLimitKBps = 0) } }, kind = BtnKind.Outline, height = 36.dp)
            }
        }

        // Özet
        Column(
            Modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Vf.Surface).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text("Toplam hız", fontSize = 12.sp, color = Vf.Muted)
                    val parts = Format.bytes(total).split(' ')
                    Text(
                        buildAnnotatedString {
                            append(if (total > 0) parts.first() else "0")
                            withStyle(SpanStyle(fontSize = 16.sp, color = Vf.Muted, fontWeight = FontWeight.Normal)) { append(" " + (if (total > 0) parts.getOrElse(1) { "" } else "MB") + "/s") }
                        },
                        fontSize = 34.sp, fontWeight = FontWeight.Bold, color = Vf.Text,
                    )
                }
                Sparkline(history, Modifier.width(76.dp).height(40.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile("${active.size}", "Aktif", Modifier.weight(1f), Vf.AccentText)
                StatTile("${waiting.size}", "Sırada", Modifier.weight(1f), Vf.Amber)
                StatTile(if (active.isEmpty()) "0" else "$connections", "Bağlantı", Modifier.weight(1f), Vf.Sky)
                StatTile(eta, "Kalan", Modifier.weight(1f), Vf.Violet)
            }
        }

        // Sekmeler
        Row(
            Modifier.padding(12.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Vf.Surface).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            DlTab.entries.forEach { t ->
                val n = when (t) { DlTab.Active -> active.size; DlTab.Waiting -> waiting.size; DlTab.Finished -> finished.size }
                val sel = t == tab
                Box(
                    Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(9.dp)).background(if (sel) Vf.Accent else Color.Transparent)
                        .semantics { selected = sel }.clickable(role = Role.Tab) { tab = t },
                    contentAlignment = Alignment.Center,
                ) { Text("${t.label} ($n)", color = if (sel) Color.White else Vf.TextSoft, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal, fontSize = 14.sp) }
            }
        }

        AnimatedContent(tab, Modifier.weight(1f), transitionSpec = { fadeIn(tween(VfMotionMs)) togetherWith fadeOut(tween(160)) }, label = "dlTab") { t ->
            val list = when (t) { DlTab.Active -> active; DlTab.Waiting -> waiting; DlTab.Finished -> finished }
            LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                if (list.isEmpty()) item {
                    Text(
                        when (t) {
                            DlTab.Active -> "Şu an inen bir şey yok. Tarayıcıda bir video bulup İndir'e dokunun."
                            DlTab.Waiting -> "Sırada bekleyen iş yok."
                            DlTab.Finished -> "Henüz biten indirme yok."
                        },
                        color = Vf.Muted, fontSize = 14.sp, modifier = Modifier.padding(8.dp),
                    )
                }
                itemsIndexed(list, key = { _, j -> j.id }) { i, j ->
                    JobCard(j, speeds[j.id], i, list.size, t == DlTab.Waiting, vm, onOpen, onShare, Modifier.animateItem())
                }
                if (t == DlTab.Finished && list.any { it.state == JobState.Done || it.state == JobState.Cancelled }) item {
                    VfButton("Bitenleri listeden temizle", vm::clearFinished, Modifier.fillMaxWidth(), kind = BtnKind.Outline, height = 44.dp)
                }
            }
        }

        Row(
            Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface)
                .padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Yalnızca Wi-Fi", fontSize = 14.sp, color = Vf.Text)
                Text("Kesilen indirmeler kaldığı yerden sürer", fontSize = 11.sp, color = Vf.Muted)
            }
            VfSwitch(settings.wifiOnly) { v -> vm.updateSettings { it.copy(wifiOnly = v) } }
        }
    }
}

@Composable
private fun StatTile(value: String, label: String, modifier: Modifier, color: Color) {
    Column(modifier.clip(RoundedCornerShape(10.dp)).background(color.copy(alpha = 0.12f)).padding(horizontal = 8.dp, vertical = 8.dp)) {
        Text(value, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(label, fontSize = 11.sp, color = Vf.Muted)
    }
}

/** Son 12 saniyenin toplam hızı; en son çubuk en parlak. */
@Composable
private fun Sparkline(values: List<Long>, modifier: Modifier) {
    val max = (values.maxOrNull() ?: 0L).coerceAtLeast(1L)
    val padded = List(maxOf(0, 12 - values.size)) { 0L } + values.takeLast(12)
    Row(modifier.semantics { contentDescription = "Son saniyelerin hız grafiği" }, horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom) {
        padded.forEachIndexed { i, v ->
            val h by animateFloatAsState((v.toFloat() / max).coerceIn(0.08f, 1f), tween(VfMotionMs, easing = VfEase), label = "bar")
            val c = when { i >= 10 -> Vf.Orange; i >= 7 -> Vf.AccentText; i >= 4 -> Vf.Accent; else -> Vf.Violet.copy(alpha = 0.5f) }
            Box(Modifier.weight(1f).fillMaxHeight(h).clip(RoundedCornerShape(2.dp)).background(c))
        }
    }
}

@Composable
private fun JobCard(
    j: JobRecord, speed: Long?, index: Int, count: Int, reorder: Boolean, vm: MainViewModel,
    onOpen: (String, String?) -> Unit, onShare: (String, String?) -> Unit, modifier: Modifier,
) {
    val failed = j.state == JobState.Failed
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(j.title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = Vf.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(j.qualityLabel + optionsSummary(j), fontSize = 12.sp, color = Vf.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stateText(j), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = if (failed) Vf.Error else if (j.state == JobState.Done) Vf.Ok else Vf.AccentText)
            }
            if (reorder) {
                VfIconButton(VfIcons.Up, "Yukarı taşı", { vm.move(j.id, -1) }, bg = Vf.Surface2, enabled = index > 0, size = 40.dp, iconSize = 18.dp)
                VfIconButton(VfIcons.Down, "Aşağı taşı", { vm.move(j.id, +1) }, bg = Vf.Surface2, enabled = index < count - 1, size = 40.dp, iconSize = 18.dp)
            }
            when {
                j.state in JobRecord.RUNNING || j.state == JobState.Queued -> {
                    VfIconButton(VfIcons.Pause, "Duraklat", { vm.pause(j.id) }, bg = Vf.Surface2, iconSize = 18.dp)
                    VfIconButton(VfIcons.Close, "İptal", { vm.cancel(j.id) }, bg = Vf.Surface2, iconSize = 18.dp)
                }
                j.state == JobState.Paused -> {
                    VfIconButton(VfIcons.Play, "Sürdür", { vm.resume(j.id) }, bg = Vf.Accent, tint = Color.White, iconSize = 18.dp)
                    VfIconButton(VfIcons.Close, "İptal", { vm.cancel(j.id) }, bg = Vf.Surface2, iconSize = 18.dp)
                }
                failed -> {
                    VfIconButton(VfIcons.Retry, "Yeniden dene", { vm.resume(j.id) }, bg = Vf.Accent, tint = Color.White, iconSize = 18.dp)
                    VfIconButton(VfIcons.Trash, "Listeden kaldır", { vm.remove(j.id) }, bg = Vf.Surface2, iconSize = 18.dp)
                }
                else -> VfIconButton(VfIcons.Trash, "Listeden kaldır", { vm.remove(j.id) }, bg = Vf.Surface2, iconSize = 18.dp)
            }
        }
        if (j.isActive || j.state == JobState.Paused) {
            val f by animateFloatAsState((j.fraction ?: 0.0).toFloat(), tween(400, easing = VfEase), label = "progress")
            Box(
                Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(Vf.Line)
                    .semantics { contentDescription = "İlerleme " + (j.fraction?.let { "yüzde ${(it * 100).toInt()}" } ?: "belirsiz") },
            ) {
                Box(
                    Modifier.fillMaxWidth(f).fillMaxHeight().clip(RoundedCornerShape(4.dp))
                        .background(if (j.state == JobState.Paused) Brush.horizontalGradient(listOf(Vf.LineStrong, Vf.LineStrong)) else Brush.horizontalGradient(listOf(Vf.Accent, Vf.Orange))),
                )
            }
            Row {
                Text(
                    Format.bytes(j.downloadedBytes) + (j.totalBytes?.let { " / " + Format.bytes(it) } ?: "") + (j.fraction?.let { " · %${(it * 100).toInt()}" } ?: ""),
                    fontSize = 12.sp, color = Vf.TextSoft, modifier = Modifier.weight(1f),
                )
                if (speed != null && speed > 0) {
                    val left = j.totalBytes?.let { (it - j.downloadedBytes).coerceAtLeast(0) }
                    Text(
                        buildAnnotatedString {
                            withStyle(SpanStyle(color = Vf.AccentText, fontWeight = FontWeight.SemiBold)) { append(Format.bytes(speed) + "/s") }
                            left?.let { append(" · " + Format.duration(it.toDouble() / speed).ifBlank { "<1 sn" }) }
                        },
                        fontSize = 12.sp, color = Vf.TextSoft,
                    )
                }
            }
            if (j.message.isNotBlank()) Text(j.message, fontSize = 11.sp, color = Vf.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        j.error?.let { Text(it, color = Vf.Error, fontSize = 13.sp) }
        // Eski kayıtlardaki ayrıntı satırları (Ayrıntı:, Altyazı dosyası:, "… altyazı: sitenin …") gösterilmez.
        j.warnings.filterNot { it.startsWith("Ayrıntı") || it.startsWith("Altyazı dosyası:") || Regex("""^\S+( / \S+)? altyazı: """).containsMatchIn(it) }
            .forEach { Text(if (it.startsWith("Altyazı: ")) it else "ⓘ $it", fontSize = 12.sp, color = Vf.Muted) }
        val saved = j.savedUri
        if (j.state == JobState.Done && saved != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VfButton("Oynat", { onOpen(saved, j.mimeType) }, Modifier.weight(1f), leading = VfIcons.Play, height = 44.dp)
                VfButton("Paylaş", { onShare(saved, j.mimeType) }, Modifier.weight(1f), kind = BtnKind.Secondary, leading = VfIcons.Share, height = 44.dp)
                VfIconButton(VfIcons.Lock, "Kasaya taşı", { vm.moveToVault(android.net.Uri.parse(saved), j.title + "." + (j.mimeType?.substringAfter('/') ?: "mp4"), j.mimeType ?: "video/mp4") }, bg = Vf.Surface2)
            }
        }
    }
}

private fun optionsSummary(j: JobRecord): String = buildString {
    j.options.trim?.let { append(" · kırpılmış ").append(Format.duration(it.startSeconds).ifBlank { "0:00" }).append("–").append(it.endSeconds?.let(Format::duration) ?: "son") }
    j.options.subtitle?.let { append(" · altyazı") }
    when (j.options.effect) { VideoEffect.HdrToSdr -> append(" · HDR→SDR"); VideoEffect.Cinema -> append(" · Sinema"); VideoEffect.Shrink -> append(" · Küçült"); VideoEffect.None -> Unit }
}

private fun stateText(j: JobRecord): String = when (j.state) {
    JobState.Queued -> if (j.message.isNotBlank() && j.message != "Sırada") "Sırada · ${j.message}" else "Sırada"
    JobState.Preparing -> "Hazırlanıyor"
    JobState.Downloading -> "İndiriliyor"
    JobState.Merging -> "Birleştiriliyor"
    JobState.Saving -> "Kaydediliyor"
    JobState.Paused -> if (j.userPaused) "Duraklatıldı" else j.message.ifBlank { "Bekliyor" }
    JobState.Done -> "Tamamlandı" + (j.totalBytes?.let { " · ${Format.bytes(it)}" } ?: "")
    JobState.Failed -> "Başarısız"
    JobState.Cancelled -> "İptal edildi"
}
