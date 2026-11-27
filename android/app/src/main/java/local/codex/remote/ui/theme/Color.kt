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
    bgCanvas = Color(0xFF0E1014),
    surfaceBase = Color(0xFF151820),
    surfaceElevated = Color(0xFF1C202A),
    surfaceHover = Color(0xFF232836),
    borderSubtle = Color(0xFF262B38),
    borderStrong = Color(0xFF363D4F),
    textPrimary = Color(0xFFF2F4F8),
    textSecondary = Color(0xFF9CA3B2),
    textTertiary = Color(0xFF6B7280),
    accentPrimary = Color(0xFF6E9BFF),
    accentSoftBg = Color(0xFF1A2742),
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
    bgCanvas = Color(0xFFF8F7F4),
    surfaceBase = Color(0xFFFFFFFF),
    surfaceElevated = Color(0xFFF1EFEA),
    surfaceHover = Color(0xFFE8E5DE),
    borderSubtle = Color(0xFFE6E3DC),
    borderStrong = Color(0xFFCFCBC2),
    textPrimary = Color(0xFF181B22),
    textSecondary = Color(0xFF5A6270),
    textTertiary = Color(0xFF8A92A0),
    accentPrimary = Color(0xFF2553B8),
    accentSoftBg = Color(0xFFEBF1FC),
    statusOnline = Color(0xFF15803D),
    statusRunning = Color(0xFF2563EB),
    statusPending = Color(0xFFB45309),
    statusPendingBg = Color(0xFFFEF3C7),
    statusDanger = Color(0xFFDC2626),
    statusDangerBg = Color(0xFFFEE2E2),
    codeBg = Color(0xFFF4F3EF),
    codeHeaderBg = Color(0xFFEAE8E1),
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
