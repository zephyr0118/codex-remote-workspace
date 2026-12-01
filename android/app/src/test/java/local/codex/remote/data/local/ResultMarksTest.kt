package local.codex.remote.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResultMarksTest {
    @Test fun unreadAndSeenSurviveReloadWithoutReopeningAReplayedTurn() {
        val first = ResultMarks()
        assertTrue(first.finish("thread", "turn-a"))
        val saved = ResultMarks(first.encode())
        assertEquals(mapOf("thread" to "turn-a"), saved.unread())
        assertTrue(saved.markSeen("thread", "turn-a"))

        val restored = ResultMarks(saved.encode())
        assertFalse(restored.finish("thread", "turn-a"))
        assertEquals(emptyMap<String, String>(), restored.unread())
        assertTrue(restored.finish("thread", "turn-b"))
        assertFalse(restored.markSeen("thread", "turn-a"))
        assertEquals(mapOf("thread" to "turn-b"), restored.unread())
    }

    @Test fun unreadRemainsBoundedAndNextResultSurvivesAnUnreadableCache() {
        val marks = ResultMarks("corrupt")
        repeat(401) { index -> marks.finish("thread-$index", "turn-$index") }
        assertEquals(400, marks.unread().size)
        assertFalse(marks.unread().containsKey("thread-0"))
        assertEquals("turn-400", ResultMarks(marks.encode()).unread()["thread-400"])
    }
}
