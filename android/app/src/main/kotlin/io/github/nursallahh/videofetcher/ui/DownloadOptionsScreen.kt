package io.github.nursallahh.videofetcher.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.model.VideoEffect
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.util.Clock
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.core.util.Labels
import io.github.nursallahh.videofetcher.core.util.Relevance
import io.github.nursallahh.videofetcher.core.util.SubtitleLang

/**
 * İndirme ekranı (sade): kalite listesi → kırpma (isteğe bağlı) → "Diğer seçenekler" (kapalı) →
 * sayfadaki diğer videolar (kapalı). Kırpma çubuğu sürüklenirken yalnızca kendi durumunu günceller, bırakınca kaydeder
 * (eski sürümde her harekette tüm ekran yeniden çiziliyordu; takılma bundandı).
 */
@Composable
fun DownloadOptionsScreen(ui: UiState, settings: AppSettings, vm: MainViewModel, onPickTree: () -> Unit) {
    BackHandler { vm.closeOverlay() }
    val c = ui.draftCandidate
    val d = ui.draft
    val labels = remember(ui.all) { Labels.qualities(ui.all) }
    val qualities = remember(ui.primary) { ui.primary.filter { it.unsupportedReason == null } }
    val others = remember(ui.other) { ui.other.filter { it.unsupportedReason == null } }
    val duration = c?.durationSeconds?.takeIf { it.isFinite() && it > 0 } ?: 0.0
    val title = remember(ui.pageTitle, c?.id) { vm.suggestedName(c) }
    val site = remember(ui.browserUrl) { ui.browserUrl?.let { runCatching { java.net.URI(it).host?.removePrefix("www.") }.getOrNull() } }
    var scheduling by remember { mutableStateOf(false) }
    var casting by remember { mutableStateOf(false) }
    var previewing by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        VfHeader(
            title = title,
            subtitle = listOfNotNull(site, Format.duration(duration).ifBlank { null }).joinToString(" · ").ifBlank { null },
            navIcon = VfIcons.Back, navLabel = "Geri", onNav = vm::closeOverlay,
        )
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // 1) Kalite
            OptCard {
                Section("KALİTE")
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    qualities.forEachIndexed { i, q ->
                        val sp = ui.sourceSpeeds[q.id]?.let { " · ${Format.bytes(it)}/s" } ?: ""
                        QualityRow(q, (labels[q.id] ?: Labels.quality(q)) + sp, best = i == 0, selected = q.id == d.qualityId) { vm.editDraft { it.copy(qualityId = q.id) } }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Seçili kaliteyi indirmeden birkaç saniye oynat
                    VfButton("Önizle", { previewing = true }, Modifier.weight(1f), kind = BtnKind.Outline, height = 40.dp, leading = VfIcons.Play, enabled = c != null)
                    // Her kaynaktan deneme indirmesi: aynı kalitedeki en hızlı kaynak seçilir
                    if (qualities.size + others.size >= 2) VfButton(if (ui.racing) "Ölçülüyor…" else "En hızlı kaynak", vm::raceSources, Modifier.weight(1f),
                        kind = BtnKind.Outline, height = 40.dp, enabled = !ui.racing)
                }
            }

            // 2) Altyazı (masaüstündeki gibi): sitede altyazı varsa listeden seçilir; yoksa dil seçilip "Ara" ile internetten
            //    bulunanlar listeye eklenir. "Otomatik" seçiliyse indirirken site → video içi → internet sırasıyla bulunur.
            if (c?.audioOnly != true) OptCard {
                Section("ALTYAZI")
                var lang by rememberSaveable(c?.id) { mutableStateOf(d.subtitleLang ?: "tr") }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("tr" to "TR", "en" to "EN", "tr,en" to "TR+EN").forEach { (code, label) ->
                        VfChip(label, {
                            lang = code
                            vm.editDraft { it.copy(subtitleLang = code) }
                        }, active = lang == code && d.subtitleLang != null)
                    }
                    Spacer(Modifier.weight(1f))
                    VfButton(if (ui.onlineSearching) "Aranıyor…" else "Ara", { vm.searchOnlineSubtitles(lang) },
                        kind = BtnKind.Outline, height = 40.dp, enabled = !ui.onlineSearching, leading = VfIcons.Captions)
                }
                val site = remember(c, ui.subtitles, ui.subProbe) { vm.siteSubtitles(c) }
                val online = ui.onlineSubs
                val picked = (site + online).firstOrNull { it.url == d.subtitleUrl }
                val current = when {
                    d.subtitleLang == null && picked == null -> "— Altyazısız (sadece video) —"
                    picked != null -> subtitleLabel(picked, picked in online)
                    else -> "Otomatik: ${langLabel(d.subtitleLang!!)} (önce site, yoksa internet)"
                }
                var open by remember { mutableStateOf(false) }
                Box {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Vf.Surface2).clickable { open = true }.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(current, color = Vf.Text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Icon(VfIcons.Down, null, tint = Vf.Muted, modifier = Modifier.size(16.dp))
                    }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        DropdownMenuItem(text = { Text("— Altyazısız (sadece video) —") }, onClick = {
                            open = false; vm.editDraft { it.copy(subtitleLang = null, subtitleUrl = null, burnSubtitles = false) } })
                        DropdownMenuItem(text = { Text("Otomatik: ${langLabel(lang)} (önce site, yoksa internet)") }, onClick = {
                            open = false; vm.editDraft { it.copy(subtitleLang = lang, subtitleUrl = null) } })
                        site.forEach { t ->
                            DropdownMenuItem(text = { Text(subtitleLabel(t, false), maxLines = 1, overflow = TextOverflow.Ellipsis) }, onClick = {
                                open = false; vm.editDraft { it.copy(subtitleUrl = t.url, subtitleLang = it.subtitleLang ?: lang) } })
                        }
                        online.forEach { t ->
                            DropdownMenuItem(text = { Text(subtitleLabel(t, true), maxLines = 1, overflow = TextOverflow.Ellipsis) }, onClick = {
                                open = false; vm.editDraft { it.copy(subtitleUrl = t.url, subtitleLang = it.subtitleLang ?: lang) } })
                        }
                    }
                }
                Text(
                    when {
                        site.isNotEmpty() && online.isEmpty() -> "Sitede ${site.size} altyazı bulundu. Listeden seçebilir ya da \"Ara\" ile internette arayabilirsiniz."
                        site.isEmpty() && online.isEmpty() -> "Sitede altyazı bulunamadı. Dili seçip \"Ara\"ya dokunun; bulunanlar listeye eklenir."
                        else -> "Sitede ${site.size}, internette ${online.size} altyazı. Seçilen altyazı videoya eklenir ve yanına .srt olarak kaydedilir."
                    },
                    color = Vf.Muted, fontSize = 12.sp,
                )
                // Videoyu indirmeden yalnızca altyazı (.srt → İndirilenler/VideoFetcher)
                VfButton(if (ui.subOnlyBusy) "Altyazı indiriliyor…" else "Yalnızca altyazıyı indir", vm::downloadSubtitleOnly, Modifier.fillMaxWidth(),
                    kind = BtnKind.Outline, height = 40.dp, enabled = !ui.subOnlyBusy && c != null, leading = VfIcons.Captions)
                if (d.subtitleLang != null || picked != null) {
                    SettingRow("Görüntüye yaz", if (d.burnSubtitles) "Her oynatıcıda görünür, kapatılamaz; video yeniden kodlanır"
                        else "Kapalı: videonun içine ayrı iz olarak eklenir (oynatıcıdan açılıp kapatılır)") {
                        VfSwitch(d.burnSubtitles) { v -> vm.editDraft { it.copy(burnSubtitles = v) } }
                    }
                }
            }

            // 3) Kırpma
            OptCard {
                var trimOn by rememberSaveable(c?.id) { mutableStateOf(d.trimStart.isNotBlank() || d.trimEnd.isNotBlank()) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(VfIcons.Scissors, null, tint = Vf.Amber, modifier = Modifier.size(18.dp))
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Text("Bir kısmını indir", color = Vf.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                        Text(if (trimOn) "Seçilen aralık iner" else "Kapalı: videonun tamamı iner", color = Vf.Muted, fontSize = 12.sp)
                    }
                    VfSwitch(trimOn) { on -> trimOn = on; if (!on) vm.editDraft { it.copy(trimStart = "", trimEnd = "") } }
                }
                AnimatedVisibility(trimOn, enter = expandVertically(tween(VfMotionMs, easing = VfEase)) + fadeIn(), exit = shrinkVertically(tween(200)) + fadeOut()) {
                    if (duration > 0) TrimSlider(duration, d.trimStart, d.trimEnd) { s, e -> vm.editDraft { it.copy(trimStart = s, trimEnd = e) } }
                    else TrimSteppers(d.trimStart, d.trimEnd) { s, e -> vm.editDraft { it.copy(trimStart = s, trimEnd = e) } }
                }
            }

            // 4) Diğer seçenekler (kapalı başlar)
            Expandable("Diğer seçenekler", summary = listOfNotNull(
                if (d.effect != VideoEffect.None) effectName(d.effect) else null,
                settings.saveTreeLabel,
            ).joinToString(" · ").ifBlank { "Görüntü, kayıt yeri" }) {
                if (c?.audioOnly != true) {
                    Section("GÖRÜNTÜ")
                    Column(Modifier.selectableGroup()) {
                        RadioLine("Orijinal (önerilen)", d.effect == VideoEffect.None) { vm.editDraft { it.copy(effect = VideoEffect.None) } }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) RadioLine("HDR → SDR", d.effect == VideoEffect.HdrToSdr) { vm.editDraft { it.copy(effect = VideoEffect.HdrToSdr) } }
                        RadioLine("Sinema (canlı renkler)", d.effect == VideoEffect.Cinema) { vm.editDraft { it.copy(effect = VideoEffect.Cinema) } }
                        RadioLine("Küçült: ~%60 daha küçük dosya (H.265, görüntü neredeyse aynı)", d.effect == VideoEffect.Shrink) { vm.editDraft { it.copy(effect = VideoEffect.Shrink) } }
                    }
                    if (d.effect != VideoEffect.None) Text("İndirme bitince video yeniden işlenir; uzun sürebilir.", fontSize = 12.sp, color = Vf.Warn)
                }
                Section("KAYIT YERİ")
                SettingRow(settings.saveTreeLabel ?: if (c?.audioOnly == true) "Müzik/VideoFetcher" else "Filmler/VideoFetcher", "") {
                    VfButton("Değiştir", onPickTree, kind = BtnKind.Outline, height = 40.dp)
                }
            }

            // 5) Sayfadaki diğer videolar (reklam / fragman olabilir)
            if (others.isNotEmpty()) {
                Expandable("Sayfadaki diğer videolar (${others.size})", summary = "Reklam ya da fragman olabilir") {
                    Column(Modifier.selectableGroup()) {
                        others.forEachIndexed { i, o ->
                            val meta = listOfNotNull(
                                Format.duration(o.durationSeconds.takeIf { it.isFinite() && it > 0 } ?: 0.0).ifBlank { null },
                                o.sizeBytes?.let { Format.bytes(it) }, Labels.format(o),
                            ).joinToString(" · ")
                            RadioLine("Video ${i + 2} · $meta", o.id == d.qualityId) { vm.editDraft { it.copy(qualityId = o.id) } }
                        }
                    }
                }
            }
            d.error?.let { Text(it, color = Vf.Error, fontSize = 14.sp) }
        }
        if (previewing && c != null) PreviewDialog(c) { previewing = false }
        if (casting) io.github.nursallahh.videofetcher.player.CastDialog(vm.cast, onDismiss = { casting = false }) { id -> casting = false; vm.castCandidate(id) }
        if (scheduling) ScheduleDialog(onDismiss = { scheduling = false }) { at -> scheduling = false; vm.submitOptions(now = false, atMs = at) }
        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            VfIconButton(VfIcons.History, "Zamanla", { scheduling = true }, bg = Vf.Surface2, enabled = c != null, size = 52.dp)
            if (vm.castAvailable && c?.audioOnly != true) VfIconButton(VfIcons.Tv, "TV'de oynat", { casting = true }, bg = Vf.Surface2, enabled = c != null, size = 52.dp)
            VfButton("Sıraya ekle", { vm.submitOptions(now = false) }, Modifier.weight(1f), kind = BtnKind.Outline, enabled = c != null)
            VfButton(
                "İndir" + (c?.sizeBytes?.let { " · " + Format.bytes(it) } ?: ""), { vm.submitOptions(now = true) },
                Modifier.weight(1.3f), leading = VfIcons.Download, enabled = c != null,
            )
        }
    }
}

