package com.goldcd.audiobookdrive.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.goldcd.audiobookdrive.model.ThemePreference

val AmberGoldLight = Color(0xFFD97706)
val AmberGoldDark = Color(0xFFF59E0B)

private val LightColors = lightColorScheme(
    primary = Color(0xFF1E3A5F),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD7E6FA),
    onPrimaryContainer = Color(0xFF0A1E36),
    secondary = Color(0xFFB45309),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFDE6C4),
    onSecondaryContainer = Color(0xFF3B1800),
    tertiary = Color(0xFF0F766E),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFCCFBF1),
    onTertiaryContainer = Color(0xFF042F2E),
    background = Color(0xFFFAF8F5),
    onBackground = Color(0xFF181C20),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF181C20),
    surfaceVariant = Color(0xFFEDEAE4),
    onSurfaceVariant = Color(0xFF44484E),
    outline = Color(0xFF75787E)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8CC0FF),
    onPrimary = Color(0xFF00315C),
    primaryContainer = Color(0xFF19487A),
    onPrimaryContainer = Color(0xFFD7E6FA),
    secondary = Color(0xFFFBBF24),
    onSecondary = Color(0xFF422006),
    secondaryContainer = Color(0xFF633B00),
    onSecondaryContainer = Color(0xFFFDE6C4),
    tertiary = Color(0xFF5EEAD4),
    onTertiary = Color(0xFF003731),
    tertiaryContainer = Color(0xFF115E59),
    onTertiaryContainer = Color(0xFFCCFBF1),
    background = Color(0xFF0E131A),
    onBackground = Color(0xFFE3E7ED),
    surface = Color(0xFF161D26),
    onSurface = Color(0xFFE3E7ED),
    surfaceVariant = Color(0xFF222B38),
    onSurfaceVariant = Color(0xFFC1C7D0),
    outline = Color(0xFF8B929C)
)

@Composable
fun AudiobookDriveTheme(
    themePreference: ThemePreference = ThemePreference.SYSTEM,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themePreference) {
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
        ThemePreference.LIGHT -> false
        ThemePreference.DARK -> true
    }

    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        typography = Typography,
        content = content
    )
}
