package local.codex.remote.data.model

import kotlinx.coroutines.runBlocking
import local.codex.remote.Json
import local.codex.remote.Timeline
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SessionMediaAndCacheTest {
    @Test fun imagesChosenAlongsideDocumentsRemainVisualInputs() {
        assertTrue(visualAttachment("IMAGE/JPEG", false))
        assertTrue(visualAttachment("image/png; source=cloud", false))
        assertTrue(visualAttachment("image/webp", false))
        assertTrue(visualAttachment("", true))
        assertFalse(visualAttachment("image/svg+xml", false))
        assertFalse(visualAttachment("application/pdf", false))
    }

    @Test fun uploadLimitsAreNegotiatedBeforeAllowingLargeFileSnapshots() {
        val features = Json.of("documentAttachments", Json.of("multiple", true, "maxCount", 40,
            "maxBytes", 389_120, "maxCombinedBytes", 409_600, "uploadMaxBytes", 70 * 1024 * 1024,
            "uploadMaxTotalBytes", 80 * 1024 * 1024, "uploadChunkBytes", 512 * 1024,
            "extensions", JSONArray(listOf("PDF", "env.example", "../../exe"))))
        val full = attachmentLimits(features, uploadMethods)
        assertEquals(6, full.maxCount)
        assertEquals(32 * 1024 * 1024, full.maxFileBytes)
        assertEquals(64 * 1024 * 1024, full.maxTotalBytes)
        assertEquals(256 * 1024, full.chunkBytes)
        assertEquals(setOf("pdf", "env.example"), full.extensions)
        val legacy = attachmentLimits(features, uploadMethods - "remote/attachment/cancel")
        assertEquals(389_120, legacy.maxFileBytes)
        assertEquals(409_600, legacy.maxTotalBytes)
        assertEquals(0, legacy.chunkBytes)
        assertTrue(legacy.supportsDocuments)
        assertFalse(attachmentLimits(null, uploadMethods).supportsDocuments)
    }

    @Test fun mixedAttachmentBatchPreservesSelectionOrderAndEachStagedIdentifier() {
        val image = PreparedAttachment(AttachmentUiState("photo", "photo.jpg", 64, true),
            Json.of("type", "image", "url", "data:image/jpeg;base64,AAAA"))
        val legacy = PreparedAttachment(AttachmentUiState("inline", "note.txt", 3, false),
            Json.of("type", "file", "name", "note.txt", "base64", "AAAA"))
        val alpha = PreparedAttachment(AttachmentUiState("a", "alpha.pdf", 1000, false),
            Json.of("type", "file", "name", "alpha.pdf"), File("fixture-alpha.part"))
        val beta = PreparedAttachment(AttachmentUiState("b", "beta.pdf", 2000, false),
            Json.of("type", "file", "name", "beta.pdf"), File("fixture-beta.part"))
        val entries = listOf(alpha, image, legacy, beta)
        val rows = Json.rows(sessionTurnInput("hello", entries, listOf("upload-a", "upload-b")))
        assertEquals(listOf("text", "file", "image", "file", "file"), rows.map { Json.string(it, "type") })
        assertEquals("hello", Json.string(rows[0], "text"))
        assertEquals("upload-a", Json.string(rows[1], "uploadId"))
        assertEquals("AAAA", Json.string(rows[3], "base64"))
        assertEquals("upload-b", Json.string(rows[4], "uploadId"))
        assertFalse(rows[4].has("base64"))
        assertThrows(IllegalArgumentException::class.java) { sessionTurnInput("", entries, listOf("wrong")) }
    }

    @Test fun savedNativeHistoryKeepsItsCursorOnlyWhenItsAnchorSurvives() = runBlocking {
        val timeline = Timeline()
        timeline.restore(Json.of("rows", JSONArray().put(Json.of("id", "anchor", "turn", "turn-id", "type", "userMessage", "seen", true))))
        val calls = mutableListOf<JSONObject>()
        val history = SessionHistory("thread-id", timeline, { it == "thread/items/list" }) { _, args ->
            calls += args
            Json.of("data", JSONArray())
        }
        val stored = Json.of("olderCursor", "original-page", "olderAnchor", "anchor", "forwardCursor", "forward-page")
        history.restoreCheckpoint(stored)
        assertTrue(history.canLoadEarlier)
        val checkpoint = history.checkpoint(timeline.snapshot())
        assertEquals("original-page", Json.string(checkpoint, "olderCursor"))
        assertEquals("forward-page", Json.string(checkpoint, "forwardCursor"))
        history.loadEarlier()
        assertEquals("original-page", Json.string(calls.single(), "cursor"))

        timeline.clear()
        history.restoreCheckpoint(stored)
        assertTrue(history.canLoadEarlier)
        val refreshed = history.checkpoint(timeline.snapshot())
        assertTrue(refreshed.optBoolean("needOlderCursor"))
        assertEquals("", Json.string(refreshed, "olderCursor"))
        assertEquals("", Json.string(refreshed, "forwardCursor"))
    }

    @Test fun memoryAndEncryptedHistoryRecordsRestoreTheSameMessagesAndPagination() {
        val markdown = "汉字 **粗体**\n\n```kotlin\nval n = 1\n```"
        val timeline = Timeline().apply {
            restore(Json.of("rows", JSONArray()
                .put(Json.of("id", "prompt", "turn", "t1", "type", "userMessage", "text", "  保留原始空格  ", "seen", true))
                .put(Json.of("id", "reply", "turn", "t1", "type", "agentMessage", "text", markdown, "seen", true, "settled", true)),
                "latestTurn", "t1", "latestStatus", "completed", "totalTokens", 77))
        }
        val header = Json.of("version", 1, "threadId", "t", "olderCursor", "prev", "olderAnchor", "prompt")
        val record = CachedThreadHistory(header, timeline.snapshot())
        header.put("olderCursor", "wrong")
        timeline.clear()

        val disk = checkNotNull(CachedThreadHistory.fromDisk(JSONObject(record.diskRecord().toString())))
        for (copy in listOf(record, disk)) {
            val reopened = Timeline().apply { restore(copy.snapshot) }
            val history = SessionHistory("t", reopened, { true }) { _, _ -> error("cached history is local") }
            history.restoreCheckpoint(copy.header())
            assertTrue(history.canLoadEarlier)
            assertEquals("prev", history.checkpoint(reopened.snapshot()).optString("olderCursor"))
            assertEquals(listOf("  保留原始空格  ", markdown), reopened.view().rows().map { it.text() })
            assertEquals("completed", reopened.view().latestStatus())
            assertEquals(77L, reopened.view().totalTokens())
        }
    }

    @Test fun textHistoryAutomaticallyCrossesEmptyPagesAndRestoresWholeReplies() = runBlocking {
        val timeline = Timeline()
        val calls = mutableListOf<String>()
        val full = "完整回复".repeat(9_000)
        fun reply(id: String, text: String, phase: String = "final_answer") =
            Json.of("turnId", "turn", "completedAtMs", 1, "item",
                Json.of("id", id, "type", "agentMessage", "text", text, "phase", phase))
        val methods = setOf("thread/items/list", SessionHistory.CONVERSATION)
        val history = SessionHistory("thread", timeline, methods::contains) { method, args ->
            assertEquals(SessionHistory.CONVERSATION, method)
            val cursor = Json.string(args, "cursor")
            calls += cursor
            when (cursor) {
                "" -> Json.of("data", JSONArray().put(reply("last", full)), "nextCursor", "tools", "backwardsCursor", "tail")
                "tools" -> Json.of("data", JSONArray().put(Json.of("turnId", "turn", "item",
                    Json.of("type", "commandExecution", "id", "tool", "command", "fixture-command"))), "nextCursor", "older")
                "older" -> Json.of("data", JSONArray().put(reply("previous", "过程文字", "commentary")))
                else -> error("Unexpected cursor: $cursor")
            }
        }
        history.refresh()
        history.loadAllEarlier()
        val snapshot = timeline.conversationSnapshot()
        val checkpoint = history.checkpoint(snapshot)
        assertEquals(listOf("", "tools", "older"), calls)
        assertTrue(checkpoint.optBoolean("reachedStart"))
        assertFalse(history.canLoadEarlier)
        val restored = Timeline().apply { restore(snapshot.json()) }
        assertEquals(listOf("previous", "last"), restored.view().rows().map { it.id() })
        assertEquals("commentary", restored.renderedItem("previous").phase())
        assertEquals(full, restored.renderedItem("last").text())
    }
}
