package local.codex.remote.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import local.codex.remote.Timeline
import local.codex.remote.ui.components.MarkdownBlock
import local.codex.remote.ui.components.StreamingMarkdownDocument

private const val LongReplyLength = 1_500
private const val CachedReplies = 16
private const val CachedCharacters = 768_000

internal fun Timeline.RenderRow.isStreamingReply(activeTurn: String): Boolean =
    type() == "agentMessage" && activeTurn.isNotEmpty() && turnId() == activeTurn && !settled()

internal data class MarkdownRequest(val rowId: String, val source: String)
internal data class PreparedReply(val source: String, val blocks: List<MarkdownBlock>)

internal class ReplyMarkdownCache {
    private data class Entry(val value: PreparedReply, val parser: StreamingMarkdownDocument)

    private val mutex = Mutex()
    private val entries = linkedMapOf<String, Entry>()
    var documents by mutableStateOf<Map<String, PreparedReply>>(emptyMap())
        private set

    suspend fun prepare(request: MarkdownRequest, keep: (String) -> Boolean) = mutex.withLock {
        val previous = entries[request.rowId]
        if (previous?.value?.source == request.source) return@withLock

        val parser = previous?.parser ?: StreamingMarkdownDocument()
        val blocks = withContext(Dispatchers.Default) { parser.update(request.source) }
        entries.remove(request.rowId)
        entries[request.rowId] = Entry(PreparedReply(request.source, blocks), parser)
        var characters = entries.values.sumOf { it.value.source.length }
        while (entries.size > CachedReplies || characters > CachedCharacters) {
            val evicted = entries.keys.firstOrNull { it != request.rowId && !keep(it) }
                ?: entries.keys.firstOrNull { it != request.rowId } ?: break
            characters -= entries.remove(evicted)?.value?.source?.length ?: 0
        }
        documents = entries.mapValues { it.value.value }
    }
}

internal sealed interface ConversationListItem {
    val key: String
    val contentType: String

    data class DateMarker(val before: String, val epochMs: Long) : ConversationListItem {
        override val key = "date/$before"
        override val contentType = "date"
    }

    data class Original(val entry: ConversationEntry) : ConversationListItem {
        override val key = entry.key
        override val contentType = when (entry) {
            is ConversationEntry.Group -> "activity"
            is ConversationEntry.Message -> if (entry.row.type() == "userMessage") "user" else "reply"
        }
    }

    data class AwaitingReply(val request: MarkdownRequest) : ConversationListItem {
        override val key = replyAnchor(request.rowId)
        override val contentType = "markdown-loading"
    }

    data class ReplyContent(val rowId: String, val value: List<MarkdownBlock>, val partial: Boolean) : ConversationListItem {
        override val key = replyAnchor(rowId)
        override val contentType = "markdown-reply"
    }

    data class Block(val rowId: String, val index: Int, val value: MarkdownBlock, val partial: Boolean) : ConversationListItem {
        override val key = replyAnchor(rowId).let { if (index == 0) it else "$it/markdown/$index" }
        override val contentType = "markdown-block"
    }

    data class ReplyFooter(val row: Timeline.RenderRow, val streaming: Boolean) : ConversationListItem {
        override val key = "${replyAnchor(row.id())}/footer"
        override val contentType = "reply-footer"
    }
}

internal fun replyAnchor(id: String): String = "message/$id"

internal fun conversationListItems(
    entries: List<ConversationEntry>,
    activeTurn: String,
    documents: Map<String, PreparedReply>,
): List<ConversationListItem> = buildList {
    var lastTimestamp = 0L
    val timezone = java.time.ZoneId.systemDefault()
    entries.forEach { entry ->
        val row = (entry as? ConversationEntry.Message)?.row
        val timestamp = row?.startedAtMs() ?: 0L
        if (timestamp > 0) {
            if (shouldDisplayDateMarker(lastTimestamp, timestamp, timezone)) add(ConversationListItem.DateMarker(entry.key, timestamp))
            lastTimestamp = timestamp
        }
        if (row == null || row.type() != "agentMessage" || row.questionFallback()) {
            add(ConversationListItem.Original(entry))
            return@forEach
        }
        val streaming = row.isStreamingReply(activeTurn)
        val prepared = documents[row.id()]
        if (!streaming && prepared == null && (row.text().isBlank() || row.fromHistory() && row.text().length < LongReplyLength)) {
            add(ConversationListItem.Original(entry))
            return@forEach
        }

        if (prepared == null) {
            add(ConversationListItem.AwaitingReply(MarkdownRequest(row.id(), row.text())))
        } else if (prepared.blocks.isEmpty()) {
            // Keep the first key even when a stream consists only of Markdown whitespace.
            add(ConversationListItem.AwaitingReply(MarkdownRequest(row.id(), prepared.source)))
        } else if (sharedMarkdownSelection(prepared)) {
            add(ConversationListItem.ReplyContent(row.id(), prepared.blocks, streaming || prepared.source != row.text()))
        } else {
            prepared.blocks.forEachIndexed { index, block ->
                add(ConversationListItem.Block(row.id(), index, block,
                    index == prepared.blocks.lastIndex && (streaming || prepared.source != row.text())))
            }
        }
        add(ConversationListItem.ReplyFooter(row, streaming))
    }
}

internal fun sharedMarkdownSelection(reply: PreparedReply): Boolean =
    reply.source.length <= 6_000 || (reply.source.length <= 36_000 && reply.blocks.size <= 12)


internal fun shouldDisplayDateMarker(previous: Long, current: Long, zone: java.time.ZoneId): Boolean {
    if (current <= 0 || current <= previous) return false
    if (previous <= 0 || current - previous >= 15 * 60_000L) return true
    return java.time.Instant.ofEpochMilli(current).atZone(zone).toLocalDate() !=
        java.time.Instant.ofEpochMilli(previous).atZone(zone).toLocalDate()
}
