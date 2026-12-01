package local.codex.remote.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import local.codex.remote.data.local.AccentMode

@Immutable
data class CodexColors(
    val bgCanvas: Color,
    val surfaceBase: Color,
    val surfaceElevated: Color,
    val surfaceHover: Color,
    val borderSubtle: Color,
    val borderStrong: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accentPrimary: Color,
    val accentSoftBg: Color,
    val statusOnline: Color,
    val statusRunning: Color,
    val statusPending: Color,
    val statusPendingBg: Color,
    val statusDanger: Color,
    val statusDangerBg: Color,
    val codeBg: Color,
    val codeHeaderBg: Color,
    val diffAddBg: Color,
    val diffAddText: Color,
    val diffDelBg: Color,
    val diffDelText: Color,
)

internal val ObsidianDark = CodexColors(
    bgCanvas = Color(0xFF0D0F13),
    surfaceBase = Color(0xFF14171F),
    surfaceElevated = Color(0xFF1C202B),
    surfaceHover = Color(0xFF242938),
    borderSubtle = Color(0xFF262C3A),
    borderStrong = Color(0xFF384054),
    textPrimary = Color(0xFFF3F5F9),
    textSecondary = Color(0xFFA6AEBF),
    textTertiary = Color(0xFF6B7385),
    accentPrimary = Color(0xFF7CA7FF),
    accentSoftBg = Color(0xFF192642),
    statusOnline = Color(0xFF34D399),
    statusRunning = Color(0xFF60A5FA),
    statusPending = Color(0xFFFBBF24),
    statusPendingBg = Color(0xFF2B2212),
    statusDanger = Color(0xFFF87171),
    statusDangerBg = Color(0xFF2E1619),
    codeBg = Color(0xFF0B0D11),
    codeHeaderBg = Color(0xFF141820),
    diffAddBg = Color(0xFF122B1E),
    diffAddText = Color(0xFF6EE7B7),
    diffDelBg = Color(0xFF2F1519),
    diffDelText = Color(0xFFFCA5A5),
)

internal val WarmAlabaster = CodexColors(
    bgCanvas = Color(0xFFF7F8FA),
    surfaceBase = Color(0xFFFFFFFF),
    surfaceElevated = Color(0xFFF0F2F6),
    surfaceHover = Color(0xFFE5E9F0),
    borderSubtle = Color(0xFFE5E8EF),
    borderStrong = Color(0xFFCBD2DF),
    textPrimary = Color(0xFF111827),
    textSecondary = Color(0xFF465060),
    textTertiary = Color(0xFF8892A2),
    accentPrimary = Color(0xFF1A56DB),
    accentSoftBg = Color(0xFFEFF4FF),
    statusOnline = Color(0xFF15803D),
    statusRunning = Color(0xFF2563EB),
    statusPending = Color(0xFFB45309),
    statusPendingBg = Color(0xFFFEF3C7),
    statusDanger = Color(0xFFDC2626),
    statusDangerBg = Color(0xFFFEE2E2),
    codeBg = Color(0xFFF3F5F8),
    codeHeaderBg = Color(0xFFE9EDF3),
    diffAddBg = Color(0xFFDCFCE7),
    diffAddText = Color(0xFF166534),
    diffDelBg = Color(0xFFFEE2E2),
    diffDelText = Color(0xFF991B1B),
)

internal val MidnightOled = ObsidianDark.copy(
    bgCanvas = Color(0xFF000000),
    surfaceBase = Color(0xFF0C0E12),
    surfaceElevated = Color(0xFF141820),
    surfaceHover = Color(0xFF1D2230),
    codeBg = Color(0xFF07090C),
    codeHeaderBg = Color(0xFF10131A),
)

internal fun CodexColors.withAccent(accent: AccentMode, dark: Boolean): CodexColors {
    val (primary, soft) = when (accent) {
        AccentMode.COBALT -> return this
        AccentMode.EMERALD -> if (dark) 0xFF52DBA5 to 0xFF122F26 else 0xFF08774E to 0xFFE2F6EC
        AccentMode.INDIGO -> if (dark) 0xFFB2A3FF to 0xFF282145 else 0xFF5643AE to 0xFFF0EBFC
        AccentMode.AMBER -> if (dark) 0xFFFFC56E to 0xFF362617 else 0xFF925407 to 0xFFFBF0DB
    }
    return copy(accentPrimary = Color(primary), accentSoftBg = Color(soft))
}

val LocalCodexColors = staticCompositionLocalOf { WarmAlabaster }
