package local.codex.remote.ui.home

import local.codex.remote.Json
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.data.remote.ControlEvent
import local.codex.remote.data.remote.DeltaEvent
import local.codex.remote.data.remote.RemoteEvent

/** Keeps just the visible prefix of each thread's latest assistant message. */
internal class HomeOutputPreviews {
    private data class Excerpt(val turnId: String, val itemId: String, val text: String, val complete: Boolean = false)

    private val excerpts = linkedMapOf<String, Excerpt>()

    fun clear() = excerpts.clear()

    fun preview(row: ThreadUiState): String = excerpts[row.id]?.let { previewLine(it.text) }
        ?: row.preview.takeUnless { row.running }.orEmpty()

    fun observe(event: RemoteEvent): Pair<String, String>? = when (event) {
        is DeltaEvent -> observeDelta(event)
        is ControlEvent -> observeControl(event)
    }

    private fun observeDelta(event: DeltaEvent): Pair<String, String>? {
        if (event.method != "item/agentMessage/delta" || event.itemId.isEmpty() || event.delta.isEmpty()) return null
        val prior = excerpts[event.threadId]?.takeIf { it.turnId == event.turnId && it.itemId == event.itemId }
        if (prior?.complete == true || (prior?.text?.length ?: 0) >= 1_000) return null
        val text = prior?.text.orEmpty()
        val appended = if (text.isEmpty()) event.delta.trimStart() else event.delta
        return update(event.threadId, Excerpt(event.turnId, event.itemId, text + appended.take(1_000 - text.length)))
    }

    private fun observeControl(event: ControlEvent): Pair<String, String>? {
        if (event.method != "turn/started" && event.method != "item/completed") return null
        val params = event.params()
        val threadId = Json.string(params, "threadId")
        if (event.method == "turn/started") {
            val turnId = Json.string(params.optJSONObject("turn"), "id")
            if (turnId.isEmpty() || excerpts[threadId]?.turnId == turnId) return null
            return update(threadId, Excerpt(turnId, "", ""))
        }
        val item = params.optJSONObject("item")
        if (Json.string(item, "type") != "agentMessage") return null
        val text = Json.string(item, "text").trimStart().take(1_000)
        if (text.isBlank()) return null
        return update(threadId, Excerpt(Json.string(params, "turnId"), Json.string(item, "id"), text, complete = true))
    }

    private fun update(threadId: String, next: Excerpt): Pair<String, String>? {
        if (threadId.isEmpty()) return null
        val prior = excerpts.remove(threadId)
        excerpts[threadId] = next
        if (excerpts.size > 1_000) excerpts.remove(excerpts.keys.first())
        val current = previewLine(next.text)
        return if (prior != null && previewLine(prior.text) == current) null else threadId to current
    }
}
