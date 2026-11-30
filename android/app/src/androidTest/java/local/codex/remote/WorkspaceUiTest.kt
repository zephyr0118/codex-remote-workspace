package local.codex.remote

import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream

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

    private fun find(parent: AccessibilityNodeInfo, match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (match(parent)) return parent
        for (index in 0 until parent.childCount) {
            val child = parent.getChild(index) ?: continue
            find(child, match)?.let { return it }
        }
        return null
    }

    private fun await(label: String, exact: Boolean = true) = awaitNode(label) { node ->
        listOfNotNull(node.text, node.contentDescription).any { if (exact) it.toString() == label else it.contains(label) }
    }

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
