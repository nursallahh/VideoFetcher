package io.github.nursallahh.videofetcher.ui

import android.annotation.SuppressLint
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.nursallahh.videofetcher.browser.MediaSniffer

/**
 * Masaüstündeki gömülü WebView2 sekmesinin karşılığı (tek sekme). Bulunan akış sayısı alt düğmede görünür;
 * dokununca seçenekler alt panelde açılır ve indirme buradan başlatılabilir.
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(ui: UiState, vm: MainViewModel, onDownload: () -> Unit) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    var showSheet by rememberSaveable { mutableStateOf(false) }
    val adBlock by rememberUpdatedState(ui.adBlock)
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(ui.message) { ui.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() } }

    BackHandler {
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else vm.goHome()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = vm::goHome) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Ana ekrana dön") } },
                title = { Text(ui.browserUrl ?: "", maxLines = 1, overflow = TextOverflow.Ellipsis, style = androidx.compose.material3.MaterialTheme.typography.bodyMedium) },
                actions = {
                    FilterChip(selected = ui.adBlock, onClick = { vm.setAdBlock(!ui.adBlock) }, label = { Text(if (ui.adBlock) "Reklam engeli açık" else "Reklam engeli kapalı") })
                    IconButton(onClick = { webView?.reload() }) { Icon(Icons.Filled.Refresh, contentDescription = "Sayfayı yenile") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            when {
                ui.protectedSystem != null -> ExtendedFloatingActionButton(onClick = { showSheet = true }, icon = { Icon(Icons.Filled.Lock, null) }, text = { Text("Korumalı içerik") })
                ui.browserFoundCount > 0 -> ExtendedFloatingActionButton(onClick = { showSheet = true }, icon = {}, text = { Text("${ui.browserFoundCount} video bulundu") })
            }
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = true
                        settings.setSupportMultipleWindows(true) // window.open açılır pencereleri onCreateWindow'da engellenir
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        webChromeClient = object : android.webkit.WebChromeClient() {
                            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?) = false
                        }
                        MediaSniffer(
                            onCandidate = vm::onBrowserCandidate,
                            onDrm = vm::onBrowserDrm,
                            onPageChanged = vm::onBrowserPageChanged,
                            onTitle = vm::onBrowserTitle,
                            adBlockEnabled = { adBlock },
                        ).attach(this)
                        ui.browserUrl?.let { loadUrl(it) }
                        webView = this
                    }
                },
                onRelease = { it.stopLoading(); it.destroy() },
            )
            if (ui.analyzing) LoadingRow("Yükleniyor…")
        }
    }

    if (showSheet) {
        ModalBottomSheet(onDismissRequest = { showSheet = false }) {
            Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).verticalScroll(rememberScrollState()).padding(16.dp).navigationBarsPadding(), horizontalAlignment = Alignment.Start) {
                ui.protectedSystem?.let { NoticeCard(Icons.Filled.Lock, "Korumalı içerik — indirilemez", "Bu sayfadaki video ($it) ile korunuyor.", isError = true) }
                if (ui.hasResults) OptionsCard(ui, vm) { onDownload(); showSheet = false }
            }
        }
    }
}
