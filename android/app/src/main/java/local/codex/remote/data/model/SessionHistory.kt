package local.codex.remote.data.model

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

    val canLoadEarlier: Boolean get() = older != null || gap != null || needOlder
    val hasGap: Boolean get() = gap != null

    fun reset() {
        older = null
        gap = null
        forward = ""
        latestStartedAt = 0
        legacy = false
        needOlder = false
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
            "needOlderCursor", reload)
    }

    suspend fun refresh() {
        val priorActive = timeline.activeTurn()
        try {
            try { synchronizeLatest() }
            catch (failure: RemoteException) {
                if (!supports(ITEMS) || legacy || failure.isUnmaterialized()) throw failure
            }
            if (supports(ITEMS) && !legacy) {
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

    suspend fun loadEarlier() {
        if (needOlder) {
            needOlder = false
            try { refresh() }
            catch (failure: Exception) { needOlder = true; throw failure }
        }
        val missing = gap
        if (missing != null) loadDescending(missing, catchUp = true)
        else older?.let { if (legacy || !supports(ITEMS)) loadLegacy(it) else loadDescending(it, catchUp = false) }
    }

    private suspend fun synchronizeLatest() {
        if (!supports(TURNS)) return
        var revision = timeline.revision()
        val response = call(TURNS, Json.of("threadId", threadId, "limit", 1, "itemsView", "notLoaded", "sortDirection", "desc"))
        val latest = rows(response).firstOrNull()
        if (latest == null) {
            if (response.optJSONArray("data") != null && timeline.revision() == revision && timeline.hasNativeItems()) {
                timeline.clear()
                reset()
            }
            return
        }
        val id = Json.string(latest, "id")
        val started = latest.optLong("startedAt")
        val previous = timeline.latestTurn()
        if (id.isNotEmpty() && previous.isNotEmpty() && id != previous && timeline.revision() == revision &&
            (timeline.isBeforeTurn(id, previous) || (started > 0 && latestStartedAt > started))) {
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
            if (!catchUp || (older == null && batch.overlap()) || (!batch.overlap() && next == null)) older = next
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
        var view = "full"
        val revision = timeline.revision()
        val token = start?.token.orEmpty()
        while (true) {
            val args = Json.of("threadId", threadId, "sortDirection", "desc", "itemsView", view, "limit", limit)
            if (token.isNotEmpty()) args.put("cursor", token)
            try {
                val response = call(TURNS, args)
                val entries = mutableListOf<JSONObject>()
                for (turn in rows(response)) {
                    val id = Json.string(turn, "id")
                    if (view == "full") {
                        val completed = Json.string(turn, "status") != "inProgress"
                        Json.rows(turn.optJSONArray("items")).asReversed().forEach { item ->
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
                return
            } catch (failure: RemoteException) {
                when {
                    !failure.tooLarge() -> throw failure
                    limit > 1 -> limit = (limit / 4).coerceAtLeast(1)
                    view == "full" && supports(ITEMS) -> view = "notLoaded"
                    else -> throw failure
                }
            }
        }
    }

    private suspend fun itemPage(cursor: String, direction: String, initialLimit: Int = 16, turn: String = ""): JSONObject {
        var limit = initialLimit
        // Headers-only memory-saving mode for older historical pages: defer heavy command/tool outputs until tapped.
        var defer = direction == "desc" && cursor.isNotEmpty()
        while (true) {
            val args = Json.of("threadId", threadId, "sortDirection", direction, "limit", limit)
            if (cursor.isNotEmpty()) args.put("cursor", cursor)
            if (turn.isNotEmpty()) args.put("turnId", turn)
            if (defer) args.put("deferOutput", Json.of("commandExecution", true, "mcpToolCall", true))
            try { return call(ITEMS, args) }
            catch (failure: RemoteException) {
                val msg = failure.message.orEmpty()
                when {
                    defer && (msg.contains("deferOutput", ignoreCase = true) || msg.contains("unknown field", ignoreCase = true)) -> defer = false
                    !failure.tooLarge() -> throw failure
                    limit > 1 -> limit = (limit / 4).coerceAtLeast(1)
                    !defer -> defer = true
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
            timeline.mergeUpdates(rows(response), revision)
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

    companion object {
        private const val ITEMS = "thread/items/list"
        private const val TURNS = "thread/turns/list"
        const val CACHE_SCHEMA_VERSION = 2

        /** Single invariant-enforcing snapshot builder for prefetched thread caches. */
        fun buildPrefetchRecord(
            threadId: String,
            title: String,
            epoch: String,
            response: JSONObject,
            timeline: Timeline,
            mergedOldest: String,
        ): CachedThreadHistory {
            val olderCursor = Json.string(response, "nextCursor")
            val olderAnchor = if (olderCursor.isNotEmpty()) {
                mergedOldest.ifEmpty { timeline.view().rows().firstOrNull()?.id().orEmpty() }
            } else ""
            val header = Json.of(
                "version", 1,
                "schemaVersion", CACHE_SCHEMA_VERSION,
                "threadId", threadId,
                "title", title,
                "seenEpoch", epoch,
                "seenSequence", 0,
                "nativeHistory", true,
                "legacyHistory", false,
                "olderCursor", olderCursor,
                "olderAnchor", olderAnchor,
                "gapCursor", "",
                "gapAnchor", "",
                "forwardCursor", Json.string(response, "backwardsCursor"),
                "savedMarker", "",
                "latestStartedAt", 0,
                "needOlderCursor", false,
            )
            return CachedThreadHistory(header, timeline.snapshot())
        }
    }
}
