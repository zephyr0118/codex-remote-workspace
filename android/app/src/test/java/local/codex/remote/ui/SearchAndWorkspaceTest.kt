package local.codex.remote.ui

import local.codex.remote.Json
import local.codex.remote.ui.home.WorkspaceFolder
import local.codex.remote.ui.home.decodeWorkspaceFolders
import local.codex.remote.ui.search.matchedSearchRanges
import local.codex.remote.ui.search.parseSearchMatch
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SearchAndWorkspaceTest {
    @Test fun nativeSearchUsesPreviewWhenTheDesktopNameIsNull() {
        val entry = Json.of("thread", Json.of("id", "native-thread", "name", null, "preview", "开始重构", "projectId", null),
            "snippet", null)
        val row = requireNotNull(parseSearchMatch(entry, archived = true))
        assertEquals("开始重构", row.title)
        assertEquals("", row.projectId)
        assertEquals("", row.snippet)
        assertEquals(true, row.archived)
    }

    @Test fun searchHighlightsOriginalMixedCaseAndChineseRanges() {
        val snippet = "Build CUDA 就绪"
        assertEquals(listOf(6..9), matchedSearchRanges(snippet, "  cUdA  "))
        assertEquals(listOf(0..4, 11..12), matchedSearchRanges(snippet, "build 就绪"))
        assertEquals(listOf(0..4), matchedSearchRanges("alpha", "alpha lph"))
        assertEquals(emptyList<IntRange>(), matchedSearchRanges(snippet, "\t"))
    }

    @Test fun desktopFoldersUseTheSelectedRootAndOpaqueRelativePath() {
        val decoded = decodeWorkspaceFolders(Json.of("roots", JSONArray()
            .put(Json.of("id", "root-7", "name", "项目", "relativePath", "ignored"))
            .put(Json.of("id", "root-7", "name", "重复"))
            .put(Json.of("name", "缺少 ID"))), null)
        assertEquals(listOf(WorkspaceFolder("root-7", "", "项目")), decoded)
        val children = decodeWorkspaceFolders(Json.of("entries", JSONArray()
            .put(Json.of("id", "different", "name", "功能测试", "relativePath", "嵌套/功能测试"))
            .put(Json.of("name", "没有相对路径"))), decoded.single())
        assertEquals(listOf(WorkspaceFolder("root-7", "嵌套/功能测试", "功能测试")), children)
        assertThrows(IllegalStateException::class.java) { decodeWorkspaceFolders(Json.of(), decoded.single()) }
    }
}
