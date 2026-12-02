package local.codex.remote.ui.chat

import local.codex.remote.Timeline
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ChatExportTest {
    @Test fun exportIdentifiesIncompleteHistoryAndRows() {
        val reply = Timeline.RenderRow("reply", "turn", "agentMessage", "", "可见内容", "", "completed",
            true, true, true, true, 0L, 0L, emptyList(), emptyList(), false, "", null, emptyList(),
            listOf(Timeline.MessageMedia("image", "截图.png", "")), "")
        val export = markdownExport(ExportSource("测试", listOf(reply), "", true, desktop = "电脑 A",
            exportedAt = Instant.EPOCH), withCommands = false, withDiff = false)
        for (label in listOf("电脑 A", "1970-01-01T00:00:00Z", "部分会话记录", "可见内容", "已截断", "尚未加载", "截图.png")) {
            assertTrue(label, label in export)
        }
        assertFalse("完整会话" in export)
    }
}
