package io.github.nursallahh.videofetcher.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight

/**
 * UI yönü A "Kızıl Sahne": koyu zemin, kırmızı vurgu. Tasarım tuvalindeki renkler birebir.
 * Video uygulaması olduğu için her zaman koyu tema (sistem açık temadayken de).
 */
object Vf {
    val Bg = Color(0xFF0B0B0F)
    val Page = Color(0xFF111116)
    val Surface = Color(0xFF15151B)
    val Surface2 = Color(0xFF1E1E26)
    val Line = Color(0xFF2A2A33)
    val LineStrong = Color(0xFF3F3F46)
    val Text = Color(0xFFF4F4F6)
    val TextSoft = Color(0xFFD4D4D8)
    val Muted = Color(0xFFA1A1AA)
    val Accent = Color(0xFFE11D48)      // dolgu (beyaz yazı 4,7:1)
    val AccentText = Color(0xFFFB7185)  // koyu zemin üzerinde yazı/ikon
    val AccentSoft = Color(0xFF2A1219)  // seçili satır zemini
    val AccentSoftText = Color(0xFFFDA4AF)
    // İkincil renkler: bölümleri ve sayıları ayırt etmek için (koyu zeminde 4,5:1 üstü)
    val Sky = Color(0xFF38BDF8)
    val Teal = Color(0xFF2DD4BF)
    val Amber = Color(0xFFFBBF24)
    val Violet = Color(0xFFA78BFA)
    val Orange = Color(0xFFFB923C)
    val Ok = Color(0xFF86EFAC)
    val Warn = Color(0xFFFDBA74)
    val Error = Color(0xFFFCA5A5)
}

private val Scheme = darkColorScheme(
    primary = Vf.Accent, onPrimary = Color.White, primaryContainer = Vf.AccentSoft, onPrimaryContainer = Vf.AccentSoftText,
    secondary = Vf.TextSoft, tertiary = Vf.Ok,
    background = Vf.Bg, onBackground = Vf.Text, surface = Vf.Surface, onSurface = Vf.Text,
    surfaceVariant = Vf.Surface2, onSurfaceVariant = Vf.Muted, surfaceContainer = Vf.Surface, surfaceContainerHigh = Vf.Surface2,
    surfaceContainerLow = Vf.Surface, outline = Vf.LineStrong, outlineVariant = Vf.Line,
    error = Vf.Error, errorContainer = Color(0xFF3B1215), onErrorContainer = Vf.Error,
)

/** Durum renkleri (eski ekranlarla uyum için korunur). */
data class StatusColors(val warn: Color, val warnContainer: Color, val ok: Color, val running: Color)
val LocalStatus = staticCompositionLocalOf { StatusColors(Vf.Warn, Color(0xFF431407), Vf.Ok, Vf.AccentText) }

@Composable
fun VideoFetcherTheme(content: @Composable () -> Unit) {
    val base = Typography()
    val type = base.copy(
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.Bold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.Bold),
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.Bold),
    )
    CompositionLocalProvider(LocalStatus provides StatusColors(Vf.Warn, Color(0xFF431407), Vf.Ok, Vf.AccentText)) {
        MaterialTheme(colorScheme = Scheme, typography = type, content = content)
    }
}
