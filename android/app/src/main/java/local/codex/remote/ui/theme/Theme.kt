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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

object CodexTheme {
    val colors: CodexColors
        @Composable get() = LocalCodexColors.current
}

internal fun codexMaterialColors(darkTheme: Boolean): ColorScheme {
    val (colors, inverse) = if (darkTheme) ObsidianDark to WarmAlabaster else WarmAlabaster to ObsidianDark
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

private val darkMaterialColors = codexMaterialColors(true)
private val lightMaterialColors = codexMaterialColors(false)

@Composable
fun CodexRemoteTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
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

    val colors = if (darkTheme) ObsidianDark else WarmAlabaster
    CompositionLocalProvider(LocalCodexColors provides colors) {
        MaterialTheme(
            colorScheme = if (darkTheme) darkMaterialColors else lightMaterialColors,
            typography = CodexMaterialTypography,
            shapes = CodexMaterialShapes,
            content = { CompositionLocalProvider(LocalContentColor provides colors.textPrimary, content = content) },
        )
    }
}