@Composable
private fun OptCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Vf.Surface).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content,
    )
}

/** Başlığa dokununca açılıp kapanan kart. */
@Composable
private fun Expandable(title: String, summary: String, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 180f else 0f, tween(VfMotionMs, easing = VfEase), label = "chevron")
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Vf.Surface)) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = if (open) "Kapat" else "Aç") { open = !open }.heightIn(min = 56.dp).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Vf.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(summary, color = Vf.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(VfIcons.Down, null, tint = Vf.Muted, modifier = Modifier.size(20.dp).rotate(turn))
        }
        AnimatedVisibility(open, enter = expandVertically(tween(VfMotionMs, easing = VfEase)) + fadeIn(), exit = shrinkVertically(tween(200)) + fadeOut()) {
            Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        }
    }
}

@Composable
private fun QualityRow(q: MediaCandidate, label: String, best: Boolean, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (selected) Vf.AccentSoft else Color.Transparent)
            .border(1.dp, if (selected) Vf.Accent else Vf.Line, RoundedCornerShape(12.dp))
            .selectable(selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 54.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(20.dp).clip(CircleShape).then(if (selected) Modifier.background(Vf.Accent) else Modifier.border(2.dp, Vf.LineStrong, CircleShape)), contentAlignment = Alignment.Center) {
            if (selected) Icon(VfIcons.Check, null, tint = Color.White, modifier = Modifier.size(12.dp))
        }
        Text(if (q.audioOnly) "Yalnızca ses" else label, color = if (selected) Vf.AccentSoftText else Vf.Text, fontWeight = FontWeight.Bold, fontSize = 16.sp,
            modifier = Modifier.padding(start = 12.dp).width(if (q.audioOnly) 110.dp else 72.dp), maxLines = 1)
        Text(Labels.format(q) + if (best) " · önerilen" else "", color = Vf.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(q.sizeBytes?.let { Format.bytes(it) } ?: "", color = if (selected) Vf.AccentSoftText else Vf.TextSoft, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

private fun effectName(e: VideoEffect) = when (e) {
    VideoEffect.None -> "Orijinal"
    VideoEffect.HdrToSdr -> "HDR → SDR"
    VideoEffect.Cinema -> "Sinema"
    VideoEffect.Shrink -> "Küçült (H.265)"
}

private fun fmt(sec: Double): String = if (sec.isFinite() && sec >= 0) Clock.format(sec) else "0:00"

/** Kaydırıcı yerel durumla akıcı çalışır; değer yalnızca parmak kalkınca kaydedilir. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TrimSlider(duration: Double, start: String, end: String, onCommit: (String, String) -> Unit) {
    val max = duration.toFloat()
    var range by remember(duration) {
        val s = (Clock.parse(start) ?: 0.0).coerceIn(0.0, duration).toFloat()
        val e = (Clock.parse(end) ?: duration).coerceIn(0.0, duration).toFloat()
        mutableStateOf(s..maxOf(s, e))
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        RangeSlider(
            value = range, valueRange = 0f..max,
            onValueChange = { range = it },
            onValueChangeFinished = {
                val a = range.start.toDouble(); val b = range.endInclusive.toDouble()
                onCommit(if (a < 1.0) "" else Clock.format(a), if (b > duration - 1.0) "" else Clock.format(b))
            },
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Vf.Accent, inactiveTrackColor = Vf.LineStrong),
            modifier = Modifier.semantics { contentDescription = "Kırpma aralığı" },
        )
        Row {
            Text("${fmt(range.start.toDouble())} – ${fmt(range.endInclusive.toDouble())}", color = Vf.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text("${fmt((range.endInclusive - range.start).toDouble())} seçili", color = Vf.Muted, fontSize = 13.sp)
        }
        Text("Kesim kayıpsızdır; başlangıç en yakın anahtar kareye denk gelir (birkaç saniye erken başlayabilir).", color = Vf.Muted, fontSize = 11.sp)
    }
}

/** Süre bilinmiyorsa: başlangıç ve bitiş için ±10 sn / ±1 dk düğmeleri (klavye gerekmez). */
@Composable
private fun TrimSteppers(start: String, end: String, onChange: (String, String) -> Unit) {
    val s = Clock.parse(start) ?: 0.0
    val e = Clock.parse(end)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Stepper("Başlangıç", fmt(s)) { delta -> onChange(Clock.format((s + delta).coerceAtLeast(0.0)), end) }
        Stepper("Bitiş", e?.let { fmt(it) } ?: "sona kadar") { delta -> onChange(start, Clock.format(((e ?: (s + 60.0)) + delta).coerceAtLeast(s + 1.0))) }
    }
}

@Composable
private fun Stepper(label: String, value: String, onDelta: (Double) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = Vf.Muted, fontSize = 13.sp, modifier = Modifier.width(72.dp))
        Text(value, color = Vf.Text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
        listOf(-60.0 to "−1dk", -10.0 to "−10", 10.0 to "+10", 60.0 to "+1dk").forEach { (d, t) -> VfChip(t, { onDelta(d) }) }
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

private fun langLabel(code: String) = code.split(',').joinToString("+") { when (it) { "tr" -> "Türkçe"; "en" -> "İngilizce"; else -> it.uppercase() } }

/** "[Dahili • TR] 3qdw6y99cdtb_Turkish.vtt" / "[TR • OpenSubtitles] Dizi S2E5" (masaüstündeki biçim). */
private fun subtitleLabel(t: io.github.nursallahh.videofetcher.core.model.SubtitleTrack, online: Boolean): String {
    val lang = when (t.language) { "und", "" -> "?"; else -> t.language.uppercase() }
    if (online) {
        val src = t.name.substringBefore(" · ").ifBlank { "İnternet" }
        return "[$lang • $src] " + t.name.substringAfter(" · ", t.name)
    }
    val file = io.github.nursallahh.videofetcher.core.util.Urls.pathOnly(t.url).substringAfterLast('/').takeIf { '.' in it && it.length in 3..70 }
    val name = t.name.trim().takeIf { it.isNotBlank() && !it.startsWith("Altyazı (") } ?: file ?: "Site içi altyazı"
    return "[Dahili • $lang] $name"
}

/**
 * Kalite önizleme: seçili akış indirilmeden (sayfanın başlıklarıyla) oynatılır; videonun %20'sinden başlar,
 * 20 sn sonra durur. Görüntü kalitesini ve kaynağın çalıştığını indirmeden görmek için.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun PreviewDialog(c: io.github.nursallahh.videofetcher.core.model.MediaCandidate, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var info by remember { mutableStateOf("Yükleniyor…") }
    val player = remember(c.id) {
        val ds = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(c.headers.filterKeys { !it.equals("Range", true) })
            .setAllowCrossProtocolRedirects(true)
            .apply { c.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value?.let { setUserAgent(it) } }
        androidx.media3.exoplayer.ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(ds))
            .build().apply {
                val mime = when (c.protocol) {
                    io.github.nursallahh.videofetcher.core.model.StreamProtocol.Hls -> androidx.media3.common.MimeTypes.APPLICATION_M3U8
                    io.github.nursallahh.videofetcher.core.model.StreamProtocol.Dash -> androidx.media3.common.MimeTypes.APPLICATION_MPD
                    else -> null
                }
                val uri = if (c.protocol == io.github.nursallahh.videofetcher.core.model.StreamProtocol.Dash) c.masterUrl ?: c.url else c.url
                setMediaItem(androidx.media3.common.MediaItem.Builder().setUri(uri).apply { if (mime != null) setMimeType(mime) }.build())
                prepare(); playWhenReady = true
            }
    }
    LaunchedEffect(player) {
        var seeked = false
        val t0 = System.currentTimeMillis()
        while (true) {
            kotlinx.coroutines.delay(300)
            val d = player.duration
            if (!seeked && d > 60_000) { player.seekTo(d / 5); seeked = true }
            player.videoSize.takeIf { it.height > 0 }?.let { v -> info = "${v.width}×${v.height}" + (player.videoFormat?.bitrate?.takeIf { it > 0 }?.let { b -> " · %.1f Mbps".format(b / 1e6) } ?: "") }
            val err = player.playerError
            if (err != null) { info = "Oynatılamadı: ${err.errorCodeName}"; break }
            if (System.currentTimeMillis() - t0 > 25_000) { player.pause(); break }
        }
    }
    androidx.compose.runtime.DisposableEffect(player) { onDispose { player.release() } }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Vf.Surface2,
        title = { Text("Önizleme") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { androidx.media3.ui.PlayerView(it).apply { this.player = player; useController = true } },
                    modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)),
                )
                Text(info, color = Vf.Muted, fontSize = 12.sp)
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Kapat", color = Vf.AccentText) } },
    )
}
