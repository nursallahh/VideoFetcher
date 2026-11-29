package io.github.nursallahh.videofetcher.ui

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.nursallahh.videofetcher.browser.MediaSniffer
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.core.util.Labels

/**
 * A1 "Tara": tek satırlık araç çubuğu + tam ekran site. Bulunan videolar alttan kayan panelde;
 * en iyi kalite tek dokunuşla iner, diğer kaliteler seçenek ekranını (A3) açar.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    ui: UiState,
    settings: AppSettings,
    vm: MainViewModel,
    isTop: Boolean,
    tabCount: Int,
    activeDownloads: Int,
    totalSpeed: Long,
    onOpenDrawer: () -> Unit,
    onOpenDownloads: () -> Unit,
) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    val adBlock by rememberUpdatedState(settings.adBlock)
    val focus = LocalFocusManager.current
    var episodesOpen by remember { mutableStateOf(false) }
    // Tablet / yatay: bulunan videolar alttan değil sağdan panel olarak açılır.
    val sidePanel = LocalConfiguration.current.screenWidthDp >= 720
    val showSheet = ui.hasResults || ui.protectedSystem != null || activeDownloads > 0 || ui.batch != null
    BackHandler(enabled = isTop && webView?.canGoBack() == true) { webView?.goBack() }

    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        // Tek satır: menü · adres · sekmeler
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!LocalWideLayout.current) VfIconButton(VfIcons.Menu, "Menüyü aç", onOpenDrawer, size = 38.dp, iconSize = 18.dp)
            AddressField(ui, settings, vm, webView, Modifier.weight(1f)) { focus.clearFocus(); vm.scan() }
            Box(
                Modifier.size(38.dp).shadow(4.dp, RoundedCornerShape(12.dp), ambientColor = Color.Black.copy(alpha = 0.3f), spotColor = Color.Black.copy(alpha = 0.45f))
                    .clip(RoundedCornerShape(12.dp)).background(Vf.Surface).clickable(role = Role.Button, onClickLabel = "Sekmeler", onClick = onOpenDrawer)
                    .semantics { contentDescription = "$tabCount sekme" },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(20.dp).border(2.dp, Vf.Sky, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
                    Text("$tabCount", color = Vf.Sky, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        if (ui.analyzing || ui.extracting) LoadingRow(if (ui.extracting) "yt-dlp ile çözümleniyor…" else "Sayfa inceleniyor…")
        ui.error?.let { NoticeCard(VfIcons.Close, "İncelenemedi", it, isError = true, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) }

        Row(Modifier.fillMaxWidth().weight(1f)) {
        Box(Modifier.weight(1f).fillMaxHeight()) {
            val url = ui.browserUrl
            if (url != null) {
                AndroidView(
                    modifier = Modifier.fillMaxSize().semantics { contentDescription = "Web sayfası" },
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            setBackgroundColor(android.graphics.Color.parseColor("#111116"))
                            val web = this.settings
                            web.javaScriptEnabled = true
                            web.domStorageEnabled = true
                            web.mediaPlaybackRequiresUserGesture = true
                            web.setSupportMultipleWindows(true)
                            web.javaScriptCanOpenWindowsAutomatically = false
                            webChromeClient = object : android.webkit.WebChromeClient() {
                                override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?) = false
                            }
                            MediaSniffer(
                                onCandidate = vm::onBrowserCandidate, onDrm = vm::onBrowserDrm, onPageChanged = vm::onBrowserPageChanged,
                                onTitle = vm::onBrowserTitle, adBlockEnabled = { adBlock }, onSubtitle = vm::onBrowserSubtitle,
                                onLinks = vm::onPageLinks,
                            ).attach(this)
                            loadUrl(url)
                            webView = this
                        }
                    },
                    update = { wv -> if (wv.url != url && wv.originalUrl != url) wv.loadUrl(url) },
                    onRelease = { it.stopLoading(); it.destroy() },
                )
            } else if (!ui.hasResults) {
                EmptyHint()
            }

            if (!sidePanel) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                AnimatedVisibility(
                    visible = showSheet,
                    enter = slideInVertically(tween(420, easing = VfEase)) { it } + fadeIn(tween(300)),
                    exit = slideOutVertically(tween(280, easing = VfEase)) { it } + fadeOut(tween(200)),
                ) {
                    FoundSheet(ui, vm, activeDownloads, totalSpeed, onOpenDownloads) { episodesOpen = true }
                }
            }
            BatchWebView(vm)
        }
            if (sidePanel) AnimatedVisibility(
                visible = showSheet,
                enter = slideInHorizontally(tween(380, easing = VfEase)) { it } + fadeIn(tween(260)),
                exit = slideOutHorizontally(tween(260, easing = VfEase)) { it } + fadeOut(tween(180)),
            ) {
                Box(Modifier.width(380.dp).fillMaxHeight().padding(start = 8.dp)) {
                    FoundSheet(ui, vm, activeDownloads, totalSpeed, onOpenDownloads, side = true) { episodesOpen = true }
                }
            }
        }
    }
    if (episodesOpen) EpisodeSheet(ui, vm) { episodesOpen = false }
}

/** Toplu bölüm indirmede bölüm sayfalarını görünmeden açan tarayıcı (kullanıcı görmez, sesi kapalı). */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun BatchWebView(vm: MainViewModel) {
    val url by vm.batchUrl.collectAsStateWithLifecycle()
    val target = url ?: return
    AndroidView(
        modifier = Modifier.size(2.dp).alpha(0f).clearAndSetSemantics { },
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                MediaSniffer(
                    onCandidate = vm::onBatchCandidate, onDrm = {}, onPageChanged = {}, onTitle = {},
                    adBlockEnabled = { true }, onSubtitle = vm::onBatchSubtitle, autoplay = true,
                ).attach(this)
                loadUrl(target)
            }
        },
        update = { wv -> if (wv.url != target && wv.originalUrl != target) wv.loadUrl(target) },
        onRelease = { it.stopLoading(); it.destroy() },
    )
}

