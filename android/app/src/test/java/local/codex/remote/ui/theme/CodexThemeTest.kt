package local.codex.remote.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexThemeTest {
    @Test
    fun palettesMatchTheDesignSpecification() {
        assertEquals(
            listOf(
                0x0E1014, 0x151820, 0x1C202A, 0x232836, 0x262B38, 0x363D4F, 0xF2F4F8, 0x9CA3B2,
                0x6B7280, 0x6E9BFF, 0x1A2742, 0x34D399, 0x60A5FA, 0xFBBF24, 0x2B2212, 0xF87171,
                0x2E1619, 0x0B0D11, 0x141820, 0x122B1E, 0x6EE7B7, 0x2F1519, 0xFCA5A5,
            ),
            rgb(ObsidianDark),
        )
        assertEquals(
            listOf(
                0xF8F7F4, 0xFFFFFF, 0xF1EFEA, 0xE8E5DE, 0xE6E3DC, 0xCFCBC2, 0x181B22, 0x5A6270,
                0x8A92A0, 0x2553B8, 0xEBF1FC, 0x15803D, 0x2563EB, 0xB45309, 0xFEF3C7, 0xDC2626,
                0xFEE2E2, 0xF4F3EF, 0xEAE8E1, 0xDCFCE7, 0x166534, 0xFEE2E2, 0x991B1B,
            ),
            rgb(WarmAlabaster),
        )
    }

    @Test
    fun activeTextAndItsSemanticSurfacesMeetAaContrast() {
        for ((dark, palette) in listOf(true to ObsidianDark, false to WarmAlabaster)) {
            val scheme = codexMaterialColors(dark)
            assertEquals(palette.accentPrimary, scheme.primary)
            assertEquals(palette.bgCanvas, scheme.background)
            listOf(
                scheme.onPrimary to scheme.primary,
                scheme.onPrimaryContainer to scheme.primaryContainer,
                scheme.onSurface to scheme.surface,
                scheme.onSurfaceVariant to scheme.surfaceVariant,
                scheme.onError to scheme.error,
                scheme.onErrorContainer to scheme.errorContainer,
                palette.textPrimary to palette.bgCanvas,
                palette.textSecondary to palette.surfaceHover,
                palette.textPrimary to palette.codeBg,
                palette.textSecondary to palette.codeHeaderBg,
                palette.statusOnline to palette.bgCanvas,
                palette.statusRunning to palette.bgCanvas,
                palette.statusPending to palette.statusPendingBg,
                palette.diffAddText to palette.diffAddBg,
                palette.diffDelText to palette.diffDelBg,
            ).forEach { (text, background) ->
                assertTrue("$text on $background", contrast(text, background) >= 4.5f)
            }
        }
    }

    @Test
    fun typographyAndGeometryMatchTheDesignScale() {
        with(CodexTypography) {
            assertTypography(displayTitle, 22f, 28, FontWeight.SemiBold, -0.3f)
            assertTypography(screenTitle, 17f, 22, FontWeight.SemiBold, -0.2f)
            assertTypography(sectionLabel, 12f, 16, FontWeight.SemiBold, 0.4f)
            assertTypography(baseChat, 15.5f, 24, FontWeight.Normal, 0f)
            assertTypography(baseBody, 14.5f, 21, FontWeight.Normal, 0f)
            assertTypography(captionMeta, 12f, 16, FontWeight.Medium, 0.1f)
            assertTypography(baseCode, 12.5f, 19, FontWeight.Normal, 0f)
            assertEquals(FontFamily.Monospace, codeBlockFallback.fontFamily)
        }
        with(CodexSpacing) {
            assertEquals(listOf(4.dp, 8.dp, 12.dp, 16.dp, 20.dp, 24.dp),
                listOf(grid, small, compact, pageHorizontal, comfortable, large))
        }
        with(CodexShapes) {
            assertEquals(listOf(6f, 12f, 16f, 16f, 24f, 28f, 999f),
                listOf(badge, card, field, bubble, composer, sheet, pill).map(::topRadius))
            val size = Size(100f, 100f)
            assertEquals(4f, userBubble.bottomEnd.toPx(size, Density(1f)))
            assertEquals(0f, sheet.bottomEnd.toPx(size, Density(1f)))
        }
    }

    @Test
    fun pureBlackPaletteAndAccentChoicesRemainReadable() {
        assertEquals(Color.Black, MidnightOled.bgCanvas)
        assertEquals(Color(0xFF0C0E12), MidnightOled.surfaceBase)
        assertEquals(Color(0xFF141820), MidnightOled.surfaceElevated)
        assertEquals(Color(0xFF07090C), MidnightOled.codeBg)
        for ((base, dark) in listOf(WarmAlabaster to false, ObsidianDark to true, MidnightOled to true)) {
            for (choice in local.codex.remote.data.local.AccentMode.entries) {
                val palette = base.withAccent(choice, dark)
                assertTrue(contrast(palette.accentPrimary, palette.surfaceBase) >= 4.5f)
            }
        }
    }

    private fun assertTypography(style: TextStyle, size: Float, line: Int, weight: FontWeight, spacing: Float) {
        assertEquals(size.sp, style.fontSize)
        assertEquals(line.sp, style.lineHeight)
        assertEquals(weight, style.fontWeight)
        assertEquals(spacing.sp, style.letterSpacing)
    }

    private fun topRadius(shape: RoundedCornerShape) = shape.topStart.toPx(Size(100f, 100f), Density(1f))

    private fun contrast(first: Color, second: Color): Float {
        val l1 = first.luminance()
        val l2 = second.luminance()
        return (maxOf(l1, l2) + 0.05f) / (minOf(l1, l2) + 0.05f)
    }

    private fun rgb(c: CodexColors) = listOf(
        c.bgCanvas, c.surfaceBase, c.surfaceElevated, c.surfaceHover, c.borderSubtle, c.borderStrong, c.textPrimary,
        c.textSecondary, c.textTertiary, c.accentPrimary, c.accentSoftBg, c.statusOnline, c.statusRunning,
        c.statusPending, c.statusPendingBg, c.statusDanger, c.statusDangerBg, c.codeBg, c.codeHeaderBg,
        c.diffAddBg, c.diffAddText, c.diffDelBg, c.diffDelText,
    ).map { it.toArgb() and 0xFFFFFF }
}
