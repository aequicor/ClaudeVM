package dev.claudevm.app.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * App theme. A small Material3 dark+light scheme that follows the OS setting.
 *
 * We only override the brand accents (a warm Claude-ish amber) and leave the rest of the Material3
 * tonal palette to the framework defaults so contrast/elevation stay correct in both modes.
 */

private val BrandAmber = Color(0xFFD97757)      // primary accent
private val BrandAmberDark = Color(0xFFC15F3C)

private val DarkColors = darkColorScheme(
    primary = BrandAmber,
    onPrimary = Color(0xFF1A1A1A),
    secondary = Color(0xFF8AB4F8),
)

private val LightColors = lightColorScheme(
    primary = BrandAmberDark,
    onPrimary = Color.White,
    secondary = Color(0xFF1A73E8),
)

@Composable
fun ClaudeVmTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) DarkColors else LightColors
    MaterialTheme(
        colorScheme = colors,
        typography = Typography(),
        content = content,
    )
}