@Composable
private fun AddressField(ui: UiState, settings: AppSettings, vm: MainViewModel, webView: WebView?, modifier: Modifier, onGo: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    // Kapalıyken yalnızca alan adı (ör. animecix.tv) görünür; dokununca tam adres düzenlenir.
    val host = remember(ui.address) { runCatching { java.net.URI(ui.address).host?.removePrefix("www.") }.getOrNull() }
    val secure = ui.address.startsWith("https://")
    val shape = RoundedCornerShape(19.dp)
    Row(
        modifier.height(38.dp).clip(shape).background(Vf.Surface)
            .border(1.dp, if (focused) Vf.Accent else Vf.Line, shape).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(VfIcons.Lock, if (secure) "Güvenli bağlantı" else null, tint = if (secure) Vf.Teal else Vf.Muted, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (ui.address.isEmpty()) Text("Ara ya da adres yaz", color = Vf.Muted, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(
                value = if (focused || host == null) ui.address else host, onValueChange = { if (focused) vm.onAddressChange(it) }, singleLine = true,
                textStyle = TextStyle(color = Vf.Text, fontSize = 14.sp, fontWeight = if (focused) FontWeight.Normal else FontWeight.Medium),
                cursorBrush = SolidColor(Vf.AccentText),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { onGo() }),
                modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.semantics { contentDescription = "Adres" },
            )
        }
        // Adres çubuğuna dokununca: yazılanı tek dokunuşla silen ✕; değilken sayfayı yenile
        if (focused && ui.address.isNotEmpty()) {
            VfIconButton(VfIcons.Close, "Adresi temizle", { vm.onAddressChange("") }, bg = Color.Transparent, tint = Vf.Muted, size = 34.dp, iconSize = 14.dp)
        } else if (webView != null) {
            VfIconButton(VfIcons.Reload, "Sayfayı yenile", { webView.reload() }, bg = Color.Transparent, tint = Vf.Muted, size = 34.dp, iconSize = 15.dp)
        }
        Box {
            VfIconButton(Icons.Filled.MoreVert, "Sayfa seçenekleri", { menu = true }, bg = Color.Transparent, tint = Vf.Muted, size = 34.dp, iconSize = 18.dp)
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                val url = ui.browserUrl
                DropdownMenuItem(text = { Text("Tara / git") }, onClick = { menu = false; onGo() })
                DropdownMenuItem(text = { Text("Sayfayı yenile") }, leadingIcon = { Icon(VfIcons.Reload, null, Modifier.size(18.dp)) }, onClick = { menu = false; webView?.reload() }, enabled = webView != null)
                DropdownMenuItem(
                    text = { Text(if (url != null && vm.browserStore.isBookmarked(url)) "Yer iminden kaldır" else "Yer imine ekle") },
                    leadingIcon = { Icon(VfIcons.Bookmark, null, Modifier.size(18.dp)) }, onClick = { menu = false; vm.toggleBookmark() }, enabled = url != null,
                )
                DropdownMenuItem(
                    text = { Text(if (settings.adBlock) "Reklam engeli: açık" else "Reklam engeli: kapalı") },
                    trailingIcon = { VfSwitch(settings.adBlock) { v -> vm.updateSettings { it.copy(adBlock = v) } } },
                    onClick = { vm.updateSettings { it.copy(adBlock = !it.adBlock) } },
                )
                if (vm.externalExtractorName != null) DropdownMenuItem(text = { Text("yt-dlp ile tara") }, onClick = { menu = false; vm.extractWithYtDlp() })
            }
        }
    }
}

