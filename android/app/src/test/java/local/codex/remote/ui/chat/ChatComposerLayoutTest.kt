package local.codex.remote.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatComposerLayoutTest {
    @Test fun defaultTypeKeepsFiveLinesWithTheKeyboardClosedAndThreeWhileTyping() {
        assertEquals(5, composerLineLimit(25f, keyboardVisible = false, extraRows = false))
        assertEquals(3, composerLineLimit(25f, keyboardVisible = true, extraRows = false))
        assertEquals(2, composerLineLimit(25f, keyboardVisible = true, extraRows = true))
    }

    @Test fun largerTextProtectsTheConversationAndKeepsAtLeastOneEditableLine() {
        assertEquals(4, composerLineLimit(32.5f, keyboardVisible = false, extraRows = false))
        assertEquals(2, composerLineLimit(32.5f, keyboardVisible = true, extraRows = false))
        assertEquals(1, composerLineLimit(38f, keyboardVisible = true, extraRows = true))
        for (height in listOf(20f, 25f, 30f, 35f, 45f, 65f, 75f)) {
            val idle = composerLineLimit(height, false, false)
            val active = composerLineLimit(height, true, false)
            val stacked = composerLineLimit(height, true, true)
            assertTrue(stacked in 1..active && active <= idle)
        }
    }
}
