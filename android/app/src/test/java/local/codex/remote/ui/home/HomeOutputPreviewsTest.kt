package local.codex.remote.ui.home

import local.codex.remote.Json
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.data.remote.remoteEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeOutputPreviewsTest {
    private val previews = HomeOutputPreviews()
    private val running = ThreadUiState("one", "任务", status = "active", preview = "旧摘要")

    @Test fun onlyAssistantOutputChangesTheRunningPreview() {
        assertEquals("", previews.preview(running))
        val command = Json.of("id", "command", "type", "commandExecution",
            "command", "C:\\Program Files\\WindowsApps\\CodexRuntime\\codex.exe")
        assertNull(previews.observe(remoteEvent("item/started", "epoch", 1, Json.of("threadId", "one", "item", command))))
        assertNull(previews.observe(delta("item/commandExecution/outputDelta", "one", "运行命令参数")))
        assertNull(previews.observe(remoteEvent("item/completed", "epoch", 2,
            Json.of("threadId", "one", "item", Json.of("type", "userMessage")))))
        assertEquals("", previews.preview(running))

        assertEquals("one" to "正在检查", previews.observe(delta("item/agentMessage/delta", "one", "正在检查")))
        assertEquals("one" to "正在检查 结果", previews.observe(delta("item/agentMessage/delta", "one", "\n结果")))
        assertNull(previews.observe(delta("item/fileChange/outputDelta", "one", "diff --git ...")))
        assertEquals("正在检查 结果", previews.preview(running))
    }

    @Test fun finalTextReplacesTheDraftAndANewTurnClearsOnlyItsOwnPreview() {
        previews.observe(delta("item/agentMessage/delta", "one", "草稿"))
        previews.observe(delta("item/agentMessage/delta", "two", "另一个会话的输出"))
        val completion = remoteEvent("item/completed", "epoch", 3, Json.of("threadId", "one", "turnId", "turn",
            "item", Json.of("type", "agentMessage", "id", "item", "text", "检查完毕。")))
        assertEquals("one" to "检查完毕。", previews.observe(completion))
        assertNull(previews.observe(delta("item/agentMessage/delta", "one", "重复的增量")))

        val start = remoteEvent("turn/started", "epoch", 4,
            Json.of("threadId", "one", "turn", Json.of("id", "next")))
        assertEquals("one" to "", previews.observe(start))
        assertEquals("", previews.preview(running))
        assertEquals("另一个会话的输出", previews.preview(running.copy(id = "two")))
    }

    private fun delta(method: String, thread: String, text: String) = remoteEvent(method, "epoch", 2,
        Json.of("threadId", thread, "turnId", "turn", "itemId", "item", "delta", text))
}