@Composable
private fun FoundSheet(ui: UiState, vm: MainViewModel, activeDownloads: Int, totalSpeed: Long, onOpenDownloads: () -> Unit, side: Boolean = false, onEpisodes: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val labels = remember(ui.all) { Labels.qualities(ui.all) }
    val usable = ui.primary.filter { it.unsupportedReason == null }
    val best = usable.firstOrNull { it.id in ui.selectedIds } ?: usable.firstOrNull { !it.audioOnly } ?: usable.firstOrNull()
    val rest = usable.filter { it.id != best?.id }
    val shape = if (side) RoundedCornerShape(18.dp) else RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    Column(
        Modifier.fillMaxWidth()
            .shadow(24.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
            .clip(shape).background(Vf.Surface)
            .then(if (side) Modifier.fillMaxHeight() else Modifier.heightIn(max = if (expanded) 560.dp else 420.dp))
            .animateContentSize(tween(VfMotionMs, easing = VfEase))
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().height(22.dp).clickable(role = Role.Button, onClickLabel = if (expanded) "Paneli daralt" else "Paneli genişlet") { expanded = !expanded },
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.width(40.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Brush.horizontalGradient(listOf(Vf.Accent, Vf.Orange)))) }

        if (activeDownloads > 0) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Vf.Surface2).clickable(role = Role.Button, onClick = onOpenDownloads)
                    .heightIn(min = 40.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(Vf.AccentText))
                Text(
                    "$activeDownloads indiriliyor" + if (totalSpeed > 0) " · ${Format.bytes(totalSpeed)}/s" else "",
                    color = Vf.Text, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                Text("Yönet ›", color = Vf.AccentText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        ui.batch?.let { b ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Vf.AccentSoft).heightIn(min = 44.dp).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Vf.AccentSoftText)
                Text(
                    "Bölümler aranıyor ${b.done + 1}/${b.total}" + (b.current?.let { " · ${it.title}" } ?: ""),
                    color = Vf.AccentSoftText, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                )
                VfButton("Durdur", vm::cancelBatch, kind = BtnKind.Ghost, height = 40.dp)
            }
        }

        ui.protectedSystem?.let {
            NoticeCard(VfIcons.Lock, "Korumalı içerik — indirilemez", "Bu video DRM ya da şifreleme ($it) ile korunuyor. VideoFetcher korumalı içeriği indirmez.", isError = true)
        }

        if (ui.hasResults) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("${ui.all.size} video bulundu", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Vf.Text, modifier = Modifier.weight(1f))
                val dur = (best ?: ui.all.first()).durationSeconds
                Text(listOfNotNull(ui.pageTitle?.take(22), Format.duration(dur).ifBlank { null }).joinToString(" · "), fontSize = 13.sp, color = Vf.Muted, maxLines = 1)
            }
            best?.let { BestRow(it, labels[it.id] ?: Labels.quality(it), onOpen = { vm.openOptions(it.id) }, onDownload = { vm.quickDownload(it.id) }) }
            if (rest.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val tones = listOf(Vf.Sky, Vf.Amber, Vf.Violet)
                    rest.take(3).forEachIndexed { i, c -> QualityTile(c, labels[c.id] ?: Labels.quality(c), Modifier.weight(1f), if (c.audioOnly) Vf.Teal else tones[i]) { vm.openOptions(c.id) } }
                    repeat(3 - rest.take(3).size) { Spacer(Modifier.weight(1f)) }
                }
            }
            if (ui.episodes.size >= 2) {
                VfChip("Bölümler (${ui.episodes.size}) · toplu indir", onEpisodes, icon = VfIcons.Download)
            }
            if (rest.size > 3 || ui.other.isNotEmpty()) {
                Text(
                    if (expanded) "Daha az göster" else "Tüm akışlar (${rest.size - minOf(3, rest.size) + ui.other.size} daha)",
                    color = Vf.AccentText, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    modifier = Modifier.clickable(role = Role.Button) { expanded = !expanded }.padding(vertical = 6.dp),
                )
            }
            if (expanded) {
                (rest.drop(3) + ui.other).forEach { c -> StreamLine(c, labels[c.id] ?: Labels.quality(c)) { vm.openOptions(c.id) } }
                if (ui.other.isNotEmpty()) Text("Alttakiler reklam ya da önizleme olabilir.", fontSize = 12.sp, color = Vf.Muted)
                ui.warnings.forEach { Text("ⓘ $it", fontSize = 12.sp, color = Vf.Muted) }
            }
        }
    }
}

