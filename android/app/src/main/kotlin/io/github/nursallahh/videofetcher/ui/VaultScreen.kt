package io.github.nursallahh.videofetcher.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.nursallahh.videofetcher.core.util.Format
import io.github.nursallahh.videofetcher.data.VaultItem
import java.text.DateFormat
import java.util.Date

/** Şifreli kasa: kilitliyken içerik (adlar dahil) gösterilmez; parmak izi / ekran kilidiyle açılır. */
@Composable
fun VaultScreen(ui: UiState, vm: MainViewModel, onOpenDrawer: () -> Unit, onUnlock: () -> Unit, onOpen: (Uri, String) -> Unit) {
    var confirm by remember { mutableStateOf<VaultItem?>(null) }
    Column(Modifier.fillMaxSize().background(Vf.Bg)) {
        VfHeader("Kasa", subtitle = if (ui.vaultUnlocked) "${ui.vault.size} dosya · şifreli" else "Kilitli", onNav = onOpenDrawer) {
            if (ui.vaultUnlocked) VfButton("Kilitle", vm::lockVault, kind = BtnKind.Outline, height = 40.dp)
        }
        if (!ui.vaultUnlocked) {
            Column(
                Modifier.padding(16.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Vf.Surface).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)).background(Vf.AccentSoft), contentAlignment = Alignment.Center) {
                    Icon(VfIcons.Lock, null, tint = Vf.AccentSoftText, modifier = Modifier.size(26.dp))
                }
                Text("Kasa kilitli", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Vf.Text)
                Text(
                    "Kasadaki dosyalar bu cihazda şifreli saklanır ve galeride görünmez. Açmak için parmak izi ya da ekran kilidi gerekir. " +
                        "Dosya eklemek için Dosyalarım'da ya da İndirmeler'de \"Kasaya taşı\"ya dokunun.",
                    fontSize = 13.sp, color = Vf.TextSoft,
                )
                VfButton("Kilidi aç", onUnlock, Modifier.fillMaxWidth(), leading = VfIcons.Lock)
            }
            return@Column
        }
        if (ui.vaultBusy) LoadingRow("Kasa açılıyor…")
        if (!ui.vaultBusy && ui.vault.isEmpty()) Text("Kasa boş.", color = Vf.Muted, fontSize = 14.sp, modifier = Modifier.padding(20.dp))
        LazyColumn(contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(ui.vault, key = { it.id }) { item ->
                Column(Modifier.animateItem().fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Vf.Surface).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(item.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = Vf.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        Format.bytes(item.sizeBytes) + " · " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(item.addedMs)),
                        fontSize = 12.sp, color = Vf.Muted,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        VfButton("Oynat", { vm.openVaultItem(item, onOpen) }, Modifier.weight(1f), leading = VfIcons.Play, height = 44.dp)
                        VfButton("Kasadan çıkar", { vm.exportVaultItem(item) }, Modifier.weight(1f), kind = BtnKind.Secondary, height = 44.dp)
                        VfIconButton(VfIcons.Trash, "Kalıcı olarak sil", { confirm = item }, bg = Vf.Surface2)
                    }
                }
            }
        }
    }
    confirm?.let { item ->
        AlertDialog(
            onDismissRequest = { confirm = null }, containerColor = Vf.Surface2,
            title = { Text("Kasadan silinsin mi?") },
            text = { Text("\"${item.name}\" kalıcı olarak silinecek; geri alınamaz.") },
            confirmButton = { TextButton(onClick = { confirm = null; vm.deleteVaultItem(item) }) { Text("Sil", color = Vf.AccentText) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Vazgeç", color = Vf.Text) } },
        )
    }
}
