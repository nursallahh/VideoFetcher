package io.github.nursallahh.videofetcher

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.nursallahh.videofetcher.ui.FilesScreen
import io.github.nursallahh.videofetcher.ui.FindScreen
import io.github.nursallahh.videofetcher.ui.MainViewModel
import io.github.nursallahh.videofetcher.ui.OptionsScreen
import io.github.nursallahh.videofetcher.ui.Overlay
import io.github.nursallahh.videofetcher.ui.QueueScreen
import io.github.nursallahh.videofetcher.ui.SettingsScreen
import io.github.nursallahh.videofetcher.ui.Tab
import io.github.nursallahh.videofetcher.ui.VideoFetcherTheme

/** UI B "Kontrol": alt gezinme (Bul / Sıra / Dosyalar) + Seçenekler ve Ayarlar katmanları. */
class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* reddedilse de indirme sürer */ }
    private val legacyStoragePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) vm.showMessage("Android 9 ve altında dosyaları Filmler klasörüne kaydetmek için depolama izni gerekiyor. Ayarlar'dan bir klasör de seçebilirsiniz.")
    }
    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val label = uri.lastPathSegment?.substringAfterLast(':')?.ifBlank { null } ?: "Seçilen klasör"
            vm.updateSettings { it.copy(saveTreeUri = uri.toString(), saveTreeLabel = label) }
        } catch (_: SecurityException) {
            vm.showMessage("Bu klasöre kalıcı yazma izni alınamadı.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            VideoFetcherTheme {
                val ui by vm.ui.collectAsStateWithLifecycle()
                val jobs by vm.jobs.collectAsStateWithLifecycle()
                val settings by vm.settings.collectAsStateWithLifecycle()
                val browserVersion by vm.browserVersion.collectAsStateWithLifecycle()
                val snackbar = remember { SnackbarHostState() }
                LaunchedEffect(ui.message) { ui.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() } }
                BackHandler(enabled = ui.overlay != Overlay.None || ui.tab != Tab.Find) {
                    if (ui.overlay != Overlay.None) vm.closeOverlay() else vm.selectTab(Tab.Find)
                }
                val activeCount = jobs.count { it.isActive || it.state == io.github.nursallahh.videofetcher.core.model.JobState.Paused }
                Scaffold(
                    snackbarHost = { SnackbarHost(snackbar) },
                    bottomBar = {
                        if (ui.overlay == Overlay.None) NavigationBar {
                            NavigationBarItem(selected = ui.tab == Tab.Find, onClick = { vm.selectTab(Tab.Find) }, icon = { Icon(Icons.Filled.Search, null) }, label = { Text("Bul") })
                            NavigationBarItem(
                                selected = ui.tab == Tab.Queue, onClick = { vm.selectTab(Tab.Queue) },
                                icon = { BadgedBox(badge = { if (activeCount > 0) Badge { Text("$activeCount") } }) { Icon(Icons.AutoMirrored.Filled.List, null) } },
                                label = { Text(if (activeCount > 0) "Sıra ($activeCount)" else "Sıra") },
                            )
                            NavigationBarItem(selected = ui.tab == Tab.Files, onClick = { vm.selectTab(Tab.Files) }, icon = { Icon(Icons.Filled.Done, null) }, label = { Text("Dosyalar") })
                        }
                    },
                ) { pad ->
                    Box(Modifier.fillMaxSize().padding(pad)) {
                        when (ui.overlay) {
                            Overlay.Options -> OptionsScreen(ui, settings, vm, onPickTree = { pickTree.launch(null) })
                            Overlay.Settings -> SettingsScreen(settings, vm, vm.externalExtractorName, onPickTree = { pickTree.launch(null) }, onClearTree = ::clearTree)
                            Overlay.None -> when (ui.tab) {
                                // Bul sekmesi hep bileşimde kalmaz; WebView durumu BrowserRepository + MediaSniffer üzerinden korunur.
                                Tab.Find -> FindScreen(ui, settings, vm, browserVersion)
                                Tab.Queue -> QueueScreen(jobs, settings, vm,
                                    onOpen = { u, m -> openFile(Uri.parse(u), m) }, onShare = { u, m -> shareFile(Uri.parse(u), m) })
                                Tab.Files -> FilesScreen(ui, vm, onOpen = ::openFile, onShare = ::shareFile)
                            }
                        }
                    }
                }
            }
        }
        requestRuntimePermissions()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        vm.onAppForeground()
    }

    /** F1: başka uygulamadan "Paylaş → VideoFetcher" veya bir http(s) bağlantısı açılması. */
    private fun handleIntent(intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SEND -> if (intent.type?.startsWith("text/") == true) vm.onSharedText(intent.getStringExtra(Intent.EXTRA_TEXT))
            Intent.ACTION_VIEW -> intent.dataString?.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.let(vm::onSharedText)
        }
    }

    private fun clearTree() {
        vm.settings.value.saveTreeUri?.let { s ->
            try { contentResolver.releasePersistableUriPermission(Uri.parse(s), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) {}
        }
        vm.updateSettings { it.copy(saveTreeUri = null, saveTreeLabel = null) }
    }

    /** API 26–28 depolama (kayıt için zorunlu, SAF klasörü seçildiyse gerekmez), API 33+ bildirim (isteğe bağlı). */
    private fun requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && vm.settings.value.saveTreeUri == null &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) legacyStoragePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        else if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openFile(uri: Uri, mime: String?) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime ?: "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(i) } catch (_: ActivityNotFoundException) { vm.showMessage("Bu dosyayı açabilecek bir oynatıcı bulunamadı.") } catch (_: Exception) { vm.showMessage("Dosya açılamadı.") }
    }

    private fun shareFile(uri: Uri, mime: String?) {
        val i = Intent(Intent.ACTION_SEND).setType(mime ?: "video/*").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, "Paylaş")) } catch (_: Exception) { vm.showMessage("Paylaşım başlatılamadı.") }
    }
}
