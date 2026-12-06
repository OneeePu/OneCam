package com.onecam.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Accent = Color(0xFFE8C15A)
private val OnAccent = Color(0xFF1A1708)
private val SurfaceDark = Color(0xFF121212)
private val SurfaceDarkHigh = Color(0xFF1E1E1E)

private val DarkColors = darkColorScheme(
    primary = Accent,
    onPrimary = OnAccent,
    secondary = Accent,
    onSecondary = OnAccent,
    background = Color.Black,
    onBackground = Color(0xFFEDEDED),
    surface = SurfaceDark,
    onSurface = Color(0xFFEDEDED),
    surfaceVariant = SurfaceDarkHigh,
    onSurfaceVariant = Color(0xFFBDBDBD),
    error = Color(0xFFCF6679),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF7A5C00),
    onPrimary = Color.White,
    secondary = Accent,
    onSecondary = OnAccent,
    background = Color(0xFFFAFAFA),
    onBackground = Color(0xFF1A1A1A),
)

@Composable
fun OneCamTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
