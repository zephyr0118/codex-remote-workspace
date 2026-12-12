package local.codex.remote.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import local.codex.remote.R

internal data class ReadingOptions(val scale: Float = 1f, val codePoints: Float = 12.5f)
internal val LocalReadingOptions = staticCompositionLocalOf { ReadingOptions() }

object CodexTypography {
    val displayTitle = type(size = 22f, line = 28, weight = FontWeight.SemiBold, spacing = -0.3f)
    val screenTitle = type(size = 17f, line = 22, weight = FontWeight.SemiBold, spacing = -0.2f)
    val listTitle = type(size = 16f, line = 22, weight = FontWeight.SemiBold, spacing = -0.1f)
    val tabLabel = type(size = 14f, line = 20, weight = FontWeight.Medium)
    val preview = type(size = 14f, line = 20)
    val sectionLabel = type(size = 12f, line = 16, weight = FontWeight.SemiBold, spacing = 0.4f)
    internal val baseChat = type(size = 16f, line = 25)
    internal val baseBody = type(size = 14.5f, line = 21)
    val bodyChat: TextStyle
        @Composable get() = scaledReading(baseChat, LocalReadingOptions.current.scale)
    val bodyDefault: TextStyle
        @Composable get() = scaledReading(baseBody, LocalReadingOptions.current.scale)
    val captionMeta = type(size = 12f, line = 16, weight = FontWeight.Medium, spacing = 0.1f)
    val codeBlockFallback = type(size = 12.5f, line = 19).copy(fontFamily = FontFamily.Monospace)
    internal val baseCode = codeBlockFallback.copy(fontFamily = FontFamily(Font(R.font.jetbrains_mono_regular)))
    val codeBlock: TextStyle
        @Composable get() = scaledReading(baseCode, LocalReadingOptions.current.codePoints / 12.5f)

    private fun type(
        size: Float,
        line: Int,
        weight: FontWeight = FontWeight.Normal,
        spacing: Float = 0f,
    ): TextStyle = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = weight,
        fontSize = size.sp,
        lineHeight = line.sp,
        letterSpacing = spacing.sp,
    )
}

private fun scaledReading(style: TextStyle, scale: Float): TextStyle =
    if (scale == 1f) style else style.copy(fontSize = style.fontSize * scale, lineHeight = style.lineHeight * scale)

internal val CodexMaterialTypography = Typography(
    displayLarge = CodexTypography.displayTitle,
    displayMedium = CodexTypography.displayTitle,
    displaySmall = CodexTypography.displayTitle,
    headlineLarge = CodexTypography.displayTitle,
    headlineMedium = CodexTypography.displayTitle,
    headlineSmall = CodexTypography.displayTitle,
    titleLarge = CodexTypography.screenTitle,
    titleMedium = CodexTypography.screenTitle,
    titleSmall = CodexTypography.sectionLabel,
    bodyLarge = CodexTypography.baseChat,
    bodyMedium = CodexTypography.baseBody,
    bodySmall = CodexTypography.captionMeta,
    labelLarge = CodexTypography.baseBody.copy(fontWeight = FontWeight.Medium),
    labelMedium = CodexTypography.captionMeta,
    labelSmall = CodexTypography.captionMeta,
)
