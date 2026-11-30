package io.github.nursallahh.videofetcher.ui

import android.net.Uri
import android.os.Build
import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.library.LibraryItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** "Dosyalarım": uygulamanın kaydettiği video ve sesler; oynat / paylaş / sil. */
@Composable
fun FilesScreen(ui: UiState, vm: MainViewModel, onOpenDrawer: () -> Unit, onOpen: (Uri, String?) -> Unit, onShare: (Uri, String?) -> Unit) {
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<LibraryItem?>(null) }
    val deleteRequest = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { vm.refreshLibrary() }
    var cleanup by remember { mutableStateOf(false) }
    var subFor by remember { mutableStateOf<LibraryItem?>(null) }
    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        VfHeader("Dosyalarım", subtitle = "${ui.library.size} dosya", onNav = onOpenDrawer) {
            VfIconButton(VfIcons.Skip, if (ui.introScan != null) "Girişler taranıyor ${ui.introScan}" else "Girişleri ve jenerikleri bul", vm::scanIntros, enabled = ui.introScan == null)
            VfIconButton(VfIcons.Broom, "Depolamayı temizle", { cleanup = true })
            VfIconButton(VfIcons.Reload, "Listeyi yenile", vm::refreshLibrary)
        }
        ui.shrinking?.let { sh ->
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Küçültülüyor · %${(sh.progress * 100).toInt()}", color = Vf.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(sh.name, color = Vf.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    androidx.compose.material3.LinearProgressIndicator(progress = { sh.progress.toFloat() }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp), color = Vf.Accent)
                }
                TextButton(onClick = vm::cancelShrink) { Text("İptal", color = Vf.AccentText) }
            }
        }
        ui.introScan?.let { p ->
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Girişler ve jenerikler aranıyor · $p", color = Vf.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("Bölümlerin sesi karşılaştırılıyor", color = Vf.Muted, fontSize = 12.sp)
                    androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), color = Vf.Accent)
                }
            }
        }
        ui.subAdding?.let { name ->
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Altyazı aranıyor ve ekleniyor…", color = Vf.Text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text(name, color = Vf.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), color = Vf.Accent)
                }
            }
        }
        LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (ui.libraryLoading) item { LoadingRow("Yükleniyor…") }
            if (!ui.libraryLoading && ui.library.isEmpty()) item {
                Text(
                    "Henüz indirilen dosya yok. Videolar Filmler/VideoFetcher, sesler Müzik/VideoFetcher klasörüne kaydedilir. Ayarlar'dan başka bir klasör seçtiyseniz dosyalar orada görünür.",
                    color = Vf.Muted, fontSize = 14.sp, modifier = Modifier.padding(8.dp),
                )
            }
            items(ui.library, key = { it.uri.toString() }) { item ->
                Column(
                    Modifier.animateItem().fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Thumb(item)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(item.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Vf.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                listOfNotNull(
                                    if (item.mimeType.startsWith("audio")) "Ses" else "Video", Format.bytes(item.sizeBytes),
                                    Format.duration(item.durationMs / 1000.0).ifBlank { null },
                                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.dateAddedSec * 1000)),
                                ).joinToString(" · "),
                                fontSize = 12.sp, color = Vf.Muted,
                            )
                            if (item.mimeType.startsWith("video")) vm.introLabel(item)?.let { Text("⏭ $it", fontSize = 12.sp, color = Vf.Sky) }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        VfButton("Oynat", { onOpen(item.uri, item.mimeType) }, Modifier.weight(1f), leading = VfIcons.Play, height = 44.dp)
                        VfButton("Paylaş", { onShare(item.uri, item.mimeType) }, Modifier.weight(1f), kind = BtnKind.Secondary, leading = VfIcons.Share, height = 44.dp)
                        if (item.mimeType.startsWith("video")) VfIconButton(VfIcons.Captions, "Altyazı ekle", { subFor = item }, bg = Vf.Surface2, enabled = ui.subAdding == null)
                        if (item.mimeType.startsWith("video")) VfIconButton(VfIcons.Shrink, "Küçült (H.265)", { vm.shrink(item) }, bg = Vf.Surface2, enabled = ui.shrinking == null)
                        VfIconButton(VfIcons.Lock, "Kasaya taşı", { vm.moveToVault(item.uri, item.name, item.mimeType) }, bg = Vf.Surface2)
                        VfIconButton(VfIcons.Trash, "Sil", { confirm = item }, bg = Vf.Surface2)
                    }
                }
            }
        }
    }
    subFor?.let { item ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { subFor = null },
            title = { Text("Altyazı ekle") },
            text = { Text("İnternette bu videoya uyan altyazı aranır (dosya karması, ad ve süre denetimiyle), videonun içine eklenir ve yanına .srt kaydedilir. Videoyu yeniden indirmeniz gerekmez.") },
            confirmButton = { TextButton(onClick = { subFor = null; vm.addSubtitle(item, "tr") }) { Text("Türkçe", color = Vf.AccentText) } },
            dismissButton = { TextButton(onClick = { subFor = null; vm.addSubtitle(item, "en") }) { Text("İngilizce", color = Vf.AccentText) } },
        )
    }
    if (cleanup) CleanupDialog(ui.library, vm, onDismiss = { cleanup = false }) { chosen ->
        cleanup = false
        scope.launch {
            val need = vm.deleteMany(chosen)
            if (need.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val pi = MediaStore.createDeleteRequest(vm.getApplication<android.app.Application>().contentResolver, need)
                deleteRequest.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            } else vm.showMessage("${chosen.size - need.size} dosya silindi · ${Format.bytes(chosen.sumOf { it.sizeBytes })} yer açıldı")
        }
    }
    confirm?.let { item ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            containerColor = Vf.Surface2,
            title = { Text("Dosya silinsin mi?") },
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
                }) { Text("Sil", color = Vf.AccentText) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Vazgeç", color = Vf.Text) } },
        )
    }
}

