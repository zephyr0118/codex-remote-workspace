package local.codex.remote.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp
import local.codex.remote.ui.theme.CodexTheme

/** A terminal and its mobile companion. Decorative, with no embedded text. */
@Composable
internal fun DeviceLinkIllustration() {
    val colors = CodexTheme.colors
    Canvas(Modifier.size(184.dp, 120.dp)) {
        scale(size.width / 184f, pivot = Offset.Zero) {
            val ink = colors.textPrimary
            val accent = colors.accentPrimary
            val paper = colors.surfaceBase
            val soft = colors.accentSoftBg
            drawCircle(soft, 57f, Offset(92f, 60f))
            drawCircle(soft, 5f, Offset(20f, 41f))
            drawCircle(soft, 3f, Offset(166f, 66f))
            drawRoundRect(ink, Offset(32f, 25f), Size(106f, 69f), CornerRadius(9f))
            drawRoundRect(paper, Offset(35f, 28f), Size(100f, 63f), CornerRadius(6f))
            for (i in 0..2) drawCircle(if (i == 0) accent else colors.borderStrong, 2f, Offset(44f + i * 7f, 36f))
            drawLine(ink, Offset(25f, 98f), Offset(143f, 98f), 4f, StrokeCap.Round)
            drawLine(accent, Offset(51f, 52f), Offset(58f, 59f), 3f, StrokeCap.Round)
            drawLine(accent, Offset(58f, 59f), Offset(51f, 66f), 3f, StrokeCap.Round)
            drawLine(accent, Offset(65f, 66f), Offset(76f, 66f), 3f, StrokeCap.Round)
            drawRoundRect(paper, Offset(110f, 44f), Size(42f, 65f), CornerRadius(10f), style = Stroke(6f))
            drawRoundRect(accent, Offset(110f, 44f), Size(42f, 65f), CornerRadius(10f))
            drawLine(paper, Offset(126f, 51f), Offset(136f, 51f), 2f, StrokeCap.Round)
            drawLine(paper, Offset(122f, 76f), Offset(128f, 82f), 3f, StrokeCap.Round)
            drawLine(paper, Offset(128f, 82f), Offset(140f, 70f), 3f, StrokeCap.Round)
            for (r in listOf(9f, 16f)) drawArc(accent, 274f, 72f, false, Offset(145f - r, 38f - r),
                Size(r * 2, r * 2), style = Stroke(2.5f, cap = StrokeCap.Round))
        }
    }
}
