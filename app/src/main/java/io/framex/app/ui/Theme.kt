package io.framex.app.ui

import android.content.SharedPreferences
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

enum class ThemeMode(val key: String) {
    SYSTEM("system"),
    LIGHT("light"),
    DARK("dark");

    fun next(): ThemeMode = when (this) {
        SYSTEM -> LIGHT
        LIGHT -> DARK
        DARK -> SYSTEM
    }

    companion object {
        fun fromKey(key: String?): ThemeMode = entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

class ThemePreferences(private val prefs: SharedPreferences) {
    fun load(): ThemeMode = ThemeMode.fromKey(prefs.getString(KEY_THEME, ThemeMode.SYSTEM.key))

    fun save(mode: ThemeMode) {
        prefs.edit().putString(KEY_THEME, mode.key).apply()
    }

    companion object {
        const val PREFS_NAME = "framex_prefs"
        private const val KEY_THEME = "theme_mode"
    }
}

@Immutable
data class FrameXColors(
    val isDark: Boolean,
    val canvas: Color,
    val hero: Color,
    val event: Color,
    val ink: Color,
    val inkMuted: Color,
    val onDark: Color,
    val onDarkMuted: Color,
    val card: Color,
    val hairline: Color,
    val controlBorder: Color,
    val chipSurface: Color,
    val primary: Color,
    val onPrimary: Color,
    val heroAccent: Color,
    val onHeroAccent: Color,
    val switchOffTrack: Color,
    val switchThumbOn: Color,
    val disabledContainer: Color,
    val disabledContent: Color,
    val disabledOutline: Color,
    val focusRing: Color,
)

val LightFrameXColors = FrameXColors(
    isDark = false,
    canvas = Color(0xFFF5F5F7),
    hero = Color(0xFF272729),
    event = Color(0xFF252527),
    ink = Color(0xFF1D1D1F),
    inkMuted = Color(0xFF6E6E73),
    onDark = Color(0xFFFFFFFF),
    onDarkMuted = Color(0xFFCCCCCC),
    card = Color(0xFFFFFFFF),
    hairline = Color(0xFFE0E0E0),
    controlBorder = Color(0xFF86868B),
    chipSurface = Color(0xFFFFFFFF),
    primary = Color(0xFF0066CC),
    onPrimary = Color(0xFFFFFFFF),
    heroAccent = Color(0xFF2997FF),
    onHeroAccent = Color(0xFF000000),
    switchOffTrack = Color(0xFF86868B),
    switchThumbOn = Color(0xFFFFFFFF),
    disabledContainer = Color(0xFF3A3A3C),
    disabledContent = Color(0xFFCCCCCC),
    disabledOutline = Color(0xFF8E8E93),
    focusRing = Color(0xFF0071E3),
)

val DarkFrameXColors = FrameXColors(
    isDark = true,
    canvas = Color(0xFF000000),
    hero = Color(0xFF2A2A2C),
    event = Color(0xFF272729),
    ink = Color(0xFFFFFFFF),
    inkMuted = Color(0xFFA1A1A6),
    onDark = Color(0xFFFFFFFF),
    onDarkMuted = Color(0xFFCCCCCC),
    card = Color(0xFF1D1D1F),
    hairline = Color(0xFF3A3A3C),
    controlBorder = Color(0xFF8E8E93),
    chipSurface = Color(0xFF1D1D1F),
    primary = Color(0xFF2997FF),
    onPrimary = Color(0xFF000000),
    heroAccent = Color(0xFF2997FF),
    onHeroAccent = Color(0xFF000000),
    switchOffTrack = Color(0xFF8E8E93),
    switchThumbOn = Color(0xFF000000),
    disabledContainer = Color(0xFF3A3A3C),
    disabledContent = Color(0xFFCCCCCC),
    disabledOutline = Color(0xFF8E8E93),
    focusRing = Color(0xFF2997FF),
)

val LocalFrameXColors = staticCompositionLocalOf { LightFrameXColors }

@Composable
fun FrameXTheme(themeMode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colors = if (dark) DarkFrameXColors else LightFrameXColors
    val scheme = if (dark) {
        darkColorScheme(
            primary = colors.primary,
            onPrimary = colors.onPrimary,
            background = colors.canvas,
            onBackground = colors.ink,
            surface = colors.canvas,
            onSurface = colors.ink,
        )
    } else {
        lightColorScheme(
            primary = colors.primary,
            onPrimary = colors.onPrimary,
            background = colors.canvas,
            onBackground = colors.ink,
            surface = colors.canvas,
            onSurface = colors.ink,
        )
    }
    CompositionLocalProvider(LocalFrameXColors provides colors) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
