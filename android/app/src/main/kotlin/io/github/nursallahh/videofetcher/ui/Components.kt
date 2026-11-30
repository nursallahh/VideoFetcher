package io.github.nursallahh.videofetcher.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Geniş ekran (tablet/yatay): sol menü kalıcı, menü düğmeleri gizlenir. */
val LocalWideLayout = androidx.compose.runtime.staticCompositionLocalOf { false }

/** Tasarımdaki cubic-bezier(.2,.8,.2,1): hızlı başlayıp yumuşak duran geçiş. */
val VfEase = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)
const val VfMotionMs = 240

enum class BtnKind { Primary, Secondary, Outline, Ghost }

/**
 * Basınca hafifçe küçülen, gölgesi azalan düğme. Gölge koyu zeminde bile seçilebilir ama göze batmaz
 * (tuvaldeki `0 1px 3px rgba(0,0,0,.28), 0 6px 18px rgba(0,0,0,.2)` karşılığı).
 */
@Composable
fun VfButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: BtnKind = BtnKind.Primary,
    enabled: Boolean = true,
    leading: ImageVector? = null,
    height: Dp = 52.dp,
    shape: Shape = RoundedCornerShape(14.dp),
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, tween(160, easing = VfEase), label = "press")
    val elev by animateDpAsState(if (pressed || kind == BtnKind.Ghost || kind == BtnKind.Outline) 1.dp else 6.dp, tween(VfMotionMs, easing = VfEase), label = "elev")
    val bg: Brush = when (kind) {
        BtnKind.Primary -> Brush.horizontalGradient(listOf(Color(0xFFF0284F), Color(0xFFC8103E)))
        BtnKind.Secondary -> SolidColor(Vf.Surface2)
        else -> SolidColor(Color.Transparent)
    }
    val fg = when (kind) { BtnKind.Primary -> Color.White; BtnKind.Ghost -> Vf.AccentText; else -> Vf.Text }
    Box(
        modifier
            .graphicsLayer { scaleX = scale; scaleY = scale; alpha = if (enabled) 1f else 0.45f }
            .then(if (kind == BtnKind.Primary || kind == BtnKind.Secondary) Modifier.shadow(elev, shape, ambientColor = Color.Black.copy(alpha = 0.35f), spotColor = Color.Black.copy(alpha = 0.5f)) else Modifier)
            .clip(shape)
            .background(bg)
            .then(if (kind == BtnKind.Outline) Modifier.border(1.dp, Vf.LineStrong, shape) else Modifier)
            .clickable(src, LocalIndication.current, enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = height)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            leading?.let { Icon(it, contentDescription = null, tint = fg, modifier = Modifier.size(18.dp)) }
            Text(text, color = fg, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** 44 dp kare ikon düğmesi; [bg] şeffaf değilse aynı hafif gölgeyi alır. */
@Composable
fun VfIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    bg: Color = Vf.Surface,
    tint: Color = Vf.Text,
    enabled: Boolean = true,
    size: Dp = 44.dp,
    iconSize: Dp = 20.dp,
) {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.94f else 1f, tween(160, easing = VfEase), label = "press")
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier
            .size(size)
            .graphicsLayer { scaleX = scale; scaleY = scale; alpha = if (enabled) 1f else 0.4f }
            .then(if (bg != Color.Transparent) Modifier.shadow(if (pressed) 1.dp else 4.dp, shape, ambientColor = Color.Black.copy(alpha = 0.3f), spotColor = Color.Black.copy(alpha = 0.45f)) else Modifier)
            .clip(shape)
            .background(bg)
            .clickable(src, LocalIndication.current, enabled = enabled, role = Role.Button, onClickLabel = contentDescription, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(iconSize)) }
}

/** Ekran başlığı: tek satır, durum çubuğu payı yalnızca kök düzende bir kez uygulanır (0.2'deki çift boşluk hatası). */
@Composable
fun VfHeader(
    title: String,
    subtitle: String? = null,
    navIcon: ImageVector = VfIcons.Menu,
    navLabel: String = "Menüyü aç",
    onNav: () -> Unit,
    actions: @Composable () -> Unit = {},
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!(navIcon == VfIcons.Menu && LocalWideLayout.current)) VfIconButton(navIcon, navLabel, onNav)
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Vf.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            subtitle?.let { Text(it, fontSize = 12.sp, color = Vf.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        actions()
    }
}

@Composable
fun VfCard(modifier: Modifier = Modifier, padding: Dp = 14.dp, content: @Composable () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(16.dp)).background(Vf.Surface).padding(padding)) { content() }
}

@Composable
fun LoadingRow(text: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Vf.AccentText)
        Spacer(Modifier.width(10.dp))
        Text(text, color = Vf.TextSoft, fontSize = 14.sp)
    }
}

@Composable
fun NoticeCard(icon: ImageVector, title: String, body: String, isError: Boolean, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(if (isError) Color(0xFF2A1215) else Vf.Surface2).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, contentDescription = null, tint = if (isError) Vf.Error else Vf.AccentText, modifier = Modifier.size(20.dp))
        Column {
            Text(title, fontWeight = FontWeight.SemiBold, color = Vf.Text, fontSize = 14.sp)
            Text(body, color = Vf.TextSoft, fontSize = 13.sp)
        }
    }
}

@Composable
fun Section(title: String) = Text(title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.8.sp, color = Vf.Muted)

