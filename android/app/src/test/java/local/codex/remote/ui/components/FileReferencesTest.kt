package local.codex.remote.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileReferencesTest {
    @Test fun bareWindowsAndPosixFilesKeepPunctuationAndLineNumbers() {
        val win = """D:\demo\mobile\src\ui\ChatScreen.kt"""
        val source = "检查$win:128，另请看 /home/demo/mobile/src/HistoryStore.kt#L12。"
        val tokens = inlineMarkdown(source).filterIsInstance<MarkdownInline.FilePath>()
        assertEquals(listOf(win, "/home/demo/mobile/src/HistoryStore.kt"), tokens.map { it.path })
        assertEquals("检查ChatScreen.kt:128，另请看 HistoryStore.kt:12。", compactPreview(source))
        assertEquals("已修改 ChatScreen.kt并提交", compactPreview("已修改 ${win}并提交"))
    }

    @Test fun duplicateFilenamesAndGenericEntrypointsIncludeTheirFolder() {
        val source = "/home/demo/mobile/chat/State.kt 与 /home/demo/mobile/search/State.kt"
        assertEquals("chat/State.kt 与 search/State.kt", compactPreview(source))
        assertEquals("chat/index.ts", compactPreview("/home/demo/mobile/chat/index.ts"))
        assertEquals(source, compactPreview(source, "mobile"))
        assertEquals("ChatScreen.kt:35", compactPreview("`android/app/src/main/java/chat/ChatScreen.kt:35`"))
    }

    @Test fun quotedPathsAndEscapedFileUrisKeepSpacesAndPlusSigns() {
        val source = """请检查 "D:\My Project (1)\src\MainView.kt" 和 file:///D:/My%20Project/A+B.txt"""
        val paths = inlineMarkdown(source).filterIsInstance<MarkdownInline.FilePath>()
        assertEquals(listOf("""D:\My Project (1)\src\MainView.kt""", "D:/My Project/A+B.txt"), paths.map { it.path })
        assertEquals("检查 Studio.exe", compactPreview("""检查 D:\Program Files\Demo\Studio.exe"""))
        assertEquals("截图", compactPreview("![截图](/D:/sample/screens/chat.png)"))
        assertEquals("说明", compactPreview("[说明](docs/mobile/guide.md#L12)"))
    }

    @Test fun webAddressesAndLiteralCommandsAreNotTurnedIntoLocalFiles() {
        for (s in listOf("https://sample.org/home/dir/page.html", "3/4", "打开/关闭", "/api/v1/demo",
            "`git diff -- app/src/example.kt`", "`https://example.org/a/b.md`")) {
            assertTrue(inlineMarkdown(s).none { it is MarkdownInline.FilePath })
        }
        assertEquals("忽略 *标记*\n继续", (inlineMarkdown("忽略 *标记*\n继续", literal = true).single() as MarkdownInline.Plain).text)
    }

    @Test fun openingAFileRequiresAnUnambiguousProjectRelativePath() {
        assertEquals("src/Main.kt", relativeProjectPath("""D:\demo\src\Main.kt""", "d:/demo/"))
        assertEquals("docs/guide.md", relativeProjectPath("./docs/guide.md", ""))
        for (s in listOf("D:/demo2/a.kt", "../x.kt", "docs/../../x.kt", "/home/other/x.kt", "C:/other/x.kt", "file:///a.kt")) {
            assertNull(relativeProjectPath(s, "D:/demo"))
        }
    }
}
