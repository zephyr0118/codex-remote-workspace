package local.codex.remote.ui.theme

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import local.codex.remote.data.local.AppearancePreferences
import local.codex.remote.data.local.ThemeMode

object CodexTheme {
    val colors: CodexColors
        @Composable get() = LocalCodexColors.current
}

internal fun codexMaterialColors(
    darkTheme: Boolean,
    colors: CodexColors = if (darkTheme) ObsidianDark else WarmAlabaster,
    inverse: CodexColors = if (darkTheme) WarmAlabaster else ObsidianDark,
): ColorScheme {
    val foregroundOnAccent = if (darkTheme) colors.bgCanvas else colors.surfaceBase
    val defaults = if (darkTheme) darkColorScheme() else lightColorScheme()
    return defaults.copy(
        primary = colors.accentPrimary,
        onPrimary = foregroundOnAccent,
        primaryContainer = colors.accentSoftBg,
        onPrimaryContainer = colors.textPrimary,
        inversePrimary = inverse.accentPrimary,
        secondary = colors.accentPrimary,
        onSecondary = foregroundOnAccent,
        secondaryContainer = colors.accentSoftBg,
        onSecondaryContainer = colors.textPrimary,
        tertiary = colors.textSecondary,
        onTertiary = foregroundOnAccent,
        tertiaryContainer = colors.surfaceElevated,
        onTertiaryContainer = colors.textPrimary,
        background = colors.bgCanvas,
        onBackground = colors.textPrimary,
        surface = colors.surfaceBase,
        onSurface = colors.textPrimary,
        surfaceVariant = colors.surfaceElevated,
        onSurfaceVariant = colors.textSecondary,
        surfaceTint = Color.Transparent,
        inverseSurface = inverse.surfaceBase,
        inverseOnSurface = inverse.textPrimary,
        error = colors.statusDanger,
        onError = foregroundOnAccent,
        errorContainer = colors.statusDangerBg,
        onErrorContainer = colors.diffDelText,
        outline = colors.borderStrong,
        outlineVariant = colors.borderSubtle,
        surfaceBright = colors.surfaceBase,
        surfaceDim = colors.bgCanvas,
        surfaceContainerLowest = colors.bgCanvas,
        surfaceContainerLow = colors.surfaceBase,
        surfaceContainer = colors.surfaceBase,
        surfaceContainerHigh = colors.surfaceElevated,
        surfaceContainerHighest = colors.surfaceHover,
    )
}

@Composable
fun CodexRemoteTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    appearance: AppearancePreferences = AppearancePreferences(),
    content: @Composable () -> Unit,
) {
    val view = LocalView.current
    val window = LocalActivity.current?.window
    if (window != null && !view.isInEditMode) {
        SideEffect {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    val colors = remember(darkTheme, appearance.theme, appearance.accent) {
        val base = when {
            appearance.theme == ThemeMode.OLED -> MidnightOled
            darkTheme -> ObsidianDark
            else -> WarmAlabaster
        }
        base.withAccent(appearance.accent, darkTheme)
    }
    val palette = remember(darkTheme, colors, appearance.accent) {
        val inverse = (if (darkTheme) WarmAlabaster else ObsidianDark).withAccent(appearance.accent, !darkTheme)
        codexMaterialColors(darkTheme, colors, inverse)
    }
    val reading = remember(appearance.reading, appearance.code) { ReadingOptions(appearance.reading.scale, appearance.code.points) }
    CompositionLocalProvider(LocalCodexColors provides colors, LocalReadingOptions provides reading) {
        MaterialTheme(
            colorScheme = palette,
            typography = CodexMaterialTypography.copy(bodyLarge = CodexTypography.bodyChat, bodyMedium = CodexTypography.bodyDefault),
            shapes = CodexMaterialShapes,
            content = { CompositionLocalProvider(LocalContentColor provides colors.textPrimary, content = content) },
        )
    }
}

@Composable
internal fun FullScreenDialogBars() {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    val lightBackground = CodexTheme.colors.bgCanvas.luminance() > .5f
    SideEffect {
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = lightBackground
        controller.isAppearanceLightNavigationBars = lightBackground
    }
}