@Composable
fun RadioLine(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (selected) Vf.AccentSoft else Color.Transparent)
            .heightIn(min = 48.dp).selectable(selected = selected, role = Role.RadioButton, onClick = onClick).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = Vf.AccentText, unselectedColor = Vf.Muted))
        Text(label, modifier = Modifier.padding(start = 8.dp), color = if (selected) Vf.AccentSoftText else Vf.Text, fontSize = 15.sp)
    }
}

@Composable
fun SettingRow(title: String, value: String, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, color = Vf.Text, fontSize = 15.sp)
            Text(value, fontSize = 12.sp, color = Vf.Muted)
        }
        trailing()
    }
}

@Composable
fun VfSwitch(checked: Boolean, onChange: (Boolean) -> Unit) = Switch(
    checked = checked, onCheckedChange = onChange,
    colors = SwitchDefaults.colors(checkedTrackColor = Vf.Accent, checkedThumbColor = Color.White, uncheckedTrackColor = Vf.Surface2, uncheckedBorderColor = Vf.LineStrong, uncheckedThumbColor = Vf.Muted),
)

/** Küçük sayı rozeti (menüdeki "İndirmeler 2"). */
@Composable
fun CountBadge(n: Int) {
    Box(Modifier.heightIn(min = 22.dp).clip(RoundedCornerShape(11.dp)).background(Vf.Accent).padding(horizontal = 7.dp), contentAlignment = Alignment.Center) {
        Text("$n", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

/** Yuvarlak köşeli çizgi kutu (A3'teki "Altyazı: Türkçe" gibi seçim çipleri). */
@Composable
fun VfChip(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: ImageVector? = null, active: Boolean = false) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier.clip(shape).background(if (active) Vf.AccentSoft else Vf.Surface).border(1.dp, if (active) Vf.Accent else Vf.Line, shape)
            .clickable(role = Role.Button, onClick = onClick).heightIn(min = 40.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        icon?.let { Icon(it, null, tint = if (active) Vf.AccentSoftText else Vf.Muted, modifier = Modifier.size(16.dp)) }
        Text(text, color = if (active) Vf.AccentSoftText else Vf.Text, fontSize = 13.sp, maxLines = 1)
    }
}

/** Hafif çizgili ayırıcı (MaterialTheme.colorScheme.outlineVariant tonunda). */
@Composable
fun VfDivider(modifier: Modifier = Modifier) = Box(modifier.fillMaxWidth().heightIn(min = 1.dp, max = 1.dp).background(MaterialTheme.colorScheme.outlineVariant))


/** Uygulama içi küçük bildirim: bir bölüm bitince "sonraki bölüm indirilsin mi?". */
@Composable
fun NextEpisodeBanner(p: NextPrompt, onYes: () -> Unit, onNo: () -> Unit) {
    // İnce tek satır (ekranı kaplamasın); 12 sn içinde dokunulmazsa kendiliğinden kapanır.
    androidx.compose.runtime.LaunchedEffect(p) { kotlinx.coroutines.delay(12_000); onNo() }
    Row(
        Modifier.widthIn(max = 460.dp).fillMaxWidth().shadow(6.dp, RoundedCornerShape(22.dp), ambientColor = Color.Black, spotColor = Color.Black)
            .clip(RoundedCornerShape(22.dp)).background(Vf.Surface2).border(1.dp, Vf.Line, RoundedCornerShape(22.dp))
            .heightIn(min = 44.dp).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Sonraki bölüm: ${p.episode.title}", color = Vf.Text, fontSize = 13.sp, fontWeight = FontWeight.Medium,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        androidx.compose.material3.TextButton(onClick = onYes, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp)) {
            Text("İndir", color = Vf.AccentText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
        VfIconButton(VfIcons.Close, "Kapat", onNo, bg = Color.Transparent, tint = Vf.Muted, size = 36.dp, iconSize = 14.dp)
    }
}

/** "Panoda video bulundu" ince şeridi; inceleme sürerken "Panodaki bağlantı inceleniyor…". */
@Composable
fun ClipBanner(c: ClipFind, onDownload: () -> Unit, onOpen: () -> Unit, onClose: () -> Unit) {
    Row(
        Modifier.widthIn(max = 520.dp).fillMaxWidth().shadow(6.dp, RoundedCornerShape(22.dp), ambientColor = Color.Black, spotColor = Color.Black)
            .clip(RoundedCornerShape(22.dp)).background(Vf.Surface2).border(1.dp, Vf.Line, RoundedCornerShape(22.dp))
            .heightIn(min = 44.dp).padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(VfIcons.Download, null, tint = Vf.Sky, modifier = Modifier.size(16.dp))
        Text(
            if (c.candidate == null) "Panodaki bağlantı inceleniyor…" else "Panoda video: ${c.title ?: ""}" + (c.label?.let { " · $it" } ?: ""),
            color = Vf.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        if (c.candidate != null) {
            androidx.compose.material3.TextButton(onClick = onOpen, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
                Text("Aç", color = Vf.Text, fontSize = 13.sp)
            }
            androidx.compose.material3.TextButton(onClick = onDownload, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
                Text("İndir", color = Vf.AccentText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        VfIconButton(VfIcons.Close, "Kapat", onClose, bg = Color.Transparent, tint = Vf.Muted, size = 36.dp, iconSize = 14.dp)
    }
}
