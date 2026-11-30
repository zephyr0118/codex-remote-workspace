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
}
