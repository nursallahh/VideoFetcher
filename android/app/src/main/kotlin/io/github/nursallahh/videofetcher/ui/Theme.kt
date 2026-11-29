package io.github.nursallahh.videofetcher.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight

/**
 * UI yönü B ("Kontrol") paleti: mavi vurgu, yeni/uyarı durumları için turuncu (mavi/turuncu, renk körlüğünde de ayrışır).
 * Marka tutarlılığı için dinamik renk (Material You) kullanılmaz.
 */
private val Light = lightColorScheme(
    primary = Color(0xFF1D4ED8), onPrimary = Color.White, primaryContainer = Color(0xFFDBEAFE), onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = Color(0xFF4B5563), tertiary = Color(0xFF065F46), tertiaryContainer = Color(0xFFD1FAE5),
    background = Color(0xFFF3F5F9), onBackground = Color(0xFF0B1220), surface = Color(0xFFFFFFFF), onSurface = Color(0xFF0B1220),
    surfaceVariant = Color(0xFFE7ECF3), onSurfaceVariant = Color(0xFF4B5563), outline = Color(0xFFD7DCE5),
    error = Color(0xFF991B1B), errorContainer = Color(0xFFFDECEA), onErrorContainer = Color(0xFF7A1A10),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF60A5FA), onPrimary = Color(0xFF0B1220), primaryContainer = Color(0xFF172554), onPrimaryContainer = Color(0xFFDBEAFE),
    secondary = Color(0xFFA3AEC2), tertiary = Color(0xFFA7F3D0), tertiaryContainer = Color(0xFF0C2E22),
    background = Color(0xFF0A0D14), onBackground = Color(0xFFF1F5F9), surface = Color(0xFF121826), onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF1A2232), onSurfaceVariant = Color(0xFFA3AEC2), outline = Color(0xFF263042),
    error = Color(0xFFFECACA), errorContainer = Color(0xFF3B1215), onErrorContainer = Color(0xFFFECACA),
)

/** Durum renkleri (Material şemasında karşılığı olmayanlar). */
data class StatusColors(val warn: Color, val warnContainer: Color, val ok: Color, val running: Color)
val LocalStatus = staticCompositionLocalOf { StatusColors(Color(0xFF9A3412), Color(0xFFFFEDD5), Color(0xFF065F46), Color(0xFF1E40AF)) }

@Composable
fun VideoFetcherTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val base = Typography()
    val type = base.copy(
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.Bold),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.Bold),
    )
    val status = if (dark) StatusColors(Color(0xFFFDBA74), Color(0xFF431407), Color(0xFFA7F3D0), Color(0xFF93C5FD))
    else StatusColors(Color(0xFF9A3412), Color(0xFFFFEDD5), Color(0xFF065F46), Color(0xFF1E40AF))
    androidx.compose.runtime.CompositionLocalProvider(LocalStatus provides status) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, typography = type, content = content)
    }
}
