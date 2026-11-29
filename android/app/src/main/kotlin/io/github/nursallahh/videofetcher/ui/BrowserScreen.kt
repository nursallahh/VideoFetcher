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
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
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
    BackHandler(enabled = isTop && webView?.canGoBack() == true) { webView?.goBack() }

    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        // Tek satır: menü · adres · sekmeler
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VfIconButton(VfIcons.Menu, "Menüyü aç", onOpenDrawer)
            AddressField(ui, settings, vm, webView, Modifier.weight(1f)) { focus.clearFocus(); vm.scan() }
            Box(
                Modifier.size(44.dp).shadow(4.dp, RoundedCornerShape(12.dp), ambientColor = Color.Black.copy(alpha = 0.3f), spotColor = Color.Black.copy(alpha = 0.45f))
                    .clip(RoundedCornerShape(12.dp)).background(Vf.Surface).clickable(role = Role.Button, onClickLabel = "Sekmeler", onClick = onOpenDrawer)
                    .semantics { contentDescription = "$tabCount sekme" },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(22.dp).border(2.dp, Vf.Text, RoundedCornerShape(6.dp)), contentAlignment = Alignment.Center) {
                    Text("$tabCount", color = Vf.Text, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        if (ui.analyzing || ui.extracting) LoadingRow(if (ui.extracting) "yt-dlp ile çözümleniyor…" else "Sayfa inceleniyor…")
        ui.error?.let { NoticeCard(VfIcons.Close, "İncelenemedi", it, isError = true, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) }

        Box(Modifier.fillMaxWidth().weight(1f)) {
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

            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                AnimatedVisibility(
                    visible = ui.hasResults || ui.protectedSystem != null || activeDownloads > 0,
                    enter = slideInVertically(tween(420, easing = VfEase)) { it } + fadeIn(tween(300)),
                    exit = slideOutVertically(tween(280, easing = VfEase)) { it } + fadeOut(tween(200)),
                ) {
                    FoundSheet(ui, vm, activeDownloads, totalSpeed, onOpenDownloads)
                }
            }
        }
    }
}

@Composable
private fun AddressField(ui: UiState, settings: AppSettings, vm: MainViewModel, webView: WebView?, modifier: Modifier, onGo: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier.height(44.dp).clip(RoundedCornerShape(12.dp)).background(Vf.Surface).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(VfIcons.Lock, null, tint = Vf.Muted, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            if (ui.address.isEmpty()) Text("Adres, video bağlantısı ya da arama", color = Vf.Muted, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(
                value = ui.address, onValueChange = vm::onAddressChange, singleLine = true,
                textStyle = TextStyle(color = Vf.Text, fontSize = 15.sp, fontWeight = FontWeight.Medium),
                cursorBrush = SolidColor(Vf.AccentText),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { onGo() }),
                modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.semantics { contentDescription = "Adres" },
            )
        }
        // Adres çubuğuna dokununca: yazılanı tek dokunuşla silen ✕
        if (focused && ui.address.isNotEmpty()) {
            VfIconButton(VfIcons.Close, "Adresi temizle", { vm.onAddressChange("") }, bg = Color.Transparent, tint = Vf.Muted, size = 40.dp, iconSize = 16.dp)
        }
        Box {
            VfIconButton(Icons.Filled.MoreVert, "Sayfa seçenekleri", { menu = true }, bg = Color.Transparent, tint = Vf.Muted, size = 40.dp)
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
private fun FoundSheet(ui: UiState, vm: MainViewModel, activeDownloads: Int, totalSpeed: Long, onOpenDownloads: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val labels = remember(ui.all) { Labels.qualities(ui.all) }
    val usable = ui.primary.filter { it.unsupportedReason == null }
    val best = usable.firstOrNull { it.id in ui.selectedIds } ?: usable.firstOrNull { !it.audioOnly } ?: usable.firstOrNull()
    val rest = usable.filter { it.id != best?.id }
    Column(
        Modifier.fillMaxWidth()
            .shadow(24.dp, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp), ambientColor = Color.Black, spotColor = Color.Black)
            .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)).background(Vf.Surface)
            .heightIn(max = if (expanded) 560.dp else 420.dp)
            .animateContentSize(tween(VfMotionMs, easing = VfEase))
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.fillMaxWidth().height(22.dp).clickable(role = Role.Button, onClickLabel = if (expanded) "Paneli daralt" else "Paneli genişlet") { expanded = !expanded },
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.width(40.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Vf.LineStrong)) }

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
                    rest.take(3).forEach { c -> QualityTile(c, labels[c.id] ?: Labels.quality(c), Modifier.weight(1f)) { vm.openOptions(c.id) } }
                    repeat(3 - rest.take(3).size) { Spacer(Modifier.weight(1f)) }
                }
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
        Text(label, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Vf.Text, modifier = Modifier.width(68.dp), maxLines = 1)
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text("En iyi kalite · ${Labels.format(c)}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Vf.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sizeAndExtras(c), fontSize = 12.sp, color = Vf.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        VfButton("İndir", onDownload, leading = VfIcons.Download, height = 42.dp, shape = RoundedCornerShape(10.dp))
    }
}

@Composable
private fun QualityTile(c: MediaCandidate, label: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(12.dp)).border(1.dp, Vf.Line, RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 54.dp).padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Vf.Text, maxLines = 1)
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
