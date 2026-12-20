package local.codex.remote.ui.components

import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import ru.wertik.orcex.font.stix2.StixTwoMath
import ru.wertik.orcex.layout.MathLayout
import ru.wertik.orcex.render.android.AndroidLatexEngine
import ru.wertik.orcex.render.android.CanvasMathRenderer

private val typesetter = Dispatchers.Default.limitedParallelism(2)
@Volatile private var mathFont: Typeface? = null

private class Equation(val font: Typeface, val layout: MathLayout, val padding: Float) {
    val width = layout.width + padding * 2
    val height = layout.height + padding * 2
}

@Composable
private fun rememberEquation(math: MarkdownMath, size: TextUnit): Result<Equation>? = key(math.tex, size) {
    val context = LocalContext.current.applicationContext
    val px = with(LocalDensity.current) { size.toPx() }
    val result by produceState<Result<Equation>?>(null, px) {
        value = withContext(typesetter) {
            try {
                val input = requireNotNull(math.layoutInput())
                val font = mathFont ?: StixTwoMath.load(context).also { mathFont = it }
                val layout = AndroidLatexEngine(font).layout(input, px)
                require(layout.width in 0.1f..30000f && layout.height in 0.1f..4000f)
                Result.success(Equation(font, layout, px * .13f))
            } catch (e: RuntimeException) {
                Result.failure(e)
            }
        }
    }
    result
}

@Composable
private fun Equation.Draw(math: MarkdownMath, color: Color) {
    val renderer = remember(font, color) { CanvasMathRenderer(font, color.toArgb()) }
    val density = LocalDensity.current
    val dimensions = with(density) { Modifier.size(width.toDp(), height.toDp()) }
    val scroll = key(math.source) { rememberScrollState() }
    Box(Modifier.drawWithContent {
        drawContent()
        if (scroll.maxValue in 1 until Int.MAX_VALUE) {
            val scale = size.width / (size.width + scroll.maxValue)
            val left = scroll.value * scale
            val bottom = size.height - 1.dp.toPx()
            drawLine(color.copy(alpha = .32f), Offset(left, bottom),
                Offset(left + size.width * scale, bottom), 1.5.dp.toPx())
        }
    }.horizontalScroll(scroll)) {
        Canvas(dimensions.semantics { contentDescription = "公式 " + math.tex }) {
            renderer.draw(drawContext.canvas.nativeCanvas, layout, padding, padding)
        }
    }
}

@Composable
internal fun DisplayMath(math: MarkdownMath) {
    val style = CodexTypography.bodyChat
    val color = CodexTheme.colors.textPrimary
    val result = rememberEquation(math, style.fontSize * 1.25f)
    Box(Modifier.fillMaxWidth().padding(vertical = 3.dp), contentAlignment = Alignment.Center) {
        when {
            result == null -> Spacer(Modifier.height(with(LocalDensity.current) { style.lineHeight.toDp() }))
            result.isFailure -> Text(math.source, style = style, color = color)
            else -> result.getOrThrow().Draw(math, color)
        }
    }
}

internal fun List<MarkdownInline>.equations(): Set<MarkdownMath> = buildSet {
    fun visit(tokens: List<MarkdownInline>) {
        for (token in tokens) when (token) {
            is MarkdownMath -> add(token)
            is MarkdownInline.Emphasis -> visit(token.content)
            else -> Unit
        }
    }
    visit(this@equations)
}

@Composable
internal fun inlineEquations(
    math: Set<MarkdownMath>,
    size: TextUnit,
    color: Color,
    maxWidth: Dp,
): Map<String, InlineTextContent> {
    val density = LocalDensity.current
    if (maxWidth <= 0.dp) return emptyMap()
    val content = mutableMapOf<String, InlineTextContent>()
    // Bound the number of simultaneous layout jobs in a single pathological paragraph.
    for (token in math.take(64)) {
        val equation = rememberEquation(token, size * 1.08f)?.getOrNull() ?: continue
        val placeholder = with(density) {
            Placeholder(minOf(equation.width.toDp(), maxWidth).toSp(), equation.height.toSp(),
                PlaceholderVerticalAlign.TextCenter)
        }
        content[token.source] = InlineTextContent(placeholder) { equation.Draw(token, color) }
    }
    return content
}
