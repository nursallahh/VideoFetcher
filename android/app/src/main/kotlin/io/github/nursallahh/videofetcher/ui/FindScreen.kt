package io.github.nursallahh.videofetcher.ui

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.nursallahh.videofetcher.browser.MediaSniffer
import io.github.nursallahh.videofetcher.core.model.MediaCandidate
import io.github.nursallahh.videofetcher.core.store.AppSettings
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.core.util.Relevance

/**
 * B1 "Bul": adres + Tara, sekmeler (F10), sayfa önizlemesi ve alaka sırasına göre bulunan akışlar.
 * Çoklu seçim ile toplu sıraya ekleme; satırdaki "+" B2 seçeneklerini açar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun FindScreen(ui: UiState, settings: AppSettings, vm: MainViewModel, @Suppress("UNUSED_PARAMETER") browserVersion: Int) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    var menu by remember { mutableStateOf(false) }
    var sheet by rememberSaveable { mutableStateOf<String?>(null) } // "bookmarks" | "history"
    val adBlock by rememberUpdatedState(settings.adBlock)
    val tabs = vm.browserStore.tabs()
    val activeTab = vm.browserStore.active()

    BackHandler(enabled = webView?.canGoBack() == true) { webView?.goBack() }

    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("Bul") },
            actions = {
                FilterChip(selected = settings.adBlock, onClick = { vm.updateSettings { it.copy(adBlock = !it.adBlock) } },
                    label = { Text(if (settings.adBlock) "Reklam engeli açık" else "Reklam engeli kapalı") })
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Diğer seçenekler") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(if (ui.browserUrl != null && vm.browserStore.isBookmarked(ui.browserUrl)) "Yer iminden kaldır" else "Yer imine ekle") },
                        onClick = { menu = false; vm.toggleBookmark() }, enabled = ui.browserUrl != null)
                    DropdownMenuItem(text = { Text("Yer imleri") }, onClick = { menu = false; sheet = "bookmarks" })
                    DropdownMenuItem(text = { Text("Geçmiş") }, onClick = { menu = false; sheet = "history" })
                    DropdownMenuItem(text = { Text("Sayfayı yenile") }, onClick = { menu = false; webView?.reload() }, enabled = webView != null)
                    if (vm.externalExtractorName != null) DropdownMenuItem(text = { Text("yt-dlp ile tara") }, onClick = { menu = false; vm.extractWithYtDlp() })
                    DropdownMenuItem(text = { Text("Ayarlar") }, leadingIcon = { Icon(Icons.Filled.Settings, null) }, onClick = { menu = false; vm.openSettings() })
                }
            },
        )
        // Adres satırı
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = ui.address, onValueChange = vm::onAddressChange, modifier = Modifier.weight(1f),
                singleLine = true, label = { Text("Adres ya da video bağlantısı") }, isError = ui.error != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { vm.scan() }),
            )
            Button(onClick = vm::scan, enabled = !ui.analyzing, modifier = Modifier.height(56.dp)) { Text("Tara") }
        }
        // F10: sekme şeridi
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(tabs, key = { it.id }) { t ->
                InputChip(
                    selected = t.id == activeTab?.id, onClick = { vm.switchTab(t.id) },
                    label = { Text(t.title.ifBlank { t.url.removePrefix("https://").take(24) }, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(110.dp)) },
                    trailingIcon = { IconButton(onClick = { vm.closeTab(t.id) }) { Icon(Icons.Filled.Close, contentDescription = "Sekmeyi kapat") } },
                )
            }
            item { IconButton(onClick = vm::newTab) { Icon(Icons.Filled.Add, contentDescription = "Yeni sekme") } }
        }
        if (ui.analyzing || ui.extracting) LoadingRow(if (ui.extracting) "yt-dlp ile çözümleniyor…" else "İnceleniyor…")
        ui.error?.let { NoticeCard(Icons.Filled.Warning, "İncelenemedi", it, isError = true, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }

        // Sayfa önizlemesi (gömülü tarayıcı)
        val url = ui.browserUrl
        if (url != null) {
            Box(Modifier.fillMaxWidth().weight(if (ui.hasResults) 0.9f else 2f)) {
                AndroidView(
                    modifier = Modifier.fillMaxSize().semantics { contentDescription = "Sayfa önizlemesi" },
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            // `settings` burada ekranın AppSettings parametresini gösterir; WebView ayarları açıkça this üzerinden.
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
            }
        } else if (!ui.hasResults) {
            EmptyFindHint(Modifier.weight(1f))
        }

        // Bulunan akışlar
        if (ui.hasResults || ui.protectedSystem != null) {
            Surface(tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth().weight(1.1f)) {
                LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ui.protectedSystem?.let { item { NoticeCard(Icons.Filled.Lock, "Korumalı içerik — indirilemez", "Bu video DRM ya da şifreleme ($it) ile korunuyor. VideoFetcher korumalı içeriği indirmez.", isError = true) } }
                    if (ui.hasResults) item {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text("Bu sayfada ${ui.all.size} akış", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            Text("Alaka sırasıyla", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(ui.primary, key = { it.id }) { c -> StreamRow(c, c.id in ui.selectedIds, { vm.toggleSelected(c.id) }, { vm.openOptions(c.id) }) }
                    if (ui.other.isNotEmpty()) {
                        item { Text("Düşük alakalı (reklam/önizleme olabilir)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        items(ui.other, key = { it.id }) { c -> StreamRow(c, c.id in ui.selectedIds, { vm.toggleSelected(c.id) }, { vm.openOptions(c.id) }) }
                    }
                    if (ui.subtitles.isNotEmpty()) item { Text("Altyazı bulundu: " + ui.subtitles.joinToString { it.name }, style = MaterialTheme.typography.bodySmall) }
                    ui.warnings.forEach { w -> item { Text("ⓘ $w", style = MaterialTheme.typography.bodySmall) } }
                    if (ui.hasResults) item {
                        Button(onClick = vm::enqueueSelected, enabled = ui.selectedIds.isNotEmpty(), modifier = Modifier.fillMaxWidth().height(52.dp)) {
                            Text(if (ui.selectedIds.isEmpty()) "Sıraya eklemek için akış seçin" else "Seçilenleri sıraya ekle (${ui.selectedIds.size})")
                        }
                    }
                }
            }
        }
    }

    sheet?.let { which ->
        ModalBottomSheet(onDismissRequest = { sheet = null }) {
            val list = if (which == "bookmarks") vm.browserStore.bookmarks() else vm.browserStore.history()
            Column(Modifier.fillMaxWidth().heightIn(max = 520.dp).padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (which == "bookmarks") "Yer imleri" else "Geçmiş", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (which == "history" && list.isNotEmpty()) TextButton(onClick = { vm.clearHistory(); sheet = null }) { Text("Geçmişi temizle") }
                }
                if (list.isEmpty()) Text(if (which == "bookmarks") "Henüz yer imi yok." else "Geçmiş boş.", modifier = Modifier.padding(vertical = 16.dp))
                LazyColumn {
                    items(list) { p ->
                        TextButton(onClick = { sheet = null; vm.openUrl(p.url) }, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(p.title.ifBlank { p.url }, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                                Text(p.url, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        HorizontalDivider()
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun EmptyFindHint(modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Nasıl çalışır?", style = MaterialTheme.typography.titleMedium)
        Text("• Doğrudan bir .m3u8, .mpd ya da video bağlantısı yapıştırıp Tara'ya dokunun.")
        Text("• Web sayfasıysa burada açılır; videoyu oynatın, bulunan akışlar aşağıda listelenir.")
        Text("• Başka bir uygulamadan Paylaş → VideoFetcher ile de bağlantı gönderebilirsiniz.")
        Text("• DRM ya da şifreyle korunan içerik indirilmez.")
    }
}

@Composable
private fun StreamRow(c: MediaCandidate, selected: Boolean, onToggle: () -> Unit, onOptions: () -> Unit) {
    val label = if (c.audioOnly) "Yalnızca ses (M4A)" else Relevance.qualityLabel(c.resolution, c.url, c.protocol.name)
    val details = listOfNotNull(
        c.protocol.name.uppercase().replace("DIRECTFILE", "Dosya"),
        Format.duration(c.durationSeconds).ifBlank { null },
        c.sizeBytes?.let { (if (c.durationSeconds > 0) "~" else "") + Format.bytes(it) },
        if (c.separateAudioUrl != null && !c.audioOnly) "ayrı ses" else null,
        if (c.subtitles.isNotEmpty()) "altyazı" else null,
    ).joinToString(" • ")
    Surface(shape = MaterialTheme.shapes.medium, tonalElevation = if (selected) 3.dp else 0.dp, color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface) {
        Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).toggleable(value = selected, enabled = c.unsupportedReason == null, role = Role.Checkbox, onValueChange = { onToggle() }).padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = selected, onCheckedChange = null, enabled = c.unsupportedReason == null)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(label, fontWeight = FontWeight.SemiBold)
                    Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    c.unsupportedReason?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
                RelevanceBadge(c.relevanceScore)
            }
            OutlinedButton(onClick = onOptions, enabled = c.unsupportedReason == null, contentPadding = PaddingValues(horizontal = 10.dp)) { Text("Seçenekler") }
        }
    }
}
