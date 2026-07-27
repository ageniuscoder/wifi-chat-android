package com.wifichat.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

val Accent = Color(0xFF8B5CF6)
val AccentHover = Color(0xFF7C3AED)
val AccentLight = Color(0xFFA78BFA)
val DarkBg = Color(0xFF0F0F17)
val DarkSurface = Color(0xFF16161F)
val DarkCard = Color(0xFF1E1E2A)
val DarkBorder = Color(0xFF2A2A3D)
val DarkElevated = Color(0xFF222233)
val LightBg = Color(0xFFF8F9FC)
val LightSurface = Color(0xFFFFFFFF)
val LightCard = Color(0xFFF3F4F8)
val LightBorder = Color(0xFFE2E4EA)
val Success = Color(0xFF10B981)
val SuccessLight = Color(0xFF34D399)
val Danger = Color(0xFFEF4444)
val Warning = Color(0xFFF59E0B)
val Info = Color(0xFF3B82F6)
val OwnMsgStart = Color(0xFF7C3AED)
val OwnMsgEnd = Color(0xFF6D28D9)

val AvatarColors = listOf(
    Color(0xFF8B5CF6), Color(0xFFF97316), Color(0xFF10B981),
    Color(0xFFF59E0B), Color(0xFF3B82F6), Color(0xFFEC4899),
    Color(0xFF06B6D4), Color(0xFFEF4444), Color(0xFF6366F1),
    Color(0xFF14B8A6), Color(0xFFE879F9), Color(0xFF22D3EE)
)

fun getUserColor(name: String): Color {
    var h = 0
    for (c in name) h = c.code + ((h shl 5) - h)
    return AvatarColors[kotlin.math.abs(h) % AvatarColors.size]
}

private val DarkColorScheme = darkColorScheme(
    primary = Accent,
    secondary = AccentHover,
    tertiary = AccentLight,
    background = DarkBg,
    surface = DarkSurface,
    surfaceVariant = DarkCard,
    outline = DarkBorder,
    outlineVariant = DarkBorder.copy(alpha = 0.5f),
    onPrimary = Color.White,
    onBackground = Color(0xFFE8E8F0),
    onSurface = Color(0xFFE8E8F0),
    onSurfaceVariant = Color(0xFF9394A5),
    error = Danger,
    primaryContainer = Accent.copy(alpha = 0.12f),
    secondaryContainer = DarkElevated,
)

private val LightColorScheme = lightColorScheme(
    primary = Accent,
    secondary = AccentHover,
    tertiary = AccentLight,
    background = LightBg,
    surface = LightSurface,
    surfaceVariant = LightCard,
    outline = LightBorder,
    outlineVariant = LightBorder.copy(alpha = 0.5f),
    onPrimary = Color.White,
    onBackground = Color(0xFF111118),
    onSurface = Color(0xFF111118),
    onSurfaceVariant = Color(0xFF6B6D7B),
    error = Danger,
    primaryContainer = Accent.copy(alpha = 0.08f),
    secondaryContainer = LightCard,
)

@Composable
fun WiFiChatTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            window.statusBarColor = colorScheme.background.toArgb()
            window.navigationBarColor = colorScheme.background.toArgb()
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !darkTheme
        }
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
