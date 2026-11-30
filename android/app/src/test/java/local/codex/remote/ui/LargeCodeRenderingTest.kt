package local.codex.remote.ui

import local.codex.remote.ui.components.CodeSyntax
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LargeCodeRenderingTest {
    @Test fun boundedHighlightingPreservesEveryLineAndItsText() {
        val syntax = CodeSyntax()
        assertTrue(syntax.update("val sample = 1", "kotlin").single().spans.isNotEmpty())
        val source = List(5_001) { "val sample$it = $it" }
        val large = syntax.update(source.joinToString("\n"), "kotlin")
        assertEquals(source, large.map { it.text })
        assertTrue(large.all { it.spans.isEmpty() })
        val oversizedLine = "val sample = \"" + "界".repeat(20_000) + "\""
        val line = syntax.update(oversizedLine, "kotlin").single()
        assertEquals(oversizedLine, line.text)
        assertTrue(line.spans.isEmpty())
    }
}
