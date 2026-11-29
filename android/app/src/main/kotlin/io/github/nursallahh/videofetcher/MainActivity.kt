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
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.nursallahh.videofetcher.ui.BrowserScreen
import io.github.nursallahh.videofetcher.ui.HomeScreen
import io.github.nursallahh.videofetcher.ui.LibraryScreen
import io.github.nursallahh.videofetcher.ui.MainViewModel
import io.github.nursallahh.videofetcher.ui.Screen
import io.github.nursallahh.videofetcher.ui.VideoFetcherTheme

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* reddedilse de indirme sürer */ }
    private val legacyStoragePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.download() else vm.showMessage("Android 9 ve altında videoyu Filmler klasörüne kaydetmek için depolama izni gerekiyor.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            VideoFetcherTheme {
                val ui by vm.ui.collectAsStateWithLifecycle()
                val jobs by vm.jobs.collectAsStateWithLifecycle()
                BackHandler(enabled = ui.screen != Screen.Home) { vm.goHome() }
                when (ui.screen) {
                    Screen.Home -> HomeScreen(ui, jobs, vm, onDownload = ::requestDownload, onOpen = ::openFile, onShare = ::shareFile)
                    Screen.Browser -> BrowserScreen(ui, vm, onDownload = ::requestDownload)
                    Screen.Library -> LibraryScreen(ui, vm, onOpen = ::openFile, onShare = ::shareFile)
                }
            }
        }
    }

    /** İndirmeden önce gereken izinler: API 26–28 depolama (zorunlu), API 33+ bildirim (isteğe bağlı). */
    private fun requestDownload() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            legacyStoragePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE); return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        vm.download()
    }

    private fun openFile(uri: Uri, mime: String?) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime ?: "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(i) } catch (_: ActivityNotFoundException) { vm.showMessage("Bu dosyayı açabilecek bir oynatıcı bulunamadı.") } catch (_: Exception) { vm.showMessage("Dosya açılamadı.") }
    }

    private fun shareFile(uri: Uri, mime: String?) {
        val i = Intent(Intent.ACTION_SEND).setType(mime ?: "video/*").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivity(Intent.createChooser(i, "Videoyu paylaş")) } catch (_: Exception) { vm.showMessage("Paylaşım başlatılamadı.") }
    }
}
