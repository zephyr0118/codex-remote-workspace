package local.codex.remote.data.local

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import local.codex.remote.Json
import org.json.JSONArray
import org.json.JSONException

internal data class UnreadResults(val profileId: String = "", val turns: Map<String, String> = emptyMap())

/** Stores only thread and turn identifiers. A seen turn remains recorded to deduplicate replay. */
internal class ResultMarks(encoded: String = "[]") {
    private data class Mark(val turn: String, val unread: Boolean, val epoch: String, val sequence: Long)
    private val marks = LinkedHashMap<String, Mark>()

    init {
        val rows = try { Json.rows(JSONArray(encoded)) } catch (_: JSONException) { emptyList() }
        for (row in rows.takeLast(MAX_THREADS)) {
            val thread = Json.string(row, "thread")
            val turn = Json.string(row, "turn")
            if (thread.isNotEmpty() && turn.isNotEmpty()) marks[thread] =
                Mark(turn, row.optBoolean("unread"), Json.string(row, "epoch"), row.optLong("sequence"))
        }
    }

    fun finish(thread: String, turn: String, epoch: String = "", sequence: Long = 0): Boolean {
        if (thread.isEmpty() || turn.isEmpty()) return false
        val previous = marks[thread]
        val ordered = epoch.isNotEmpty() && sequence > 0
        if (ordered && previous?.epoch == epoch && previous.sequence >= sequence) return false
        if (previous?.turn == turn) {
            if (!ordered) return false
            marks[thread] = previous.copy(epoch = epoch, sequence = sequence)
            return true
        }
        marks.remove(thread)
        marks[thread] = Mark(turn, true, epoch, sequence)
        if (marks.size > MAX_THREADS) marks.remove(marks.keys.first())
        return true
    }

    fun markSeen(thread: String, turn: String): Boolean {
        val mark = marks[thread] ?: return false
        if (mark.turn != turn || !mark.unread) return false
        marks[thread] = mark.copy(unread = false)
        return true
    }

    fun finished(thread: String, turn: String) = marks[thread]?.turn == turn

    fun unread(): Map<String, String> = marks.filterValues { it.unread }.mapValues { it.value.turn }

    fun encode(): String = JSONArray().apply {
        marks.forEach { (thread, mark) ->
            put(Json.of("thread", thread, "turn", mark.turn, "unread", mark.unread, "epoch", mark.epoch, "sequence", mark.sequence))
        }
    }.toString()

    private companion object { const val MAX_THREADS = 400 }
}

internal class ResultInbox(private val settings: SharedPreferences) {
    private var profileId = ""
    private var storageKey = ""
    private var marks = ResultMarks()
    private val tracking = linkedMapOf<String, String>()
    fun tracked() = tracking.toMap()

    fun track(thread: String, turn: String) {
        if (storageKey.isEmpty() || thread.isBlank() || turn.isBlank() || tracking[thread] == turn || marks.finished(thread, turn)) return
        tracking.remove(thread)
        tracking[thread] = turn
        while (tracking.size > 64) tracking.remove(tracking.keys.first())
        save()
    }

    fun release(thread: String, turn: String): Boolean {
        if (tracking[thread] != turn) return false
        tracking.remove(thread)
        save()
        return true
    }

    private val snapshots = MutableStateFlow(UnreadResults())
    val unread = snapshots.asStateFlow()

    fun select(profile: String, accountScope: String = "") {
        val key = if (profile.isEmpty() || accountScope.isEmpty()) profile else "$profile/$accountScope"
        if (key == storageKey) return
        profileId = profile
        storageKey = key
        tracking.clear()
        if (key.isNotEmpty()) {
            val data = runCatching { org.json.JSONObject(settings.getString("tracking/$key", "{}").orEmpty()) }.getOrNull()
            data?.keys()?.asSequence()?.take(64)?.forEach { tracking[it] = data.optString(it) }
        }
        marks = ResultMarks(if (key.isEmpty()) "[]" else settings.getString(key, "[]").orEmpty())
        publish()
    }

    fun finish(profile: String, thread: String, turn: String, epoch: String, sequence: Long) {
        if (profile.isNotEmpty() && profile == profileId && marks.finish(thread, turn, epoch, sequence)) save()
    }

    fun markSeen(profile: String, thread: String, turn: String) {
        if (profile.isNotEmpty() && profile == profileId && marks.markSeen(thread, turn)) save()
    }

    fun clear() {
        if (profileId.isEmpty()) return
        marks = ResultMarks()
        tracking.clear()
        settings.edit().remove(storageKey).remove("tracking/$storageKey").apply()
        publish()
    }

    private fun save() {
        if (storageKey.isEmpty()) return
        settings.edit().putString(storageKey, marks.encode())
            .putString("tracking/$storageKey", org.json.JSONObject(tracking.toMap()).toString()).apply()
        publish()
    }

    private fun publish() {
        snapshots.value = UnreadResults(profileId, marks.unread())
    }
}
