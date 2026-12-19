package local.codex.remote

import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import local.codex.remote.ui.chat.ChatRowProjector
import local.codex.remote.ui.chat.indexChatRows
import local.codex.remote.ui.chat.ConversationEntryProjector
import local.codex.remote.ui.chat.ConversationListItem
import local.codex.remote.ui.chat.ConversationListProjector
import local.codex.remote.ui.chat.PreparedReply
import local.codex.remote.ui.chat.conversationEntries
import local.codex.remote.ui.chat.conversationListItems
import local.codex.remote.ui.components.StreamingMarkdownDocument
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConversationProjectionBenchmark {
    @Test fun growingReplyWithFiveThousandHistoryRows() {
        assumeTrue(Build.HARDWARE == "ranchu" &&
            InstrumentationRegistry.getArguments().getString("conversationProjectionBenchmark") == "true")

        val timeline = Timeline()
        val body = "历史在重连后保留。**中文**、Latin  words、标点与换行应与桌面输出一致。\n".repeat(12)
        val history = (5_000 downTo 1).map { index ->
            Json.of("turnId", "history-$index", "completedAtMs", index * 3_000L,
                "item", Json.of("id", "reply-$index", "type", "agentMessage", "text", "$index $body"))
        }
        timeline.mergeEntries(history, "", timeline.revision())
        val entries = ConversationEntryProjector()
        val items = ConversationListProjector()
        val markdown = StreamingMarkdownDocument()
        val turn = "live-turn"
        val reply = "live-reply"
        val baseline = mutableListOf<Long>()
        val candidate = mutableListOf<Long>()
        val indexer = ChatRowProjector()
        val oldIndex = mutableListOf<Long>()
        val newIndex = mutableListOf<Long>()
        timeline.acceptDelta("item/agentMessage/delta", turn, reply,
            ("### 已输出标题\n\n这一节来自当前流式回复。\n\n- 已完成的第一项\n- 第二项  保留空格\n\n").repeat(240), 0)
        repeat(70) { index ->
            timeline.acceptDelta("item/agentMessage/delta", turn, reply,
                "### 当前第 $index 节\n\n这里的追加文本。\n\n", 0)
            val rows = timeline.view().rows()
            assertEquals(5_001, rows.size)
            val a = SystemClock.elapsedRealtimeNanos()
            val fullIndex = indexChatRows(rows, turn, null)
            val b = SystemClock.elapsedRealtimeNanos()
            val incremental = indexer.update(rows, turn, null)
            val end = SystemClock.elapsedRealtimeNanos()
            assertEquals(fullIndex.replyMark, incremental.replyMark)
            assertEquals(fullIndex.runningReplies, incremental.runningReplies)
            assertEquals(fullIndex.latestReply, incremental.latestReply)
            if (index >= 10) {
                oldIndex.add(b - a)
                newIndex.add(end - b)
            }
            val raw = rows.last().text()
            val docs = mapOf(reply to PreparedReply(raw, markdown.update(raw)))
            fun measure(
                samples: MutableList<Long>,
                project: () -> List<ConversationListItem>,
            ): List<ConversationListItem> {
                val started = SystemClock.elapsedRealtimeNanos()
                val projected = project()
                val elapsed = SystemClock.elapsedRealtimeNanos() - started
                if (index >= 10) samples.add(elapsed)
                return projected
            }
            val full = { measure(baseline) { conversationListItems(conversationEntries(rows), turn, docs) } }
            val reuse = { measure(candidate) { items.update(entries.update(rows, turn), turn, docs) } }
            if (index % 2 == 0) assertEquals(full(), reuse()) else assertEquals(reuse(), full())
        }
        Log.i("ConversationBench", "index-old=" + oldIndex.joinToString(","))
        Log.i("ConversationBench", "index-new=" + newIndex.joinToString(","))
        Log.i("ConversationBench", "full-ns=${baseline.joinToString(",")}")
        Log.i("ConversationBench", "reuse-ns=${candidate.joinToString(",")}")
    }
}
