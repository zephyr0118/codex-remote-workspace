package local.codex.remote.data.model

import kotlinx.coroutines.yield
import kotlinx.coroutines.delay
import local.codex.remote.Json
import local.codex.remote.Timeline
import local.codex.remote.data.remote.RemoteException
import org.json.JSONArray
import org.json.JSONObject

/** Paginates the desktop's native items without translating or synthesizing its cursors. */
internal class SessionHistory(
    private val threadId: String,
    private val timeline: Timeline,
    private val supports: (String) -> Boolean,
    private val call: suspend (String, JSONObject) -> JSONObject,
) {
    private data class Cursor(val token: String, val anchor: String)

    private var older: Cursor? = null
    private var gap: Cursor? = null
    private var forward = ""
    private var latestStartedAt = 0L
    private var legacy = false
    private var needOlder = false
    private var reachedStart = false
    private var deferSupported = true

    val canLoadEarlier: Boolean get() = older != null || gap != null || needOlder
    val hasGap: Boolean get() = gap != null

    fun reset() {
        older = null
        gap = null
        forward = ""
        latestStartedAt = 0
        legacy = false
        needOlder = false
        reachedStart = false
    }

    fun restoreCheckpoint(record: JSONObject) {
        val fallbackOldest = timeline.view().rows().firstOrNull()?.id().orEmpty()
        fun read(tokenKey: String, anchorKey: String): Cursor? {
            val token = Json.string(record, tokenKey).ifEmpty { return null }
            val rawAnchor = Json.string(record, anchorKey)
            val anchor = rawAnchor.ifEmpty { fallbackOldest }
            if (anchor.isNotEmpty() && timeline.renderedItem(anchor) == null) return null
            return Cursor(token, anchor)
        }
        older = read("olderCursor", "olderAnchor")
        gap = read("gapCursor", "gapAnchor")
        needOlder = record.optBoolean("needOlderCursor") ||
            (older == null && Json.string(record, "olderCursor").isNotEmpty()) ||
            (gap == null && Json.string(record, "gapCursor").isNotEmpty())
        forward = if (needOlder) "" else Json.string(record, "forwardCursor")
        latestStartedAt = record.optLong("latestStartedAt")
        legacy = record.optBoolean("legacyHistory")
        reachedStart = !needOlder && record.optBoolean("reachedStart")
    }

    fun checkpoint(snapshot: Timeline.Snapshot): JSONObject {
        fun retained(cursor: Cursor?): Cursor? = cursor?.takeIf {
            if (it.anchor.isEmpty()) !snapshot.trimmed() else snapshot.contains(it.anchor)
        }
        val prior = retained(older)
        val missing = retained(gap)
        val reload = needOlder || older != prior || gap != missing || (older == null && snapshot.trimmed())
        return Json.of("nativeHistory", timeline.hasNativeItems() && !legacy, "legacyHistory", legacy,
            "olderCursor", prior?.token.orEmpty(), "olderAnchor", prior?.anchor.orEmpty(),
            "gapCursor", missing?.token.orEmpty(), "gapAnchor", missing?.anchor.orEmpty(),
            "forwardCursor", if (reload) "" else forward, "savedMarker", "", "latestStartedAt", latestStartedAt,
            "needOlderCursor", reload, "reachedStart", reachedStart && !reload,
            "schemaVersion", CACHE_SCHEMA_VERSION)
    }

    suspend fun refresh(threadRunning: Boolean = false) {
        val priorActive = timeline.activeTurn()
        if (legacy && supports(CONVERSATION)) {
            // Cached turn cursors cannot be used with the conversation item endpoint.
            legacy = false
            older = null
            gap = null
            forward = ""
            needOlder = false
            reachedStart = false
        }
        try {
            try { synchronizeLatest(threadRunning || priorActive.isNotEmpty()) }
            catch (failure: RemoteException) {
                if (!supportsItemPages() || failure.isUnmaterialized()) throw failure
            }
            if (supportsItemPages() && !legacy) {
                try {
                    if (!loadForward()) loadDescending(null, catchUp = timeline.hasNativeItems())
                } catch (failure: RemoteException) {
                    if (!supports(TURNS) || !failure.suggestsLegacy()) throw failure
                    legacy = true
                    gap = null
                    forward = ""
                    loadLegacy(null)
                }
            } else if (supports(TURNS)) loadLegacy(null)
            else throw RemoteException("当前 Codex 版本未提供历史读取。仍可接收原会话的新输出。")
            refreshUnfinished(priorActive)
        } catch (failure: RemoteException) {
            if (!failure.isUnmaterialized()) throw failure
        }
    }

    suspend fun refreshLiveTail(turn: String): Boolean {
        if (turn.isEmpty() || turn != timeline.activeTurn() || !supportsItemPages()) return false
        val revision = timeline.revision()
        val page = itemPage("", "desc", 24, turn)
        // Let the bridge's queued live deltas arrive before applying a quiet-stream snapshot.
        delay(80)
        return turn == timeline.activeTurn() && revision == timeline.revision() && timeline.mergeLiveTail(rows(page), revision)
    }

    suspend fun loadEarlier() {
        if (needOlder) {
            needOlder = false
            try {
                if (legacy || !supportsItemPages()) loadLegacy(null)
                else loadDescending(null, catchUp = false)
            }
            catch (failure: Exception) { needOlder = true; throw failure }
            return
        }
        val missing = gap
        if (missing != null) loadDescending(missing, catchUp = true)
        else older?.let { if (legacy || !supportsItemPages()) loadLegacy(it) else loadDescending(it, catchUp = false) }
    }

    suspend fun loadAllEarlier(onBatch: () -> Unit = {}) {
        val visited = hashSetOf<String>()
        var batches = 0
        while (canLoadEarlier) {
            val cursor = (gap ?: older)?.token
            if (!needOlder && cursor != null && !visited.add(cursor)) {
                throw RemoteException("历史游标重复，请刷新原会话。")
            }
            loadEarlier()
            if (++batches % 3 == 0 || !canLoadEarlier) onBatch()
            yield()
        }
    }

    private suspend fun synchronizeLatest(protectRunningTurn: Boolean) {
        if (!supports(TURNS)) return
        var revision = timeline.revision()
        val response = call(TURNS, Json.of("threadId", threadId, "limit", 1, "itemsView", "notLoaded", "sortDirection", "desc"))
        val latest = Json.rows(response.optJSONArray("data")).firstOrNull()
        if (latest == null) {
            if (!protectRunningTurn && response.optJSONArray("data") != null &&
                timeline.revision() == revision && timeline.hasNativeItems()) {
                timeline.clear()
                reset()
            }
            return
        }
        val id = Json.string(latest, "id")
        val started = latest.optLong("startedAt")
        val previous = timeline.latestTurn()
        // A live turn can precede its persisted history. A lagging page is not a revert.
        // Explicit thread/reverted events reset the timeline before calling refresh.
        if (id.isEmpty()) return
        if (protectRunningTurn && previous.isNotEmpty() && id != previous &&
            timeline.hasTurn(id) && !timeline.hasTurn(previous)) return
        if (previous.isNotEmpty() && id != previous &&
            (timeline.isBeforeTurn(id, previous) || (started > 0 && latestStartedAt > started))) {
            if (protectRunningTurn || timeline.revision() != revision) return
            if (timeline.hasTurn(id)) timeline.keepThroughTurn(id) else timeline.clear()
            reset()
            revision = timeline.revision()
        }
        latestStartedAt = started
        timeline.syncLatestTurn(latest, revision)
    }

    private suspend fun loadForward(): Boolean {
        if (forward.isEmpty() || gap != null || !timeline.hasNativeItems()) return false
        var cursor = forward
        try {
            repeat(12) {
                val revision = timeline.revision()
                val response = itemPage(cursor, "asc")
                timeline.mergeEntries(rows(response).asReversed(), "", revision)
                cursor = response.nextAfter(cursor)
                if (cursor.isEmpty()) {
                    val latestRevision = timeline.revision()
                    val latest = itemPage("", "desc", 1)
                    forward = Json.string(latest, "backwardsCursor")
                    timeline.mergeUpdates(rows(latest), latestRevision)
                    return true
                }
            }
        } catch (_: RemoteException) {
            // Reconcile an expired forward cursor against the newest native page.
        }
        forward = ""
        return false
    }

    private suspend fun loadDescending(start: Cursor?, catchUp: Boolean) {
        var cursor = start
        var chatMessagesLoaded = 0
        val maxPasses = if (catchUp) 6 else 5
        repeat(maxPasses) { pass ->
            val token = cursor?.token.orEmpty()
            val revision = timeline.revision()
            val response = itemPage(token, "desc")
            val nextToken = response.nextAfter(token)
            val pageRows = rows(response)
            chatMessagesLoaded += pageRows.count { entry ->
                val type = Json.string(entry.optJSONObject("item"), "type")
                type == "userMessage" || type == "agentMessage"
            }
            val effectiveAnchor = cursor?.anchor?.ifEmpty {
                if (start != null) timeline.view().rows().firstOrNull()?.id().orEmpty() else ""
            }.orEmpty()
            val batch = timeline.mergeEntries(pageRows, effectiveAnchor, revision)
            val anchor = batch.oldest().ifEmpty { cursor?.anchor.orEmpty() }
            val next = nextToken.takeIf { it.isNotEmpty() }?.let { Cursor(it, anchor) }
            if (start == null && pass == 0) forward = Json.string(response, "backwardsCursor")
            if (!catchUp || (older == null && !reachedStart && batch.overlap()) || next == null) older = next
            if (next == null) reachedStart = true
            if (!catchUp) {
                if (next == null || chatMessagesLoaded >= 1) return
                cursor = next
                return@repeat
            }
            gap = if (batch.overlap()) null else next
            if (gap == null) return
            cursor = next
        }
    }

    private suspend fun loadLegacy(start: Cursor?) {
        var limit = 8
        var view = if (supportsItemPages()) "notLoaded" else "full"
        val revision = timeline.revision()
        val token = start?.token.orEmpty()
        while (true) {
            val args = Json.of("threadId", threadId, "sortDirection", "desc", "itemsView", view, "limit", limit)
            if (token.isNotEmpty()) args.put("cursor", token)
            try {
                val response = call(TURNS, args)
                val entries = mutableListOf<JSONObject>()
                for (turn in Json.rows(response.optJSONArray("data"))) {
                    val id = Json.string(turn, "id")
                    if (view == "full") {
                        val completed = Json.string(turn, "status") != "inProgress"
                        Json.rows(turn.optJSONArray("items")).asReversed().filter(::conversationItem).forEach { item ->
                            entries += Json.of("turnId", id, "item", item, "completedAtMs", if (completed) 0 else null)
                        }
                    } else {
                        var cursor = ""
                        do {
                            val page = itemPage(cursor, "desc", 24, id)
                            entries += rows(page)
                            cursor = page.nextAfter(cursor)
                        } while (cursor.isNotEmpty())
                    }
                }
                val effectiveAnchor = start?.anchor?.ifEmpty {
                    timeline.view().rows().firstOrNull()?.id().orEmpty()
                }.orEmpty()
                val batch = timeline.mergeEntries(entries, effectiveAnchor, revision)
                older = response.nextAfter(token).takeIf { it.isNotEmpty() }?.let { Cursor(it, batch.oldest()) }
                reachedStart = older == null
                return
            } catch (failure: RemoteException) {
                when {
                    !failure.tooLarge() -> throw failure
                    limit > 1 -> limit = (limit / 4).coerceAtLeast(1)
                    view == "full" && supportsItemPages() -> view = "notLoaded"
                    else -> throw failure
                }
            }
        }
    }

    private fun supportsItemPages(): Boolean = supports(CONVERSATION) || supports(ITEMS)

    private suspend fun itemPage(cursor: String, direction: String,
        initialLimit: Int = if (supports(CONVERSATION)) 80 else 24, turn: String = ""): JSONObject {
        var limit = initialLimit
        var defer = deferSupported
        val method = if (supports(CONVERSATION)) CONVERSATION else ITEMS
        while (true) {
            val args = Json.of("threadId", threadId, "sortDirection", direction, "limit", limit)
            if (cursor.isNotEmpty()) args.put("cursor", cursor)
            if (turn.isNotEmpty()) args.put("turnId", turn)
            if (defer) args.put("deferOutput", Json.of("commandExecution", true, "mcpToolCall", true))
            try { return call(method, args) }
            catch (failure: RemoteException) {
                val msg = failure.message.orEmpty()
                when {
                    defer && (msg.contains("deferOutput", ignoreCase = true) || msg.contains("unknown field", ignoreCase = true)) -> {
                        deferSupported = false
                        defer = false
                    }
                    !failure.tooLarge() -> throw failure
                    limit > 1 -> limit = (limit / 4).coerceAtLeast(1)
                    else -> throw failure
                }
            }
        }
    }

    private suspend fun refreshUnfinished(turn: String) {
        if (turn.isEmpty() || !supports("thread/items/read")) return
        val unfinished = timeline.unfinishedItems(turn, 4)
        if (unfinished.isEmpty()) return
        try {
            val revision = timeline.revision()
            val response = call("thread/items/read", Json.of("threadId", threadId, "turnId", turn, "itemIds", JSONArray(unfinished)))
            timeline.mergeUpdates(Json.rows(response.optJSONArray("data")), revision)
        } catch (_: RemoteException) { /* Later stream events can settle these items. */ }
    }

    private fun JSONObject.nextAfter(cursor: String): String {
        val next = Json.string(this, "nextCursor")
        if (next.isNotEmpty() && next == cursor) throw RemoteException("历史游标未前进，请刷新原会话。")
        return next
    }

    private fun RemoteException.tooLarge(): Boolean = message.orEmpty().let {
        "过大" in it || "超过" in it || it.contains("too large", ignoreCase = true)
    }

    private fun RemoteException.suggestsLegacy(): Boolean = !tooLarge() && message.orEmpty().let {
        "not materialized" !in it && ("turnId" in it || ITEMS in it)
    }

    private fun RemoteException.isUnmaterialized(): Boolean = message.orEmpty().trim().trimEnd('.').let {
        it == "thread $threadId is not materialized yet; $ITEMS is unavailable before first user message" ||
            it == "thread $threadId is not materialized yet; $TURNS is unavailable before first user message"
    }

    private fun rows(response: JSONObject): List<JSONObject> = Json.rows(response.optJSONArray("data"))
        .filter { conversationItem(it.optJSONObject("item")) }
    private fun conversationItem(item: JSONObject?): Boolean =
        Json.string(item, "type").let { it == "userMessage" || it == "agentMessage" }

    companion object {
        private const val ITEMS = "thread/items/list"
        private const val TURNS = "thread/turns/list"
        const val CONVERSATION = "remote/history/conversation"
        const val CACHE_SCHEMA_VERSION = 3
    }
}
