package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColorScheme = darkColorScheme(
    primary = TapMindCyan,
    onPrimary = TapMindNavy,
    primaryContainer = Color(0xFF003B34),
    onPrimaryContainer = TapMindCyan,
    secondary = TapMindIndigoSoft,
    onSecondary = TapMindNavy,
    secondaryContainer = Color(0xFF232859),
    onSecondaryContainer = Color(0xFFE0E7FF),
    tertiary = TapMindSuccessGreen,
    background = TapMindNavy,
    onBackground = Color(0xFFF1F5F9),
    surface = TapMindSurfaceDark,
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = TapMindSurfaceVariantDark,
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = TapMindCardBorderDark,
    error = TapMindErrorRose,
    onError = Color.White
)

private val LightColorScheme = lightColorScheme(
    primary = TapMindIndigo,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE0E7FF),
    onPrimaryContainer = Color(0xFF1E1B4B),
    secondary = TapMindCyanDark,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCFBF1),
    onSecondaryContainer = Color(0xFF042F2E),
    tertiary = TapMindSuccessGreen,
    background = TapMindLightBg,
    onBackground = Color(0xFF0F172A),
    surface = TapMindLightSurface,
    onSurface = Color(0xFF0F172A),
    surfaceVariant = TapMindLightSurfaceVariant,
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
    error = TapMindErrorRose,
    onError = Color.White
)

@Composable
fun MyApplicationTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        content = content
    )
}
