package local.codex.remote.ui.chat

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import java.security.MessageDigest
import java.util.Base64
import local.codex.remote.Json
import local.codex.remote.ui.components.downloadableUrl
import org.junit.Assert.*
import org.junit.Test

class PhoneDownloadsTest {
    private fun packet(offset: Int, data: ByteArray): org.json.JSONObject =
        Json.of("id", "x", "offset", offset, "data", Base64.getEncoder().encodeToString(data),
            "sha256", MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) })

    @Test fun pipelineReordersRepliesBoundsMemoryAndWritesShortTail() = runTest {
        val bytes = ByteArray(701) { it.toByte() }
        val out = ByteArrayOutputStream()
        val progress = mutableListOf<Long>()
        var active = 0
        var peak = 0
        receiveFile(Json.of("threadId", "t"), out, { n, total ->
            assertEquals(701L, total)
            progress += n
        }) { method, args ->
            if (method == "remote/file/open") Json.of("size", bytes.size, "id", "x")
            else {
                val start = args.getInt("offset")
                peak = maxOf(peak, ++active)
                delay(if (start == 32) 200L else 20L)
                active--
                packet(start, bytes.copyOfRange(start, minOf(start + 32, bytes.size)))
            }
        }
        assertEquals(FILE_WINDOW, peak)
        assertArrayEquals(bytes, out.toByteArray())
        assertEquals((0L..700L step 32).toList() + 701L, progress)
    }

    @Test fun cancellationStopsAllOutstandingRequests() = runTest {
        var active = 0
        val out = ByteArrayOutputStream()
        val job = launch {
            receiveFile(Json.of("threadId", "t"), out, { _, _ -> }) { method, args ->
                when {
                    method == "remote/file/open" -> Json.of("size", 100, "id", "x")
                    args.getInt("offset") == 0 -> packet(0, byteArrayOf(42))
                    else -> {
                        active++
                        try { awaitCancellation() } finally { active-- }
                    }
                }
            }
        }
        testScheduler.runCurrent()
        assertEquals(FILE_WINDOW, active)
        job.cancelAndJoin()
        assertEquals(0, active)
        assertEquals(1, out.size())
    }

    @Test fun shortMiddleBlockWithValidHashCannotSkipBytes() = runTest {
        val out = ByteArrayOutputStream()
        val failure = runCatching {
            receiveFile(Json.of("threadId", "t"), out, { _, _ -> }) { method, args ->
                if (method == "remote/file/open") Json.of("size", 6, "id", "x")
                else packet(args.getInt("offset"), if (args.getInt("offset") == 2) ByteArray(1) else ByteArray(2))
            }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(2, out.size())
    }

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
