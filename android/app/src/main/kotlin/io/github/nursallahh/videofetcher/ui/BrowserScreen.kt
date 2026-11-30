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
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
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
    browserVersion: Int,
    onOpenDrawer: () -> Unit,
    onOpenDownloads: () -> Unit,
) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    val adBlock by rememberUpdatedState(settings.adBlock)
    val focus = LocalFocusManager.current
    var episodesOpen by remember { mutableStateOf(false) }
    // Tablet / yatay: bulunan videolar alttan değil sağdan panel olarak açılır.
    val sidePanel = LocalConfiguration.current.screenWidthDp >= 720
    // Panel kendiliğinden açılmaz: sağ üstteki "yakalandı" rozeti sayıyı gösterir, dokununca açılır; aşağı kaydırınca kapanır.
    var sheetOpen by rememberSaveable { mutableStateOf(false) }
    val hasSomething = ui.hasResults || ui.protectedSystem != null || ui.batch != null
    LaunchedEffect(ui.browserUrl) { sheetOpen = false }
    if (ui.batch != null) LaunchedEffect(Unit) { sheetOpen = true }
    val showSheet = sheetOpen && hasSomething
    BackHandler(enabled = isTop && showSheet) { sheetOpen = false }
    // Geri/ileri durumu WebView'den gelen geçmiş olaylarıyla güncellenir (eskiden yalnız çizim anında okunuyordu;
    // tek sayfalı sitelerde ve ilk geçişte tuş pasif kalıyordu).
    var canBack by remember { mutableStateOf(false) }
    var canForward by remember { mutableStateOf(false) }
    // Sayfanın kendi değiştirdiği adres (geri, yönlendirme) WebView'e yeniden yüklettirilmez; yalnız kullanıcının yazdığı adres yüklenir.
    var shownUrl by remember { mutableStateOf<String?>(null) }
    // Tarayıcının başlık bildirimini yakalayıcıya iletmek için (yeniden çizim gerektirmez)
    val snifferRef = remember { java.util.concurrent.atomic.AtomicReference<MediaSniffer?>(null) }
    var backAt by remember { mutableStateOf(0L) }
    var leftUrl by remember { mutableStateOf<String?>(null) }
    val onHistory: (WebView) -> Unit = { v ->
        canBack = v.canGoBack(); canForward = v.canGoForward()
        // Geri gidilen sayfa kendiliğinden aynı yere yönlendirdiyse (JS yönlendirme) bir adım daha geri gidilir.
        if (System.currentTimeMillis() - backAt < 2_500 && v.url != null && v.url == leftUrl && v.canGoBackOrForward(-2)) {
            backAt = 0L; v.goBackOrForward(-2)
        }
    }
    fun goBack() {
        val w = webView ?: return
        if (!w.canGoBack()) return
        leftUrl = w.url; backAt = System.currentTimeMillis()
        w.goBack()
    }
    BackHandler(enabled = isTop && canBack && !showSheet) { goBack() }

    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        // Tek satır: menü · adres · sekmeler
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!LocalWideLayout.current) VfIconButton(VfIcons.Menu, "Menüyü aç", onOpenDrawer, size = 38.dp, iconSize = 18.dp)
            // Tek sayfa geri: sayfa değiştikçe (adres güncellenince) yeniden hesaplanır; geri gidilecek sayfa yoksa soluk.
            if (ui.browserUrl != null) {
                VfIconButton(VfIcons.Back, "Önceki sayfa", { goBack() },
                    size = 38.dp, iconSize = 18.dp, enabled = canBack, tint = if (canBack) Vf.Text else Vf.Muted)
            }
            AddressField(ui, settings, vm, webView, Modifier.weight(1f)) { focus.clearFocus(); vm.scan() }
            CaptureBadge(ui, open = showSheet) { sheetOpen = !sheetOpen }
            Box(
                Modifier.size(38.dp).shadow(4.dp, RoundedCornerShape(12.dp), ambientColor = Color.Black.copy(alpha = 0.3f), spotColor = Color.Black.copy(alpha = 0.45f))
                    .clip(RoundedCornerShape(12.dp)).background(Vf.Surface).clickable(role = Role.Button, onClickLabel = "Sekmeler", onClick = onOpenDrawer)
                    .semantics { contentDescription = "$tabCount sekme" },
                contentAlignment = Alignment.Center,
            ) {
                // Yazı boyutu dp'den hesaplanır: telefonda büyük yazı açıkken de sayı kutuya sığar.
                val digits = if (tabCount > 99) "99+" else "$tabCount"
                val tabFont = with(LocalDensity.current) { (if (digits.length > 1) 9.dp else 11.dp).toSp() }
                Box(Modifier.defaultMinSize(minWidth = 20.dp, minHeight = 20.dp).border(2.dp, Vf.Sky, RoundedCornerShape(6.dp)).padding(horizontal = 3.dp), contentAlignment = Alignment.Center) {
                    Text(
                        digits, color = Vf.Sky, fontSize = tabFont, fontWeight = FontWeight.Bold, maxLines = 1,
                        style = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false), lineHeight = tabFont),
                    )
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
                            // Akıcılık ve Chrome'a yakın görünüm: mobil görünüm alanı, yakınlaştırma, ekran dışını önceden çizme
                            web.useWideViewPort = true
                            web.loadWithOverviewMode = true
                            web.setSupportZoom(true)
                            web.builtInZoomControls = true
                            web.displayZoomControls = false
                            web.offscreenPreRaster = true
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
                            }
                            isVerticalScrollBarEnabled = false
                            webChromeClient = object : android.webkit.WebChromeClient() {
                                // Sayfa (ya da tek sayfalı sitede yeni bölüm) başlığı değişince: ad hep güncel başlıktan.
                                override fun onReceivedTitle(view: WebView, title: String?) { snifferRef.get()?.updateTitle(title) }

                                /**
                                 * "Yeni sekmede aç" (target=_blank) bağlantıları ve window.open: kullanıcı dokunduysa aynı sekmede açılır;
                                 * kendiliğinden açılmaya çalışan (reklam) pencereler engellenir.
                                 */
                                override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
                                    if (!isUserGesture) return false
                                    val pageSite = io.github.nursallahh.videofetcher.core.util.MediaClassifier.siteOf(android.net.Uri.parse(view.url ?: "").host)
                                    fun allowed(u: String): Boolean {
                                        val h = android.net.Uri.parse(u).host
                                        if (!adBlock) return true
                                        if (io.github.nursallahh.videofetcher.core.util.MediaClassifier.isBlockedAdHost(h)) return false
                                        return true
                                    }
                                    val hit = view.hitTestResult
                                    if (hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE && hit.extra?.startsWith("http") == true) {
                                        // Kullanıcının dokunduğu gerçek bağlantı ("yeni sekmede aç"): reklam ağı değilse aynı sekmede açılır.
                                        val u = hit.extra!!
                                        if (allowed(u)) view.loadUrl(u) else vm.onAdBlocked(android.net.Uri.parse(u).host ?: "reklam")
                                        return false
                                    }
                                    // Adres bilinmiyorsa geçici bir pencere açılıp ilk yüklenecek adres yakalanır.
                                    val temp = WebView(view.context)
                                    temp.webViewClient = object : android.webkit.WebViewClient() {
                                        override fun shouldOverrideUrlLoading(v: WebView, request: android.webkit.WebResourceRequest): Boolean {
                                            val u = request.url.toString()
                                            // Bağlantıya değil sayfaya dokununca açılan pencereler (popunder reklamlar) başka siteye gidiyorsa açılmaz.
                                            val sameSite = io.github.nursallahh.videofetcher.core.util.MediaClassifier.siteOf(request.url.host) == pageSite
                                            if (u.startsWith("http") && allowed(u) && (sameSite || !adBlock)) view.loadUrl(u)
                                            else vm.onAdBlocked(request.url.host ?: "reklam")
                                            v.post { v.destroy() }
                                            return true
                                        }
                                    }
                                    (resultMsg.obj as WebView.WebViewTransport).webView = temp
                                    resultMsg.sendToTarget()
                                    return true
                                }
                            }
                            MediaSniffer(
                                onCandidate = vm::onBrowserCandidate, onDrm = vm::onBrowserDrm,
                                onPageChanged = { u -> shownUrl = u; vm.onBrowserPageChanged(u) },
                                onTitle = vm::onBrowserTitle, adBlockEnabled = { adBlock }, onSubtitle = vm::onBrowserSubtitle,
                                onLinks = vm::onPageLinks, onBlocked = vm::onAdBlocked, onMeta = vm::onPageMeta,
                                onHistory = onHistory, onNotice = vm::showMessage,
                            ).also { snifferRef.set(it); it.attach(this) }
                            loadUrl(url)
                            shownUrl = url
                            webView = this
                        }
                    },
                    update = { wv -> if (url != shownUrl && wv.url != url && wv.originalUrl != url) { shownUrl = url; wv.loadUrl(url) } },
                    onRelease = { it.stopLoading(); it.destroy(); webView = null; canBack = false; canForward = false },
                )
            } else if (!ui.hasResults) {
                StartPage(vm, browserVersion)
            }

            if (!sidePanel) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
                AnimatedVisibility(
                    visible = showSheet,
                    enter = slideInVertically(tween(420, easing = VfEase)) { it } + fadeIn(tween(300)),
                    exit = slideOutVertically(tween(280, easing = VfEase)) { it } + fadeOut(tween(200)),
                ) {
                    FoundSheet(ui, vm, activeDownloads, totalSpeed, onOpenDownloads, onClose = { sheetOpen = false }) { episodesOpen = true }
                }
            }
        }
            if (sidePanel) AnimatedVisibility(
                visible = showSheet,
                enter = slideInHorizontally(tween(380, easing = VfEase)) { it } + fadeIn(tween(260)),
                exit = slideOutHorizontally(tween(260, easing = VfEase)) { it } + fadeOut(tween(180)),
            ) {
                Box(Modifier.width(380.dp).fillMaxHeight().padding(start = 8.dp)) {
                    FoundSheet(ui, vm, activeDownloads, totalSpeed, onOpenDownloads, side = true, onClose = { sheetOpen = false }) { episodesOpen = true }
                }
            }
        }
    }
    if (episodesOpen) EpisodeSheet(ui, vm) { episodesOpen = false }
}

