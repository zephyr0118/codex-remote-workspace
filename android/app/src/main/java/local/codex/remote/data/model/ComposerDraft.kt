package local.codex.remote.data.model

import local.codex.remote.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private const val quoteLimit = 600

internal fun composerQuote(source: String): String {
    val text = source.normalizeQuoteLineEndings().trim('\n')
    if (text.length <= quoteLimit) return text
    return text.take(quoteLimit - 1).dropLastWhile(Char::isHighSurrogate) + "…"
}

internal fun composerMessage(draft: ComposerUiState): String {
    val text = draft.text.ifBlank { "" }
    if (draft.quote.isBlank()) return text
    val quote = draft.quote.normalizeQuoteLineEndings().lineSequence()
        .joinToString("\n") { line -> if (line.isEmpty()) ">" else "> $line" }
    return if (text.isEmpty()) quote else "$quote\n\n$text"
}

private fun String.normalizeQuoteLineEndings() = replace("\r\n", "\n").replace('\r', '\n')

internal fun composerSnapshot(composer: ComposerUiState, attachments: List<PreparedAttachment>): JSONObject = Json.of(
    "version", 1, "text", composer.text, "quote", composer.quote, "model", composer.model,
    "effort", composer.effort, "speed", composer.speed.name,
    "attachments", JSONArray(attachments.map { item ->
        Json.of("id", item.state.id, "name", item.state.name, "bytes", item.bytes, "image", item.state.image,
            "details", item.state.details, "input", item.input, "snapshot", item.snapshot?.name.orEmpty())
    }),
)

internal data class RestoredComposer(val state: ComposerUiState, val attachments: List<PreparedAttachment>, val missing: Int)

internal fun restoreComposer(record: JSONObject, cacheDirectory: File?): RestoredComposer? {
    if (record.optInt("version") != 1) return null
    val rows = record.optJSONArray("attachments") ?: return null
    if (rows.length() > 6) return null
    val restored = Json.rows(rows).mapNotNull { item ->
        val id = Json.string(item, "id")
        val name = Json.string(item, "name")
        val bytes = item.optLong("bytes", -1)
        val image = item.optBoolean("image")
        val input = item.optJSONObject("input") ?: return@mapNotNull null
        val snapshot = Json.string(item, "snapshot")
        if (id.isBlank() || name.isBlank() || bytes !in 1..(32L * 1024 * 1024)) return@mapNotNull null
        val file = when {
            snapshot.isEmpty() -> null
            cacheDirectory != null && snapshot.matches(Regex("codex-upload-[a-zA-Z0-9_-]+\\.part")) -> runCatching {
                val candidate = File(cacheDirectory.canonicalFile, snapshot)
                candidate.takeIf { it.canonicalFile == it.absoluteFile && it.isFile && it.length() == bytes }
            }.getOrNull() ?: return@mapNotNull null
            else -> return@mapNotNull null
        }
        if (file == null && Json.string(input, if (image) "url" else "base64").isEmpty()) return@mapNotNull null
        PreparedAttachment(AttachmentUiState(id, name, bytes, image, details = Json.string(item, "details")), input, file)
    }
    return RestoredComposer(ComposerUiState(text = Json.string(record, "text"), quote = Json.string(record, "quote"),
        model = Json.string(record, "model"), effort = Json.string(record, "effort"),
        speed = ResponseSpeed.entries.firstOrNull { it.name == Json.string(record, "speed") } ?: ResponseSpeed.DESKTOP),
        restored, rows.length() - restored.size)
}
