package io.github.nursallahh.videofetcher.ui

import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.library.LibraryItem
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/** Masaüstündeki 📚 Kütüphane flyout'unun karşılığı: oynat, paylaş, sil. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(ui: UiState, vm: MainViewModel, onOpen: (Uri, String?) -> Unit, onShare: (Uri, String?) -> Unit) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var confirm by remember { mutableStateOf<LibraryItem?>(null) }
    val deleteRequest = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { vm.refreshLibrary() }
    LaunchedEffect(ui.message) { ui.message?.let { snackbar.showSnackbar(it); vm.consumeMessage() } }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = vm::goHome) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Ana ekrana dön") } },
                title = { Text("İndirilenler") },
                actions = { IconButton(onClick = vm::refreshLibrary) { Icon(Icons.Filled.Refresh, contentDescription = "Listeyi yenile") } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (ui.libraryLoading) item { LoadingRow("Yükleniyor…") }
            if (!ui.libraryLoading && ui.library.isEmpty()) item {
                Text("Henüz indirilen video yok. Videolar Filmler/VideoFetcher klasörüne kaydedilir.", style = MaterialTheme.typography.bodyMedium)
            }
            items(ui.library, key = { it.uri.toString() }) { item ->
                Card {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(item.name, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(Format.bytes(item.sizeBytes), Format.duration(item.durationMs / 1000.0).ifBlank { null },
                            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.dateAddedSec * 1000))).joinToString(" • "),
                            style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onOpen(item.uri, item.mimeType) }) { Text("Oynat") }
                            OutlinedButton(onClick = { onShare(item.uri, item.mimeType) }) { Text("Paylaş") }
                            TextButton(onClick = { confirm = item }) { Text("Sil") }
                        }
                    }
                }
            }
        }
    }

    confirm?.let { item ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Video silinsin mi?") },
            text = { Text("\"${item.name}\" cihazdan kalıcı olarak silinecek.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch {
                        if (!vm.deleteFromLibrary(item)) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                val pi = MediaStore.createDeleteRequest(vm.getApplication<android.app.Application>().contentResolver, listOf(item.uri))
                                deleteRequest.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                            } else vm.showMessage("Bu dosya silinemedi (izin yok).")
                        }
                    }
                }) { Text("Sil") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Vazgeç") } },
        )
    }
}