/** Videonun küçük resmi (API 29+ sistem küçük resmi, öncesinde ilk kareden). Ses için ikon. */
@Composable
private fun Thumb(item: LibraryItem) {
    val ctx = LocalContext.current
    val bmp by produceState<ImageBitmap?>(null, item.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ctx.contentResolver.loadThumbnail(item.uri, android.util.Size(320, 180), null)
                else MediaMetadataRetriever().run { try { setDataSource(ctx, item.uri); getFrameAtTime(1_000_000) } finally { release() } }
            }.getOrNull()?.asImageBitmap()
        }
    }
    Box(Modifier.size(width = 96.dp, height = 56.dp).clip(RoundedCornerShape(10.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        else Icon(if (item.mimeType.startsWith("audio")) VfIcons.Captions else VfIcons.Play, null, tint = Vf.AccentText, modifier = Modifier.size(18.dp))
        if (b != null && !item.mimeType.startsWith("audio") && item.durationMs > 0) {
            Text(
                Format.duration(item.durationMs / 1000.0), color = Color.White, fontSize = 10.sp,
                modifier = Modifier.align(Alignment.BottomEnd).padding(3.dp).clip(RoundedCornerShape(4.dp)).background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 4.dp),
            )
        }
    }
}

/** Yer imleri ve geçmiş (sol menüden). */
@Composable
fun PagesScreen(history: Boolean, vm: MainViewModel, version: Int, onOpenDrawer: () -> Unit) {
    // BrowserRepository her değişiklikte [version]'ı artırır; liste o zaman yeniden okunur.
    val list = remember(version, history) { if (history) vm.browserStore.history() else vm.browserStore.bookmarks() }
    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        VfHeader(if (history) "Geçmiş" else "Yer imleri", onNav = onOpenDrawer) {
            if (history && list.isNotEmpty()) VfButton("Temizle", vm::clearHistory, kind = BtnKind.Outline, height = 40.dp)
        }
        if (list.isEmpty()) {
            Text(
                if (history) "Geçmiş boş." else "Henüz yer imi yok. Tarayıcıda adres kutusundaki ⋮ menüsünden \"Yer imine ekle\"yi seçin.",
                color = Vf.Muted, fontSize = 14.sp, modifier = Modifier.padding(20.dp),
            )
        }
        LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            itemsIndexed(list, key = { i, p -> "$i|${p.url}" }) { _, p ->
                Row(
                    Modifier.animateItem().fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Vf.Surface)
                        .clickable(role = Role.Button) { vm.openUrl(p.url) }.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(if (history) VfIcons.History else VfIcons.Bookmark, null, tint = Vf.Muted, modifier = Modifier.size(18.dp))
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(p.title.ifBlank { p.url }, color = Vf.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(p.url.removePrefix("https://"), color = Vf.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/**
 * Depolama temizliği: toplam alan, izlenen / 30 günden eski / en büyük videolar. Hızlı seçim düğmeleri ve
 * tek tek işaretleme; silerken yanlarındaki .srt dosyaları da silinir.
 */
@Composable
private fun CleanupDialog(items: List<LibraryItem>, vm: MainViewModel, onDismiss: () -> Unit, onDelete: (List<LibraryItem>) -> Unit) {
    val now = System.currentTimeMillis() / 1000
    val watched = remember(items) { items.filter { vm.isWatched(it) }.map { it.uri }.toSet() }
    fun old(i: LibraryItem) = now - i.dateAddedSec > 30L * 24 * 3600
    var chosen by remember(items) { mutableStateOf(items.filter { it.uri in watched }.map { it.uri }.toSet()) }
    val sorted = remember(items) { items.sortedByDescending { it.sizeBytes } }
    val chosenSize = items.filter { it.uri in chosen }.sumOf { it.sizeBytes }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Vf.Surface2,
        title = { Text("Depolamayı temizle") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${items.size} dosya · toplam ${Format.bytes(items.sumOf { it.sizeBytes })}", color = Vf.Muted, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    VfChip("İzlenenler (${watched.size})", { chosen = watched })
                    VfChip("30 günden eski", { chosen = items.filter { old(it) }.map { it.uri }.toSet() })
                    VfChip("Hiçbiri", { chosen = emptySet() })
                }
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(sorted, key = { it.uri.toString() }) { item ->
                        val on = item.uri in chosen
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (on) Vf.AccentSoft else Color.Transparent)
                                .clickable { chosen = if (on) chosen - item.uri else chosen + item.uri }.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.Checkbox(checked = on, onCheckedChange = { v -> chosen = if (v) chosen + item.uri else chosen - item.uri })
                            Column(Modifier.weight(1f)) {
                                Text(item.name, color = Vf.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    listOfNotNull(Format.bytes(item.sizeBytes), if (item.uri in watched) "İzlendi" else null, if (old(item)) "30+ gün" else null).joinToString(" · "),
                                    color = if (item.uri in watched) Vf.Teal else Vf.Muted, fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onDelete(items.filter { it.uri in chosen }) }, enabled = chosen.isNotEmpty()) {
                Text(if (chosen.isEmpty()) "Sil" else "${chosen.size} dosyayı sil · ${Format.bytes(chosenSize)}", color = Vf.AccentText)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Vazgeç", color = Vf.Text) } },
    )
}
