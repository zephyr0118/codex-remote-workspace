package local.codex.remote

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import local.codex.remote.data.local.PreferencesStore
import local.codex.remote.data.local.ResultInbox
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.PendingRequestUiState
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.data.remote.SynchronizationState
import local.codex.remote.ui.home.HomeActions
import local.codex.remote.ui.home.HomeScreen
import local.codex.remote.data.model.ComposerUiState
import local.codex.remote.data.model.HistoryUiState
import local.codex.remote.data.model.SessionHistory
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.data.remote.ConnectionState
import local.codex.remote.ui.chat.ChatComposer
import local.codex.remote.ui.chat.ChatTopBar
import local.codex.remote.ui.chat.conversationTitle
import local.codex.remote.ui.chat.ChatComposerActions
import local.codex.remote.ui.chat.ChatConnectionStatus
import local.codex.remote.ui.chat.ChatMessageActions
import local.codex.remote.ui.chat.ChatMessageList
import local.codex.remote.ui.chat.ConversationEntry
import local.codex.remote.ui.chat.PhoneDownloads
import local.codex.remote.ui.chat.PhoneFile
import local.codex.remote.ui.chat.DownloadStatus
import local.codex.remote.ui.chat.receiveFile
import local.codex.remote.ui.components.LocalMarkdownFileLink
import local.codex.remote.ui.components.MarkdownFileLinks
import local.codex.remote.ui.chat.PermissionMode
import local.codex.remote.ui.chat.PermissionSheet
import local.codex.remote.ui.chat.PermissionState
import local.codex.remote.ui.chat.ProcessMessages
import local.codex.remote.ui.chat.SendMode
import local.codex.remote.ui.chat.conversationEntries
import local.codex.remote.ui.components.MarkdownRenderer
import local.codex.remote.ui.theme.CodexRemoteTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceUiTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val automation = runner.uiAutomation

    @Test fun permissionsNeedConfirmationAndRespectDesktopReadback() {
        val state = mutableStateOf(PermissionState(current = "ask"))
        val sent = mutableListOf<PermissionMode>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        PermissionSheet(state.value, true, true, {}, {}) { mode ->
                            sent.add(mode)
                            state.value = PermissionState(current = mode.wire, saved = true)
                        }
                    }
                }
            }
            await("当前 · 请求批准")
            SystemClock.sleep(450)
            capture("permission-options")
            tapNode(await("完全访问", exact = false))
            tap("应用到此会话")
            await("允许完全访问？")
            SystemClock.sleep(400)
            capture("permission-confirm")
            tap("取消")
            runner.waitForIdleSync()
            assertTrue(sent.isEmpty())
            tap("应用到此会话")
            tap("允许完全访问")
            await("已生效 · 完全访问")
            tapNode(await("只读", exact = false))
            tap("应用到此会话")
            await("已生效 · 只读")
            assertEquals(listOf(PermissionMode.FULL, PermissionMode.READ), sent)
        }
    }

    @Test fun saveConversationFileToDownloads() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        val context = runner.targetContext
        val bytes = ByteArray(700001) { (it % 251).toByte() }
        val downloads = PhoneDownloads(kotlinx.coroutines.MainScope())
        val path = """D:\Workspace\demo\artifacts\验收报告.zip"""
        val links = MarkdownFileLinks({ _, _ -> }, { source, name ->
            assertEquals(path, source)
            downloads.start(context, PhoneFile(source, name), null, { name }) { out, report ->
                receiveFile(Json.of("threadId", "t"), out, report) { method, args ->
                    if (method == "remote/file/open") Json.of("id", "test", "size", bytes.size)
                    else {
                        val start = args.getInt("offset")
                        val part = bytes.copyOfRange(start, minOf(start + 100000, bytes.size))
                        kotlinx.coroutines.delay(when (start) {
                            0 -> 380L
                            100000 -> 1400L
                            else -> 100L
                        })
                        Json.of("offset", start, "id", "test", "data", java.util.Base64.getEncoder().encodeToString(part),
                            "sha256", java.security.MessageDigest.getInstance("SHA-256").digest(part).joinToString("") { "%02x".format(it) })
                    }
                }
            }
        }, { true }, {})
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        androidx.compose.runtime.CompositionLocalProvider(LocalMarkdownFileLink provides links) {
                            Column(Modifier.safeDrawingPadding()) { MarkdownRenderer("[验收报告.zip]($path)") }
                            DownloadStatus(downloads) {}
                        }
                    }
                }
            }
            runner.waitForIdleSync()
            SystemClock.sleep(500)
            val node = awaitNode("文件名", freshTree = true) { it.isVisibleToUser && it.text?.toString()?.trim() == "验收报告.zip" }
            val area = Rect().also(node::getBoundsInScreen)
            runInput("input tap ${area.centerX()} ${area.centerY()}")
            awaitNode("下载到手机", freshTree = true) { matches(it, "下载到手机", true) }
            SystemClock.sleep(350)
            capture("file-options")
            assertNull(downloads.state.value)
            tap("下载到手机")
            await("正在下载")
            await("/s", exact = false)
            capture("file-saving")
            await("已保存到手机")
            val uri = checkNotNull(downloads.state.value?.uri)
            try {
                capture("file-done")
                assertTrue(context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }.contentEquals(bytes))
            } finally { context.contentResolver.delete(uri, null, null) }
        }
    }

    @Test fun shortFileLabelOpensAndCopiesTheUnshortenedPath() {
        val path = """D:\Workspace\demo\android\app\src\main\java\chat\ChatScreen.kt"""
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        Column(Modifier.safeDrawingPadding()) { MarkdownRenderer("$path:128") }
                    }
                }
            }
            val node = awaitNode("短路径") { it.isVisibleToUser && it.text?.toString()?.trim() == "ChatScreen.kt:128" }
            val area = Rect().also(node::getBoundsInScreen)
            runInput("input tap ${area.left + 80} ${area.centerY()}")
            await("第 128 行")
            await(path)
            tap("复制路径")
            await("已复制路径")
            val clipboard = runner.targetContext.getSystemService(ClipboardManager::class.java)
            runner.runOnMainSync { assertEquals(path, clipboard?.primaryClip?.getItemAt(0)?.text?.toString()) }
        }
    }

    @Test fun earlierProgressStopsStreamingWhenNextReplyIsComplete() {
        val timeline = Timeline()
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")))
        timeline.sent("user", "live", "优化月度支出页面", emptyList(), true, "")
        fun progress(method: String, id: String, text: String) {
            timeline.accept(method, Json.of("turnId", "live", "item",
                Json.of("type", "agentMessage", "phase", "commentary", "id", id, "text", text)))
        }
        progress("item/started", "first", "已经收到几个")
        fun current() = SessionUiState("test", "测试会话", connection = ConnectionState(),
            rows = timeline.view().rows(), activeTurn = timeline.activeTurn(), threadRunning = true,
            history = HistoryUiState(loaded = true))
        val session = mutableStateOf(current())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        Column(Modifier.safeDrawingPadding()) {
                            val title = conversationTitle("未命名会话", "", session.value.rows.first().bodyText())
                            ChatTopBar(title, "month-spend", ChatConnectionStatus.RUNNING, true, {}, {}, true, {}, {})
                            ChatMessageList(session.value, ChatMessageActions({}, {}, {}, { _, _, _ -> }, {}, {}, {}), Modifier)
                        }
                    }
                }
            }
            await("输出中")
            assertNull(findNow("未命名会话"))
            progress("item/completed", "next", "开始整理首页、月度分析和年度分析。")
            runner.runOnMainSync { session.value = current() }
            await("开始整理首页", exact = false)
            SystemClock.sleep(350)
            assertNull(findNow("输出中"))
            timeline.acceptDelta("item/agentMessage/delta", "live", "first", "界面建议。", 0)
            runner.runOnMainSync { session.value = current() }
            await("已经收到几个界面建议", exact = false)
            assertNull(findNow("输出中"))
            capture("stream-fixed")
        }
    }

    @Test fun runningMessagesSurviveLaggingHistoryAndContinueStreaming() {
        val timeline = Timeline()
        val old = Json.of("turnId", "old", "completedAtMs", 1, "item",
            Json.of("id", "answer", "type", "agentMessage", "text", "上一轮回答"))
        timeline.mergeEntries(listOf(old), "", timeline.revision())
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")))
        fun progress(id: String, body: String) {
            timeline.accept("item/completed", Json.of("turnId", "live", "item",
                Json.of("type", "agentMessage", "phase", "commentary", "id", id, "text", body)))
        }
        timeline.sent("phone", "live", "手机刚发的内容", emptyList(), true, "")
        progress("one", "第一步检查")
        progress("two", "第二步检查")
        val history = SessionHistory("test", timeline, { true }) { method, _ ->
            val item = if (method == "thread/turns/list") Json.of("id", "old", "status", "completed") else old
            Json.of("data", org.json.JSONArray().put(item))
        }
        fun current() = SessionUiState("test", "测试会话", connection = ConnectionState(),
            rows = timeline.view().rows(), activeTurn = timeline.activeTurn(), threadRunning = true,
            history = HistoryUiState(loaded = true))
        val session = mutableStateOf(current())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        ChatMessageList(session.value, ChatMessageActions({}, {}, {}, { _, _, _ -> }, {}, {}, {}),
                            Modifier.safeDrawingPadding())
                    }
                }
            }
            await("第二步检查", exact = false)
            kotlinx.coroutines.runBlocking { history.refresh(threadRunning = true) }
            timeline.mergeLiveTail(listOf(Json.of("turnId", "live", "item",
                Json.of("id", "empty", "type", "userMessage", "clientId", "phone"))), timeline.revision())
            progress("three", "第三步继续执行")
            runner.runOnMainSync { session.value = current() }
            await("第三步继续执行", exact = false)
            val prompt = Rect().also(await("手机刚发的内容")::getBoundsInScreen)
            val first = Rect().also(await("第一步检查", exact = false)::getBoundsInScreen)
            assertTrue(prompt.bottom <= first.top)
            await("第二步检查", exact = false)
            await("收起过程消息")
        }
    }

    @Test fun reopenLongTurnAfterInterruptedSync() {
        val timeline = Timeline()
        timeline.syncLatestTurn(Json.of("id", "long", "status", "completed"), 0)
        val counts = listOf(4, 2, 3, 1, 3, 2, 4, 3, 1, 1, 2, 1, 4, 1, 1, 1, 2, 3)
        var interrupted = true
        val history = SessionHistory("test", timeline, { it == SessionHistory.CONVERSATION }) { _, args ->
            val i = args.optInt("cursor", 0)
            if (i == 7 && interrupted) throw local.codex.remote.data.remote.RemoteException("offline")
            val rows = org.json.JSONArray()
            repeat(counts[i]) { offset ->
                val n = 38 - counts.take(i).sum() - offset
                val item = when (n) {
                    0 -> Json.of("id", "prompt", "type", "userMessage", "content",
                        org.json.JSONArray().put(Json.of("type", "text", "text", "检查月度与年度统计")))
                    38 -> Json.of("id", "final", "type", "agentMessage", "phase", "final_answer", "text", "月度与年度统计已核对完成。")
                    else -> Json.of("id", "step-$n", "type", "agentMessage", "phase", "commentary", "text", "正在核对第 $n 组数据")
                }
                rows.put(Json.of("item", item, "turnId", "long", "completedAtMs", 1))
            }
            Json.of("data", rows, "nextCursor", if (i < counts.lastIndex) (i + 1).toString() else "")
        }
        kotlinx.coroutines.runBlocking {
            assertTrue(runCatching { history.recoverLatestTurn() }.exceptionOrNull() is local.codex.remote.data.remote.RemoteException)
            assertEquals("final", timeline.view().rows().last().id())
            interrupted = false
            history.recoverLatestTurn()
        }
        val reopened = Timeline().apply { restore(timeline.conversationSnapshot()) }
        val rows = reopened.view().rows()
        assertEquals(listOf("prompt") + (1..37).map { "step-$it" } + "final", rows.map { it.id() })
        val session = SessionUiState("test", "测试会话", connection = ConnectionState(), rows = rows,
            latestTurn = "long", history = HistoryUiState(loaded = true))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        ChatMessageList(session, ChatMessageActions({}, {}, {}, { _, _, _ -> }, {}, {}, {}),
                            Modifier.safeDrawingPadding())
                    }
                }
            }
            await("月度与年度统计已核对完成", exact = false)
            capture("long-reopened")
        }
    }

    @Test fun recoverMissingProcessPagesInOrder() {
        val timeline = Timeline()
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")))
        timeline.sent("phone", "live", "帮我检查这次更新", emptyList(), true, "")
        val messages = listOf("开始检查更新", "核对文件路径", "检查文档预览", "验证安装包")
        fun event(i: Int) = Json.of("turnId", "live", "completedAtMs", 1, "item",
            Json.of("id", "step-$i", "type", "agentMessage", "phase", "commentary", "text", messages[i]))
        timeline.mergeLiveTail(listOf(event(3), event(0)), timeline.revision())
        val history = SessionHistory("test", timeline, { it == SessionHistory.CONVERSATION }) { _, args ->
            when (Json.string(args, "cursor")) {
                "" -> Json.of("data", org.json.JSONArray().put(event(3)), "nextCursor", "tools")
                "tools" -> Json.of("data", org.json.JSONArray(), "nextCursor", "older")
                "older" -> Json.of("data", org.json.JSONArray().put(event(2)).put(event(1)).put(event(0)))
                else -> error("Unexpected cursor")
            }
        }
        fun current() = SessionUiState("test", "测试会话", connection = ConnectionState(),
            rows = timeline.view().rows(), activeTurn = timeline.activeTurn(), threadRunning = true,
            history = HistoryUiState(loaded = true))
        val session = mutableStateOf(current())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        ChatMessageList(session.value, ChatMessageActions({}, {}, {}, { _, _, _ -> }, {}, {}, {}),
                            Modifier.safeDrawingPadding())
                    }
                }
            }
            await(messages.last(), exact = false)
            await(messages.first(), exact = false)
            capture("gap-before")
            kotlinx.coroutines.runBlocking { assertTrue(history.refreshLiveTail("live")) }
            runner.runOnMainSync { session.value = current() }
            await(messages[1], exact = false)
            val bounds = messages.map { text -> Rect().also(await(text, exact = false)::getBoundsInScreen) }
            assertTrue(bounds.zipWithNext().all { (first, second) -> first.bottom <= second.top })
            assertEquals(5, timeline.view().rows().size)
            capture("gap-after")
        }
    }

    @Test fun switchingDoesNotManufactureAStop() {
        val timeline = Timeline()
        val id = "alpha"
        timeline.accept("turn/started", Json.of("turn", Json.of("id", id)))
        timeline.accept("item/completed", Json.of("turnId",id,"item",
            Json.of("id","q","type","agentMessage","text","正在核对项目改动")))
        val old = Json.of("id",id,"status","interrupted")
        timeline.syncLatestTurn(old,timeline.revision())
        fun session() = timeline.view().let { view ->
            SessionUiState("test","跨账号核对",connection=ConnectionState(),
                ready=true,rows=view.rows(),latestTurn=id,latestStatus=view.latestStatus(),
                activeTurn=view.activeTurn(),history=HistoryUiState(loaded=true))
        }
        val state = mutableStateOf(session())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        ChatMessageList(state.value, ChatMessageActions({}, {}, {}, { _, _, _ -> }, {}, {}, {}),
                            Modifier.safeDrawingPadding(), jumpToLatest=false,onJumpHandled={})
                    }
                }
            }
            await("本轮结果待核实", false)
            assertTrue(findNow("本轮已停止") == null)
            capture("switch-checking")
            scenario.onActivity {
                timeline.acceptDelta("item/agentMessage/delta",id,"final","继续核对",0)
                check(timeline.activeTurn() == id)
                val item = Json.of("turnId",id,"item",Json.of("id","final","type","agentMessage","text","FINAL-370"))
                repeat(2) { timeline.accept("item/completed",item) }
                timeline.accept("turn/completed",Json.of("turn",Json.of("id",id,"status","completed")))
                timeline.syncLatestTurn(old,timeline.revision())
                state.value=session()
            }
            await("FINAL-370",false)
            check(state.value.latestStatus=="completed")
            assertTrue(state.value.rows.count { it.bodyText()=="FINAL-370" } == 1)
            assertTrue(findNow("本轮已停止")==null)
            capture("switch-recovered")
        }
    }

    @Test fun refreshOnlyTheLastAccount() {
        val clock = 1798250400000L
        val last = DesktopAccount("r", "r***@example.test", "", true, "available", null,
            listOf(QuotaWindow(30, 10080, clock / 1000 + 69000, "codex/secondary", "cockpit", clock - 3600000)))
        val first = last.copy(id = "c", label = "c***@example.test",
            windows = listOf(QuotaWindow(39, 43200, clock / 1000 + 1100000, "codex/primary", "cockpit", clock)))
        val state = mutableStateOf(DesktopAccounts("c", listOf(first,last), bridgeNowMs=clock,targetedQuota=true))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        local.codex.remote.ui.home.CockpitAccountDialog("电脑 A",
                            AccountSwitchUiState("lab", state.value), true, false, { _, _ -> error("no switching") },
                            { error("no bulk refresh") }, {}, {}, {}, onRefreshAccount = { id ->
                                check(id == last.id)
                                state.value = state.value.copy(accounts = listOf(first, last.copy(
                                    windows = listOf(last.windows.single().copy(usedPercent=0,sampledAtMs=clock)))))
                            })
                    }
                }
            }
            await("历史 · 剩余 70%", false)
            capture("weekly-history")
            tap("单独核实 r***@example.test 额度")
            await("剩余 100%", false)
            await("剩余 61%", false)
            capture("weekly-confirmed")
        }
    }

    @Test fun quotaBoundaryIsNotARefill() {
        val clock = 1798250400000L
        val initial = DesktopAccount("a", "开发组", "工作区 A", true, "available", null,
            listOf(QuotaWindow(98,300,clock/1000,"codex/primary","cockpit",clock-60000),
                QuotaWindow(39,10080,clock/1000+86400,"codex/secondary","cockpit",clock-60000)))
        val state = mutableStateOf(DesktopAccounts("a", listOf(initial), bridgeNowMs = clock-60000))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        local.codex.remote.ui.home.CockpitAccountDialog("电脑 A",
                            AccountSwitchUiState("lab", state.value), true, false, { _, _ -> },
                            { state.value = DesktopAccounts("a",listOf(initial.copy(windows = listOf(
                                initial.windows.first().copy(usedPercent=7,resetsAt=clock/1000+18000,
                                    sampledAtMs=clock+120000),initial.windows.last()))),bridgeNowMs=clock+120000) },
                            {},{}, {})
                    }
                }
            }
            await("剩余 2%", false)
            capture("quota-before")
            scenario.onActivity { state.value = DesktopAccounts("a",listOf(initial),bridgeNowMs=clock-1500) }
            await("已到重置时间，待核实",false)
            await("剩余 61%",false)
            capture("quota-expired")
            tap("刷新")
            await("剩余 93%",false)
            await("剩余 61%",false)
            capture("quota-confirmed")
        }
    }

    @Test fun accountWorkerRecoveryRefreshesWithoutSubmitting() {
        val offline = mutableStateOf(true)
        val dark = mutableStateOf(false)
        val refreshes = java.util.concurrent.atomic.AtomicInteger()
        val submits = java.util.concurrent.atomic.AtomicInteger()
        fun account(id: String, reason: String = "") = DesktopAccount(id, id + "***@example.org", "",
            reason.isEmpty(), "available", true, listOf(QuotaWindow(0, 10080, null)), reason)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = dark.value) {
                        val reason = if (offline.value) "WORKER_OFFLINE" else ""
                        val catalog = DesktopAccounts("r", listOf(account("r"), account("d", reason).copy(viaCockpit = true),
                            account("s"), account("c", "UNSUPPORTED_ID")), reason, runningSwitch = true, running = 2)
                        local.codex.remote.ui.home.CockpitAccountDialog("开发电脑",
                            AccountSwitchUiState("demo", catalog, readyToSwitch = true), true, false,
                            { _, _ -> submits.incrementAndGet() }, { refreshes.incrementAndGet(); offline.value = false },
                            {}, {}, {})
                    }
                }
            }
            await("电脑端切换服务离线", exact = false)
            SystemClock.sleep(450)
            capture("account-offline")
            tapNode(await("d***@example.org", exact = false))
            SystemClock.sleep(200)
            assertTrue(findNow("确认切换账号") == null)
            awaitNode("服务自动恢复", timeoutMs = 10000, freshTree = true) { refreshes.get() == 1 && matches(it, "d***@example.org", false) }
            SystemClock.sleep(550)
            capture("account-ready")
            tapNode(await("d***@example.org", exact = false))
            await("确认切换账号")
            await("已检测到 2 个会话正在运行。")
            await("Cockpit 切换可能重启桌面端", exact = false)
            SystemClock.sleep(450)
            capture("account-running")
            tap("取消")
            scenario.onActivity { dark.value = true }
            SystemClock.sleep(650)
            capture("account-dark")
            assertTrue(submits.get() == 0)
        }
    }

    @Test fun waitingRequestsVisibleBeforeOpeningThread() {
        val ask = PendingRequestUiState.from(Json.of("requestId", "ask", "method", "item/tool/requestUserInput",
            "params", Json.of("threadId", "q", "questions", org.json.JSONArray().put(
                Json.of("id", "one", "question", "这次需要同时更新平板布局吗？")))))!!
        val approval = PendingRequestUiState.from(Json.of("requestId", "allow", "method", "item/commandExecution/requestApproval",
            "params", Json.of("threadId", "p", "reason", "需要运行完整的回归测试。")))!!
        val original = HomeUiState(ConnectionState(state = RemoteLink.State.ONLINE, profileId = "test"),
            SynchronizationState(ready = true), filter = HomeFilter.RUNNING, verifiedCatalog = true,
            threads = listOf(
                ThreadUiState("r", "检查同步性能", projectName = "服务端", status = "active", preview = "正在分析同步耗时…"),
                ThreadUiState("q", "调整会话列表布局", projectName = "移动端", status = "active", attention = ThreadAttention.QUESTION),
                ThreadUiState("p", "验证任务恢复逻辑", projectName = "桌面桥接", status = "active", attention = ThreadAttention.APPROVAL)))
        val state = mutableStateOf(original)
        val switcher = mutableStateOf(false)
        val opened = java.util.concurrent.atomic.AtomicReference("")
        val actions = HomeActions({}, {}, {}, {}, {}, {}, {}, {}, {}, {}, { opened.set(it) }, { _, _ -> },
            { _, _ -> }, { _, _ -> }, { thread, request -> opened.set("$thread/$request") }, {}, {}, {})
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = switcher.value) {
                        HomeScreen(state.value, actions, computer = "开发电脑")
                        if (switcher.value) local.codex.remote.ui.home.SessionSwitcher(state.value, "r", listOf("p"),
                            emptySet(), { switcher.value = false }, { opened.set(it) })
                    }
                }
            }
            await("共 2 项需要你处理", exact = false)
            SystemClock.sleep(600)
            capture("waiting-flags")
            scenario.onActivity { state.value = original.copy(pending = listOf(ask, approval)) }
            await("这次需要同时更新平板布局吗？", exact = false)
            await("需要运行完整的回归测试。", exact = false)
            SystemClock.sleep(400)
            capture("waiting-home")
            tapNode(await("共 2 项需要你处理", exact = false))
            await("待处理 · 2", exact = false)
            SystemClock.sleep(500)
            capture("waiting-inbox")
            tapNode(await("需要运行完整的回归测试。", exact = false))
            SystemClock.sleep(550)
            assertTrue(opened.get() == "p/allow")
            scenario.onActivity { state.value = original.copy(threads = original.threads.map { it.copy(attention = ThreadAttention.NONE) }) }
            SystemClock.sleep(700)
            assertTrue(findNow("共 2 项需要你处理") == null)
            capture("waiting-resolved")
            scenario.onActivity {
                state.value = original.copy(pending = listOf(ask, approval))
                switcher.value = true
            }
            await("切换会话")
            SystemClock.sleep(600)
            capture("waiting-switcher")
            tapNode(await("这次需要同时更新平板布局吗？", exact = false))
            SystemClock.sleep(500)
            assertTrue(opened.get() == "q")
        }
    }

    @Test fun mathFormulasRenderOffline() {
        val sample = """
            \[ 4932\div2=2466\ \mathrm{mAh} \]
            因此不能再将 4932 乘以 2，也不能将 2466 直接除以 5400。

            ### 5.2 根据典型容量计算
            以宣传和系统使用的 5400 mAh 作为基准：
            \[
            SOH=\frac{4932}{5400}\times100\%
            \]
            得到 **91.33%**，对应容量损失为
            [ 5400-4932=468\ \mathrm{mAh} ]
            容量衰减：
            $$\frac{468}{5400}\times100\%=8.67\%$$

            ### 5.3 根据额定容量计算
            以额定容量 5260 mAh 作为基准：
            \[SOH=\frac{4932}{5260}\times100\%\]

            行内公式 \(E=mc^2\) 和 `x_1` 代码。
        """.trimIndent()
        val dark = mutableStateOf(false)
        val body = mutableStateOf(sample)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = dark.value) {
                        Surface(Modifier.fillMaxSize()) {
                            Column(Modifier.safeDrawingPadding().padding(16.dp)) { MarkdownRenderer(body.value) }
                        }
                    }
                }
            }
            await("5.3 根据额定容量计算")
            SystemClock.sleep(1000)
            capture("math-light")
            for (part in listOf("4932\\div", "SOH=\\frac{4932}{5400}", "5400-4932", "\\frac{468}", "SOH=\\frac{4932}{5260}")) {
                awaitNode("公式 " + part, timeoutMs = 5000) { matches(it, "公式 " + part, false) }
            }
            scenario.onActivity { dark.value = true }
            SystemClock.sleep(700)
            capture("math-dark")
            scenario.onActivity {
                body.value = """
                    ### 常用公式
                    根式与上下标 \(x_1=\sqrt{a^2+b^2}\)，以及行内分数 $\frac{1}{2}$。
                    \[\sum_{i=1}^{n}i=\frac{n(n+1)}{2}\]
                    \[\int_0^1 x^2\,dx=\frac{1}{3}\]
                    \[\begin{pmatrix}a&b\\c&d\end{pmatrix}\]
                    \[x_1+x_2+x_3+x_4+x_5+x_6+x_7+x_8+x_9+x_{10}\]
                    \[\unknown{raw}\]

                    | 项目 | 表达式 |
                    | --- | --- |
                    | 长度 | \(\sqrt{x_1^2+y_1^2}\) |
                """.trimIndent()
            }
            await("\\[\\unknown{raw}\\]")
            SystemClock.sleep(600)
            capture("math-more")
            val wide = await("公式 x_1+x_2", exact = false)
            val scroller = generateSequence(wide) { it.parent }.first { it.isScrollable }
            assertTrue(scroller.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            SystemClock.sleep(600)
            capture("math-scrolled")
            for (part in listOf("\\sum", "\\int", "\\begin{pmatrix}", "x_1+x_2")) {
                awaitNode("公式 " + part, timeoutMs = 5000) { matches(it, "公式 " + part, false) }
            }
        }
    }

    @Test fun expandedProgressDoesNotInvalidateTheFollowingReply() {
        val timeline = Timeline()
        fun reply(id: String, phase: String, body: String) {
            timeline.accept("item/completed", Json.of("turnId", "turn", "item",
                Json.of("type", "agentMessage", "phase", phase, "id", id, "text", body)))
        }
        for (i in 1..17) reply("step-$i", "commentary", "已核对 **第 $i 步** 的改动。")
        reply("result", "final_answer", "## 检查结果\n\n目录和会话均已核对完成。\n\n- 历史顺序正确\n- 草稿已保留\n\n\\[SOH=\\frac{4932}{5400}\\times100\\%\\]")
        val session = SessionUiState("test", "测试会话", connection = ConnectionState(),
            rows = timeline.view().rows(), latestTurn = "turn", history = HistoryUiState(loaded = true))
        val jump = mutableStateOf(false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        ChatMessageList(session, ChatMessageActions({}, {}, {}, { _, _, _ -> }, {}, {}, {}),
                            Modifier.safeDrawingPadding(), jumpToLatest = jump.value,
                            onJumpHandled = { jump.value = false })
                    }
                }
            }
            await("检查结果")
            tap("展开过程消息")
            await("收起过程消息")
            scenario.onActivity { jump.value = true }
            await("收起第 17 条过程消息")
            await("公式 SOH=", exact = false)
            await("引用回复")
            SystemClock.sleep(1_500)
            val draws = java.util.concurrent.atomic.AtomicInteger()
            val observer = android.view.ViewTreeObserver.OnDrawListener { draws.incrementAndGet() }
            scenario.onActivity { it.window.decorView.viewTreeObserver.addOnDrawListener(observer) }
            try {
                SystemClock.sleep(2_000)
            } finally {
                scenario.onActivity { it.window.decorView.viewTreeObserver.removeOnDrawListener(observer) }
            }
            android.util.Log.i("ProgressReplyQA", "idleDrawsInTwoSeconds=" + draws.get())
            capture("expanded-progress-reply")
            assertTrue("Unrequested redraw loop: " + draws.get(), draws.get() < 10)
            assertTrue(findNow("检查结果") != null)
            assertTrue(findNow("收起第 17 条过程消息") != null)
        }
    }

    @Test fun collapsingOneProcessMessageKeepsItsNeighborsAndFollowUpInOrder() {
        val timeline = Timeline()
        fun progress(id: String, text: String) {
            timeline.accept("item/completed", Json.of("turnId", "turn", "item",
                Json.of("type", "agentMessage", "phase", "commentary", "id", id, "text", text)))
        }
        progress("first", "第一条进展")
        progress("second", "第二条进展\n第二段内容")
        progress("third", "第三条进展")
        timeline.accept("item/completed", Json.of("turnId", "turn", "item",
            Json.of("type", "userMessage", "id", "follow", "content",
                org.json.JSONArray().put(Json.of("type", "text", "text", "补充要求")))))
        val entries = conversationEntries(timeline.view().rows())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        Column(Modifier.safeDrawingPadding()) {
                            entries.forEach { entry ->
                                when (entry) {
                                    is ConversationEntry.Group -> ProcessMessages(entry, "", null) { Text(it.text()) }
                                    is ConversationEntry.Message -> Text(entry.row.text())
                                }
                            }
                        }
                    }
                }
            }
            tap("展开过程消息")
            await("第二段内容", exact = false)
            tap("收起第 2 条过程消息")
            await("展开第 2 条过程消息")
            assertNull(findNow("第二条进展\n第二段内容"))
            fun top(text: String) = Rect().also(await(text)::getBoundsInScreen).top
            assertTrue(top("第一条进展") < top("第三条进展"))
            assertTrue(top("第三条进展") < top("补充要求"))
            tap("展开第 2 条过程消息")
            await("第二段内容", exact = false)
            tap("收起过程消息")
            await("展开过程消息")
            assertNull(findNow("第三条进展"))
        }
    }

    @Test fun runningComposerKeepsStopAndOffersQueueAndSteerOnlyForDrafts() {
        val draft = mutableStateOf(ComposerUiState(
            canQueue = true, model = "桌面代码模型 Pro", effort = "high", queueCount = 1
        ))
        val submissions = java.util.concurrent.LinkedBlockingQueue<SendMode>()
        val actions = ChatComposerActions(
            onTextChange = { draft.value = draft.value.copy(text = it) }, readDraft = { draft.value.text },
            onClearQuote = {}, onAttachments = {}, onRemoveAttachment = {}, onPreviewAttachment = {},
            onCancelUpload = {}, onChooseModel = {}, onQueue = {}, onStop = {},
            onSend = { submissions.add(it); draft.value = draft.value.copy(text = "") },
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    CodexRemoteTheme(darkTheme = false) {
                        Column(Modifier.safeDrawingPadding()) {
                            ChatComposer("thread", draft.value, ready = true, connection = ChatConnectionStatus.RUNNING,
                                running = true, activeTurn = "turn", methods = setOf(
                                    "turn/interrupt", "turn/steer", "model/list", "thread/queue/list"
                                ),
                                maxAttachments = 4, modelDisplayName = "桌面代码模型 Pro", focusRequested = false,
                                onFocusHandled = {}, actions = actions)
                        }
                    }
                }
            }
            await("停止当前执行")
            assertNull(findNow("排队"))
            assertNull(findNow("插队"))
            for ((label, mode) in listOf("排队" to SendMode.QUEUE, "插队" to SendMode.STEER)) {
                runner.runOnMainSync { actions.onTextChange("继续检查") }
                await("排队")
                await("插队")
                await("停止当前执行")
                if (mode == SendMode.QUEUE) capture("running-composer")
                tap(label)
                assertEquals(mode, submissions.poll(3, java.util.concurrent.TimeUnit.SECONDS))
                awaitNode("发送后收起排队和插队", freshTree = true) {
                    matches(it, "停止当前执行", true) && findNow("排队") == null && findNow("插队") == null
                }
            }
        }
    }

    @Test fun mainActivityShowsWorkspaceNavigation() {
        ActivityScenario.launch(MainActivity::class.java).use {
            await("打开导航")
            awaitNode("首页操作") { matches(it, "搜索会话", true) || matches(it, "连接电脑", true) }
            if (findNow("连接电脑") != null && findNow("搜索会话") == null) {
                tap("打开导航")
                await("检查更新", exact = false)
                assertNull(findNow("查找项目或会话"))
                assertNull(findNow("新增项目"))
            }
        }
    }

    @Test fun queuedForegroundStartCanStopWhenBackgroundConnectionIsDisabled() {
        val preferences = PreferencesStore.get(runner.targetContext)
        val previous = preferences.backgroundConnection.value
        try {
            runner.runOnMainSync { preferences.setBackgroundConnection(false) }
            ActivityScenario.launch(MainActivity::class.java).use { app ->
                app.onActivity { activity ->
                    ContextCompat.startForegroundService(activity, Intent(activity, BackgroundConnectionService::class.java))
                }
                // Keep the instrumentation process alive past Android's foreground start deadline.
                SystemClock.sleep(12_000L)
                await("打开导航")
                app.onActivity { assertTrue(!preferences.backgroundConnection.value) }
            }
        } finally {
            runner.runOnMainSync { preferences.setBackgroundConnection(previous) }
        }
    }

    @Test fun pairedFixtureKeepsAnUnsentDraftAcrossTabs() {
        val parameters = InstrumentationRegistry.getArguments()
        val fixture = parameters.getString("fixtureChat").orEmpty()
        val profile = parameters.getString("fixtureProfile").orEmpty()
        assumeTrue(fixture.isNotEmpty() && profile.isNotEmpty())
        ActivityScenario.launch(MainActivity::class.java).use {
            await(profile, exact = false)
            tap(fixture)
            await("桌面已连接", exact = false)
            val existing = parameters.getString("fixtureDraft").orEmpty()
            val draft = "v3-instrumented-draft"
            fun replaceDraft(text: String) {
                tap("给 Codex 发消息")
                runInput("input keycombination 113 29")
                runInput("input keyevent 67")
                if (text.isNotEmpty()) {
                    require(text.matches(Regex("[a-z0-9-]{1,100}")))
                    runInput("input text $text")
                }
            }
            replaceDraft(draft)
            try {
                await(draft, exact = false)
                tap("执行过程")
                tap("文件变更")
                await("当前轮暂无文件变更")
                tap("对话")
                await(draft, exact = false)
                tap("返回")
                tap(fixture)
                await(draft, exact = false)
            } finally {
                replaceDraft(existing)
            }
        }
    }

    @Test fun deterministicWhitespaceReplyRendersAndCanBeQuoted() = withRenderingFixture {
        sendFixture("preview-format-whitespace", "WHITESPACE-QA-END")
        await("空格验收：中文 API  beta joins  here\nexplicit break", exact = false)
        await("slash line\nnext line", exact = false)
        await("left\u00a0right，中文全角空格 left\u3000right", exact = false)
        capture("whitespace-reply")
        tap("引用回复")
        await("移除引用")
        runInput("input text qa-quote-draft")
        await("qa-quote-draft", exact = false)
        capture("quote-draft")
        tap("移除引用")
        tap("执行过程")
        tap("对话")
        await("qa-quote-draft", exact = false)
    }

    @Test fun airplaneModeShowsPhoneOfflineAndResumesTheSameDraft() = withRenderingFixture { scenario ->
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("networkRecoveryFixture") == "true" && Build.HARDWARE == "ranchu")
        assumeTrue(runInput("settings get global airplane_mode_on").trim() == "0")
        val wifi = runInput("settings get global wifi_on").trim() == "1"
        val cellular = runInput("settings get global mobile_data").trim() == "1"
        val recoverInBackground = args.getString("networkBackgroundFixture") == "true"
        val manager = checkNotNull(runner.targetContext.getSystemService(ConnectivityManager::class.java))
        val draft = "preview-format-whitespace"
        setNetworkDraft("preview-format-reconnect")
        try {
            runInput("cmd connectivity airplane-mode enable")
            runInput("svc wifi disable")
            runInput("svc data disable")
            val lostAt = awaitDefaultNetwork(manager, available = false)
            try {
                awaitLiveConnectionStatus("手机已断网", timeoutMs = 8_000L)
            } catch (failure: AssertionError) {
                val status = listOf("桌面已连接", "正在重连", "桌面离线").firstOrNull { text ->
                    automation.rootInActiveWindow?.let { root ->
                        find(root) { it.isVisibleToUser && matches(it, text, false) }
                    } != null
                }
                android.util.Log.i("CodexNetworkQa", "未及时识别手机断网，界面状态为 ${status.orEmpty()}")
                capture("phone-network-missing-status")
                throw failure
            }
            android.util.Log.i("CodexNetworkQa", "default-network-lost-to-ui-ms=${SystemClock.elapsedRealtime() - lostAt}")
            setNetworkDraft(draft)
            awaitNode("断网草稿提示", freshTree = true) {
                it.isVisibleToUser && matches(it, "手机网络已断开，草稿会保存在手机。", true)
            }
            awaitNode("草稿保留在输入框", freshTree = true) {
                it.isVisibleToUser && it.isEditable && matches(it, draft, true)
            }
            capture("phone-network-offline-draft")
            if (recoverInBackground) scenario.moveToState(Lifecycle.State.CREATED)
        } finally {
            runInput("cmd connectivity airplane-mode disable")
            runInput(if (wifi) "svc wifi enable" else "svc wifi disable")
            runInput(if (cellular) "svc data enable" else "svc data disable")
        }
        val restoredAt = awaitDefaultNetwork(manager, available = true)
        if (recoverInBackground) scenario.moveToState(Lifecycle.State.RESUMED)
        awaitLiveConnectionStatus("桌面已连接", timeoutMs = 15_000L)
        val send = awaitNode("重连后草稿可发送", timeoutMs = 5_000L, freshTree = true) {
            it.isVisibleToUser && it.isEnabled && matches(it, "发送消息", true)
        }
        android.util.Log.i("CodexNetworkQa", "default-network-restored-to-ready-ms=${SystemClock.elapsedRealtime() - restoredAt}")
        capture("phone-network-restored-draft")
        tapNode(send)
        // The fixture returns this marker only for the exact draft entered while offline.
        await("WHITESPACE-QA-END", exact = false)
    }

    private fun awaitLiveConnectionStatus(expected: String, timeoutMs: Long, exact: Boolean = false) {
        val statuses = listOf("手机已断网", "桌面已连接", "正在连接", "正在重连", "正在同步", "等待电脑上线", "桌面离线", "执行中")
        awaitNode(expected, timeoutMs, freshTree = true) { node ->
            (Build.VERSION.SDK_INT >= 34 || statuses.any { matches(node, it, false) } && node.refresh()) &&
                node.isVisibleToUser && matches(node, expected, exact)
        }
    }

    @Test fun relayLossShowsReconnectingAndPreservesRunningDraft() = withRenderingFixture {
        assumeTrue(InstrumentationRegistry.getArguments().getString("relayRecoveryFixture") == "true")
        val manager = checkNotNull(runner.targetContext.getSystemService(ConnectivityManager::class.java))
        enterFixturePrompt("preview-format-stop")
        await("停止当前执行")
        awaitLiveConnectionStatus("执行中", timeoutMs = 8_000L)
        val draft = "preview-format-steer"
        setNetworkDraft(draft)
        android.util.Log.i("CodexNetworkQa", "relay-cut-ready")
        awaitLiveConnectionStatus("正在重连", timeoutMs = 30_000L, exact = true)
        assertTrue("中转中断时手机仍有网络", manager.activeNetwork != null)
        awaitNode("正在重连时的草稿提示", freshTree = true) {
            it.isVisibleToUser && matches(it, "正在重连电脑，草稿会保存在手机。", true)
        }
        awaitNode("重连时保留插队草稿", freshTree = true) {
            it.isVisibleToUser && it.isEditable && matches(it, draft, true)
        }
        capture("relay-reconnecting-with-draft")
        android.util.Log.i("CodexNetworkQa", "relay-restore-ready")
        awaitLiveConnectionStatus("执行中", timeoutMs = 30_000L)
        val steer = awaitNode("重连后可以插队", freshTree = true) {
            it.isVisibleToUser && it.isEnabled && matches(it, "插队", true)
        }
        tapNode(steer)
        awaitLiveConnectionStatus("桌面已连接", timeoutMs = 20_000L)
        awaitNode("原草稿在回复结束后仍可见", freshTree = true) {
            it.isVisibleToUser && !it.isEditable && matches(it, draft, true)
        }
        capture("relay-restored-steering")
    }

    private fun setNetworkDraft(text: String) {
        val editor = awaitNode("会话草稿编辑框") { it.isEditable && it.isVisibleToUser }
        replaceEditorText(editor, text)
    }

    @Test fun largeAttachmentResumesAfterPhoneNetworkLoss() = withRenderingFixture {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("uploadRecoveryFixture") == "true" && Build.HARDWARE == "ranchu")
        assumeTrue(runInput("settings get global airplane_mode_on").trim() == "0")
        val baseline = args.getString("uploadRecoveryBaseline") == "true"
        val filename = "upload-resume-qa.zip"
        tap("添加附件")
        tap("文档")
        if (findNow(filename) == null) {
            val roots = findNow("Show roots") ?: findNow("显示根目录")
            if (roots != null) {
                tapNode(roots)
                val downloads = awaitNode("下载目录") {
                    it.isVisibleToUser && (matches(it, "Downloads", true) || matches(it, "下载", true))
                }
                tapNode(downloads)
            }
        }
        tap(filename)
        await("移除附件 $filename")
        awaitNode("附件可发送") { it.isVisibleToUser && it.isEnabled && matches(it, "发送消息", true) }
        tap("发送消息")
        val deadline = SystemClock.elapsedRealtime() + 6_000L
        var sentChunks = 0
        while (sentChunks < 2 && SystemClock.elapsedRealtime() < deadline) {
            val trace = runInput("logcat -d --pid=${android.os.Process.myPid()} -s CodexRemotePreview:D")
            sentChunks = trace.lineSequence().count { it.endsWith("发送 remote/attachment/chunk") }
            if (sentChunks < 2) SystemClock.sleep(100)
        }
        assertTrue("测试需要第二个分块进入等待回执的状态", sentChunks == 2)
        val wifi = runInput("settings get global wifi_on").trim() == "1"
        val cellular = runInput("settings get global mobile_data").trim() == "1"
        val manager = checkNotNull(runner.targetContext.getSystemService(ConnectivityManager::class.java))
        try {
            runInput("cmd connectivity airplane-mode enable")
            runInput("svc wifi disable")
            runInput("svc data disable")
            awaitDefaultNetwork(manager, available = false)
            if (!baseline) {
                await("等待网络恢复", exact = false)
                capture("upload-disconnected")
            }
            SystemClock.sleep(25_000L)
            if (baseline) {
                awaitNode("旧版上传失败", timeoutMs = 8_000L) {
                    it.isVisibleToUser && it.isEnabled && matches(it, "移除附件 $filename", true)
                }
                assertTrue(findNow("附件传输进度") == null)
                capture("upload-disconnected-before")
                return@withRenderingFixture
            }
            await("等待网络恢复", exact = false)
        } finally {
            runInput("cmd connectivity airplane-mode disable")
            runInput(if (wifi) "svc wifi enable" else "svc wifi disable")
            runInput(if (cellular) "svc data enable" else "svc data disable")
        }
        awaitDefaultNetwork(manager, available = true)
        await("USB 预览已连通", exact = false)
        await("桌面已连接", exact = false)
        capture("upload-completed")
    }

    private fun awaitDefaultNetwork(manager: ConnectivityManager, available: Boolean): Long {
        val until = SystemClock.elapsedRealtime() + 12_000L
        while (SystemClock.elapsedRealtime() < until) {
            if ((manager.activeNetwork != null) == available) return SystemClock.elapsedRealtime()
            SystemClock.sleep(100L)
        }
        throw AssertionError("Android default network availability did not become $available")
    }

    @Test fun deterministicRichReplyKeepsRaggedRowsAndCode() = withRenderingFixture {
        sendFixture("preview-format-rich", "RICH-QA-END")
        scrollUntil("全屏查看表格", towardStart = true)
        tap("全屏查看表格")
        await("a|b")
        await("line\ntwo")
        tap("复制已加载表格为 TSV")
        val clipboard = runner.targetContext.getSystemService(ClipboardManager::class.java)
        val expected = "Key\tValue\nfirst\t\nsecond\ta|b\nthird\tline two"
        var copied = ""
        repeat(15) {
            if (copied == expected) return@repeat
            runner.runOnMainSync {
                copied = clipboard?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            }
            SystemClock.sleep(140L)
        }
        assertEquals(expected, copied)
        capture("rich-table")
        tap("关闭全屏表格")
        scrollUntil("全屏阅读代码", towardStart = true)
        tap("全屏阅读代码")
        await("关闭全屏代码")
        await("val first = 1", exact = false)
        await("val last = 2", exact = false)
        capture("rich-code")
        tap("关闭全屏代码")
    }

    @Test fun desktopDriveLinkShowsOnlyItsLabelAndCopiesTheWindowsPath() = withRenderingFixture {
        val label = "本机已校验的 Windows 3.1.7 安装包"
        val path = "C:/Users/QA/AppData/Local/CodexRemoteBuild/bridge-317/codex-remote-windows-v3.1.7.zip"
        sendFixture("preview-format-windows-file-link", "FILE-LINK-QA-END")
        val link = awaitNode("简短的安装包链接") {
            it.isVisibleToUser && it.text?.toString()?.trim() == label
        }
        capture("windows-drive-link")
        tapNode(link)
        await("完整本机路径")
        await(path)
        capture("windows-drive-link-details")
        tap("复制路径")
        await("已复制路径")
        val clipboard = runner.targetContext.getSystemService(ClipboardManager::class.java)
        runner.runOnMainSync {
            assertEquals(path, clipboard?.primaryClip?.getItemAt(0)?.text?.toString())
        }
    }

    @Test fun deterministicLargeTableReachesLastRow() = withRenderingFixture {
        sendFixture("preview-format-table", "TABLE-QA-END")
        scrollUntil("全屏查看表格", towardStart = true)
        tap("全屏查看表格")
        await("关闭全屏表格")
        scrollUntil("QA-ROW-22", towardStart = false)
        await("item-22")
        capture("table-last-row")
        tap("关闭全屏表格")
    }

    @Test fun codeReaderNavigatesSearchAndExposesTheWideLineEnding() = withRenderingFixture {
        val baseline = InstrumentationRegistry.getArguments().getString("codeReaderBaseline") == "true"
        enterFixturePrompt("preview-format-reader")
        awaitNode("完整的代码块或结束标记") {
            it.isVisibleToUser && (matches(it, "145 行", true) || matches(it, "CODE-READER-QA-END", false))
        }
        scrollUntil("全屏阅读代码", towardStart = true)
        tap("全屏阅读代码")
        await("关闭全屏代码")
        fun fill(text: String) {
            val field = awaitNode("代码阅读器输入框") { it.isVisibleToUser && it.isEditable }
            replaceEditorText(field, text)
        }
        if (baseline) {
            assertTrue(findNow("跳到行") == null)
            fill("WIDE-SUFFIX-VERIFY")
            await("1 / 1")
        } else {
            fill("reader-match")
            await("1 / 2")
            await("reader-match-early", exact = false)
            tap("下一项")
            await("2 / 2")
            await("reader-match-late", exact = false)
            capture("code-reader-search")
            tap("上一项")
            await("1 / 2")
            val match = awaitNode("可选择的代码行") {
                it.isVisibleToUser && !it.isEditable && matches(it, "reader-match-early", false)
            }
            val matchArea = Rect().also(match::getBoundsInScreen)
            val windowArea = Rect().also { automation.rootInActiveWindow?.getBoundsInScreen(it) }
            assertTrue(matchArea.intersect(windowArea))
            val selectX = matchArea.left + matchArea.width() / 8
            val selectY = matchArea.centerY()
            val copySelection = runner.targetContext.getString(android.R.string.copy)
            val selectionClipboard = runner.targetContext.getSystemService(ClipboardManager::class.java)
            runner.runOnMainSync { selectionClipboard.setPrimaryClip(ClipData.newPlainText("QA", "unselected-qa")) }
            val service = automation.serviceInfo
            val flags = service.flags
            try {
                service.flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                automation.serviceInfo = service
                runner.waitForIdleSync()
                runInput("input touchscreen swipe $selectX $selectY $selectX $selectY 850")
                val copy = awaitNode(copySelection, timeoutMs = 8_000, includeAllWindows = true) {
                    it.isVisibleToUser && matches(it, copySelection, true)
                }
                capture("code-reader-selection")
                tapNode(copy)
            } finally {
                service.flags = flags
                automation.serviceInfo = service
            }
            var selectedText = "unselected-qa"
            repeat(15) {
                if (selectedText != "unselected-qa") return@repeat
                runner.runOnMainSync {
                    selectedText = selectionClipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                }
                SystemClock.sleep(140L)
            }
            assertTrue(selectedText.isNotBlank() && match.text.toString().contains(selectedText))
            await("关闭全屏代码")
            tap("清除代码搜索")
            tap("跳到行")
            await("行号")
            fill("999")
            await("第 1–145 行")
            tap("跳转")
            await("行号")
            fill("64")
            awaitNode("有效行号可跳转") { it.isVisibleToUser && it.isEnabled && matches(it, "跳转", true) }
            capture("code-reader-line-dialog")
            tap("跳转")
            await("64")
        }
        val wide = awaitNode("宽代码行") { it.isVisibleToUser && !it.isEditable && matches(it, "WIDE-SUFFIX-VERIFY", false) }
        val row = Rect().also(wide::getBoundsInScreen)
        val screen = Rect().also { automation.rootInActiveWindow?.getBoundsInScreen(it) }
        assertTrue(!row.isEmpty && !screen.isEmpty)
        repeat(8) {
            val start = screen.left + screen.width() * 85 / 100
            val end = screen.left + screen.width() * 16 / 100
            runInput("input swipe $start ${row.centerY()} $end ${row.centerY()} 240")
        }
        capture(if (baseline) "code-reader-wide-before" else "code-reader-wide-after")
        tap("复制代码")
        val clipboard = runner.targetContext.getSystemService(ClipboardManager::class.java)
        runner.runOnMainSync {
            val copied = clipboard?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            assertTrue(copied.contains("中文".repeat(42) + "  WIDE-SUFFIX-VERIFY"))
            assertTrue(copied.contains("val line145"))
        }
    }

    @Test fun deterministicStreamingTurnCanBeStopped() = withRenderingFixture {
        enterFixturePrompt("preview-format-stop")
        await("停止当前执行")
        awaitNode("任务运行中显示流式回复", freshTree = true) {
            it.isVisibleToUser && matches(it, "STOP-QA-START", false)
        }
        tap("停止当前执行")
        await("停止这一轮")
        tap("停止")
        await("已停止", exact = false)
        capture("stopped-stream")
    }

    @Test fun runningComposerCanSteerOrQueueDirectly() = withRenderingFixture {
        enterFixturePrompt("preview-format-stop")
        await("停止当前执行")
        writeFixturePrompt("preview-format-queued")
        await("插队")
        await("排队")
        tap("排队")
        tap("待发 1")
        await("待发送队列")
        await("preview-format-queued")
        capture("queued-follow-up")
        runInput("input keyevent KEYCODE_BACK")
        await("停止当前执行")

        writeFixturePrompt("preview-format-steer")
        awaitNode("可插队") { it.isVisibleToUser && it.isEnabled && matches(it, "插队", true) }
        capture("running-send-actions")
        tap("插队")
        awaitNode("插队回执清空输入框", timeoutMs = 8_000L) {
            it.isEditable && it.isVisibleToUser && !matches(it, "preview-format-steer", false)
        }
        tap("会话操作")
        tap("查找会话内容")
        val search = awaitNode("关键词输入框") { it.isEditable && it.isVisibleToUser }
        replaceEditorText(search, "preview-format-steer")
        await("找到 1 条消息")
        awaitNode("插队消息进入当前对话") {
            it.isVisibleToUser && !it.isEditable && matches(it, "preview-format-steer", true)
        }
    }

    @Test fun steeringWhileReadingOlderOutputKeepsTheReadingPosition() = withRenderingFixture {
        fun awayFromLatest() = awaitNode("正在阅读较早的输出") {
            it.isVisibleToUser && (matches(it, "回到最新", true) || matches(it, "有新回复", true))
        }
        fun enter(prompt: String) {
            val editor = awaitNode("会话输入框") { it.isEditable && it.isVisibleToUser }
            replaceEditorText(editor, prompt)
        }
        enter("preview-format-viewport")
        tap("发送消息")
        await("停止当前执行")
        scrollUntil("回到最新", towardStart = true, alternative = "有新回复")
        capture("steer-reading-history")

        enter("preview-format-queued")
        tap("排队")
        await("待发 1")
        awayFromLatest()

        val steer = "preview-format-steer"
        enter(steer)
        val button = awaitNode("插队入口", timeoutMs = 10_000L) { it.isVisibleToUser && matches(it, "插队", true) }
        tapNode(button)
        awaitNode("插队回执已清空输入框", timeoutMs = 8_000L) {
            it.isEditable && it.isVisibleToUser && !matches(it, steer, exact = false)
        }
        awayFromLatest()
        assertTrue(findNow(steer) == null)
        capture("steer-accepted-offscreen")
        tap("会话操作")
        tap("查找会话内容")
        val search = awaitNode("关键词输入框") { it.isEditable && it.isVisibleToUser }
        replaceEditorText(search, steer)
        await("找到 1 条消息")
        capture("steer-found-in-search")
    }

    @Test fun queueMutationsRecoverTheirLostReceipts() = withRenderingFixture {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("queueReceiptFixture") == "true")
        val baseline = args.getString("queueReceiptBaseline") == "true"
        enterFixturePrompt("preview-format-viewport")
        await("停止当前执行")
        writeFixturePrompt("queue-first-qa")
        tap("排队")
        await("待发 1")
        writeFixturePrompt("queue-urgent-qa")
        tap("排队")
        await("待发 2")
        writeFixturePrompt("preview-format-steer")
        tap("待发 2")
        await("待发送队列")
        await("2 条待发送消息")

        val second = awaitNode("第二条排队消息") { it.isVisibleToUser && matches(it, "queue-urgent-qa", true) }
        val expand = generateSequence(second) { it.parent }
            .firstNotNullOfOrNull { node -> find(node) { it.isVisibleToUser && matches(it, "展开队列操作", true) } }
            ?: throw AssertionError("无法展开第二条排队消息")
        val action = generateSequence(expand) { it.parent }.firstOrNull { it.isClickable }
        if (action?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) tapNode(expand)
        awaitNode("调序按钮可用") { it.isVisibleToUser && it.isEnabled && matches(it, "移到队首", true) }
        tap("移到队首")
        if (baseline) {
            await("电脑回复超时", exact = false)
            capture("queue-reorder-before")
            return@withRenderingFixture
        }
        await("正在等待电脑确认队列操作")
        capture("queue-reorder-waiting")
        await("已更新发送顺序")
        capture("queue-reorder-confirmed")
        tap("移除")
        await("从待发送队列移除此消息？")
        tap("移除")
        await("已从队列移除")
        await("1 条待发送消息")
        await("queue-first-qa")
        capture("queue-remove-confirmed")
        tap("去输入框插队")
        awaitNode("返回原草稿") { it.isEditable && it.isVisibleToUser && matches(it, "preview-format-steer", false) }
        tap("插队")
        awaitNode("插队消息已发给当前轮") {
            it.isVisibleToUser && !it.isEditable && matches(it, "preview-format-steer", true)
        }
        capture("queue-return-to-steer")
    }

    @Test fun stoppedQueueCanSendWithALostReceipt() = withRenderingFixture {
        assumeTrue(InstrumentationRegistry.getArguments().getString("queueReceiptFixture") == "true")
        enterFixturePrompt("preview-format-stop")
        await("停止当前执行")
        writeFixturePrompt("queue-start-qa")
        tap("排队")
        await("待发 1")
        tap("停止当前执行")
        await("停止这一轮")
        tap("停止")
        await("已停止", exact = false)
        tap("待发 1")
        await("待发送队列")
        tap("展开队列操作")
        awaitNode("待发消息可现在发送") { it.isVisibleToUser && it.isEnabled && matches(it, "现在发送", true) }
        tap("现在发送")
        await("电脑已接收发送请求")
        await("尚无待发送消息")
        capture("queue-start-confirmed")
        runInput("input keyevent KEYCODE_BACK")
        await("queue-start-qa")
        await("USB 预览已连通", exact = false)
    }

    @Test fun completedResultStaysUnreadUntilConversationIsRead() = withRenderingFixture {
        enterFixturePrompt("preview-format-whitespace")
        await("停止当前执行")
        tap("执行过程")
        tap("返回")
        val before = openUnreadResults()
        capture("unread-result")
        if (InstrumentationRegistry.getArguments().getString("leaveResultUnread") != "true") readUnreadResult(before)
    }

    @Test fun unreadResultSurvivesAppRelaunch() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("recoverUnreadResult") == "true")
        ActivityScenario.launch(MainActivity::class.java).use {
            readUnreadResult(openUnreadResults())
        }
    }

    private fun openUnreadResults(): Int {
        fun countChip() = awaitNode("待查看计数") { node ->
            node.isVisibleToUser && node.text?.startsWith("待查看 ") == true
        }
        tap(countChip().text.toString())
        awaitNode("待查看页面") { it.isVisibleToUser && matches(it, "待查看", true) }
        awaitNode("待查看会话") { it.isVisibleToUser && matches(it, "preview-format-whitespace", true) }
        awaitNode("新结果标记") { it.isVisibleToUser && matches(it, "新结果", true) }
        return countChip().text.toString().substringAfterLast(' ').toInt()
    }

    private fun readUnreadResult(before: Int) {
        tap("preview-format-whitespace")
        tap("对话")
        await("WHITESPACE-QA-END", exact = false)
        await("引用回复")
        SystemClock.sleep(700L)
        tap("返回")
        if (before == 1) await("暂无待查看的结果") else await("待查看 ${before - 1}")
        val transitionDeadline = SystemClock.uptimeMillis() + 4_000L
        while (findNow("preview-format-whitespace") != null && SystemClock.uptimeMillis() < transitionDeadline) {
            SystemClock.sleep(150L)
        }
        assertTrue("已读会话应退出待查看列表", findNow("preview-format-whitespace") == null)
        capture("result-seen")
    }

    @Test fun unreadResultsRestoreSeparatelyForTwoComputersWithTheSameThread() {
        val context = runner.targetContext
        val name = "unread-test-" + UUID.randomUUID()
        val settings = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            val first = ResultInbox(settings)
            first.select("computer-a")
            first.finish("computer-a", "shared-thread-id", "turn-a", epoch = "epoch-a", sequence = 12)
            first.select("computer-b")
            first.finish("computer-b", "shared-thread-id", "turn-b", epoch = "epoch-b", sequence = 24)
            first.markSeen("computer-a", "shared-thread-id", "turn-a")

            val restored = ResultInbox(settings)
            restored.select("computer-a")
            assertEquals(mapOf("shared-thread-id" to "turn-a"), restored.unread.value.turns)
            restored.markSeen("computer-a", "shared-thread-id", "turn-a")
            restored.finish("computer-a", "shared-thread-id", "older-turn-a", epoch = "epoch-a", sequence = 11)
            restored.select("computer-b")
            assertEquals(mapOf("shared-thread-id" to "turn-b"), restored.unread.value.turns)
            restored.select("computer-a")
            assertTrue(restored.unread.value.turns.isEmpty())
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test fun longConversationOutlineJumpsToPromptAndReturnsToLatest() = withRenderingFixture {
        sendFixture("preview-format-whitespace", "WHITESPACE-QA-END")
        sendFixture("preview-format-rich", "RICH-QA-END")
        sendFixture("preview-format-table", "TABLE-QA-END")
        scrollUntil("对话目录", towardStart = true)
        tap("对话目录")
        await("preview-format-whitespace")
        capture("conversation-outline")
        tap("preview-format-whitespace")
        await("preview-format-whitespace")
        await("回到最新")
        capture("conversation-reading")
        tap("回到最新")
        await("TABLE-QA-END", exact = false)
    }

    @Test fun longMarkdownReadingPositionSurvivesTabChange() = withRenderingFixture {
        val prompt = "preview-format-reading-position"
        enterFixturePrompt(prompt)
        awaitNode("普通发送已收到回执", freshTree = true) {
            it.isEditable && it.isVisibleToUser && !matches(it, prompt, false)
        }
        awaitNode("普通发送后跟随长回复末尾", freshTree = true) {
            it.isVisibleToUser && matches(it, "READ-POSITION-END", false)
        }
        await("引用回复")
        val anchorLabel = Regex("READ-BOOKMARK-2[2-5]")
        fun inReadingRange(node: AccessibilityNodeInfo) = anchorLabel.matches(node.text?.toString().orEmpty())
        scrollUntilVisible("长回复的中后段标题", towardStart = true, match = ::inReadingRange)
        await("回到最新")
        // A title can pass through the accessibility tree before the swipe's fling settles.
        automation.waitForIdle(650, 8_000)
        val anchor = awaitNode("停稳后的长回复标题", timeoutMs = 8_000L, freshTree = true) {
            it.isVisibleToUser && inReadingRange(it)
        }
        val label = checkNotNull(anchor.text).toString()
        val original = Rect().also(anchor::getBoundsInScreen)
        capture("markdown-reading-before")
        tap("文件变更")
        await("当前轮暂无文件变更")
        tap("对话")
        val restoredSection = awaitNode(label, timeoutMs = 8_000L, freshTree = true) {
            it.isVisibleToUser && matches(it, label, true)
        }
        val restored = Rect().also(restoredSection::getBoundsInScreen)
        capture("markdown-reading-after")
        val tolerance = (48 * runner.targetContext.resources.displayMetrics.density).toInt()
        assertTrue("长回复段落的阅读位置超出 48dp", kotlin.math.abs(original.top - restored.top) <= tolerance)
        android.util.Log.i("CodexHistoryQa", "markdown-anchor=$label top-before=${original.top} after-tabs=${restored.top}")
        tap("回到最新")
        await("READ-POSITION-END", exact = false)
    }

    @Test fun searchLoadsOlderPagesAndOpensMatchingReply() {
        val args = InstrumentationRegistry.getArguments()
        val index = args.getString("historySearchTarget").orEmpty()
        assumeTrue(args.getString("fixtureProfile") == "10.0.2.2" && index in setOf("193", "160"))
        val baseline = args.getString("historySearchBaseline") == "true"
        val checkReadingPosition = args.getString("historyReadingPosition") == "true"
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                tap("历史查找 · 220 轮")
                await("QA-HISTORY-220", exact = false)
                tap("会话操作")
                tap("查找会话内容")
                if (baseline) await("查找已载入的会话内容")
                val editor = awaitNode("关键词输入框") { it.isEditable && it.isVisibleToUser }
                replaceEditorText(editor, "qa-history-$index")
                if (baseline) {
                    await("未找到匹配内容")
                    assertTrue(findNow("查找更早") == null)
                    capture("history-search-before")
                    return@use
                }
                fun resultRow(node: AccessibilityNodeInfo): Boolean =
                    node.isVisibleToUser && !node.isEditable && matches(node, "合成历史回复 QA-HISTORY-$index", false)
                val result = awaitNode("自动同步的较早回复", timeoutMs = 30_000L, freshTree = true, match = ::resultRow)
                await("找到 1 条消息")
                capture("history-search-result")
                tapNode(result)
                await("会话操作")
                fun visibleReply(label: String): AccessibilityNodeInfo {
                    return awaitNode(label, timeoutMs = 8_000L, freshTree = true) {
                        it.isVisibleToUser && matches(it, "合成历史回复 QA-HISTORY-$index", false)
                    }
                }
                val original = Rect().also(visibleReply("原对话中的较早回复")::getBoundsInScreen)
                capture("history-search-jump")
                if (checkReadingPosition) {
                    tap("执行过程")
                    tap("文件变更")
                    await("当前轮暂无文件变更")
                    tap("对话")
                    val afterTabs = Rect().also(visibleReply("切换标签后仍可见原回复")::getBoundsInScreen)
                    capture("history-position-after-tabs")
                    tap("返回")
                    awaitNode("会话列表已显示", freshTree = true) {
                        it.isVisibleToUser && matches(it, "最近会话", true)
                    }
                    // Wait for the outgoing chat pane to release input during its transition.
                    SystemClock.sleep(450L)
                    tap("历史查找 · 220 轮")
                    awaitNode("已重新打开会话", freshTree = true) {
                        it.isVisibleToUser && matches(it, "会话操作", true)
                    }
                    val afterReopen = Rect().also(visibleReply("重新打开后仍可见原回复")::getBoundsInScreen)
                    capture("history-position-after-reopen")
                    val tolerance = (48 * runner.targetContext.resources.displayMetrics.density).toInt()
                    assertTrue("切换标签后的阅读位置超出 48dp", kotlin.math.abs(original.top - afterTabs.top) <= tolerance)
                    assertTrue("重新打开后的阅读位置超出 48dp", kotlin.math.abs(original.top - afterReopen.top) <= tolerance)
                    android.util.Log.i("CodexHistoryQa",
                        "history-$index-top-before=${original.top} after-tabs=${afterTabs.top} after-reopen=${afterReopen.top}")
                }
                tap("回到最新")
                await("QA-HISTORY-220", exact = false)
            } catch (failure: AssertionError) {
                capture("history-search-failure")
                throw failure
            }
        }
    }

    @Test fun selectExplicitLocalPairingFixture() {
        val file = InstrumentationRegistry.getArguments().getString("pairFixtureFile").orEmpty()
        assumeTrue(file == "codex-local-format-qa.json")
        ActivityScenario.launch(MainActivity::class.java).use {
            tap("打开导航")
            val settings = awaitNode("连接入口") {
                it.isVisibleToUser && (matches(it, "连接设置", true) || matches(it, "连接电脑", true))
            }
            tapNode(settings)
            await("连接电脑")
            scrollUntil("选择配对文件", towardStart = false)
            tap("选择配对文件")
            if (findNow(file) == null) {
                val roots = findNow("Show roots") ?: findNow("显示根目录")
                if (roots != null) {
                    tapNode(roots)
                    tapNode(awaitNode("Downloads") {
                        it.isVisibleToUser && (matches(it, "Downloads", true) || matches(it, "下载", true))
                    })
                    if (findNow("List view") != null) tap("List view")
                }
            }
            tap(file)
            await("电脑在线", exact = false)
        }
    }

    @Test fun completedLongStreamingReplyCopiesEveryCharacter() {
        val args = InstrumentationRegistry.getArguments()
        val expected = args.getString("streamingBudgetSha").orEmpty()
        assumeTrue(Build.HARDWARE == "ranchu" && Regex("[a-f0-9]{64}").matches(expected))
        val seeded = args.getString("streamingBudgetSeed").takeIf {
            it == "preview-checkpoint-baseline" || it == "preview-checkpoint-candidate"
        }
        val draft = args.getString("streamingDraftLength")?.toIntOrNull()?.takeIf { it in 1..650 }?.let { "x".repeat(it) }
        ActivityScenario.launch(MainActivity::class.java).use {
            tap(seeded ?: "preview-format-stream-budget")
            await("STREAM-BUDGET-END", exact = false)
            if (draft != null) awaitNode("重开后保留持续输入的完整草稿", freshTree = true) {
                it.isVisibleToUser && it.isEditable && matches(it, draft, true)
            }
            tap("复制全文")
            val clipboard = runner.targetContext.getSystemService(ClipboardManager::class.java)
            var copied = ""
            val until = SystemClock.elapsedRealtime() + 5_000L
            do {
                runner.runOnMainSync {
                    copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                }
                if (copied.endsWith("STREAM-BUDGET-END")) break
                SystemClock.sleep(100L)
            } while (SystemClock.elapsedRealtime() < until)
            assertEquals(62_780, copied.length)
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(copied.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            assertEquals(expected, digest)
            capture("streaming-budget-copy")
        }
    }

    @Test fun cachedLongConversationReopensAfterProcessRestartsOffline() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("offlineHistoryFixture") == "true" && Build.HARDWARE == "ranchu")
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                tap("历史查找 · 220 轮")
                awaitLiveConnectionStatus("手机已断网", timeoutMs = 15_000L)
                awaitNode("恢复离线长会话最后一条消息", freshTree = true) {
                    it.isVisibleToUser && matches(it, "QA-HISTORY-220", exact = false)
                }
                val composer = awaitNode("离线输入框可编辑", freshTree = true) { it.isVisibleToUser && it.isEditable }
                assertTrue(composer.isEnabled)
                capture("offline-long-history")
            } catch (failure: AssertionError) {
                capture("offline-long-history-failure")
                throw failure
            }
        }
    }

    @Test fun switchingDesktopsRestoresTheirOwnDraftsAndHistory() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("profileIsolationFixture") == "true" && Build.HARDWARE == "ranchu")
        val suffix = args.getString("profileIsolationLabel").orEmpty().ifEmpty { "qa" }
        fun switchTo(letter: String) {
            tap("打开导航")
            tap("切换电脑")
            val option = awaitNode("切换菜单中的电脑 $letter", includeAllWindows = true, freshTree = true) { node ->
                node.isVisibleToUser && matches(node, "验收电脑 $letter", true) &&
                    generateSequence(node) { it.parent }.none { matches(it, "切换电脑", false) }
            }
            tapNode(option)
            awaitNode("电脑 $letter 的会话目录", freshTree = true) {
                it.isVisibleToUser && matches(it, "隔离测试 $letter · 会话", true)
            }
        }
        fun awaitDraft(value: String) = awaitNode("会话中的草稿 $value", freshTree = true) {
            it.isEditable && it.isVisibleToUser && it.text?.toString() == value
        }
        fun open(letter: String, absent: String): AccessibilityNodeInfo {
            tap("隔离测试 $letter · 会话")
            await("桌面已连接", exact = false)
            await("验收电脑 $letter 的历史回复。")
            assertNull(findNow("验收电脑 $absent 的历史回复。"))
            return awaitNode("电脑 $letter 的会话输入框", freshTree = true) {
                it.isEditable && it.isVisibleToUser
            }
        }
        fun home() {
            tap("返回")
            awaitNode("会话列表已显示", freshTree = true) { it.isVisibleToUser && matches(it, "最近会话", true) }
            SystemClock.sleep(450L)
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                await("最近会话")
                val current = awaitNode("验收电脑的会话目录", freshTree = true) {
                    it.isVisibleToUser && (matches(it, "隔离测试 A · 会话", true) || matches(it, "隔离测试 B · 会话", true))
                }
                if (matches(current, "隔离测试 B · 会话", true)) switchTo("A")
                val draftA = "qa-$suffix-desktop-a-draft"
                val draftB = "qa-$suffix-desktop-b-draft"
                replaceEditorText(open("A", "B"), draftA)
                awaitDraft(draftA)
                home()
                switchTo("B")
                val editorB = open("B", "A")
                assertTrue(editorB.text?.contains(draftA) != true)
                replaceEditorText(editorB, draftB)
                awaitDraft(draftB)
                home()
                switchTo("A")
                open("A", "B")
                awaitDraft(draftA)
                assertNull(findNow(draftB))
                capture("profile-isolation-a")
                home()
                switchTo("B")
                open("B", "A")
                awaitDraft(draftB)
                assertNull(findNow(draftA))
                capture("profile-isolation-b")
            } catch (failure: AssertionError) {
                capture("profile-isolation-failure")
                throw failure
            }
        }
    }

    @Test fun projectPickerFindsTheCorrectSavedFolderAmongSameNameProjects() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("projectPickerFixture") == "true" && Build.HARDWARE == "ranchu")
        val baseline = args.getString("projectPickerBaseline") == "true"
        ActivityScenario.launch(MainActivity::class.java).use {
            try {
                await("10.0.2.2", exact = false)
                tap("新建会话")
                await("选择新会话所在的项目。")
                if (baseline) {
                    assertTrue(findNow("搜索项目名称或目录") == null)
                    capture("project-picker-before")
                    return@use
                }

                await("QA 项目 01")
                val searchLabel = "搜索项目名称或目录"
                fun search(query: String) {
                    await(searchLabel)
                    val field = awaitNode("项目搜索框") { it.isEditable && it.isVisibleToUser }
                    replaceEditorText(field, query)
                }
                fun choosePath(path: String) {
                    val row = awaitNode("项目目录 $path") { it.isVisibleToUser && matches(it, path, false) }
                    val button = generateSequence(row) { it.parent }.firstOrNull { it.isClickable }
                    if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) tapNode(row)
                }
                search("missing-project-qa")
                await("没有匹配的项目")
                await("新增项目")
                capture("project-picker-no-match")
                tap("清除项目搜索")
                await("QA 项目 01")
                search("同名")
                await("Picker-Archive", exact = false)
                await("Picker-Current", exact = false)
                capture("project-picker-duplicate-names")
                search("workspaces/picker-current")
                await("Picker-Current", exact = false)
                capture("project-picker-path")
                choosePath("Picker-Current")
                await("开始和 Codex 对话")
                await("同名工作区", exact = false)
                sendFixture("picker-current-qa", "USB 预览已连通")

                tap("返回")
                tap("打开导航")
                await("查找项目或会话")
                val drawerSearch = awaitNode("侧栏项目搜索框") { it.isEditable && it.isVisibleToUser }
                replaceEditorText(drawerSearch, "workspaces/picker-archive")
                await("Picker-Archive", exact = false)
                capture("project-drawer-path")
                choosePath("Picker-Archive")
                val create = awaitNode("选择项目后回到主页") { node ->
                    node.isVisibleToUser && node.isEnabled && matches(node, "新建会话", true) &&
                        findNow("查找项目或会话") == null && findNow("同名工作区") != null
                }
                tapNode(create)
                await("开始和 Codex 对话")
                sendFixture("picker-archive-qa", "USB 预览已连通")
            } catch (error: AssertionError) {
                capture("fixture-ui-failure")
                throw error
            }
        }
    }

    @Test fun realDesktopReplyCanBeReadAndContinued() {
        val parameters = InstrumentationRegistry.getArguments()
        val title = parameters.getString("liveChat").orEmpty()
        assumeTrue(title == "未命名会话MobileChatQA-1130")
        ActivityScenario.launch(MainActivity::class.java).use {
            if (parameters.getString("switchLiveProfile") == "true") {
                tap("打开导航")
                tap("切换电脑")
                tap("本机 Codex UI 验证")
                await("打开导航")
            }
            await("本机 Codex UI 验证", exact = false)
            if (findNow(title) == null) {
                tap("搜索会话")
                runInput("input text MobileChatQA-1130")
            }
            tap(title)
            await("桌面已连接", exact = false)
            await("DESKTOP-RENDER-QA-READY")
            await("表格 · 2 行")
            if (parameters.getString("skipInitialCapture") != "true") capture("real-desktop-rich-reply")
            tap("引用回复")
            await("移除引用")
            val editor = awaitNode("会话输入框") { it.isEditable && it.isVisibleToUser }
            val prompt = "Return only MOBILE-ACK-133."
            replaceEditorText(editor, prompt)
            await(prompt)
            tap("发送消息")
            await("MOBILE-ACK-133")
            awaitNode("收到回执后清空输入") {
                it.isEditable && it.isVisibleToUser && it.text.isNullOrEmpty()
            }
            assertTrue(findNow("核对结果") == null)
            capture("real-mobile-follow-up")
        }
    }

    private fun replaceEditorText(editor: AccessibilityNodeInfo, text: String) {
        val set = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, set)) return
        tapNode(editor)
        val selection = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, editor.text?.length ?: 0)
        }
        assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection))
        val clipboard = runner.targetContext.getSystemService(ClipboardManager::class.java)
        runner.runOnMainSync { clipboard.setPrimaryClip(ClipData.newPlainText("QA", text)) }
        runInput("input keyevent 279")
    }

    private fun withRenderingFixture(block: (ActivityScenario<MainActivity>) -> Unit) {
        val parameters = InstrumentationRegistry.getArguments()
        val profile = parameters.getString("fixtureProfile").orEmpty()
        val fixtureProfiles = setOf("Mobile QA 合成", "10.0.2.2", "验收电脑 A", "验收电脑 B")
        assumeTrue(parameters.getString("formatFixtures") == "true" && profile in fixtureProfiles)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                await(profile, exact = false)
                val create = awaitNode("新建会话", freshTree = true) {
                    it.isVisibleToUser && it.isEnabled && matches(it, "新建会话", true)
                }
                val action = generateSequence(create) { it.parent }.firstOrNull { it.isClickable && it.isEnabled }
                if (action?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) tapNode(create)
                val destination = awaitNode("示例项目或新会话", includeAllWindows = true, freshTree = true) {
                    it.isVisibleToUser && (matches(it, "选择新会话所在的项目。", true) || matches(it, "开始和 Codex 对话", true))
                }
                if (matches(destination, "选择新会话所在的项目。", true)) tap("USB 示例项目")
                await("开始和 Codex 对话")
                await("桌面已连接", exact = false)
                block(scenario)
            } catch (error: AssertionError) {
                capture("fixture-ui-failure")
                throw error
            }
        }
    }

    private fun writeFixturePrompt(prompt: String) {
        val editor = awaitNode("会话输入框") { it.isEditable && it.isVisibleToUser }
        replaceEditorText(editor, prompt)
        awaitNode("测试消息可提交") {
            it.isVisibleToUser && it.isEnabled &&
                (matches(it, "发送消息", true) || matches(it, "插队", true))
        }
    }

    private fun enterFixturePrompt(prompt: String) {
        writeFixturePrompt(prompt)
        tap("发送消息")
    }

    private fun sendFixture(prompt: String, end: String) {
        enterFixturePrompt(prompt)
        // Manual reading is intentional. Long replies can put the marker and the
        // reply toolbar beyond the LazyColumn composition window, even on a fresh turn.
        val until = SystemClock.uptimeMillis() + 50_000L
        while (SystemClock.uptimeMillis() < until) {
            if (Build.VERSION.SDK_INT >= 34) automation.clearCache()
            val root = automation.rootInActiveWindow
            if (root != null) {
                if (find(root) { it.isVisibleToUser && matches(it, end, false) } != null &&
                    find(root) { it.isVisibleToUser && matches(it, "引用回复", true) } != null) return
                val jump = find(root) { it.isVisibleToUser &&
                    (matches(it, "有新回复", true) || matches(it, "回到最新", true)) }
                if (jump != null) tapNode(jump)
            }
            SystemClock.sleep(320L)
        }
        throw AssertionError("Missing visible response marker or reply toolbar after navigating to $end")
    }

    private fun scrollUntil(label: String, towardStart: Boolean, alternative: String? = null) {
        scrollUntilVisible(label, towardStart) {
            matches(it, label, true) || alternative != null && matches(it, alternative, true)
        }
    }

    private fun scrollUntilVisible(
        label: String,
        towardStart: Boolean,
        match: (AccessibilityNodeInfo) -> Boolean,
    ) {
        fun target(node: AccessibilityNodeInfo) = node.isVisibleToUser && match(node)
        repeat(10) {
            val root = automation.rootInActiveWindow ?: return@repeat
            if (find(root, ::target) != null) return
            val area = Rect()
            root.getBoundsInScreen(area)
            if (area.isEmpty) return@repeat
            val upper = area.top + area.height() * 28 / 100
            val lower = area.top + area.height() * 63 / 100
            val from = if (towardStart) upper else lower
            val to = if (towardStart) lower else upper
            runInput("input swipe ${area.centerX()} $from ${area.centerX()} $to 360")
            SystemClock.sleep(360L)
        }
        awaitNode(label, match = ::target)
    }

    private fun capture(label: String) {
        val screenshot = automation.takeScreenshot() ?: return
        val directory = File(runner.targetContext.cacheDir, "mobile-chat-qa").apply { mkdirs() }
        File(directory, "$label.png").outputStream().use { screenshot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        screenshot.recycle()
    }

    private fun find(parent: AccessibilityNodeInfo, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (match(parent)) return parent
        for (index in 0 until parent.childCount) {
            val child = parent.getChild(index) ?: continue
            find(child, match)?.let { return it }
        }
        return null
    }

    private fun matches(node: AccessibilityNodeInfo, label: String, exact: Boolean) =
        listOfNotNull(node.text, node.contentDescription).any { if (exact) it.toString() == label else it.contains(label) }

    private fun await(label: String, exact: Boolean = true) = awaitNode(label) { matches(it, label, exact) }

    private fun findNow(label: String): AccessibilityNodeInfo? =
        automation.rootInActiveWindow?.let { root -> find(root) { matches(it, label, true) && it.isVisibleToUser } }

    private fun runInput(command: String): String =
        automation.executeShellCommand(command).use { result ->
            FileInputStream(result.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
        }

    private fun awaitNode(
        label: String,
        timeoutMs: Long = 50_000L,
        includeAllWindows: Boolean = false,
        freshTree: Boolean = false,
        match: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo {
        val until = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < until) {
            // The cached virtual tree can predate an already rendered network transition.
            if (freshTree && Build.VERSION.SDK_INT >= 34) automation.clearCache()
            automation.rootInActiveWindow?.let { find(it, match) }?.let { return it }
            if (includeAllWindows) {
                automation.windows.firstNotNullOfOrNull { it.root?.let { root -> find(root, match) } }?.let { return it }
            }
            SystemClock.sleep(180L)
        }
        throw AssertionError("Missing UI control: $label")
    }

    private fun tap(label: String) {
        val node = awaitNode(label) { it.isVisibleToUser && matches(it, label, true) }
        val action = generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
        if (action?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) tapNode(node)
    }

    private fun tapNode(node: AccessibilityNodeInfo) {
        val area = Rect()
        node.getBoundsInScreen(area)
        assertTrue(!area.isEmpty)
        val started = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action, area.exactCenterX(), area.exactCenterY(), 0)
            try { assertTrue(automation.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
    }
}
