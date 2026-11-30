package io.github.nursallahh.videofetcher.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.nursallahh.videofetcher.BuildConfig
import io.github.nursallahh.videofetcher.core.store.BrowserTab
import io.github.nursallahh.videofetcher.core.util.Format

/** A2: Web Video Caster'daki gibi net etiketli sol menü; açık sekmeler ve depolama durumu da burada. */
@Composable
fun DrawerContent(
    current: Tab,
    activeDownloads: Int,
    tabs: List<BrowserTab>,
    activeTabId: String?,
    freeBytes: Long?,
    totalBytes: Long?,
    onSelect: (Tab) -> Unit,
    onSwitchTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onSettings: () -> Unit,
    onClose: () -> Unit,
    showClose: Boolean = true,
) {
    Column(
        Modifier.fillMaxHeight().width(304.dp)
            .clip(RoundedCornerShape(topEnd = 22.dp, bottomEnd = 22.dp)).background(Vf.Surface)
            .statusBarsPadding().navigationBarsPadding(),
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 18.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Brush.linearGradient(listOf(Vf.Accent, Vf.Orange))), contentAlignment = Alignment.Center) {
                Icon(VfIcons.Download, null, tint = Color.White, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text("VideoFetcher", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Vf.Text)
                Text("sürüm ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = Vf.Muted)
            }
            if (showClose) VfIconButton(VfIcons.Back, "Menüyü kapat", onClose, bg = Color.Transparent, tint = Vf.Muted)
        }

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                DrawerItem(VfIcons.Globe, "Tarayıcı", current == Tab.Find, tint = Vf.Sky) { onSelect(Tab.Find) }
                DrawerItem(VfIcons.Download, "İndirmeler", current == Tab.Queue, tint = Vf.AccentText, badge = activeDownloads.takeIf { it > 0 }) { onSelect(Tab.Queue) }
                DrawerItem(VfIcons.Folder, "Dosyalarım", current == Tab.Files, tint = Vf.Amber) { onSelect(Tab.Files) }
                DrawerItem(VfIcons.Lock, "Kasa", current == Tab.Vault, tint = Vf.Violet) { onSelect(Tab.Vault) }
                DrawerItem(VfIcons.Bookmark, "Yer imleri", current == Tab.Bookmarks, tint = Vf.Teal) { onSelect(Tab.Bookmarks) }
                DrawerItem(VfIcons.History, "Geçmiş", current == Tab.History, tint = Vf.Orange) { onSelect(Tab.History) }
            }

            Text("AÇIK SEKMELER", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, color = Vf.Muted,
                modifier = Modifier.padding(start = 16.dp, top = 18.dp, bottom = 6.dp))
            Column(Modifier.padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                tabs.forEach { t ->
                    val active = t.id == activeTabId
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (active) Vf.Surface2 else Color.Transparent)
                            .clickable(role = Role.Button) { onSwitchTab(t.id) }.heightIn(min = 48.dp).padding(start = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(if (active) Vf.AccentText else Vf.LineStrong))
                        Text(
                            t.title.ifBlank { t.url.removePrefix("https://").removePrefix("www.").ifBlank { "Yeni sekme" } },
                            fontSize = 14.sp, color = if (active) Vf.Text else Vf.TextSoft, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                        )
                        VfIconButton(VfIcons.Close, "Sekmeyi kapat", { onCloseTab(t.id) }, bg = Color.Transparent, tint = Vf.Muted, size = 40.dp, iconSize = 16.dp)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).border(1.dp, Vf.LineStrong, RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button, onClick = onNewTab).heightIn(min = 44.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(VfIcons.Plus, null, tint = Vf.AccentText, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Yeni sekme", color = Vf.AccentText, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
            }
        }

        Box(Modifier.fillMaxWidth().height(1.dp).background(Vf.Line))
        Column(Modifier.padding(10.dp)) {
            DrawerItem(VfIcons.Settings, "Ayarlar", false, tint = Vf.TextSoft, onClick = onSettings)
            if (freeBytes != null && totalBytes != null && totalBytes > 0) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row { Text("Depolama", fontSize = 12.sp, color = Vf.Muted, modifier = Modifier.weight(1f)); Text("${Format.bytes(freeBytes)} boş", fontSize = 12.sp, color = Vf.Muted) }
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Vf.Line)) {
                        Box(Modifier.fillMaxWidth(((totalBytes - freeBytes).toFloat() / totalBytes).coerceIn(0f, 1f)).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Brush.horizontalGradient(listOf(Vf.Teal, Vf.Sky))))
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerItem(icon: ImageVector, label: String, selected: Boolean, tint: Color = Vf.Text, badge: Int? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (selected) Vf.AccentSoft else Color.Transparent)
            .semantics { this.selected = selected }
            .clickable(role = Role.Tab, onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Her bölümün kendi rengi: ikon renkli bir kutucuk içinde
        Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(tint.copy(alpha = if (selected) 0.28f else 0.14f)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(18.dp))
        }
        Text(label, color = if (selected) Vf.AccentSoftText else Vf.Text, fontSize = 15.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.weight(1f).padding(start = 12.dp))
        badge?.let { CountBadge(it) }
    }
}
