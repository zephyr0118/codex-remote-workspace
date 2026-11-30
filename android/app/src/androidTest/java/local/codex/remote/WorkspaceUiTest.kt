package local.codex.remote

import android.graphics.Rect
import android.graphics.Bitmap
import android.content.ClipboardManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class WorkspaceUiTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val automation = runner.uiAutomation

    @Test fun mainActivityShowsWorkspaceNavigation() {
        ActivityScenario.launch(MainActivity::class.java).use {
            await("打开导航")
            await("搜索会话")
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
        await("空格验收：中文 API  beta joins  here\nexplicit break")
        await("slash line\nnext line")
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

    @Test fun deterministicRichReplyKeepsRaggedRowsAndCode() = withRenderingFixture {
        sendFixture("preview-format-rich", "RICH-QA-END")
        await("表格 · 3 行")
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

    @Test fun deterministicLargeTableReachesLastRow() = withRenderingFixture {
        sendFixture("preview-format-table", "TABLE-QA-END")
        scrollUntil("全屏查看表格", towardStart = true)
        tap("全屏查看表格")
        scrollUntil("QA-ROW-22", towardStart = false)
        await("item-22")
        capture("table-last-row")
        tap("关闭全屏表格")
    }

    @Test fun deterministicStreamingTurnCanBeStopped() = withRenderingFixture {
        enterFixturePrompt("preview-format-stop")
        await("停止当前执行")
        tap("停止当前执行")
        await("已停止", exact = false)
        capture("stopped-stream")
    }

    private fun withRenderingFixture(block: () -> Unit) {
        val parameters = InstrumentationRegistry.getArguments()
        val profile = parameters.getString("fixtureProfile").orEmpty()
        assumeTrue(parameters.getString("formatFixtures") == "true" && profile == "Mobile QA 合成")
        ActivityScenario.launch(MainActivity::class.java).use {
            await(profile, exact = false)
            scrollUntil("检查 USB 预览连接", towardStart = false)
            tap("检查 USB 预览连接")
            await("桌面已连接", exact = false)
            tap("新建会话")
            await("开始和 Codex 对话")
            block()
        }
    }

    private fun enterFixturePrompt(prompt: String) {
        require(prompt.matches(Regex("preview-format-[a-z]+")))
        tap("给 Codex 发消息")
        runInput("input text $prompt")
        tap("发送消息")
    }

    private fun sendFixture(prompt: String, end: String) {
        enterFixturePrompt(prompt)
        await(end)
        await("引用回复")
    }

    private fun scrollUntil(label: String, towardStart: Boolean) {
        repeat(10) {
            val root = automation.rootInActiveWindow ?: return@repeat
            if (find(root) { matches(it, label, true) } != null) return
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
        await(label)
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

    private fun runInput(command: String) {
        automation.executeShellCommand(command).use { result ->
            FileInputStream(result.fileDescriptor).use { it.readBytes() }
        }
    }

    private fun awaitNode(label: String, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        val until = SystemClock.uptimeMillis() + 50_000L
        while (SystemClock.uptimeMillis() < until) {
            automation.rootInActiveWindow?.let { find(it, match) }?.let { return it }
            SystemClock.sleep(180L)
        }
        throw AssertionError("Missing UI control: $label")
    }

    private fun tap(label: String) {
        val area = Rect()
        await(label).getBoundsInScreen(area)
        assertTrue(!area.isEmpty)
        val started = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(started, SystemClock.uptimeMillis(), action, area.exactCenterX(), area.exactCenterY(), 0)
            try { assertTrue(automation.injectInputEvent(event, true)) }
            finally { event.recycle() }
        }
    }
}
