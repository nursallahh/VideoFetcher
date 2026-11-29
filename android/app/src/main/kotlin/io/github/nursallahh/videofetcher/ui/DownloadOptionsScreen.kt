package io.github.nursallahh.videofetcher.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.VideoEffect
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.util.Clock
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.core.util.Labels
import io.github.nursallahh.videofetcher.core.util.Urls

/** A3: oynatıcı düzeninde indirme seçimi — önizleme üstünde kalite menüsü, zaman çubuğunda kırpma, altında diğer videolar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadOptionsScreen(ui: UiState, settings: AppSettings, vm: MainViewModel, onPickTree: () -> Unit) {
    BackHandler { vm.closeOverlay() }
    val c = ui.draftCandidate
    val d = ui.draft
    val labels = remember(ui.all) { Labels.qualities(ui.all) }
    val qualities = ui.primary.filter { it.unsupportedReason == null }
    val subs = (c?.subtitles.orEmpty() + ui.subtitles).distinctBy { it.url }
    val duration = c?.durationSeconds ?: 0.0
    val site = c?.let { runCatching { java.net.URI(it.masterUrl ?: ui.browserUrl ?: it.url).host?.removePrefix("www.") }.getOrNull() }

    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        VfHeader(
            title = c?.title ?: ui.pageTitle ?: "İndirme seçenekleri",
            subtitle = listOfNotNull(site, Format.duration(duration).ifBlank { null }).joinToString(" · ").ifBlank { null },
            navIcon = VfIcons.Back, navLabel = "Geri", onNav = vm::closeOverlay,
        )
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Önizleme + kalite menüsü + kırpma çubuğu
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 10f).clip(RoundedCornerShape(14.dp)).background(Color.Black)) {
                Box(Modifier.align(Alignment.CenterStart).padding(start = 28.dp).size(56.dp).clip(CircleShape).background(Vf.Accent), contentAlignment = Alignment.Center) {
                    Icon(VfIcons.Play, null, tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Column(
                    Modifier.align(Alignment.TopEnd).padding(10.dp).width(164.dp).heightIn(max = 190.dp)
                        .clip(RoundedCornerShape(12.dp)).background(Vf.Surface.copy(alpha = 0.96f)).border(1.dp, Vf.Line, RoundedCornerShape(12.dp))
                        .verticalScroll(rememberScrollState()).padding(6.dp).selectableGroup(),
                ) {
                    Text("Kalite", fontSize = 12.sp, color = Vf.Muted, modifier = Modifier.padding(start = 8.dp, top = 2.dp, bottom = 4.dp))
                    qualities.forEach { q -> QualityMenuRow(q, labels[q.id] ?: Labels.quality(q), q.id == d.qualityId) { vm.editDraft { it.copy(qualityId = q.id) } } }
                }
                if (duration > 0) TrimBar(duration, d.trimStart, d.trimEnd, Modifier.align(Alignment.BottomCenter)) { s, e -> vm.editDraft { it.copy(trimStart = s, trimEnd = e) } }
            }

            if (duration <= 0) TrimFields(d.trimStart, d.trimEnd) { s, e -> vm.editDraft { it.copy(trimStart = s, trimEnd = e) } }

            // Seçim çipleri
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (subs.isNotEmpty()) {
                    var open by remember { mutableStateOf(false) }
                    Box {
                        val idx = subs.indexOfFirst { it.url == d.subtitleUrl }
                        VfChip(if (idx >= 0) "Altyazı: ${Labels.subtitle(subs[idx], idx)}" else "Altyazı: yok", { open = true }, icon = VfIcons.Captions, active = idx >= 0)
                        DropdownMenu(open, { open = false }) {
                            DropdownMenuItem(text = { Text("Altyazı kaydetme") }, onClick = { open = false; vm.editDraft { it.copy(subtitleUrl = null) } })
                            subs.forEachIndexed { i, s -> DropdownMenuItem(text = { Text(Labels.subtitle(s, i) + " (.srt)") }, onClick = { open = false; vm.editDraft { it.copy(subtitleUrl = s.url) } }) }
                        }
                    }
                }
                if (d.subtitleUrl != null && c?.audioOnly != true) {
                    VfChip(if (d.burnSubtitles) "Videoya yazılacak" else "Ayrı .srt", { vm.editDraft { it.copy(burnSubtitles = !it.burnSubtitles) } },
                        icon = VfIcons.Captions, active = d.burnSubtitles)
                }
                if (c?.audioOnly != true) {
                    var open by remember { mutableStateOf(false) }
                    Box {
                        VfChip(effectName(d.effect), { open = true }, icon = VfIcons.Sparkle, active = d.effect != VideoEffect.None)
                        DropdownMenu(open, { open = false }) {
                            DropdownMenuItem(text = { Text("Orijinal (kayıpsız, hızlı)") }, onClick = { open = false; vm.editDraft { it.copy(effect = VideoEffect.None) } })
                            DropdownMenuItem(text = { Text("HDR → SDR (yeniden kodlar)") }, enabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
                                onClick = { open = false; vm.editDraft { it.copy(effect = VideoEffect.HdrToSdr) } })
                            DropdownMenuItem(text = { Text("Sinema: kontrast + doygunluk (yeniden kodlar)") }, onClick = { open = false; vm.editDraft { it.copy(effect = VideoEffect.Cinema) } })
                        }
                    }
                }
                VfChip(settings.saveTreeLabel ?: if (c?.audioOnly == true) "Müzik" else "Filmler", onPickTree, icon = VfIcons.Folder)
            }
            if (d.burnSubtitles && d.subtitleUrl != null) Text("Altyazı görüntünün içine yazılır; her oynatıcıda görünür ama kapatılamaz. Video yeniden kodlanır.", fontSize = 12.sp, color = Vf.Muted)
            if (d.effect != VideoEffect.None) Text("Yeniden kodlama indirmeden sonra yapılır; videonun süresi kadar ya da daha uzun sürebilir ve pil tüketir.", fontSize = 12.sp, color = Vf.Warn)
            d.error?.let { Text(it, color = Vf.Error, fontSize = 14.sp) }

            // Bu sayfadaki diğer videolar
            val others = ui.other.filter { it.unsupportedReason == null }
            if (others.isNotEmpty()) {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface).selectableGroup()) {
                    Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Bu sayfadaki diğer videolar", fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Vf.Text)
                            Text("Reklam ya da önizleme olabilir", fontSize = 12.sp, color = Vf.Muted)
                        }
                    }
                    VfDivider()
                    others.forEach { o -> OtherVideoRow(o, labels[o.id] ?: Labels.quality(o), o.id == d.qualityId) { vm.editDraft { it.copy(qualityId = o.id) } } }
                }
            }
        }
        var scheduling by remember { mutableStateOf(false) }
        if (scheduling) ScheduleDialog(onDismiss = { scheduling = false }) { at -> scheduling = false; vm.submitOptions(now = false, atMs = at) }
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            VfIconButton(VfIcons.History, "Zamanla", { scheduling = true }, bg = Vf.Surface2, enabled = c != null, size = 52.dp)
            VfButton("Sıraya ekle", { vm.submitOptions(now = false) }, Modifier.weight(1f), kind = BtnKind.Outline, enabled = c != null)
            VfButton(
                "İndir" + (c?.sizeBytes?.let { " · " + Format.bytes(it) } ?: ""), { vm.submitOptions(now = true) },
                Modifier.weight(1.4f), leading = VfIcons.Download, enabled = c != null,
            )
        }
    }
}

private fun effectName(e: VideoEffect) = when (e) {
    VideoEffect.None -> "Orijinal"
    VideoEffect.HdrToSdr -> "HDR → SDR"
    VideoEffect.Cinema -> "Sinema"
}

@Composable
private fun QualityMenuRow(q: MediaCandidate, label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (selected) Vf.AccentSoft else Color.Transparent)
            .selectable(selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 36.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) Icon(VfIcons.Check, null, tint = Vf.AccentSoftText, modifier = Modifier.size(14.dp).padding(end = 2.dp))
        Text(if (q.audioOnly) "Yalnızca ses" else label, color = if (selected) Vf.AccentSoftText else Vf.Text, fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.weight(1f).padding(start = 4.dp), maxLines = 1)
        Text(q.sizeBytes?.let { Format.bytes(it) } ?: "", color = if (selected) Vf.AccentSoftText else Vf.Muted, fontSize = 12.sp, maxLines = 1)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TrimBar(duration: Double, start: String, end: String, modifier: Modifier, onChange: (String, String) -> Unit) {
    val s = (Clock.parse(start) ?: 0.0).coerceIn(0.0, duration).toFloat()
    val e = (Clock.parse(end) ?: duration).coerceIn(0.0, duration).toFloat()
    val full = start.isBlank() && end.isBlank()
    Column(
        modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f)))).padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        RangeSlider(
            value = s..maxOf(s, e), valueRange = 0f..duration.toFloat(),
            onValueChange = { r ->
                val a = r.start.toDouble(); val b = r.endInclusive.toDouble()
                val whole = a < 1.0 && b > duration - 1.0
                onChange(if (whole || a < 1.0) "" else Clock.format(a), if (whole || b > duration - 1.0) "" else Clock.format(b))
            },
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Vf.Accent, inactiveTrackColor = Vf.LineStrong),
            modifier = Modifier.semantics { contentDescription = "Kırpma aralığı" },
        )
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
            Text(if (full) "Kırp: tamamı" else "Kırp: ${Clock.format(s.toDouble())} – ${Clock.format(e.toDouble())}", fontSize = 12.sp, color = Color(0xFFE4E4E7), modifier = Modifier.weight(1f))
            Text("${Clock.format((e - s).toDouble())} seçili", fontSize = 12.sp, color = Color(0xFFE4E4E7))
        }
    }
}

@Composable
private fun TrimFields(start: String, end: String, onChange: (String, String) -> Unit) {
    var open by remember { mutableStateOf(start.isNotBlank() || end.isNotBlank()) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        VfChip(if (open) "Kırpmayı kapat" else "Kırp (süre bilinmiyor)", { if (open) onChange("", ""); open = !open }, icon = VfIcons.Scissors, active = open)
        AnimatedVisibility(open, enter = expandVertically(tween(VfMotionMs, easing = VfEase)) + fadeIn(), exit = shrinkVertically(tween(200)) + fadeOut()) {
            val colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Vf.Accent, unfocusedBorderColor = Vf.Line, focusedLabelColor = Vf.AccentText, cursorColor = Vf.AccentText)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(start, { onChange(it, end) }, label = { Text("Başlangıç (ör. 1:30)") }, singleLine = true, modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), colors = colors)
                OutlinedTextField(end, { onChange(start, it) }, label = { Text("Bitiş") }, singleLine = true, modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), colors = colors)
            }
        }
    }
}

@Composable
private fun OtherVideoRow(c: MediaCandidate, label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(if (selected) Vf.Surface2 else Color.Transparent).selectable(selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 52.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(18.dp).clip(CircleShape).then(if (selected) Modifier.background(Vf.Accent) else Modifier.border(2.dp, Vf.LineStrong, CircleShape)),
            contentAlignment = Alignment.Center,
        ) { if (selected) Icon(VfIcons.Play, null, tint = Color.White, modifier = Modifier.size(10.dp)) }
        Text(
            "$label · ${Urls.pathOnly(c.url).substringAfterLast('/').take(28).ifBlank { Labels.format(c) }}",
            fontSize = 14.sp, color = if (selected) Vf.Text else Vf.TextSoft, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
        )
        Text(Format.duration(c.durationSeconds).ifBlank { c.sizeBytes?.let(Format::bytes) ?: "" }, fontSize = 12.sp, color = Vf.Muted)
    }
}


/** Zamanlama: hızlı seçenekler ya da saat seçici. Seçilen saat geçmişte kalıyorsa ertesi gün. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScheduleDialog(onDismiss: () -> Unit, onPick: (Long) -> Unit) {
    val now = java.util.Calendar.getInstance()
    val state = androidx.compose.material3.rememberTimePickerState(initialHour = 2, initialMinute = 0, is24Hour = true)
    fun at(h: Int, m: Int): Long = java.util.Calendar.getInstance().apply {
        set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, m); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
        if (timeInMillis <= now.timeInMillis) add(java.util.Calendar.DAY_OF_YEAR, 1)
    }.timeInMillis
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Vf.Surface2,
        title = { Text("Ne zaman indirilsin?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    VfChip("30 dk sonra", { onPick(System.currentTimeMillis() + 30 * 60_000L) })
                    VfChip("1 saat sonra", { onPick(System.currentTimeMillis() + 60 * 60_000L) })
                    VfChip("Gece 02:00", { onPick(at(2, 0)) })
                }
                androidx.compose.material3.TimeInput(state)
                Text("Uygulama kapalı olsa da o saatte, internet varsa başlar.", fontSize = 12.sp, color = Vf.Muted)
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { onPick(at(state.hour, state.minute)) }) { Text("Zamanla", color = Vf.AccentText) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Vazgeç", color = Vf.Text) } },
    )
}
