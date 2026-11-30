package local.codex.remote.data.model

import local.codex.remote.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ComposerDraftTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun sendRetainsIndentationAndExplicitWhitespaceWithOrWithoutAQuote() {
        val text = "    pasted code  \r\n  second line\n"
        assertEquals(text, composerMessage(ComposerUiState(text = text)))
        assertEquals(">   original\n>\n> next\n\n$text",
            composerMessage(ComposerUiState(text = text, quote = composerQuote("\r\n  original\r\n\r\nnext\r\n"))))
        assertEquals("", composerMessage(ComposerUiState(text = " \n\t")))
    }

    @Test fun truncatedQuoteDoesNotSplitAnEmojiAndShowsAnEllipsis() {
        val prefix = "a".repeat(598)
        assertEquals(prefix + "…", composerQuote(prefix + "🙂 rest"))
    }

    @Test fun restoresTextContextAndPreparedDocumentAfterRecreation() {
        val file = folder.newFile("codex-upload-017.part").apply { writeText("fixture") }
        val attachment = PreparedAttachment(AttachmentUiState("local-id", "draft.txt", file.length(), false),
            Json.of("type", "file", "name", "draft.txt"), file)
        val composer = ComposerUiState(text = "未发送的草稿", quote = "引用", model = "test-model", speed = ResponseSpeed.FAST)
        val restored = requireNotNull(restoreComposer(composerSnapshot(composer, listOf(attachment)), folder.root))
        assertEquals(composer, restored.state)
        assertEquals(file.canonicalFile, restored.attachments.single().snapshot)
        assertEquals(0, restored.missing)
    }

    @Test fun aMissingOrForeignSnapshotLeavesAnExplicitReselectCount() {
        val attachment = PreparedAttachment(AttachmentUiState("local-id", "draft.txt", 7, false),
            Json.of("type", "file", "name", "draft.txt"), folder.root.resolve("codex-upload-missing.part"))
        val saved = composerSnapshot(ComposerUiState(text = "keep"), listOf(attachment))
        val restored = requireNotNull(restoreComposer(saved, folder.root))
        assertEquals(1, restored.missing)
        assertEquals("keep", restored.state.text)
        assertEquals(emptyList<PreparedAttachment>(), restored.attachments)
        assertNull(restoreComposer(Json.of("version", 99), folder.root))
    }
}
