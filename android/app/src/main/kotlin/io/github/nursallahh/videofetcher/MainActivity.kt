package io.github.nursallahh.videofetcher

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.nursallahh.videofetcher.core.model.JobState
import io.github.nursallahh.videofetcher.ui.BrowserScreen
import io.github.nursallahh.videofetcher.ui.DownloadOptionsScreen
import io.github.nursallahh.videofetcher.ui.DownloadsScreen
import io.github.nursallahh.videofetcher.ui.DrawerContent
import io.github.nursallahh.videofetcher.ui.FilesScreen
import io.github.nursallahh.videofetcher.ui.MainViewModel
import io.github.nursallahh.videofetcher.ui.Overlay
import io.github.nursallahh.videofetcher.ui.PagesScreen
import io.github.nursallahh.videofetcher.ui.SettingsScreen
import io.github.nursallahh.videofetcher.ui.VaultScreen
import io.github.nursallahh.videofetcher.ui.NextPrompt
import io.github.nursallahh.videofetcher.ui.NextEpisodeBanner
import io.github.nursallahh.videofetcher.ui.LocalWideLayout
import io.github.nursallahh.videofetcher.ui.Tab
import io.github.nursallahh.videofetcher.ui.Vf
import io.github.nursallahh.videofetcher.ui.VfEase
import io.github.nursallahh.videofetcher.ui.VideoFetcherTheme
import kotlinx.coroutines.launch

/** UI A "Kızıl Sahne": sol menü (A2), tam ekran tarayıcı (A1), indirme seçimi (A3), yönetim paneli (A4). */
class MainActivity : FragmentActivity() {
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

