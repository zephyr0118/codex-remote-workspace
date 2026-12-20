package local.codex.remote.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.wertik.orcex.core.LatexParser

class MarkdownMathTest {
    private fun parse(source: String) = StreamingMarkdownDocument().update(source)

    @Test fun capacityExamplesReachTheStrictMathParserIntact() {
        val sample = """
            \[ 4932\div2=2466\ \mathrm{mAh} \]
            \[ SOH=\frac{4932}{5400}\times100\% \]
            [ 5400-4932=468\ \mathrm{mAh} ]
            $$\frac{468}{5400}\times100\%=8.67\%$$
            \[ SOH=\frac{4932}{5260}\times100\% \]
        """.trimIndent()
        val formulas = parse(sample).filterIsInstance<MarkdownMath>()
        assertEquals(sample.lines(), formulas.map { it.source })
        formulas.forEach { LatexParser().parse(requireNotNull(it.layoutInput())) }
    }

    @Test fun streamedMultilineMathAndFollowingMarkdownMatchOneShot() {
        val source = """
            计算过程
            \[
            \frac{x_1}{y}
            - 2
            \]
            以及
            $$
            \begin{aligned}
            a &= b \\
            c &= d
            \end{aligned}
            $$
            **完成**
        """.trimIndent()
        val blocks = parse(source)
        assertEquals(2, blocks.filterIsInstance<MarkdownMath>().size)
        val stream = StreamingMarkdownDocument()
        for (i in source.indices) stream.update(source.take(i))
        assertEquals(blocks, stream.update(source))
        assertEquals(parse("重写"), stream.update("重写"))
    }

    @Test fun mixedTextLeavesCodeMoneyLinksPathsAndEscapedDollarsAlone() {
        val tokens = inlineMarkdown("""公式 \(x_1\)，${'$'}x^2$。价格 $5 和 $10，\$3，`\(\div\)` [文档](https://example.org/)""")
        assertEquals(listOf("x_1", "x^2"), tokens.filterIsInstance<MarkdownMath>().map { it.tex })
        assertEquals(1, tokens.filterIsInstance<MarkdownInline.Link>().size)
        assertEquals(1, tokens.filterIsInstance<MarkdownInline.Code>().size)
        for (text in listOf("[ 不是公式 ]", "[1]", "C:\\dev\\a.kt", "\$HOME \$PATH", "\\(unfinished", "$$")) {
            assertTrue(inlineMarkdown(text).none { it is MarkdownMath })
        }
        assertTrue(inlineMarkdown("\\(a\\)", literal = true).none { it is MarkdownMath })
        assertTrue(parse("```tex\n\\[a\\]\n```").single() is MarkdownBlock.Code)
    }

    @Test fun pipesInsideMathDoNotSplitTableCellsOrChangeCopiedSource() {
        val table = parse("| 项 | 值 |\n|---|---|\n| A | \\(|x|\\) |").single() as MarkdownBlock.Table
        assertEquals("项\t值\nA\t\\(|x|\\)", table.asTsv())
    }

    @Test fun noFalseMathForNormalBracketsOrDollars() {
        assertEquals(listOf(MarkdownBlock.Paragraph("说明\n[ 待确认 ]")), parse("说明\n[ 待确认 ]"))
        assertEquals(listOf(MarkdownInline.Plain("价格 $5 或 $10")), inlineMarkdown("价格 $5 或 $10"))
        assertEquals(listOf(MarkdownInline.Plain("$" + "x$")), inlineMarkdown("\\\$x\\\$"))
        assertEquals("a_b", (inlineMarkdown("**\\(a_b\\)**").single() as MarkdownInline.Emphasis)
            .content.filterIsInstance<MarkdownMath>().single().tex)
    }

    @Test fun excessiveOrDamagedInputHasNoLayout() {
        for (value in listOf("x".repeat(4097), "{".repeat(80) + "}".repeat(80), "\\sqrt".repeat(250), "\\frac{1}{2")) {
            assertNull(MarkdownMath(value, value).layoutInput())
        }
    }
}
