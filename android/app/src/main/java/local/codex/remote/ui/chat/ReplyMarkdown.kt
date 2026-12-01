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

private const val CachedReplies = 16
private const val CachedCharacters = 768_000

internal fun Timeline.RenderRow.isStreamingReply(activeTurn: String): Boolean =
    type() == "agentMessage" && activeTurn.isNotEmpty() && turnId() == activeTurn && !settled()

internal data class MarkdownRequest(val rowId: String, val source: String)
internal data class PreparedReply(val source: String, val blocks: List<MarkdownBlock>)

internal class ReplyMarkdownCache {
    private class Lane {
        val lock = Mutex()
        val parser = StreamingMarkdownDocument()
        var users = 0
    }

    private val worker = Dispatchers.Default.limitedParallelism(2)
    private val lanes = mutableMapOf<String, Lane>()
    private val entries = linkedMapOf<String, PreparedReply>()
    var documents by mutableStateOf<Map<String, PreparedReply>>(emptyMap())
        private set

    suspend fun prepare(request: MarkdownRequest, keep: (String) -> Boolean) {
        val id = request.rowId
        if (entries[id]?.source == request.source) return
        val lane = lanes.getOrPut(id, ::Lane)
        lane.users++
        try {
            lane.lock.withLock {
                if (entries[id]?.source == request.source) return@withLock
                val blocks = withContext(worker) { lane.parser.update(request.source) }
                entries.remove(id)
                entries[id] = PreparedReply(request.source, blocks)
                var characters = entries.values.sumOf { it.source.length }
                while (entries.size > CachedReplies || characters > CachedCharacters) {
                    val evicted = entries.keys.firstOrNull { it != id && !keep(it) }
                        ?: entries.keys.firstOrNull { it != id } ?: break
                    characters -= entries.remove(evicted)?.source?.length ?: 0
                    if (lanes[evicted]?.users == 0) lanes.remove(evicted)
                }
                documents = entries.toMap()
            }
        } finally {
            lane.users--
            if (lane.users == 0 && id !in entries) lanes.remove(id)
        }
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

    data class ReplyFooter(val row: Timeline.RenderRow) : ConversationListItem {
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
        val cleanText = if (row?.type() == "agentMessage") stripInternalDirectives(row.text()) else ""
        if (row?.type() == "agentMessage" && !row.questionFallback() && cleanText.isBlank() && !row.hasReplyFooter(cleanText)) {
            return@forEach
        }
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
        if (cleanText.isBlank()) {
            if (row.hasReplyFooter(cleanText)) add(ConversationListItem.ReplyFooter(row))
            return@forEach
        }

        if (prepared == null) {
            add(ConversationListItem.AwaitingReply(MarkdownRequest(row.id(), cleanText)))
        } else if (prepared.blocks.isEmpty()) {
            // Keep the first key even when a stream consists only of Markdown whitespace.
            add(ConversationListItem.AwaitingReply(MarkdownRequest(row.id(), prepared.source)))
        } else if (sharedMarkdownSelection(prepared)) {
            add(ConversationListItem.ReplyContent(row.id(), prepared.blocks, streaming || prepared.source != cleanText))
        } else {
            prepared.blocks.forEachIndexed { index, block ->
                add(ConversationListItem.Block(row.id(), index, block,
                    index == prepared.blocks.lastIndex && (streaming || prepared.source != cleanText)))
            }
        }
        if (row.hasReplyFooter(cleanText)) add(ConversationListItem.ReplyFooter(row))
    }
}

private fun Timeline.RenderRow.hasReplyFooter(cleanText: String): Boolean =
    questions().isNotEmpty() || outputDeferred() || clipped() || settled() && cleanText.isNotBlank()

internal fun sharedMarkdownSelection(reply: PreparedReply): Boolean =
    reply.source.length <= 6_000 || (reply.source.length <= 36_000 && reply.blocks.size <= 12)


internal fun shouldDisplayDateMarker(previous: Long, current: Long, zone: java.time.ZoneId): Boolean {
    if (current <= 0 || current <= previous) return false
    if (previous <= 0 || current - previous >= 15 * 60_000L) return true
    return java.time.Instant.ofEpochMilli(current).atZone(zone).toLocalDate() !=
        java.time.Instant.ofEpochMilli(previous).atZone(zone).toLocalDate()
}
