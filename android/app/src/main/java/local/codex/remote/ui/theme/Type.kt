package local.codex.remote.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import local.codex.remote.R

object CodexTypography {
    val displayTitle = type(size = 22f, line = 28, weight = FontWeight.SemiBold, spacing = -0.3f)
    val screenTitle = type(size = 17f, line = 22, weight = FontWeight.SemiBold, spacing = -0.2f)
    val sectionLabel = type(size = 12f, line = 16, weight = FontWeight.SemiBold, spacing = 0.4f)
    val bodyChat = type(size = 15.5f, line = 24)
    val bodyDefault = type(size = 14.5f, line = 21)
    val captionMeta = type(size = 12f, line = 16, weight = FontWeight.Medium, spacing = 0.1f)
    val codeBlockFallback = type(size = 12.5f, line = 19).copy(fontFamily = FontFamily.Monospace)
    val codeBlock = codeBlockFallback.copy(fontFamily = FontFamily(Font(R.font.jetbrains_mono_regular)))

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
    bodyLarge = CodexTypography.bodyChat,
    bodyMedium = CodexTypography.bodyDefault,
    bodySmall = CodexTypography.captionMeta,
    labelLarge = CodexTypography.bodyDefault.copy(fontWeight = FontWeight.Medium),
    labelMedium = CodexTypography.captionMeta,
    labelSmall = CodexTypography.captionMeta,
)