/** Toplu bölüm indirmede bölüm sayfalarını görünmeden açan tarayıcı (kullanıcı görmez, sesi kapalı). */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun BatchWebView(vm: MainViewModel) {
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
        // Yer imi yıldızı: tek dokunuşla ekle / kaldır
        val pageUrl = ui.browserUrl
        if (!focused && pageUrl != null) {
            val marked = remember(pageUrl, ui.message) { vm.browserStore.isBookmarked(pageUrl) }
            VfIconButton(VfIcons.Bookmark, if (marked) "Yer iminden kaldır" else "Yer imine ekle", { vm.toggleBookmark() },
                bg = Color.Transparent, tint = if (marked) Vf.Amber else Vf.Muted, size = 34.dp, iconSize = 15.dp)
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
                DropdownMenuItem(text = { Text("İleri") }, onClick = { menu = false; webView?.goForward() }, enabled = webView != null)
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

/**
 * Sağ üstteki rozet: yakalanan ve alakası yüksek (%65+) video sayısı. Hiç yüksek alakalı yoksa toplam sayı soluk renkte.
 * DRM'li içerikte kilit gösterir. Yeni video yakalanınca bir kez nabız atar.
 */
@Composable
private fun CaptureBadge(ui: UiState, open: Boolean, onClick: () -> Unit) {
    val usable = ui.all.filter { it.unsupportedReason == null }
    val strong = usable.count { it.relevanceScore >= 65 }
    val visible = usable.isNotEmpty() || ui.protectedSystem != null
    val pulse = remember { androidx.compose.animation.core.Animatable(1f) }
    LaunchedEffect(usable.size) {
        if (usable.isNotEmpty()) { pulse.animateTo(1.18f, tween(160)); pulse.animateTo(1f, tween(260, easing = VfEase)) }
    }
    AnimatedVisibility(visible, enter = androidx.compose.animation.scaleIn(tween(260, easing = VfEase)) + fadeIn(), exit = androidx.compose.animation.scaleOut(tween(180)) + fadeOut()) {
        val locked = usable.isEmpty() && ui.protectedSystem != null
        val bg = when { locked -> Vf.Surface2; strong > 0 -> Vf.Accent; else -> Vf.Surface2 }
        Row(
            Modifier.graphicsLayer { scaleX = pulse.value; scaleY = pulse.value }
                .height(38.dp)
                .shadow(6.dp, RoundedCornerShape(19.dp), ambientColor = Color.Black.copy(alpha = 0.35f), spotColor = Color.Black.copy(alpha = 0.5f))
                .clip(RoundedCornerShape(19.dp))
                .background(if (strong > 0 && !locked) Brush.horizontalGradient(listOf(Color(0xFFF0284F), Vf.Orange)) else androidx.compose.ui.graphics.SolidColor(bg))
                .border(1.dp, if (open) Color.White.copy(alpha = 0.6f) else Color.Transparent, RoundedCornerShape(19.dp))
                .clickable(role = Role.Button, onClickLabel = if (open) "Yakalanan videoları gizle" else "Yakalanan videoları göster", onClick = onClick)
                .semantics { contentDescription = if (locked) "Korumalı video" else "$strong alakalı video yakalandı, toplam ${usable.size}" }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(if (locked) VfIcons.Lock else VfIcons.Download, null, tint = if (strong > 0 && !locked) Color.White else Vf.Muted, modifier = Modifier.size(15.dp))
            if (!locked) Text(if (strong > 0) "$strong" else "${usable.size}", color = if (strong > 0) Color.White else Vf.TextSoft, fontWeight = FontWeight.Bold, fontSize = 14.sp)
        }
    }
}

/** Alaka düzeyi rozeti: %65+ yeşil, %40–64 sarı, altı soluk. */
@Composable
private fun RelevanceChip(score: Int) {
    val (c, label) = when {
        score >= 65 -> Vf.Ok to "Alaka %$score"
        score >= 40 -> Vf.Amber to "Alaka %$score"
        else -> Vf.Muted to "Alaka %$score"
    }
    Box(Modifier.clip(RoundedCornerShape(8.dp)).background(c.copy(alpha = 0.14f)).padding(horizontal = 7.dp, vertical = 3.dp)) {
        Text(label, color = c, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun FoundSheet(
    ui: UiState, vm: MainViewModel, activeDownloads: Int, totalSpeed: Long, onOpenDownloads: () -> Unit,
    side: Boolean = false, onClose: () -> Unit, onEpisodes: () -> Unit,
) {
    val labels = remember(ui.all) { Labels.qualities(ui.all) }
    val usable = ui.primary.filter { it.unsupportedReason == null }
    val best = usable.firstOrNull { it.id in ui.selectedIds } ?: usable.firstOrNull { !it.audioOnly } ?: usable.firstOrNull()
    val rest = usable.filter { it.id != best?.id }
    val shape = if (side) RoundedCornerShape(18.dp) else RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    // Aşağı sürükleyince kapanır (eşik 90 dp); bırakınca yerine yaylanır.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val threshold = with(density) { 90.dp.toPx() }
    val drag = remember { androidx.compose.animation.core.Animatable(0f) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val dragModifier = Modifier.pointerInput(Unit) {
        detectVerticalDragGestures(
            onDragEnd = {
                scope.launch {
                    if (drag.value > threshold) { onClose(); drag.snapTo(0f) } else drag.animateTo(0f, tween(220, easing = VfEase))
                }
            },
            onDragCancel = { scope.launch { drag.animateTo(0f) } },
        ) { change, dy -> change.consume(); scope.launch { drag.snapTo((drag.value + dy).coerceAtLeast(0f)) } }
    }
    Column(
        Modifier.fillMaxWidth()
            .graphicsLayer { translationY = drag.value }
            .shadow(24.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
            .clip(shape).background(Vf.Surface)
            .then(if (side) Modifier.fillMaxHeight() else Modifier.heightIn(max = 520.dp))
            .animateContentSize(tween(VfMotionMs, easing = VfEase)),
    ) {
        // Tutamak + başlık: sürükleme alanı
        Column(Modifier.fillMaxWidth().then(if (side) Modifier else dragModifier).padding(start = 16.dp, end = 8.dp, top = 6.dp)) {
            if (!side) Box(Modifier.fillMaxWidth().height(14.dp), contentAlignment = Alignment.Center) {
                Box(Modifier.width(40.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(Brush.horizontalGradient(listOf(Vf.Accent, Vf.Orange))))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (ui.hasResults) "${usable.size} video yakalandı" else "Yakalanan video yok", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Vf.Text)
                    val dur = best?.durationSeconds ?: 0.0
                    Text(listOfNotNull("${usable.count { it.relevanceScore >= 65 }} tanesi yüksek alakalı", Format.duration(dur).ifBlank { null }).joinToString(" · "), fontSize = 12.sp, color = Vf.Muted, maxLines = 1)
                }
                VfIconButton(VfIcons.Down, "Paneli kapat", onClose, bg = Color.Transparent, tint = Vf.Muted)
            }
        }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (activeDownloads > 0) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Vf.Surface2).clickable(role = Role.Button, onClick = onOpenDownloads)
                        .heightIn(min = 40.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(Vf.AccentText))
                    Text("$activeDownloads indiriliyor" + if (totalSpeed > 0) " · ${Format.bytes(totalSpeed)}/s" else "", color = Vf.Text, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(start = 8.dp))
                    Text("Yönet ›", color = Vf.AccentText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            ui.batch?.let { b ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Vf.AccentSoft).heightIn(min = 44.dp).padding(start = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Vf.AccentSoftText)
                    Text("Bölümler aranıyor ${b.done + 1}/${b.total}" + (b.current?.let { " · ${it.title}" } ?: ""), color = Vf.AccentSoftText, fontSize = 13.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 10.dp))
                    VfButton("Durdur", vm::cancelBatch, kind = BtnKind.Ghost, height = 40.dp)
                }
            }
            ui.protectedSystem?.let {
                NoticeCard(VfIcons.Lock, "Korumalı içerik — indirilemez", "Bu video DRM ya da şifreleme ($it) ile korunuyor. VideoFetcher korumalı içeriği indirmez.", isError = true)
            }
            best?.let { BestRow(it, labels[it.id] ?: Labels.quality(it), onOpen = { vm.openOptions(it.id) }, onDownload = { vm.quickDownload(it.id) }) }
            if (ui.episodes.size >= 2) VfChip("Bölümler (${ui.episodes.size}) · toplu indir", onEpisodes, icon = VfIcons.Download)
            if (rest.isNotEmpty()) {
                Section("YAKALANAN DİĞER VİDEOLAR")
                rest.forEach { c -> CapturedRow(c, labels[c.id] ?: Labels.quality(c), onOpen = { vm.openOptions(c.id) }, onDownload = { vm.quickDownload(c.id) }) }
            }
            val low = ui.other.filter { it.unsupportedReason == null }
            if (low.isNotEmpty()) {
                Section("ALAKASI DÜŞÜK · REKLAM YA DA ÖNİZLEME OLABİLİR")
                low.forEachIndexed { i, c -> CapturedRow(c, "Video ${i + 2}", onOpen = { vm.openOptions(c.id) }, onDownload = { vm.quickDownload(c.id) }) }
            }
            ui.warnings.forEach { Text("ⓘ $it", fontSize = 12.sp, color = Vf.Muted) }
        }
    }
}

/** Yakalanan video satırı: kalite, biçim/boyut/süre, alaka rozeti ve hızlı indir. */
@Composable
private fun CapturedRow(c: MediaCandidate, label: String, onOpen: () -> Unit, onDownload: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Vf.Surface2).clickable(role = Role.Button, onClickLabel = "Seçenekler", onClick = onOpen)
            .heightIn(min = 56.dp).padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (c.audioOnly) "Ses" else label, fontWeight = FontWeight.Bold, color = Vf.Text, fontSize = 15.sp)
                RelevanceChip(c.relevanceScore)
            }
            Text(Labels.format(c) + " · " + sizeAndExtras(c), fontSize = 12.sp, color = Vf.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        VfIconButton(VfIcons.Download, "İndir", onDownload, bg = Vf.Surface, tint = Vf.AccentText, size = 40.dp, iconSize = 18.dp)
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
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("En uygun · ${Labels.format(c)}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Vf.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                RelevanceChip(c.relevanceScore)
            }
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
    io.github.nursallahh.videofetcher.core.util.SubtitleLang.consolidate(c.subtitles).map { it.language }.distinct().takeIf { it.isNotEmpty() }?.let { langs ->
        val known = langs.filter { it != "und" }.map { it.uppercase() }
        if (known.isEmpty()) "Altyazı var" else known.joinToString("/") + " altyazı"
    },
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


/** Boş sekme: yer imleri (hızlı erişim) ve son ziyaretler. */
@Composable
private fun StartPage(vm: MainViewModel, version: Int) {
    val marks = remember(version) { vm.browserStore.bookmarks() }
    val recent = remember(version) { vm.browserStore.history().distinctBy { it.url }.take(6) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Yer imleri", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Vf.Text)
        if (marks.isEmpty()) {
            Text("Henüz yer imi yok. Bir sayfadayken adres çubuğundaki yıldıza dokunun.", color = Vf.Muted, fontSize = 13.sp)
        } else {
            val tones = listOf(Vf.Sky, Vf.Amber, Vf.Violet, Vf.Teal, Vf.Orange, Vf.AccentText)
            marks.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEachIndexed { i, p ->
                        val host = runCatching { java.net.URI(p.url).host?.removePrefix("www.") }.getOrNull() ?: p.url
                        val tone = tones[(host.hashCode() and 0x7fffffff) % tones.size]
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(Vf.Surface).clickable(role = Role.Button) { vm.openUrl(p.url) }.padding(10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(tone.copy(alpha = 0.18f)), contentAlignment = Alignment.Center) {
                                Text(host.take(1).uppercase(), color = tone, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                            }
                            Text(p.title.ifBlank { host }, color = Vf.Text, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        if (recent.isNotEmpty()) {
            Text("Son ziyaretler", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Vf.Text)
            recent.forEach { p ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { vm.openUrl(p.url) }.padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(VfIcons.History, null, tint = Vf.Orange, modifier = Modifier.size(16.dp))
                    Text(p.title.ifBlank { p.url }, color = Vf.TextSoft, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 10.dp))
                }
            }
        }
        Text("İpucu: bir video bağlantısını doğrudan yapıştırabilir ya da başka bir uygulamadan Paylaş → VideoFetcher ile gönderebilirsiniz.", color = Vf.Muted, fontSize = 12.sp)
    }
}
