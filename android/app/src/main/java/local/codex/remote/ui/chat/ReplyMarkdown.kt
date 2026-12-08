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
import java.time.ZoneId
import java.util.RandomAccess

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

    data class StreamingTail(val rowId: String, val text: String) : ConversationListItem {
        override val key = "${replyAnchor(rowId)}/streaming"
        override val contentType = "streaming-tail"
    }

    data class ReplyFooter(val row: Timeline.RenderRow) : ConversationListItem {
        override val key = "${replyAnchor(row.id())}/footer"
        override val contentType = "reply-footer"
    }
}

// Keep the immutable prefix and tail independently addressable for LazyColumn.
internal class JoinedChatList<T>(val prefix: List<T>, private val tail: List<T>) : AbstractList<T>(), RandomAccess {
    override val size: Int get() = prefix.size + tail.size
    override fun get(index: Int): T = if (index < prefix.size) prefix[index] else tail[index - prefix.size]

    override fun equals(other: Any?): Boolean = when {
        this === other -> true
        other is JoinedChatList<*> && prefix === other.prefix -> tail == other.tail
        else -> super.equals(other)
    }

    fun withoutLast(): List<T> = if (tail.size == 1) prefix else subList(0, lastIndex)
}

internal fun <T> List<T>.withoutTail(): List<T> =
    (this as? JoinedChatList<T>)?.withoutLast() ?: subList(0, lastIndex)

internal fun <T> samePrefixByIdentity(first: List<T>, second: List<T>, count: Int): Boolean {
    if (first === second) return true
    for (index in 0 until count) if (first[index] !== second[index]) return false
    return true
}

internal class ConversationListProjector {
    private data class Prefix(
        val entries: List<ConversationEntry>,
        val historicalDocuments: Map<String, PreparedReply>,
        val items: List<ConversationListItem>,
        val endingTimestamp: Long,
        val timezone: ZoneId,
        val tailId: String,
        val turnId: String,
    )

    private var prefix: Prefix? = null

    fun update(
        entries: List<ConversationEntry>,
        activeTurn: String,
        documents: Map<String, PreparedReply>,
    ): List<ConversationListItem> {
        val last = entries.lastOrNull()
        val liveDocumentIds = when (last) {
            is ConversationEntry.Message -> if (!last.row.questionFallback() && last.row.isStreamingReply(activeTurn)) {
                setOf(last.row.id())
            } else null
            is ConversationEntry.Group -> if (last.isRunning(activeTurn)) last.rows.mapTo(HashSet()) { it.id() } else null
            null -> null
        }
        if (last == null || liveDocumentIds == null) {
            prefix = null
            return conversationListItems(entries, activeTurn, documents)
        }
        val earlier = entries.withoutTail()
        val timezone = ZoneId.systemDefault()
        val previous = prefix
        val historyDocumentCount = documents.count { (id, _) -> id !in liveDocumentIds }
        val history = if (previous != null && previous.tailId == last.key && previous.turnId == activeTurn &&
            previous.timezone == timezone && previous.entries.size == earlier.size &&
            samePrefixByIdentity(earlier, previous.entries, earlier.size) &&
            previous.historicalDocuments.size == historyDocumentCount
        ) previous.takeIf { cached -> documents.all { (key, reply) -> key in liveDocumentIds || cached.historicalDocuments[key] === reply } }
        else null
        val stable = history ?: run {
            val items = mutableListOf<ConversationListItem>()
            val timestamp = items.appendConversationItems(earlier, activeTurn, documents, timezone, 0)
            Prefix(earlier, documents.filterKeys { it !in liveDocumentIds }, items, timestamp, timezone, last.key, activeTurn).also { prefix = it }
        }
        val suffix = buildList {
            appendConversationItems(listOf(last), activeTurn, documents, timezone, stable.endingTimestamp)
        }
        return JoinedChatList(stable.items, suffix)
    }
}

internal fun replyAnchor(id: String): String = "message/$id"

internal fun conversationListItems(
    entries: List<ConversationEntry>,
    activeTurn: String,
    documents: Map<String, PreparedReply>,
): List<ConversationListItem> = buildList {
    appendConversationItems(entries, activeTurn, documents, ZoneId.systemDefault(), 0)
}

private fun MutableList<ConversationListItem>.appendConversationItems(
    entries: List<ConversationEntry>,
    activeTurn: String,
    documents: Map<String, PreparedReply>,
    timezone: ZoneId,
    initialTimestamp: Long,
): Long {
    var lastTimestamp = initialTimestamp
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

        if (prepared == null || prepared.blocks.isEmpty() || !cleanText.startsWith(prepared.source)) {
            add(ConversationListItem.AwaitingReply(MarkdownRequest(row.id(), cleanText)))
        } else {
            val partial = streaming || prepared.source != cleanText
            if (sharedMarkdownSelection(prepared)) {
                add(ConversationListItem.ReplyContent(row.id(), prepared.blocks, partial))
            } else {
                prepared.blocks.forEachIndexed { index, block ->
                    add(ConversationListItem.Block(row.id(), index, block, index == prepared.blocks.lastIndex && partial))
                }
            }
            // Show newly arrived text while the incremental Markdown parser catches up.
            if (partial && cleanText.length > prepared.source.length) {
                val start = maxOf(prepared.source.length, cleanText.length - 800)
                val tail = cleanText.substring(start).dropWhile { it.isLowSurrogate() }
                if (tail.isNotBlank()) {
                    val prefix = if (start > prepared.source.length) "…" else ""
                    add(ConversationListItem.StreamingTail(row.id(), prefix + tail))
                }
            }
        }
        if (row.hasReplyFooter(cleanText)) add(ConversationListItem.ReplyFooter(row))
    }
    return lastTimestamp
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
