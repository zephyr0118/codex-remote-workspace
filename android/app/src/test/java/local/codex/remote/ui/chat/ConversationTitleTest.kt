package local.codex.remote.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationTitleTest {
    @Test fun placeholderUsesFirstRequestAndPreservesRenames() {
        val title = conversationTitle("未命名会话", "", "  > 引用内容\n\n优化月度支出页面\n其他要求")
        assertEquals("优化月度支出页面", title)
        assertEquals(title, conversationTitle(title, "", "补充消息"))
        assertEquals("月度支出设计", conversationTitle(title, "月度支出设计", "补充消息"))
        assertEquals("保留原名", conversationTitle("保留原名", "未命名会话", "其他文字"))
        assertEquals("项目分析", conversationTitle("New chat", "", "项目分析"))
    }
}