    /** Android 10+ panoyu yalnız odaktaki uygulamaya okutur: uygulamaya dönülünce bakılır. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val cm = getSystemService(CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return
        val text = runCatching { cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() }.getOrNull()
        vm.onClipboard(text)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Uygulama her zaman koyu: sistem açık temadayken de durum çubuğu ikonları açık renk olsun.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            VideoFetcherTheme {
                val ui by vm.ui.collectAsStateWithLifecycle()
                val jobs by vm.jobs.collectAsStateWithLifecycle()
                val settings by vm.settings.collectAsStateWithLifecycle()
                val browserVersion by vm.browserVersion.collectAsStateWithLifecycle()
                val speeds by vm.speeds.collectAsStateWithLifecycle()
                val history by vm.speedHistory.collectAsStateWithLifecycle()
                val snackbar = remember { SnackbarHostState() }
                val drawer = rememberDrawerState(DrawerValue.Closed)
                val scope = rememberCoroutineScope()
                val openDrawer: () -> Unit = { scope.launch { drawer.open() } }
                LaunchedEffect(ui.message) { ui.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() } }
                BackHandler(enabled = drawer.isOpen || ui.overlay != Overlay.None || ui.tab != Tab.Find) {
                    when {
                        drawer.isOpen -> scope.launch { drawer.close() }
                        ui.overlay != Overlay.None -> vm.closeOverlay()
                        else -> vm.selectTab(Tab.Find)
                    }
                }
                val activeCount = jobs.count { it.isActive || it.state == JobState.Paused }
                val tabs = remember(browserVersion) { vm.browserStore.tabs() }
                val activeTabId = remember(browserVersion) { vm.browserStore.active()?.id }
                val storage = remember(ui.tab, jobs.count { it.state == JobState.Done }) { storageInfo() }
                // Kapanış animasyonu sürerken son gösterilen bölüm/katman çizilmeye devam etsin (yanlış ekran yanıp sönmesin).
                val lastSection = remember { mutableStateOf(Tab.Queue) }
                if (ui.tab != Tab.Find) lastSection.value = ui.tab
                val lastPrompt = remember { mutableStateOf<NextPrompt?>(null) }
                if (ui.nextPrompt != null) lastPrompt.value = ui.nextPrompt
                val lastOverlay = remember { mutableStateOf(Overlay.Options) }
                if (ui.overlay != Overlay.None) lastOverlay.value = ui.overlay

                val wide = LocalConfiguration.current.screenWidthDp >= 840
                val drawerContent: @Composable () -> Unit = {
                    DrawerContent(
                        current = ui.tab, activeDownloads = activeCount, tabs = tabs, activeTabId = activeTabId,
                        freeBytes = storage?.first, totalBytes = storage?.second,
                        onSelect = { t -> vm.selectTab(t); scope.launch { drawer.close() } },
                        onSwitchTab = { id -> vm.switchTab(id); vm.selectTab(Tab.Find); scope.launch { drawer.close() } },
                        onCloseTab = vm::closeTab,
                        onNewTab = { vm.newTab(); vm.selectTab(Tab.Find); scope.launch { drawer.close() } },
                        onSettings = { vm.openSettings(); scope.launch { drawer.close() } },
                        onClose = { scope.launch { drawer.close() } },
                        showClose = !wide,
                    )
                }
                val body: @Composable () -> Unit = {
                    Box(Modifier.fillMaxSize().background(Vf.Bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
                        // Tarayıcı hep bileşimde kalır: menüden başka bölüme geçip dönünce sayfa yeniden yüklenmez.
                        BrowserScreen(
                            ui, settings, vm, isTop = ui.tab == Tab.Find && ui.overlay == Overlay.None,
                            tabCount = tabs.size.coerceAtLeast(1), activeDownloads = activeCount, totalSpeed = speeds.values.sum(), browserVersion = browserVersion,
                            onOpenDrawer = openDrawer, onOpenDownloads = { vm.selectTab(Tab.Queue) },
                        )
                        AnimatedVisibility(
                            visible = ui.tab != Tab.Find,
                            enter = fadeIn(tween(240, easing = VfEase)) + slideInHorizontally(tween(320, easing = VfEase)) { it / 6 },
                            exit = fadeOut(tween(180)) + slideOutHorizontally(tween(240, easing = VfEase)) { it / 6 },
                        ) {
                            AnimatedContent(
                                targetState = lastSection.value,
                                transitionSpec = { fadeIn(tween(240, easing = VfEase)) togetherWith fadeOut(tween(160)) },
                                label = "section",
                            ) { t ->
                                when (t) {
                                    Tab.Queue, Tab.Find -> DownloadsScreen(
                                        jobs, speeds, history, settings, vm, onOpenDrawer = openDrawer,
                                        onOpen = { u, m -> openFile(Uri.parse(u), m) }, onShare = { u, m -> shareFile(Uri.parse(u), m) },
                                    )
                                    Tab.Files -> FilesScreen(ui, vm, onOpenDrawer = openDrawer, onOpen = ::openFile, onShare = ::shareFile)
                                    Tab.Vault -> VaultScreen(ui, vm, onOpenDrawer = openDrawer, onUnlock = ::unlockVault, onOpen = { u, m -> openFile(u, m) })
                                    Tab.Bookmarks -> PagesScreen(history = false, vm = vm, version = browserVersion, onOpenDrawer = openDrawer)
                                    Tab.History -> PagesScreen(history = true, vm = vm, version = browserVersion, onOpenDrawer = openDrawer)
                                }
                            }
                        }
                        AnimatedVisibility(
                            visible = ui.overlay != Overlay.None,
                            enter = fadeIn(tween(220)) + slideInHorizontally(tween(340, easing = VfEase)) { it / 3 },
                            exit = fadeOut(tween(180)) + slideOutHorizontally(tween(260, easing = VfEase)) { it / 3 },
                        ) {
                            when (lastOverlay.value) {
                                Overlay.Settings -> SettingsScreen(settings, vm, vm.externalExtractorName, onPickTree = { pickTree.launch(null) }, onClearTree = ::clearTree)
                                else -> DownloadOptionsScreen(ui, settings, vm, onPickTree = { pickTree.launch(null) })
                            }
                        }
                        // Uygulama içi bildirim: "Sonraki bölüm indirilsin mi?"
                        AnimatedVisibility(
                            visible = ui.nextPrompt != null,
                            // Altta ince şerit: adres çubuğunu ve sayfayı kapatmaz.
                            modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp, vertical = 16.dp),
                            enter = slideInVertically(tween(320, easing = VfEase)) { it } + fadeIn(tween(220)),
                            exit = slideOutVertically(tween(220, easing = VfEase)) { it } + fadeOut(tween(160)),
                        ) {
                            val p = lastPrompt.value
                            if (p != null) NextEpisodeBanner(p, onYes = vm::acceptNextPrompt, onNo = vm::dismissNextPrompt)
                        }
                        // Panodaki bağlantıda video bulundu: tek dokunuşla indir
                        AnimatedVisibility(
                            visible = ui.clip != null && ui.nextPrompt == null,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 12.dp, vertical = 16.dp),
                            enter = slideInVertically(tween(320, easing = VfEase)) { it } + fadeIn(tween(220)),
                            exit = slideOutVertically(tween(220, easing = VfEase)) { it } + fadeOut(tween(160)),
                        ) {
                            val lastClip = remember { mutableStateOf<io.github.nursallahh.videofetcher.ui.ClipFind?>(null) }
                            if (ui.clip != null) lastClip.value = ui.clip
                            lastClip.value?.let { c -> io.github.nursallahh.videofetcher.ui.ClipBanner(c, onDownload = vm::downloadClip, onOpen = vm::openClip, onClose = vm::dismissClip) }
                        }
                        // Görünmez tarayıcı: toplu bölüm indirme ve süresi dolan bağlantıyı tazeleme her ekranda çalışsın.
                        io.github.nursallahh.videofetcher.ui.BatchWebView(vm)
                        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(12.dp)) { data ->
                            Snackbar(containerColor = Vf.Surface2, contentColor = Vf.Text) { Text(data.visuals.message) }
                        }
                    }
                }
                CompositionLocalProvider(LocalWideLayout provides wide) {
                    if (wide) PermanentNavigationDrawer(drawerContent = { Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start))) { drawerContent() } }) { body() }
                    else ModalNavigationDrawer(
                        drawerState = drawer,
                        // Kaydırma ile açılma kapalı: sayfada kaydırırken menü yanlışlıkla açılıyordu. Açıkken kaydırarak kapanır.
                        gesturesEnabled = drawer.isOpen,
                        scrimColor = Color.Black.copy(alpha = 0.62f),
                        drawerContent = drawerContent,
                    ) { body() }
                }
            }
        }
        requestRuntimePermissions()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStop() {
        super.onStop()
        // Arka plana geçince kasa kilitlenir. Oynatıcı hâlâ okuyor olabileceği için çözülmüş geçici dosya
        // burada değil, uygulamaya dönüşte (onStart) silinir.
        if (!isChangingConfigurations) vm.lockVault(clearFiles = false)
    }

    /** Parmak izi / yüz / ekran kilidi ile kasayı açar. */
    private fun unlockVault() {
        val strong = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val weak = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        val auth = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) strong else weak
        if (BiometricManager.from(this).canAuthenticate(auth) != BiometricManager.BIOMETRIC_SUCCESS) {
            vm.showMessage("Kasa için önce telefona ekran kilidi (PIN, desen ya da parmak izi) ayarlayın.")
            return
        }
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { vm.onVaultUnlocked() }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (errorCode != BiometricPrompt.ERROR_USER_CANCELED && errorCode != BiometricPrompt.ERROR_NEGATIVE_BUTTON && errorCode != BiometricPrompt.ERROR_CANCELED) vm.showMessage(errString.toString())
            }
        })
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder().setTitle("Kasayı aç").setSubtitle("VideoFetcher kasası").setAllowedAuthenticators(auth).build(),
        )
    }

    override fun onStart() {
        super.onStart()
        vm.clearVaultCache()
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

    /** (boş, toplam) bayt: menüdeki depolama çubuğu için paylaşılan depolama alanı. */
    private fun storageInfo(): Pair<Long, Long>? = runCatching {
        val st = android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path)
        st.availableBytes to st.totalBytes
    }.getOrNull()

    private fun openFile(uri: Uri, mime: String?) {
        // Video ve ses uygulama içi oynatıcıda (altyazı seçimi, kaldığı yerden, TV'ye yansıtma) açılır.
        if (mime == null || mime.startsWith("video/") || mime.startsWith("audio/")) {
            runCatching { startActivity(io.github.nursallahh.videofetcher.player.PlayerActivity.intent(this, uri, mime)) }.onSuccess { return }
        }
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime ?: "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(i) } catch (_: ActivityNotFoundException) { vm.showMessage("Bu dosyayı açabilecek bir oynatıcı bulunamadı.") } catch (_: Exception) { vm.showMessage("Dosya açılamadı.") }
    }

    private fun shareFile(uri: Uri, mime: String?) {
        val i = Intent(Intent.ACTION_SEND).setType(mime ?: "video/*").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, "Paylaş")) } catch (_: Exception) { vm.showMessage("Paylaşım başlatılamadı.") }
    }
}