@Composable
private fun BestRow(c: MediaCandidate, label: String, onOpen: () -> Unit, onDownload: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface2).border(1.dp, Vf.Accent, RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClickLabel = "Seçenekler", onClick = onOpen).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Vf.AccentText, modifier = Modifier.width(68.dp), maxLines = 1)
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text("En iyi kalite · ${Labels.format(c)}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Vf.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sizeAndExtras(c), fontSize = 12.sp, color = Vf.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        VfButton("İndir", onDownload, leading = VfIcons.Download, height = 42.dp, shape = RoundedCornerShape(10.dp))
    }
}

@Composable
private fun QualityTile(c: MediaCandidate, label: String, modifier: Modifier, tone: Color, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(12.dp)).background(tone.copy(alpha = 0.10f)).border(1.dp, tone.copy(alpha = 0.45f), RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 54.dp).padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = tone, maxLines = 1)
        Text(c.sizeBytes?.let { Format.bytes(it) } ?: Labels.format(c), fontSize = 11.sp, color = Vf.Muted, maxLines = 1)
    }
}

@Composable
private fun StreamLine(c: MediaCandidate, label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick, enabled = c.unsupportedReason == null)
            .heightIn(min = 48.dp).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, fontWeight = FontWeight.SemiBold, color = Vf.Text, fontSize = 14.sp, modifier = Modifier.width(72.dp))
        Column(Modifier.weight(1f)) {
            Text(Labels.format(c) + " · " + sizeAndExtras(c), fontSize = 12.sp, color = Vf.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            c.unsupportedReason?.let { Text(it, fontSize = 12.sp, color = Vf.Error) }
        }
    }
}

internal fun sizeAndExtras(c: MediaCandidate): String = listOfNotNull(
    c.sizeBytes?.let { (if (c.protocol != io.github.nursallahh.videofetcher.core.model.StreamProtocol.DirectFile) "~" else "") + Format.bytes(it) },
    Format.duration(c.durationSeconds).ifBlank { null },
    if (c.subtitles.isNotEmpty()) c.subtitles.mapIndexed { i, s -> Labels.subtitle(s, i) }.first().let { "$it altyazı" } else null,
).joinToString(" · ").ifBlank { "Boyut bilinmiyor" }

@Composable
private fun EmptyHint() {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)) {
        Text("Bir video bulalım", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Vf.Text)
        Text("Üstteki kutuya bir site adresi ya da .m3u8 / .mpd / video bağlantısı yazın. Sayfada videoyu oynatın; bulunan videolar alttan çıkar.", color = Vf.TextSoft, fontSize = 15.sp)
        Text("Başka bir uygulamadan Paylaş → VideoFetcher ile de gönderebilirsiniz. DRM ile korunan içerik indirilmez.", color = Vf.Muted, fontSize = 13.sp)
    }
}


/** Sayfada bulunan aynı dizinin bölümleri: seçip tek seferde indirme. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun EpisodeSheet(ui: UiState, vm: MainViewModel, onClose: () -> Unit) {
    val current = ui.browserUrl?.let { io.github.nursallahh.videofetcher.core.util.Episodes.numberOf(it) }
    var picked by remember(ui.episodes) { mutableStateOf(ui.episodes.filter { current != null && it.number > current }.map { it.url }.toSet()) }
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onClose, containerColor = Vf.Surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Bölümler", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Vf.Text)
            Text("Seçilen bölümler sırayla açılır, video bulunursa ön ayardaki kalitede sıraya eklenir.", fontSize = 13.sp, color = Vf.Muted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VfChip("Sonrakilerin hepsi", { picked = ui.episodes.filter { current != null && it.number > current }.map { it.url }.toSet() })
                VfChip("Hepsi", { picked = ui.episodes.map { it.url }.toSet() })
                VfChip("Temizle", { picked = emptySet() })
            }
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState())) {
                ui.episodes.forEach { e ->
                    val on = e.url in picked
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (on) Vf.AccentSoft else Color.Transparent)
                            .clickable(role = Role.Checkbox) { picked = if (on) picked - e.url else picked + e.url }.heightIn(min = 48.dp).padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.Checkbox(on, null, colors = androidx.compose.material3.CheckboxDefaults.colors(checkedColor = Vf.Accent))
                        Text("${e.number}. bölüm", fontWeight = FontWeight.SemiBold, color = Vf.Text, fontSize = 14.sp, modifier = Modifier.padding(start = 8.dp).width(84.dp))
                        Text(if (e.number == current) "şu an açık" else e.title, color = Vf.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            VfButton(
                "Seçilenleri indir (${picked.size})", { vm.downloadEpisodes(ui.episodes.filter { it.url in picked }); onClose() },
                Modifier.fillMaxWidth(), leading = VfIcons.Download, enabled = picked.isNotEmpty() && ui.batch == null,
            )
        }
    }
}
