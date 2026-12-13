package local.codex.remote.ui.chat

import local.codex.remote.ConversationQuestions
import local.codex.remote.Timeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatRowIndexTest {
    private fun row(
        id: String,
        turn: String = "past",
        text: String = "正文",
        phase: String = "final_answer",
        settled: Boolean = true,
        fallback: Boolean = false,
        answers: List<ConversationQuestions.Reply> = emptyList(),
    ) = Timeline.RenderRow(
        id, turn, if (answers.isEmpty()) "agentMessage" else "userMessage", "", text, "", "",
        settled, false, false, false, 0L, 7L, emptyList(), answers, fallback, text, null, emptyList(), emptyList(), phase,
    )

    @Test fun readsEachRowOnceEvenWithoutAnUnreadTurn() {
        val old = row("old")
        val live = row("live", turn = "now", settled = false)
        val rows = object : AbstractList<Timeline.RenderRow>() {
            var reads = 0
            override val size = 4096
            override fun get(index: Int): Timeline.RenderRow {
                reads++
                return if (index == lastIndex) live else old
            }
        }
        val index = indexChatRows(rows, "now", null)
        assertEquals(rows.size, rows.reads)
        assertEquals(setOf("live"), index.runningReplies)
        assertTrue(index.hasActiveText)
        assertSame(live, index.latestReply)
        assertNull(index.resultReply)
    }

    @Test fun keepsLatestVisibleProgressSeparateFromFinalAndUnreadReplies() {
        val answer = ConversationQuestions.Reply("call_a", 3, "继续吗？", "稍后")
        val result = row("result")
        val latest = row("latest", turn = "later")
        val rows = listOf(
            result, row("directive", text = "::done{}"), row("fallback", fallback = true),
            row("answer", answers = listOf(answer)), latest,
            row("progress", turn = "now", phase = "commentary", text = "检查中", settled = false),
            row("hidden", turn = "now", text = "::done{}"),
        )
        val index = indexChatRows(rows, "now", "past")
        assertEquals(setOf(QuestionKey("call_a", 3, "继续吗？")), index.answers)
        assertEquals("progress:7:3", index.replyMark)
        assertEquals(setOf("progress"), index.runningReplies)
        assertSame(latest, index.latestReply)
        assertSame(result, index.resultReply)
    }

    @Test fun blankActiveTextAndInactiveTurnsDoNotEndThinking() {
        val rows = listOf(row("past"), row("blank", turn = "now", text = "  ", settled = false))
        assertFalse(indexChatRows(rows, "now", null).hasActiveText)
        assertFalse(indexChatRows(rows, "", null).hasActiveText)
        assertTrue(indexChatRows(rows, "", null).runningReplies.isEmpty())
    }
}
