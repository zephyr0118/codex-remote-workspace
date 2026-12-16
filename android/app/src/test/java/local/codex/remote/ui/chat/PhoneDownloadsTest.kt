package local.codex.remote.ui.chat

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.test.runTest
import local.codex.remote.Json
import local.codex.remote.ui.components.downloadableUrl
import org.junit.Assert.*
import org.junit.Test

class PhoneDownloadsTest {
    @Test fun rejectDamagedOrMisplacedChunksBeforeWriting() = runTest {
        for ((id, offset) in listOf("other" to 0, "x" to 1, "x" to 0)) {
            val out = ByteArrayOutputStream()
            val result = runCatching {
                receiveFile(Json.of("threadId", "t"), out, { _, _ -> }) { method, _ ->
                    if (method == "remote/file/open") Json.of("size", 1, "id", "x")
                    else Json.of("id", id, "offset", offset, "data", "YQ==", "sha256", "invalid")
                }
            }
            assertTrue(result.isFailure)
            assertEquals(0, out.size())
        }
    }

    @Test fun emptyFilesNeedNoChunk() = runTest {
        val out = ByteArrayOutputStream()
        receiveFile(Json.of("threadId", "t"), out, { _, _ -> }) { method, _ ->
            assertEquals("remote/file/open", method)
            Json.of("size", 0, "id", "x")
        }
        assertEquals(0, out.size())
    }

    @Test fun fileLinksDoNotInterceptOrdinaryPages() {
        assertTrue(downloadableUrl("https://example.com/下载.PDF?a=1"))
        assertFalse(downloadableUrl("https://example.com/view?doc=x.pdf"))
        assertFalse(downloadableUrl("file:///home/example.zip"))
        assertEquals("说明.md", PhoneFile("", "../说明.md").filename)
    }
}
