package local.codex.remote.data.model

import kotlinx.coroutines.test.runTest
import local.codex.remote.ConversationQuestions
import local.codex.remote.DesktopSidebar
import local.codex.remote.Json
import local.codex.remote.Timeline
import local.codex.remote.ownsSavedDesktopState
import local.codex.remote.data.remote.ConnectionState
import local.codex.remote.data.remote.RemoteException
import local.codex.remote.data.remote.SynchronizationState
import local.codex.remote.ui.home.normalize
import local.codex.remote.ui.home.shouldResetHomeDesktop
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenStateTest {
    @Test fun `next active turn leaves the pending results filter and count during execution`() {
        val active = ThreadUiState("working", "正在执行", status = "active")
        val finished = ThreadUiState("finished", "已完成", status = "idle")
        val home = HomeUiState(ConnectionState(), SynchronizationState(), filter = HomeFilter.UNREAD,
            threads = listOf(active, finished), unreadResultIds = setOf(active.id, finished.id))
        assertFalse(home.hasUnreadResult(active))
        assertEquals(listOf(finished.id), home.visibleThreads.map { it.id })
        assertEquals(1, home.threads.count(home::hasUnreadResult))
        assertEquals(listOf(active.id), home.copy(filter = HomeFilter.RUNNING).visibleThreads.map { it.id })
        val after = home.copy(threads = listOf(active.copy(status = "idle"), finished))
        assertEquals(listOf(active.id, finished.id), after.visibleThreads.map { it.id })
    }

    @Test fun `live reconciliation requests only the active turn and defers to new streaming text`() = runTest {
        val timeline = Timeline()
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")))
        timeline.acceptDelta("item/agentMessage/delta", "live", "progress", "先", 0)
        var newDelta = true
        val history = SessionHistory("thread", timeline, { it in setOf("thread/items/list", SessionHistory.CONVERSATION) }) { method, args ->
            assertEquals(SessionHistory.CONVERSATION, method)
            assertEquals("live", args.getString("turnId"))
            assertEquals(24, args.getInt("limit"))
            if (newDelta) timeline.acceptDelta("item/agentMessage/delta", "live", "progress", "查", 0)
            Json.of("data", JSONArray().put(Json.of("turnId", "live", "item", Json.of(
                "id", "progress", "type", "agentMessage", "phase", "commentary", "text", "先查工作区",
            ))))
        }
        assertFalse(history.refreshLiveTail("live"))
        assertEquals("先查", timeline.renderedItem("progress").text())
        newDelta = false
        assertTrue(history.refreshLiveTail("live"))
        assertEquals("先查工作区", timeline.renderedItem("progress").text())
    }

    @Test fun `live history fills the middle across empty tool pages even when events race the scan`() = runTest {
        val timeline = Timeline()
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "turn")))
        timeline.mergeEntries(listOf(entry("last"), entry("first")), "", timeline.revision())
        val requests = mutableListOf<String>()
        val history = SessionHistory("chat", timeline, { it == SessionHistory.CONVERSATION }) { _, args ->
            assertEquals("turn", args.getString("turnId"))
            val cursor = args.optJSONObject("cursor")?.getString("itemId") ?: Json.string(args, "cursor")
            requests += cursor
            when (cursor) {
                "" -> page("commands", entry("last"))
                "commands" -> page("").put("nextCursor", Json.of("type", "item", "itemId", "older"))
                "older" -> {
                    timeline.acceptDelta("item/commandExecution/outputDelta", "turn", "cmd", "ok", 0)
                    page("", entry("three"), entry("two"), entry("first"))
                }
                else -> error("Unsupported cursor $cursor")
            }
        }
        assertTrue(history.refreshLiveTail("turn"))
        assertEquals(listOf("first", "two", "three", "last", "cmd"), timeline.view().rows().map { it.id() })
        assertFalse(history.refreshLiveTail("turn"))
        assertEquals(listOf("", "commands", "older", ""), requests)
    }

    @Test fun `completion and reconnect recheck behind a previously scanned row`() = runTest {
        val timeline = Timeline()
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "turn")))
        var persisted = false
        val history = SessionHistory("chat", timeline, { it == "thread/items/list" }) { _, args ->
            if (!args.has("cursor")) page("older", entry("last"))
            else if (persisted) page("", entry("middle"), entry("first"))
            else page("", entry("first"))
        }
        assertTrue(history.refreshLiveTail("turn"))
        persisted = true
        timeline.accept("turn/completed", Json.of("turn", Json.of("id", "turn", "status", "completed")))
        assertTrue(history.recoverLatestTurn())
        assertFalse(history.recoverLatestTurn())
        assertEquals("", timeline.activeTurn())
        assertEquals(listOf("first", "middle", "last"), timeline.view().rows().map { it.id() })
    }

    @Test fun `a new turn invalidates an old scan and cursor loops do not block retry`() = runTest {
        val timeline = Timeline()
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "turn")))
        var loop = true
        val history = SessionHistory("chat", timeline, { it == "thread/items/list" }) { _, args ->
            if (loop || !args.has("cursor")) page("same", entry("last"))
            else {
                timeline.accept("turn/started", Json.of("turn", Json.of("id", "other")))
                page("", entry("first"))
            }
        }
        assertTrue(runCatching { history.refreshLiveTail("turn") }.exceptionOrNull() is RemoteException)
        loop = false
        assertFalse(history.refreshLiveTail("turn"))
        assertEquals("other", timeline.activeTurn())
        assertTrue(timeline.view().rows().isEmpty())
    }

    @Test fun `older pages can repair a previous turn in a cached conversation`() = runTest {
        val timeline = Timeline()
        val latest = entry("final").put("turnId", "new")
        timeline.mergeEntries(listOf(latest, entry("last"), entry("first")), "", timeline.revision())
        val history = SessionHistory("chat", timeline, { it == SessionHistory.CONVERSATION }) { _, args ->
            when (Json.string(args, "cursor")) {
                "" -> page("tools", latest, entry("last"))
                "tools" -> page("older")
                "older" -> page("", entry("middle"), entry("first"))
                else -> error("Unexpected cursor")
            }
        }
        history.restoreCheckpoint(Json.of("forwardCursor", "obsolete", "reachedStart", true, "needOlderCursor", true))
        history.refresh()
        history.loadAllEarlier()
        assertEquals(listOf("first", "middle", "last", "final"), timeline.view().rows().map { it.id() })
    }

    @Test fun `switching computers sharing an origin resets home even if connecting state was coalesced`() {
        val original = ConnectionState(endpoint = "wss://relay.example.test", profileId = "desktop-a")
        val originalSync = SynchronizationState(epoch = "epoch-a", ready = true)
        val state = HomeUiState(original, originalSync, filter = HomeFilter.ARCHIVED)
        val selected = original.copy(profileId = "desktop-b")
        assertTrue(shouldResetHomeDesktop(state, selected, SynchronizationState(epoch = "epoch-b", ready = true)))
        assertFalse(shouldResetHomeDesktop(state, original.copy(rttMs = 42L), originalSync))
    }

    @Test fun `saved projects and chats restore only for the selected desktop`() {
        assertTrue(ownsSavedDesktopState("desktop-a", "desktop-a"))
        assertFalse(ownsSavedDesktopState("desktop-a", "desktop-b"))
        assertFalse(ownsSavedDesktopState(null, "desktop-b"))
        assertFalse(ownsSavedDesktopState("", ""))
    }

    @Test fun `projects with the same name retain every saved root even without a conversation`() {
        val projects = listOf(
            Json.of("id", "current", "name", "同名工作区", "roots",
                JSONArray().put(Json.of("path", "D:\\Work\\Picker-Current")).put(Json.of("path", "D:\\Tools\\Shared"))),
            Json.of("id", "archive", "name", "同名工作区", "roots",
                JSONArray().put(Json.of("path", "D:\\Archive\\Picker-Archive"))),
            Json.of("id", "no-root", "name", "短项目"),
        )
        val result = normalize(null, emptyList(), emptyList(), projects, emptyList()).projects
        assertEquals(listOf("current", "archive", "no-root"), result.map { it.id })
        assertTrue(result.all { it.threadCount == 0 })
        assertEquals(listOf("current", "archive"), result.filter { it.matches("同名") }.map { it.id })
        assertEquals(listOf("current"), result.filter { it.matches("work/picker-current") }.map { it.id })
        assertEquals("D:\\Tools\\Shared", result.first().matchingRoot("d:/tools/shared"))
        assertEquals(listOf("no-root"), result.filter { it.matches("短项目") }.map { it.id })
    }

    @Test fun `running and project filters use the same normalized thread identity`() {
        val shell = DesktopSidebar.parse(Json.of("version", 1, "revision", "r9", "roots", JSONArray()
            .put(Json.of("kind", "folder", "key", "pinned", "label", "置顶", "expanded", true, "children", JSONArray()
                .put(leaf("a", "项目重构", "one", "inProgress", 42))))
            .put(Json.of("kind", "folder", "key", "project:one", "label", "Remote", "expanded", true, "children", JSONArray()
                .put(leaf("a", "项目重构", "one", "inProgress", 42))
                .put(leaf("b", "归档验证", "one", "idle", 9))))))
        val pending = PendingRequestUiState.from(Json.of("requestId", "ask-1", "method", "item/tool/requestUserInput", "params",
            Json.of("threadId", "a", "questions", JSONArray().put(Json.of("id", "q", "header", "确认", "isOther", true,
                "options", JSONArray().put(Json.of("label", "继续", "description", "开始下一步")))))))!!
        val native = Json.of("id", "a", "cwd", "D:/projects/codex-remote-workspace", "name", "旧标题")
        val catalog = normalize(shell, listOf(native), listOf(Json.of("id", "gone", "name", "先前会话")), emptyList(), listOf(pending))
        assertEquals(2, catalog.projects.single().threadCount)
        assertEquals(listOf("a", "b"), catalog.active.map { it.id })
        assertEquals(1, catalog.active.first().pendingCount)
        assertTrue(catalog.active.first().pinned)
        assertTrue(pending.questions.single().allowsCustomAnswer)
        assertEquals("开始下一步", pending.questions.single().options.single().description)
        val state = HomeUiState(ConnectionState(), SynchronizationState(), threads = catalog.active, archivedThreads = catalog.archived)
        assertEquals(listOf("a"), state.copy(filter = HomeFilter.RUNNING).visibleThreads.map { it.id })
        assertEquals(listOf("a"), state.copy(query = "codex-REMOTE").visibleThreads.map { it.id })
        assertEquals(listOf("gone"), state.copy(filter = HomeFilter.ARCHIVED).visibleThreads.map { it.id })
    }

    @Test fun waitingHintsAreVerifiedDeduplicatedAndClearedByLiveStatus() {
        val status = Json.of("type", "active", "activeFlags", JSONArray().put("waitingOnUserInput"))
        val node = leaf("a", "确认方案", "one", "active", 42).put("status", status)
        val sidebar = DesktopSidebar.parse(DesktopSidebar.parse(Json.of("version", 1, "revision", "r9",
            "roots", JSONArray().put(node))).snapshot())
        fun state(live: Map<String, String> = emptyMap(), verified: Boolean = true): HomeUiState {
            val catalog = normalize(sidebar, emptyList(), emptyList(), emptyList(), emptyList(),
                threadStatuses = live, verifiedSidebar = verified)
            return HomeUiState(ConnectionState(), SynchronizationState(ready = true), threads = catalog.active)
        }
        val home = state()
        assertTrue(home.waiting.single().question)
        assertTrue(home.waiting.single().request == null)
        assertTrue(state(mapOf("a" to "active")).waiting.isEmpty())
        assertTrue(state(verified = false).waiting.isEmpty())
        assertTrue(home.copy(synchronization = SynchronizationState()).waiting.isEmpty())
        val request = PendingRequestUiState.from(Json.of("requestId", "ask", "method", "item/tool/requestUserInput",
            "params", Json.of("threadId", "a")))!!
        assertEquals(request, home.copy(pending = listOf(request)).waiting.single().request)
        val idle = home.threads.first().copy(status = "idle")
        val pending = home.copy(filter = HomeFilter.RUNNING, threads = listOf(idle), pending = listOf(request))
        assertEquals("a", pending.visibleThreads.single().id)
        assertTrue(pending.copy(pending = emptyList()).visibleThreads.isEmpty())
        val native = normalize(null, listOf(Json.of("id", "s", "status", status)), emptyList(), emptyList(), emptyList())
        assertEquals(local.codex.remote.ThreadAttention.QUESTION, native.active.single().attention)
    }

    @Test fun `running view retains a desktop turn when the directory refresh still reports idle`() {
        val folder = Json.of("kind", "folder", "key", "project:desktop", "label", "需求", "expanded", true,
            "children", JSONArray().put(leaf("desktop-chat", "桌面开始的会话", "desktop", "idle", 42))
                .put(leaf("idle-chat", "已完成会话", "desktop", "idle", 9)))
        val sidebar = DesktopSidebar.parse(Json.of("version", 1, "revision", "stale", "roots", JSONArray().put(folder)))

        fun home(status: Map<String, String>): HomeUiState {
            val catalog = normalize(sidebar, emptyList(), emptyList(), emptyList(), emptyList(), threadStatuses = status)
            return HomeUiState(ConnectionState(), SynchronizationState(ready = true), filter = HomeFilter.RUNNING,
                selectedProject = "desktop", threads = catalog.active, desktopFolders = catalog.folders)
        }

        assertTrue(home(emptyMap()).visibleThreads.isEmpty())
        val running = home(mapOf("desktop-chat" to "inProgress"))
        assertEquals(listOf("desktop-chat"), running.visibleThreads.map { it.id })
        assertEquals("需求", running.visibleThreads.single().projectName)
        assertEquals(sidebar.roots(), running.desktopFolders)
        assertTrue(home(mapOf("desktop-chat" to "completed")).visibleThreads.isEmpty())
    }

    @Test fun `timeline freezes live rows and retains the exact async question bindings`() {
        val timeline = Timeline()
        timeline.accept("item/agentMessage/delta", Json.of("itemId", "live", "turnId", "one", "delta", "正在**"))
        val before = timeline.view()
        timeline.accept("item/agentMessage/delta", Json.of("itemId", "live", "turnId", "one", "delta", "分析**"))
        val after = timeline.view()
        assertEquals("正在**", before.rows().single().text())
        assertEquals("正在**分析**", after.rows().single().text())

        val original = Json.of("id", "call_test", "type", "agentMessage", "text", "继续吗？\n- 好", "delivery", "async",
            "questions", JSONArray().put(Json.of("index", 3, "title", "继续吗？", "options", JSONArray().put("好"))))
        timeline.accept("item/completed", Json.of("turnId", "one", "item", original))
        timeline.sent("answer-1", ConversationQuestions.encode(listOf(ConversationQuestions.Reply("call_test", 3, "继续吗？", "稍后"))))
        val prompt = timeline.renderedItem("call_test")!!
        val answered = timeline.renderedItem("answer-1")!!
        assertTrue(prompt.questionFallback())
        assertEquals(listOf("好"), prompt.questions().single().options())
        assertEquals(3, prompt.questions().single().index())
        assertEquals("稍后", answered.text())
        assertEquals("call_test", answered.questionReplies().single().itemId())
    }

    @Test fun `native pagination retains overlapping live items and requests the exact older cursor`() = runTest {
        val timeline = Timeline()
        timeline.mergeEntries(listOf(entry("existing")), "", timeline.revision())
        val cursors = mutableListOf<String>()
        val history = SessionHistory("chat", timeline, { it == "thread/items/list" }) { method, args ->
            assertEquals("thread/items/list", method)
            assertEquals("desc", args.getString("sortDirection"))
            val cursor = Json.string(args, "cursor")
            cursors += cursor
            when (cursor) {
                "" -> page("catch-up", entry("newest"))
                "catch-up" -> page("earlier", entry("existing"))
                "earlier" -> page("", entry("first"))
                else -> error("Unexpected cursor $cursor")
            }
        }
        history.refresh()
        assertFalse(history.hasGap)
        assertTrue(history.canLoadEarlier)
        history.loadEarlier()
        assertEquals(listOf("", "catch-up", "earlier"), cursors)
        assertEquals(listOf("first", "existing", "newest"), timeline.view().rows().map { it.id() })
        assertFalse(history.canLoadEarlier)
    }

    @Test fun `oversized history pages shrink while keeping tool output deferred`() = runTest {
        val timeline = Timeline()
        val attempts = mutableListOf<Int>()
        val history = SessionHistory("chat", timeline, { it == "thread/items/list" }) { _, args ->
            attempts += args.getInt("limit")
            val deferred = args.getJSONObject("deferOutput")
            assertTrue(deferred.getBoolean("commandExecution"))
            assertTrue(deferred.getBoolean("mcpToolCall"))
            if (args.getInt("limit") > 1) throw RemoteException("response too large")
            page("", entry("resumed"))
        }
        history.refresh()
        assertEquals(listOf(24, 6, 1), attempts)
        assertEquals("resumed", timeline.view().rows().single().id())
    }

    @Test fun `an oversized turn cannot keep a modern text history on its legacy cursor`() = runTest {
        val timeline = Timeline()
        timeline.mergeEntries(listOf(entry("saved")), "", timeline.revision())
        val requests = mutableListOf<String>()
        val history = SessionHistory("chat", timeline, { it in setOf("thread/turns/list", SessionHistory.CONVERSATION) }) { method, args ->
            requests += method
            if (method == "thread/turns/list") {
                assertEquals("notLoaded", args.getString("itemsView"))
                throw RemoteException("结果过大，请缩小页面大小后重试")
            }
            assertEquals("", Json.string(args, "cursor"))
            page("", entry("latest"), entry("saved"))
        }
        history.restoreCheckpoint(Json.of("legacyHistory", true, "olderCursor", "old-turn-cursor", "olderAnchor", "saved"))
        history.refresh()
        history.loadAllEarlier()
        assertEquals(listOf("thread/turns/list", SessionHistory.CONVERSATION), requests)
        assertEquals(listOf("saved", "latest"), timeline.view().rows().map { it.id() })
        assertFalse(history.checkpoint(timeline.conversationSnapshot()).optBoolean("legacyHistory"))
    }

    @Test fun `transfer progress is safe for empty exact and clamped byte counts`() {
        assertEquals(0f, UploadProgress(2, 0).fraction, 0f)
        assertEquals(0f, UploadProgress(-3, 100).fraction, 0f)
        assertEquals(0.25f, UploadProgress(1024, 4096).fraction, 0f)
        assertEquals(1f, UploadProgress(Long.MAX_VALUE, 4096).fraction, 0f)
    }

    @Test fun `legacy catalog timestamps normalize the native second and millisecond formats`() {
        val live = listOf(Json.of("id", "second", "recencyAt", 1795796050),
            Json.of("id", "milli", "updatedAt", 1795796050123L))
        val rows = normalize(null, live, emptyList(), emptyList(), emptyList()).active
        assertEquals(listOf(1795796050000L, 1795796050123L), rows.map { it.updatedAt })
    }

    private fun leaf(id: String, label: String, project: String, status: String, updated: Long): JSONObject =
        Json.of("kind", "thread", "threadId", id, "label", label, "projectId", project, "status", Json.of("type", status), "updatedAt", updated)

    @Test fun `late previous turn and empty pages cannot erase running commentary`() = runTest {
        val timeline = Timeline()
        val previous = entry("answer")
        timeline.mergeEntries(listOf(previous), "", timeline.revision())
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")))
        for (id in listOf("p1", "p2")) {
            timeline.accept("item/completed", Json.of("turnId", "live", "item",
                Json.of("type", "agentMessage", "id", id, "phase", "commentary", "text", id)))
        }
        var latest = page("", Json.of("id", "turn", "status", "completed"))
        val history = SessionHistory("chat", timeline, { true }) { method, _ ->
            if (method == "thread/turns/list") latest else page("", previous)
        }
        repeat(2) {
            history.refresh()
            assertEquals(listOf("answer", "p1", "p2"), timeline.view().rows().map { it.id() })
            assertEquals("live", timeline.activeTurn())
            latest = page("")
        }
        latest = page("", Json.of("id", "live", "status", "completed"))
        history.refresh()
        assertEquals("", timeline.activeTurn())
        assertEquals("live", timeline.latestTurn())
        // A stale summary can also arrive after completion. Only an explicit
        // revert should discard the newer messages.
        latest = page("", Json.of("id", "turn", "status", "completed"))
        history.refresh()
        assertEquals(listOf("answer", "p1", "p2"), timeline.view().rows().map { it.id() })
        assertEquals("live", timeline.latestTurn())
        timeline.clear()
        history.reset()
        history.refresh()
        assertEquals(listOf("answer"), timeline.view().rows().map { it.id() })
    }

    @Test fun `stale history before the first item cannot clear the new steering target`() = runTest {
        val timeline = Timeline()
        val previous = entry("answer")
        timeline.mergeEntries(listOf(previous), "", timeline.revision())
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")))
        val history = SessionHistory("chat", timeline, { true }) { method, _ ->
            if (method == "thread/turns/list") page("", Json.of("id", "turn", "status", "completed"))
            else page("", previous)
        }
        history.refresh()
        assertEquals("live", timeline.activeTurn())
        assertEquals("live", timeline.latestTurn())
    }

    @Test fun `a quiet stream poll cannot truncate text or reopen finished commentary`() {
        val timeline = Timeline()
        fun progress(body: String) = Json.of("id", "p", "type", "agentMessage", "phase", "commentary", "text", body)
        fun poll(body: String) {
            timeline.mergeLiveTail(listOf(Json.of("turnId", "live", "item", progress(body))), timeline.revision())
        }
        timeline.accept("item/started", Json.of("turnId", "live", "item", progress("正在检查")))
        poll("正在")
        assertEquals("正在检查", timeline.renderedItem("p").text())
        poll("正在检查代码")
        assertEquals("正在检查代码", timeline.renderedItem("p").text())
        timeline.accept("item/completed", Json.of("turnId", "live", "item", progress("已检查")))
        poll("")
        assertTrue(timeline.renderedItem("p").settled())
        assertEquals("已检查", timeline.renderedItem("p").text())
    }

    @Test fun `completed turn survives stale and empty summaries after reopening`() = runTest {
        val original = Timeline()
        original.mergeEntries(listOf(entry("final").put("turnId", "new"), entry("old")), "", 0)
        original.syncLatestTurn(Json.of("id", "new", "status", "completed"), original.revision())
        for (summary in listOf(page(""), page("", Json.of("id", "turn", "status", "completed")))) {
            val timeline = Timeline()
            timeline.restore(original.conversationSnapshot())
            val history = SessionHistory("chat", timeline, { true }) { method, _ ->
                if (method == "thread/turns/list") summary else page("", entry("old"))
            }
            history.refresh()
            assertEquals(listOf("old", "final"), timeline.view().rows().map { it.id() })
            assertEquals("new", timeline.latestTurn())
        }
    }

    @Test fun `interrupted 1381 item scan retains latest reply and recovers 37 updates on retry`() = runTest {
        val timeline = Timeline()
        timeline.syncLatestTurn(Json.of("id", "turn", "status", "completed"), 0)
        val messages = listOf("final") + (37 downTo 1).map { "p$it" } + "prompt"
        val counts = listOf(4, 2, 3, 1, 3, 2, 4, 3, 1, 1, 2, 1, 4, 1, 1, 1, 2, 3)
        var interrupted = true
        val history = SessionHistory("chat", timeline, { it == SessionHistory.CONVERSATION }) { _, args ->
            val index = args.optInt("cursor", 0)
            if (interrupted && index == 7) throw RemoteException("connection interrupted")
            val rows = messages.drop(counts.take(index).sum()).take(counts[index]).map { entry(it) }
            page(if (index == counts.lastIndex) "" else (index + 1).toString(), *rows.toTypedArray())
        }
        assertTrue(runCatching { history.recoverLatestTurn() }.exceptionOrNull() is RemoteException)
        assertEquals("final", timeline.view().rows().lastOrNull()?.id())
        interrupted = false
        history.recoverLatestTurn()
        assertEquals(messages.reversed(), timeline.view().rows().map { it.id() })
    }

    @Test fun `cached forward position cannot delay or hide a new final answer`() = runTest {
        val timeline = Timeline()
        timeline.mergeEntries(listOf(entry("old")), "", 0)
        val history = SessionHistory("chat", timeline, { it == SessionHistory.CONVERSATION }) { _, args ->
            assertEquals("desc", args.getString("sortDirection"))
            if (args.has("cursor")) throw RemoteException("offline")
            page("older", entry("final").put("turnId", "new"))
        }
        history.restoreCheckpoint(Json.of("forwardCursor", "stale"))
        var visible = false
        val result = runCatching { history.refresh { visible = timeline.renderedItem("final") != null } }
        assertTrue(result.exceptionOrNull() is RemoteException)
        assertTrue(visible)
    }

    @Test fun visibleCachedTurnRecoversTwoPagesAndPublishesPureReordering() = runTest {
        val timeline = Timeline()
        timeline.mergeEntries(listOf(entry("p2"), entry("p1")), "", 0)
        val newest = listOf("final", "p6", "p5", "p4", "p3")
        val history = SessionHistory("chat", timeline, { true }) { method, args ->
            when {
                method == "thread/turns/list" -> page("", Json.of("id", "turn", "status", "completed"))
                args.has("cursor") -> page("", entry("p2"), entry("p1"))
                else -> page("older", *newest.map(::entry).toTypedArray())
            }
        }
        val expected = listOf("p1", "p2") + newest.reversed()
        repeat(2) {
            history.recheckVisibleTurn {}
            assertEquals(expected, timeline.view().rows().map { it.id() })
        }
        assertTrue(timeline.mergeLiveTail(expected.map(::entry), timeline.revision()))
        assertTrue(history.recoverLatestTurn())
        assertEquals(expected, timeline.view().rows().map { it.id() })
    }

    @Test fun desktopPagesRestoreScrambledCachedTurnsWithEmptyToolPage() = runTest {
        val timeline = Timeline()
        val expected = listOf("a1", "a2", "b1", "b2", "c1", "c2")
        fun message(id: String) = entry(id).put("turnId", id.take(1))
        timeline.mergeEntries(listOf("a1","c2","b1","c1","b2","a2").map(::message), "", 0)
        val history = SessionHistory("chat", timeline, { it == SessionHistory.CONVERSATION }) { _, args ->
            when (args.optString("cursor")) {
                "" -> page("tools", message("c2"), message("c1"))
                "tools" -> page("middle")
                "middle" -> page("start", message("b2"), message("b1"))
                else -> page("", message("a2"), message("a1"))
            }
        }
        history.restoreCheckpoint(Json.of("needOlderCursor", true))
        history.refresh()
        history.loadAllEarlier()
        assertEquals(expected, timeline.view().rows().map { it.id() })
    }

    @Test fun repeatedDesktopScansKeepLocalSteerAndReorderKnownMessagesOnly() {
        val timeline = Timeline()
        timeline.mergeEntries(listOf(entry("p1"), entry("p2")), "", 0)
        timeline.sent("local", "turn", "补充说明", emptyList(), false, "p2")
        assertTrue(timeline.orderConversation(linkedSetOf("p2", "p1")))
        assertEquals(listOf("p1", "local", "p2"), timeline.view().rows().map { it.id() })
        assertFalse(timeline.orderConversation(linkedSetOf("p2", "p1")))
    }

    private fun entry(id: String): JSONObject = Json.of("turnId", "turn", "completedAtMs", 1, "item",
        Json.of("id", id, "type", "agentMessage", "text", id))

    private fun page(cursor: String, vararg entries: JSONObject): JSONObject =
        Json.of("nextCursor", cursor, "data", JSONArray(entries.toList()))
}
