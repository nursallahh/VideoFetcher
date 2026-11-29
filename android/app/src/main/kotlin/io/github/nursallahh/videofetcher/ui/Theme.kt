package io.github.nursallahh.videofetcher.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Masaüstü paletinden: koyu lacivert zemin (#07090F), zümrüt "hazır" vurgusu (#10B981), gök mavisi bilgi (#38BDF8).
private val Light = lightColorScheme(
    primary = Color(0xFF0F766E), onPrimary = Color.White,
    secondary = Color(0xFF0369A1), tertiary = Color(0xFF047857),
    background = Color(0xFFF7F9FC), surface = Color(0xFFFFFFFF), surfaceVariant = Color(0xFFE7ECF3),
    error = Color(0xFFB42318),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF6EE7B7), onPrimary = Color(0xFF00382A),
    secondary = Color(0xFF7DD3FC), tertiary = Color(0xFF34D399),
    background = Color(0xFF07090F), surface = Color(0xFF0F131D), surfaceVariant = Color(0xFF1A2130),
    error = Color(0xFFFCA5A5),
)

@Composable
fun VideoFetcherTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> Dark
        else -> Light
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
