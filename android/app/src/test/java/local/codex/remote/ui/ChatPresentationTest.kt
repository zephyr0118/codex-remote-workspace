package local.codex.remote.ui

import kotlinx.coroutines.runBlocking
import local.codex.remote.Json
import local.codex.remote.ui.chat.interruptedOutcome
import local.codex.remote.data.remote.rejectionReason
import local.codex.remote.data.remote.RemoteException
import local.codex.remote.RemoteLink
import local.codex.remote.Timeline
import local.codex.remote.ui.chat.ChatConnectionStatus
import local.codex.remote.ui.chat.ConversationEntry
import local.codex.remote.ui.chat.ConversationEntryProjector
import local.codex.remote.ui.chat.ConversationListItem
import local.codex.remote.ui.chat.ConversationListProjector
import local.codex.remote.ui.chat.MarkdownRequest
import local.codex.remote.data.model.PatchLine
import local.codex.remote.ui.chat.PreparedReply
import local.codex.remote.ui.chat.ReplyMarkdownCache
import local.codex.remote.ui.chat.ReadingPosition
import local.codex.remote.ui.chat.chatConnectionStatus
import local.codex.remote.ui.chat.conversationEntries
import local.codex.remote.ui.chat.conversationListItems
import local.codex.remote.ui.chat.findChatHistory
import local.codex.remote.ui.chat.resultContentKeys
import local.codex.remote.ui.chat.resultContentVisible
import local.codex.remote.ui.chat.shouldDisplayDateMarker
import local.codex.remote.data.model.parseDiff
import local.codex.remote.data.model.changedWords
import local.codex.remote.data.model.DiffStatus
import local.codex.remote.ui.components.CalloutKind
import local.codex.remote.ui.components.CodeSyntax
import local.codex.remote.ui.components.CodeToken
import local.codex.remote.ui.components.codeLineIndex
import local.codex.remote.ui.components.inlineFilePath
import local.codex.remote.ui.components.MarkdownBlock
import local.codex.remote.ui.components.MarkdownInline
import local.codex.remote.ui.components.StreamingMarkdownDocument
import local.codex.remote.ui.components.TableAlignment
import local.codex.remote.ui.components.inlineMarkdown
import local.codex.remote.ui.components.asTsv
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPresentationTest {
    @Test fun projectLabelFollowsDesktopAfterOpeningFromAnIncompleteCache() {
        val project = local.codex.remote.data.model.ProjectUiState("p", "mahjong-helper", 1, listOf("D:/Work/mahjong-helper"))
        val cwd = "d:/work/MAHJONG-helper/"
        fun resolve(sidebar: String?, catalog: List<local.codex.remote.data.model.ProjectUiState>) =
            local.codex.remote.resolveChatProject(catalog, sidebar, "stale", cwd)
        assertEquals("正在同步项目名称", resolve(null, emptyList()).second)
        assertEquals("mahjong-helper", resolve(null, listOf(project)).second)
        assertEquals("p" to "mahjong-helper", resolve("p", listOf(project)))
        assertEquals("p" to "新名称", resolve("p", listOf(project.copy(title = "新名称"))))
        assertEquals("" to "未归入项目", resolve("", listOf(project)))
        assertEquals("正在同步项目名称", resolve(null, listOf(project, project.copy(id = "other"))).second)
    }

    @Test fun `a visible reply can be read above its footer before Markdown preparation`() {
        val timeline = Timeline()
        timeline.accept("item/completed", Json.of("turnId", "pending", "item", Json.of(
            "type", "agentMessage", "phase", "final_answer", "id", "reply", "text", "完整答复",
        )))
        val reply = timeline.view().rows().single()
        val placeholder = ConversationListItem.AwaitingReply(MarkdownRequest("reply", "完整答复"))
        val footer = ConversationListItem.ReplyFooter(reply)
        val firstBlock = ConversationListItem.Block("reply", 1, MarkdownBlock.Paragraph("正文"), false)
        val unrelated = ConversationListItem.AwaitingReply(MarkdownRequest("old", "早期答复"))
        assertEquals(setOf(placeholder.key), resultContentKeys(listOf(unrelated, placeholder, footer), reply))
        assertEquals(setOf(firstBlock.key), resultContentKeys(listOf(unrelated, firstBlock, footer), reply))
        assertTrue(resultContentKeys(listOf(footer), reply).isEmpty())
        assertTrue(resultContentVisible(offset = 300, size = 400, start = 0, end = 600, minimumVisible = 24))
        assertFalse(resultContentVisible(offset = 590, size = 400, start = 0, end = 600, minimumVisible = 24))
    }

    @Test fun `reading position follows the same Markdown block when earlier rows are prepended`() {
        val request = MarkdownRequest("reply-193", "答复正文")
        val first = ConversationListItem.AwaitingReply(request)
        val code = MarkdownBlock.Code("kotlin", "val result = 193", closed = true)
        val laterBlock = ConversationListItem.Block("reply-193", 3, code, false)
        val prior = ConversationListItem.AwaitingReply(MarkdownRequest("reply-181", "先前的答复"))
        val position = ReadingPosition(laterBlock.key, first.key, .35f)
        assertEquals(2, position.findIndex(listOf(prior, first, laterBlock)))
        assertEquals(1, position.findIndex(listOf(prior, first)))
        assertEquals(-1, position.findIndex(listOf(prior)))
    }

    @Test fun `connection state takes priority over a cached running turn`() {
        val disconnected = mapOf(
            RemoteLink.State.NO_NETWORK to ChatConnectionStatus.PHONE_OFFLINE,
            RemoteLink.State.RETRYING to ChatConnectionStatus.RECONNECTING,
            RemoteLink.State.CONNECTING to ChatConnectionStatus.CONNECTING,
            RemoteLink.State.PEER_OFFLINE to ChatConnectionStatus.WAITING_FOR_PC,
            RemoteLink.State.REJECTED to ChatConnectionStatus.REJECTED,
            RemoteLink.State.UNPAIRED to ChatConnectionStatus.UNPAIRED,
        )
        disconnected.forEach { (link, expected) ->
            assertEquals(expected, chatConnectionStatus(link, ready = true, running = true))
            assertTrue(expected.draftHint.isNotBlank())
        }
        assertEquals(ChatConnectionStatus.SYNCING, chatConnectionStatus(RemoteLink.State.ONLINE, ready = false, running = true))
        assertEquals(ChatConnectionStatus.RUNNING, chatConnectionStatus(RemoteLink.State.ONLINE, ready = true, running = true))
        assertEquals(ChatConnectionStatus.CONNECTED, chatConnectionStatus(RemoteLink.State.ONLINE, ready = true, running = false))
        assertEquals(ChatConnectionStatus.LIMITED, chatConnectionStatus(RemoteLink.State.ONLINE, true, false, true))
        assertEquals(ChatConnectionStatus.RUNNING, chatConnectionStatus(RemoteLink.State.ONLINE, true, true, true))
        assertEquals(ChatConnectionStatus.SYNCING, chatConnectionStatus(RemoteLink.State.ONLINE, false, false, true))
        assertEquals("本轮已停止", interruptedOutcome(false))
        assertEquals("备用连接无法确认本轮是否结束", interruptedOutcome(true))
        assertTrue(ChatConnectionStatus.LIMITED.draftHint.contains("已连接电脑"))
        assertTrue(!ChatConnectionStatus.LIMITED.draftHint.contains("重启"))
        val oldBridge = RemoteException("参数无效：effort", "REQUEST_FAILED")
        assertTrue(rejectionReason("turn/start", false, oldBridge).contains("更新电脑桥接"))
        val conflict = RemoteException("thread 123 already has an active writer", "-32600")
        assertTrue(rejectionReason("turn/start", true, conflict).contains("桌面端正在使用"))
        assertTrue(rejectionReason("turn/start", true, RemoteException("invalid", "-32600")).contains("备用连接"))
    }
    @Test fun `conversation search keeps all matches in reverse order and skips hidden directives`() = runBlocking {
        val timeline = Timeline()
        repeat(100) { index ->
            timeline.accept("item/completed", Json.of("turnId", "turn-$index", "item", Json.of(
                "type", "agentMessage", "id", "row-$index", "text", "第 ${index + 1} 轮：测试 WORKSPACE。\n::secret{only-hidden}",
            )))
        }
        val rows = timeline.view().rows()
        val matches = findChatHistory(rows, "workspace")
        assertEquals(100, matches.size)
        assertEquals("row-99", matches.first().row.id())
        assertEquals("row-0", matches.last().row.id())
        assertEquals("WORKSPACE", matches.first().snippet.substring(matches.first().match))
        assertTrue(findChatHistory(rows, "only-hidden").isEmpty())
    }

    @Test fun `search snippets keep complete emoji at the snippet boundaries`() = runBlocking {
        val timeline = Timeline()
        val text = "x".repeat(30) + "🙂" + "甲".repeat(23) + "目标" + "乙".repeat(112) + "🙂结尾"
        timeline.accept("item/completed", Json.of("turnId", "turn", "item",
            Json.of("type", "agentMessage", "id", "reply", "text", text)))
        val hit = findChatHistory(timeline.view().rows(), "目标").single()
        assertTrue(hit.snippet.startsWith("…🙂"))
        assertTrue(hit.snippet.endsWith("…"))
        assertEquals("目标", hit.snippet.substring(hit.match))
        assertFalse('\uFFFD' in hit.snippet)
    }

    @Test fun `streaming freezes complete blocks and shows an open code fence as a card`() {
        val parser = StreamingMarkdownDocument()
        val prefix = "构建日志\n\n```kotlin\nval n = 2"
        val streaming = parser.update(prefix)
        assertEquals(MarkdownBlock.Code("kotlin", "val n = 2", false), streaming[1])
        val complete = parser.update(prefix + "\n```\n\n## 下一个步骤")
        assertSame(streaming.first(), complete.first())
        assertEquals(MarkdownBlock.Code("kotlin", "val n = 2", true), complete[1])
        assertEquals(MarkdownBlock.Heading(2, "下一个步骤"), complete[2])
        assertEquals(listOf(MarkdownBlock.Paragraph("替换的流")), parser.update("替换的流"))
    }

    @Test fun `Markdown tables retain alignment code pipes and escaped delimiters`() {
        val output = StreamingMarkdownDocument().update("| 路径 | 结果 |\n| :--- | ---: |\n| `a|b` | ok\\|yes |")
        val table = output.single() as MarkdownBlock.Table
        assertEquals(listOf(TableAlignment.START, TableAlignment.END), table.alignment)
        assertEquals(listOf("`a|b`", "ok\\|yes"), table.rows.single())
        assertEquals(listOf(MarkdownInline.Plain("ok|yes")), inlineMarkdown(table.rows.single()[1]))
    }

    @Test fun `Markdown folds soft lines without changing internal spaces or explicit breaks`() {
        val input = "中文 API  beta \n  joins  here  \nnext\\\nline\n\n第二段"
        val blocks = StreamingMarkdownDocument().update(input)
        assertEquals(2, blocks.size)
        assertEquals(listOf(MarkdownInline.Plain("中文 API  beta joins  here\nnext\nline")),
            inlineMarkdown((blocks.first() as MarkdownBlock.Paragraph).text))
        assertEquals(listOf(MarkdownInline.Code("left  right")),
            inlineMarkdown("` left\n right `"))
        assertEquals(listOf(MarkdownInline.Plain("left right\u3000end")),
            inlineMarkdown("left right\u3000end"))
    }

    @Test fun `a newline at the stream boundary is not a visible blank code line`() {
        val parser = StreamingMarkdownDocument()
        val prefix = "  ```text\r\n    first\r\n\r\n    last\r\n"
        assertEquals(MarkdownBlock.Code("text", "  first\n\n  last", false), parser.update(prefix).single())
        assertEquals(MarkdownBlock.Code("text", "  first\n\n  last", true), parser.update(prefix + "  ```\r\n").single())
    }

    @Test fun `ragged table rows stay in the table and leave following blocks intact`() {
        val source = "| Key | Value |\n| --- | ---: |\n| first |\n| second | ok | extra |\n\nOutside"
        val blocks = StreamingMarkdownDocument().update(source)
        val table = blocks[0] as MarkdownBlock.Table
        assertEquals(listOf(listOf("first", ""), listOf("second", "ok")), table.rows)
        assertEquals(MarkdownBlock.Paragraph("Outside"), blocks[1])
        val one = StreamingMarkdownDocument().update("| Key |\n| --- |\n| value |").single() as MarkdownBlock.Table
        assertEquals(listOf(listOf("value")), one.rows)
    }

    @Test fun `setext and wrapped list items have the same final blocks across every stream split`() {
        val source = "Title\n=====\n\n- first\n  continued\n  - nested\n- second"
        val blocks = StreamingMarkdownDocument().update(source)
        assertEquals(MarkdownBlock.Heading(1, "Title"), blocks[0])
        val entries = (blocks[1] as MarkdownBlock.ListItems).entries
        assertEquals(listOf("first\ncontinued", "nested", "second"), entries.map { it.text })
        assertEquals(listOf(0, 2, 0), entries.map { it.indentation })
        for (end in 1..source.length) {
            val parser = StreamingMarkdownDocument()
            parser.update(source.take(end))
            assertEquals("Split at $end", blocks, parser.update(source))
        }
    }

    @Test fun `table copy produces visible cells and allows only the supported HTML break`() {
        val source = "| Label | Result |\n| --- | --- |\n| **bold** | line<br />two |\n| `a|b` | ok\\|yes |"
        val table = StreamingMarkdownDocument().update(source).single() as MarkdownBlock.Table
        assertEquals("Label\tResult\nbold\tline two\na|b\tok|yes", table.asTsv())
        assertEquals(listOf(MarkdownInline.Plain("one\ntwo<script>")), inlineMarkdown("one<BR>two<script>"))
    }

    @Test fun `partial inline emphasis and code retain content without exposing markers`() {
        assertEquals(inlineMarkdown("进度 **完成**"), inlineMarkdown("进度 **完成", streaming = true))
        assertEquals(listOf(MarkdownInline.Code("npm test")), inlineMarkdown("`npm test", streaming = true))
        assertEquals(listOf(MarkdownInline.Link("说明", "https://example.test/a(b)")), inlineMarkdown("[说明](https://example.test/a(b))"))
        assertFalse(inlineMarkdown("[本机](file:///home/test)").any { it is MarkdownInline.Link })
        assertFalse(inlineMarkdown("[凭据](https://user:pass@example.test)").any { it is MarkdownInline.Link })
    }

    @Test fun `diff handles actual plus and minus content inside hunks and decodes Git paths`() {
        val raw = "diff --git \"a/\\347\\254\\224\\350\\256\\260.md\" \"b/\\347\\254\\224\\350\\256\\260.md\"\n" +
            "--- \"a/\\347\\254\\224\\350\\256\\260.md\"\n+++ \"b/\\347\\254\\224\\350\\256\\260.md\"\n" +
            "@@ -1,2 +1,2 @@\n--- actual deletion\n+++ actual addition\n shared\n"
        val doc = parseDiff(raw, emptyList())
        assertEquals(raw, doc.patch)
        assertEquals("笔记.md", doc.files.single().path)
        assertEquals(1, doc.added)
        assertEquals(1, doc.removed)
        assertEquals(listOf(PatchLine.HUNK, PatchLine.DELETE, PatchLine.ADD), doc.files.single().lines.subList(3, 6))
        val fallback = parseDiff("", listOf(Timeline.FilePatch("folder/file.txt", "@@ -0,0 +1,2 @@\n+a\n+b")))
        assertEquals(2, fallback.added)
        assertTrue(fallback.patch.startsWith("--- a/folder/file.txt\n+++ b/folder/file.txt"))
    }

    @Test fun `turn activity grouping preserves every user and assistant message in order`() {
        val timeline = Timeline()
        fun item(id: String, type: String, vararg fields: Any) = Json.of("turnId", "turn-one", "item",
            Json.of("id", id, "type", type, *fields))
        timeline.accept("item/completed", item("visible-user", "userMessage", "content",
            JSONArray().put(Json.of("type", "text", "text", "开发计划"))))
        timeline.accept("item/completed", item("reason", "reasoning", "summary", JSONArray().put("分析已完成")))
        timeline.accept("item/completed", item("first", "agentMessage", "text", "普通进度", "phase", "commentary"))
        timeline.accept("item/completed", item("run", "commandExecution", "exitCode", 3, "command", "npm test"))
        timeline.accept("item/completed", item("steer", "userMessage", "content",
            JSONArray().put(Json.of("type", "text", "text", "补充要求"))))
        timeline.accept("item/completed", item("next", "agentMessage", "text", "根据补充继续", "phase", "commentary"))
        timeline.accept("item/completed", item("last", "agentMessage", "text", "最终说明", "phase", "final_answer"))
        timeline.accept("item/completed", item("after", "agentMessage", "text", "后到的进度", "phase", "partial_answer"))
        val activeEntries = conversationEntries(timeline.view().rows())
        assertEquals(listOf("message/visible-user", "turn/turn-one", "message/steer", "turn/turn-one/next",
            "message/last", "turn/turn-one/after"), activeEntries.map { it.key })
        val activeGroup = activeEntries[1] as ConversationEntry.Group
        assertTrue(activeGroup.rows.all { it.settled() })
        assertTrue(activeGroup.isRunning("turn-one"))

        val settledEntries = conversationEntries(timeline.view().rows())
        assertEquals(activeEntries.map { it.key }, settledEntries.map { it.key })
        val group = settledEntries[1] as ConversationEntry.Group
        assertEquals(listOf("first"), group.rows.map { it.id() })
        assertEquals(listOf("next"), (settledEntries[3] as ConversationEntry.Group).rows.map { it.id() })
        assertEquals(activeGroup.key, group.key)
        assertFalse(group.isRunning(""))
        assertEquals(3, timeline.renderedItem("run").exitCode())
    }

    @Test fun `process text grows under the same key until the turn finishes`() {
        val timeline = Timeline()
        val projector = ConversationEntryProjector()
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "running")))
        timeline.accept("item/started", Json.of("turnId", "running", "item",
            Json.of("type", "agentMessage", "phase", "commentary", "id", "progress", "text", "先检查")))
        fun progress(): ConversationEntry.Group {
            val view = timeline.view()
            return projector.update(view.rows(), view.activeTurn()).filterIsInstance<ConversationEntry.Group>().single()
        }
        val before = progress()
        assertTrue(timeline.acceptDelta("item/agentMessage/delta", "running", "progress", "读取记录", 0))
        val during = progress()
        assertEquals(before.key, during.key)
        assertEquals("先检查读取记录", during.rows.single().text())
        assertTrue(during.isRunning("running"))
        timeline.accept("item/completed", Json.of("turnId", "running", "item",
            Json.of("type", "agentMessage", "phase", "commentary", "id", "progress", "text", "先检查读取记录")))
        assertTrue(progress().isRunning("running"))
        timeline.accept("turn/completed", Json.of("turn", Json.of("id", "running", "status", "completed")))
        val after = progress()
        assertEquals(before.key, after.key)
        assertFalse(after.isRunning(timeline.activeTurn()))
    }

    @Test fun `each process message keeps the paragraphs from its own native item`() {
        val timeline = Timeline()
        val first = "先检查这段\n\n同一条消息的第二段。"
        val next = "另一条独立进度。"
        timeline.accept("item/completed", Json.of("turnId", "turn", "item",
            Json.of("type", "agentMessage", "phase", "commentary", "id", "first", "text", first)))
        timeline.accept("item/completed", Json.of("turnId", "turn", "item",
            Json.of("type", "agentMessage", "phase", "commentary", "id", "next", "text", next)))
        val group = conversationEntries(timeline.view().rows()).single() as ConversationEntry.Group
        assertEquals(listOf("first", "next"), group.rows.map { it.id() })
        assertEquals(listOf(first, next), group.rows.map { it.text() })
        assertEquals(listOf(MarkdownBlock.Paragraph("先检查这段"), MarkdownBlock.Paragraph("同一条消息的第二段。")),
            StreamingMarkdownDocument().update(group.rows.first().text()))
    }

    @Test fun `a streamed reply joins the process group as soon as its phase arrives`() {
        val timeline = Timeline()
        val projector = ConversationEntryProjector()
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")))
        timeline.acceptDelta("item/agentMessage/delta", "live", "reply", "已开始", 0)
        assertTrue(projector.update(timeline.view().rows(), "live").single() is ConversationEntry.Message)
        timeline.accept("item/started", Json.of("turnId", "live", "item",
            Json.of("type", "agentMessage", "id", "reply", "phase", "commentary")))
        val current = projector.update(timeline.view().rows(), "live").single() as ConversationEntry.Group
        assertEquals("已开始", current.rows.single().text())
        timeline.acceptDelta("item/agentMessage/delta", "live", "reply", "处理", 0)
        val next = projector.update(timeline.view().rows(), "live").single() as ConversationEntry.Group
        assertEquals(current.key, next.key)
        assertEquals("已开始处理", next.rows.single().text())
    }

    @Test fun `process text updates keep the historical list prefix in place`() {
        val timeline = Timeline()
        val entries = ConversationEntryProjector()
        val list = ConversationListProjector()
        timeline.sent("older", "历史消息")
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")))
        timeline.accept("item/started", Json.of("turnId", "live", "item",
            Json.of("type", "agentMessage", "id", "progress", "phase", "commentary", "text", "先检查")))
        val before = list.update(entries.update(timeline.view().rows(), "live"), "live", emptyMap())
        timeline.acceptDelta("item/agentMessage/delta", "live", "progress", "路径", 0)
        val markdown = PreparedReply("先检查路径", listOf(MarkdownBlock.Paragraph("先检查路径")))
        val after = list.update(entries.update(timeline.view().rows(), "live"), "live", mapOf("progress" to markdown))
        assertSame(before.first(), after.first())
        assertEquals(before.last().key, after.last().key)
    }

    @Test fun `streaming Markdown keeps the message anchor and whole reply actions as blocks grow`() {
        val timeline = Timeline()
        val parser = StreamingMarkdownDocument()
        val beginning = "第一段" + "测试文本".repeat(9_050) + "\n\n```kotlin\nval value = 1"
        val remainder = "\n```\n\n最后一段"
        fun delta(text: String) = timeline.accept("item/agentMessage/delta",
            Json.of("turnId", "turn", "itemId", "reply", "delta", text))
        fun items(active: String, docs: Map<String, PreparedReply>) =
            conversationListItems(conversationEntries(timeline.view().rows()), active, docs)
        delta(beginning)
        assertEquals(listOf("message/reply"), items("turn", emptyMap()).map { it.key })

        val started = items("turn", mapOf("reply" to PreparedReply(beginning, parser.update(beginning))))
        assertEquals(listOf("message/reply", "message/reply/markdown/1"), started.map { it.key })
        assertTrue((started[1] as ConversationListItem.Block).partial)

        delta(remainder)
        val complete = beginning + remainder
        timeline.accept("item/completed", Json.of("turnId", "turn", "item",
            Json.of("type", "agentMessage", "id", "reply", "text", complete)))
        val finished = items("", mapOf("reply" to PreparedReply(complete, parser.update(complete))))
        assertEquals(listOf("message/reply", "message/reply/markdown/1", "message/reply/markdown/2", "message/reply/footer"),
            finished.map { it.key })
        assertSame((started.first() as ConversationListItem.Block).value, (finished.first() as ConversationListItem.Block).value)
        assertTrue(finished.filterIsInstance<ConversationListItem.Block>().none { it.partial })
        assertEquals(complete, (finished.last() as ConversationListItem.ReplyFooter).row.text())
    }

    @Test fun `running commands stay available in activity while the reply streams in conversation`() {
        val timeline = Timeline()
        val entries = ConversationEntryProjector()
        val list = ConversationListProjector()
        val parser = StreamingMarkdownDocument()
        val parsed = "已经格式化的 **回复**"
        val more = "，刚收到的新文字"
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "running")))
        timeline.accept("item/started", Json.of("turnId", "running",
            "item", Json.of("type", "commandExecution", "id", "command", "command", "test")))
        assertTrue(timeline.acceptDelta("item/commandExecution/outputDelta", "running", "command", "执行中收到的输出", 0))
        assertTrue(timeline.acceptDelta("item/agentMessage/delta", "running", "reply", parsed, 0))
        val prepared = PreparedReply(parsed, parser.update(parsed))
        fun project(document: PreparedReply): List<ConversationListItem> {
            val view = timeline.view()
            return list.update(entries.update(view.rows(), view.activeTurn()), view.activeTurn(), mapOf("reply" to document))
        }
        val initial = project(prepared)
        assertTrue(timeline.acceptDelta("item/agentMessage/delta", "running", "reply", more, 0))
        val intermediate = project(prepared)
        assertEquals("running", timeline.activeTurn())
        assertTrue(intermediate.filterIsInstance<ConversationListItem.Original>().none { it.entry is ConversationEntry.Group })
        assertEquals("执行中收到的输出", timeline.renderedItem("command").text())
        assertSame(initial.filterIsInstance<ConversationListItem.ReplyContent>().single().value,
            intermediate.filterIsInstance<ConversationListItem.ReplyContent>().single().value)
        val tail = intermediate.filterIsInstance<ConversationListItem.StreamingTail>().single()
        assertEquals(more, tail.text)
        assertEquals("message/reply/streaming", tail.key)

        val completeSource = parsed + more
        val caughtUp = project(PreparedReply(completeSource, parser.update(completeSource)))
        assertTrue(caughtUp.none { it is ConversationListItem.StreamingTail })
        assertEquals(listOf(MarkdownBlock.Paragraph(completeSource)),
            caughtUp.filterIsInstance<ConversationListItem.ReplyContent>().single().value)
    }

    @Test fun `streaming projections keep the settled prefix and match full rebuilds after history changes`() {
        val timeline = Timeline()
        val entries = ConversationEntryProjector()
        val list = ConversationListProjector()
        val parser = StreamingMarkdownDocument()
        val historicalText = "带 **格式** 的往期回复"
        timeline.mergeEntries(listOf(Json.of(
            "turnId", "history", "startedAtMs", 1_760_000_000_000L, "completedAtMs", 1_760_000_001_000L,
            "item", Json.of("id", "earlier", "type", "agentMessage", "text", historicalText),
        )), "", timeline.revision())

        fun delta(text: String) {
            assertTrue(timeline.acceptDelta("item/agentMessage/delta", "current", "stream", text, 0))
        }
        fun check(activeTurn: String, documents: Map<String, PreparedReply>): List<ConversationListItem> {
            val rows = timeline.view().rows()
            val currentEntries = entries.update(rows, activeTurn)
            val reference = conversationEntries(rows)
            assertEquals(reference, currentEntries)
            return list.update(currentEntries, activeTurn, documents).also {
                assertEquals(conversationListItems(reference, activeTurn, documents), it)
            }
        }
        fun display(source: String) = PreparedReply(source, parser.update(source))

        delta("第一段继续输出")
        val first = check("current", mapOf("stream" to display("第一段继续输出")))
        assertTrue(first.first() is ConversationListItem.DateMarker)
        val tail = "\n\n" + "### 标题\n\n中文  API\n\n".repeat(410)
        delta(tail)
        val streamed = display("第一段继续输出" + tail)
        val second = check("current", mapOf("stream" to streamed))
        assertSame(first.first(), second.first())
        assertSame(first[1], second[1])
        assertTrue((second.last() as ConversationListItem.Block).partial)

        val prepared = PreparedReply(historicalText, StreamingMarkdownDocument().update(historicalText))
        val current = mapOf("earlier" to prepared, "stream" to streamed)
        assertTrue(check("current", current)[1] is ConversationListItem.ReplyContent)
        assertTrue(check("current", mapOf("stream" to streamed))[1] is ConversationListItem.AwaitingReply)

        timeline.mergeEntries(listOf(Json.of(
            "turnId", "older", "startedAtMs", 1_759_999_100_000L, "completedAtMs", 1_759_999_101_000L,
            "item", Json.of("id", "older", "type", "agentMessage", "text", "上一页"),
        )), "", timeline.revision())
        assertTrue(check("current", current).any { it.key == "message/older" })

        timeline.accept("item/completed", Json.of("turnId", "current", "item",
            Json.of("id", "stream", "type", "agentMessage", "text", streamed.source)))
        val settled = check("", current)
        assertTrue(settled.filterIsInstance<ConversationListItem.Block>().none { it.partial })
        assertEquals("message/stream/footer", settled.last().key)
    }

    @Test fun `timestamp markers separate dates and a fifteen minute pause`() {
        val zone = java.time.ZoneOffset.UTC
        val before = java.time.Instant.parse("2026-11-27T23:57:00Z").toEpochMilli()
        assertTrue(shouldDisplayDateMarker(0, before, zone))
        assertFalse(shouldDisplayDateMarker(before, before + 60_000, zone))
        assertTrue(shouldDisplayDateMarker(before, before + 180_000, zone))
        val later = before + 3_600_000
        assertFalse(shouldDisplayDateMarker(later, later + 899_999, zone))
        assertTrue(shouldDisplayDateMarker(later, later + 900_000, zone))
    }

    @Test fun `ordinary replies keep all parsed paragraphs in one selectable item`() {
        val timeline = Timeline()
        val text = "第一段\n\n第二段"
        timeline.accept("item/completed", Json.of("turnId", "turn", "item", Json.of("type", "agentMessage", "id", "reply", "text", text)))
        val blocks = StreamingMarkdownDocument().update(text)
        val items = conversationListItems(conversationEntries(timeline.view().rows()), "", mapOf("reply" to PreparedReply(text, blocks)))
        assertEquals(listOf("message/reply", "message/reply/footer"), items.map { it.key })
        assertEquals(blocks, (items.first() as ConversationListItem.ReplyContent).value)
    }

    @Test fun `code syntax reuses stable lines and recognizes language specific tokens`() {
        val parser = CodeSyntax()
        val first = parser.update("fun format(input: String) {\n  val value = 1", "kotlin")
        val second = parser.update("fun format(input: String) {\n  val value = 15\n}", "kotlin")
        assertSame(first[0], second[0])
        assertTrue(second[0].spans.any { it.token == CodeToken.TYPE })
        assertTrue(second[1].spans.any { it.token == CodeToken.NUMBER })
        assertEquals(CodeToken.KEY, parser.update("""{"name": "sample"}""", "json").single().spans.first().token)
        assertEquals(CodeToken.TAG, parser.update("<entry id='two'>", "xml").single().spans.first().token)
        assertEquals(CodeToken.ANNOTATION, parser.update("@dataclass", "python").single().spans.first().token)
    }

    @Test fun `code syntax keeps split CRLF correct and reuses the completed prefix`() {
        val syntax = CodeSyntax()
        val first = syntax.update("val one = 1\r", "kotlin")
        val second = syntax.update("val one = 1\r\n\tprintln(\"宽字符\")", "kotlin")
        assertEquals(listOf("val one = 1", "\tprintln(\"宽字符\")"), second.map { it.text })
        assertSame(first.first(), second.first())
        assertSame(second, syntax.update("val one = 1\r\n\tprintln(\"宽字符\")", "kotlin"))
        assertTrue(second[1].widthTenthsOfEm > second[1].text.length * 7)
        assertEquals(listOf("val changed = 2", ""), syntax.update("val changed = 2\n", "kotlin").map { it.text })
    }

    @Test fun `line jump uses the original file numbering with range validation`() {
        assertEquals(0, codeLineIndex("42", 42, 6))
        assertEquals(5, codeLineIndex(" 47 ", 42, 6))
        assertEquals(null, codeLineIndex("41", 42, 6))
        assertEquals(null, codeLineIndex("48", 42, 6))
        assertEquals(null, codeLineIndex("800000000000000000000", 42, 6))
        assertEquals(null, codeLineIndex("42", 42, 0))
    }

    @Test fun `callouts and safe file references preserve style and line number`() {
        val text = "> [!WARNING]\n> Check `desktop/controller.mjs:142`."
        assertEquals(MarkdownBlock.Callout(CalloutKind.WARNING, "Check `desktop/controller.mjs:142`."),
            StreamingMarkdownDocument().update(text).single())
        assertEquals(MarkdownInline.FilePath("desktop/controller.mjs:142", "desktop/controller.mjs", 142),
            inlineMarkdown("`desktop/controller.mjs:142`").single())
        assertEquals(null, inlineFilePath("../private/config.json"))
        assertEquals(null, inlineFilePath("https://test.invalid/a.json"))
    }

    @Test fun `patch rows number both sides and emphasize the changed word`() {
        val input = listOf("diff --git a/app.kt b/app.kt", "--- a/app.kt", "+++ b/app.kt",
            "@@ -6,2 +8,2 @@", " before", "-val mode = legacy", "+val mode = modern").joinToString("\n")
        val file = parseDiff(input, emptyList()).files.single()
        assertEquals(DiffStatus.MODIFIED, file.status)
        val context = file.displayRows[4]
        assertEquals(6L, context.oldLine)
        assertEquals(8L, context.newLine)
        assertEquals(7L, file.displayRows[5].oldLine)
        assertEquals(9L, file.displayRows[6].newLine)
        assertEquals("legacy", file.displayRows[5].text.substring(checkNotNull(file.displayRows[5].changedWords)))
        assertEquals("modern", file.displayRows[6].text.substring(checkNotNull(file.displayRows[6].changedWords)))
        assertEquals(null to null, changedWords("same code", "same code"))
        assertEquals(DiffStatus.RENAMED, parseDiff("diff --git a/old.kt b/new.kt\nrename from old.kt\nrename to new.kt", emptyList()).files.single().status)
    }

    @Test fun `historical markdown requests are projected without parsing the older transcript`() {
        val timeline = Timeline()
        val short = "短回复"
        val long = "较长的段落\n\n".repeat(330)
        timeline.restore(Json.of("rows", JSONArray()
            .put(Json.of("id", "short", "type", "agentMessage", "text", short, "seen", true, "settled", true))
            .put(Json.of("id", "long", "type", "agentMessage", "text", long, "seen", true, "settled", true))))
        val items = conversationListItems(conversationEntries(timeline.view().rows()), "", emptyMap())
        assertEquals(MarkdownRequest("short", short), (items.first() as ConversationListItem.AwaitingReply).request)
        assertEquals(MarkdownRequest("long", long), (items[2] as ConversationListItem.AwaitingReply).request)
        assertEquals("message/long/footer", items.last().key)
    }

    @Test fun `a whitespace only streaming item does not insert transcript rows or actions`() {
        val timeline = Timeline()
        timeline.accept("item/agentMessage/delta", Json.of("turnId", "turn", "itemId", "empty", "delta", " \n "))
        assertTrue(conversationListItems(conversationEntries(timeline.view().rows()), "turn", emptyMap()).isEmpty())
    }

    @Test fun `reply cache is bounded and only reparses the live suffix`() = runBlocking {
        val cache = ReplyMarkdownCache()
        val prefix = "先显示这一段\n\n"
        cache.prepare(MarkdownRequest("visible", prefix + "后半")) { it == "visible" }
        val head = cache.documents.getValue("visible").blocks.first()
        cache.prepare(MarkdownRequest("visible", prefix + "后半继续生成")) { it == "visible" }
        assertSame(head, cache.documents.getValue("visible").blocks.first())
        repeat(18) { index -> cache.prepare(MarkdownRequest("history-$index", "已完成的历史回复")) { it == "visible" } }
        assertEquals(16, cache.documents.size)
        assertTrue(cache.documents.containsKey("visible"))
        assertFalse(cache.documents.containsKey("history-0"))
    }

    @Test fun `historical photos never reuse desktop file paths or download unknown urls`() {
        val timeline = Timeline()
        val content = JSONArray().put(Json.of("type", "text", "text", "带附件的正文"))
            .put(Json.of("type", "localImage", "path", "D:/private/example.png"))
            .put(Json.of("type", "image", "url", "https://example.test/image.png"))
            .put(Json.of("type", "image", "url", "data:image/png;base64,ABCDEFG"))
            .put(Json.of("type", "file", "name", "sample.txt"))
        timeline.accept("item/completed", Json.of("turnId", "one", "item",
            Json.of("id", "message", "type", "userMessage", "content", content)))
        val row = timeline.renderedItem("message")!!
        assertEquals("带附件的正文", row.bodyText())
        assertEquals(listOf("", "", "data:image/png;base64,ABCDEFG", ""), row.media().map { it.imageData() })
        assertFalse(timeline.cacheSnapshot().toString().contains("ABCDEFG"))
        assertFalse(row.media().toString().contains("D:/private"))
    }

    @Test fun `older photo metadata survives bounded in-memory image retention`() {
        val timeline = Timeline()
        val inline = "data:image/png;base64," + "A".repeat(580_000)
        repeat(14) { timeline.sent("item-$it", "", listOf(Timeline.MessageMedia("image", "test-$it.png", inline))) }
        assertEquals("test-0.png", timeline.renderedItem("item-0")!!.media().single().name())
        assertEquals("", timeline.renderedItem("item-0")!!.media().single().imageData())
        assertEquals(inline, timeline.renderedItem("item-13")!!.media().single().imageData())
    }

    @Test fun `mixed native document and image attachments remove only their protocol annotations`() {
        val operation = "b6317004-ae70-4952-ac7c-901c3580d486"
        val first = bridgeDocument("D:/项目/.codex-remote-attachments/$operation-1-样例.kt".replace('/', '\\'))
        val second = bridgeDocument("D:/项目/.codex-remote-attachments/$operation-2-报告.pdf".replace('/', '\\'))
        val manual = "这是我手工写的示例：\n$first\n保留示例正文。"
        val content = JSONArray().put(Json.of("type", "text", "text", manual))
            .put(Json.of("type", "text", "text", first))
            .put(Json.of("type", "image", "url", "data:image/png;base64,ABCDEFG"))
            .put(Json.of("type", "text", "text", second))
        val timeline = Timeline()
        val row = Json.of("turnId", "one", "item", Json.of("id", "mixed", "type", "userMessage", "content", content))
        timeline.accept("item/started", row)
        timeline.accept("item/completed", row)
        val message = timeline.renderedItem("mixed")!!
        assertEquals(listOf("样例.kt", "图片", "报告.pdf"), message.media().map { it.name() })
        assertEquals(manual, message.bodyText())
        assertTrue(message.text().endsWith(second))

        val offline = Timeline()
        offline.restore(timeline.cacheSnapshot())
        val saved = offline.renderedItem("mixed")!!
        assertTrue(saved.bodyText().contains(manual))
        assertFalse(saved.bodyText().contains(second))
        assertEquals(listOf("样例.kt", "报告.pdf"), saved.media().map { it.name() })
        assertEquals(message.text(), saved.text())
    }

    @Test fun `legacy attachment references are recovered without rewriting ordinary recorded messages`() {
        val operation = "b6317004-ae70-4952-ac7c-901c3580d486"
        val valid = bridgeDocument("/workspace/.codex-remote-attachments/$operation-1-report.pdf")
        val ordinary = bridgeDocument("C:/Users/sample/Downloads/$operation-normal.pdf")
        val cache = Json.of("rows", JSONArray()
            .put(Json.of("id", "legacy", "type", "userMessage", "text", "旧消息正文\n$valid"))
            .put(Json.of("id", "ordinary", "type", "userMessage", "text", ordinary)))
        val offline = Timeline()
        offline.restore(cache)
        assertEquals("旧消息正文", offline.renderedItem("legacy")!!.bodyText())
        assertEquals("1-report.pdf", offline.renderedItem("legacy")!!.media().single().name())
        assertEquals(ordinary, offline.renderedItem("ordinary")!!.bodyText())
        assertTrue(offline.renderedItem("ordinary")!!.media().isEmpty())
    }

    private fun bridgeDocument(path: String): String = "手机发送的附件（本地路径）：${JSONObject.quote(path)}"
}
