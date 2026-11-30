package local.codex.remote.ui.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import local.codex.remote.Json
import local.codex.remote.data.remote.RemoteRepository
import org.json.JSONObject

enum class SearchFilter { ALL, ARCHIVED_ONLY }

data class SearchMatch(
    val id: String,
    val title: String,
    val projectId: String,
    val cwd: String,
    val snippet: String,
    val updatedAt: Long,
    val archived: Boolean,
) {
    fun threadRecord(): JSONObject = JSONObject()
        .put("id", id).put("name", title).put("projectId", projectId).put("cwd", cwd).put("updatedAt", updatedAt)
}

data class GlobalSearchState(
    val query: String = "",
    val filter: SearchFilter = SearchFilter.ALL,
    val matches: List<SearchMatch> = emptyList(),
    val loading: Boolean = false,
    val canLoadMore: Boolean = false,
    val error: String? = null,
)

class GlobalSearchViewModel(private val repository: RemoteRepository) : ViewModel() {
    private data class Page(val matches: List<SearchMatch>, val next: String?)

    private val mutableState = MutableStateFlow(GlobalSearchState())
    val uiState: StateFlow<GlobalSearchState> = mutableState.asStateFlow()
    private var loadJob: Job? = null
    private var activeCursor: String? = null
    private var archivedCursor: String? = null
    private var loaded = false
    private var generation = 0L

    fun changeQuery(query: String) {
        val text = query.take(500)
        if (text != mutableState.value.query) restart(text, mutableState.value.filter, debounce = true)
    }

    fun changeFilter(filter: SearchFilter) {
        if (filter != mutableState.value.filter) restart(mutableState.value.query, filter, debounce = false)
    }

    fun searchNow() = restart(mutableState.value.query, mutableState.value.filter, debounce = false)

    fun loadMore() {
        if (mutableState.value.canLoadMore && loadJob?.isActive != true) loadPage(debounce = false)
    }

    fun retry() {
        if (mutableState.value.query.isNotBlank() && loadJob?.isActive != true) loadPage(debounce = false)
    }

    private fun restart(query: String, filter: SearchFilter, debounce: Boolean) {
        generation++
        loadJob?.cancel()
        activeCursor = null
        archivedCursor = null
        loaded = false
        mutableState.value = GlobalSearchState(query, filter)
        if (query.isNotBlank()) loadPage(debounce)
    }

    private fun loadPage(debounce: Boolean) {
        val request = mutableState.value
        val peer = repository.peerScope()
        val owner = generation
        val first = !loaded
        val active = activeCursor
        val archive = archivedCursor
        mutableState.value = request.copy(loading = true, error = null)
        loadJob = viewModelScope.launch {
            if (debounce) delay(270)
            try {
                if (repository.peerScope() != peer) return@launch
                val pages = coroutineScope {
                    val current = if (request.filter == SearchFilter.ALL && (first || active != null)) {
                        async { search(request.query, archived = false, cursor = active) }
                    } else null
                    val archived = if (first || archive != null) {
                        async { search(request.query, archived = true, cursor = archive) }
                    } else null
                    current?.await() to archived?.await()
                }
                if (repository.peerScope() != peer) return@launch
                loaded = true
                activeCursor = pages.first?.next
                archivedCursor = pages.second?.next
                val matches = (request.matches + pages.first?.matches.orEmpty() + pages.second?.matches.orEmpty())
                    .distinctBy { it.id }.sortedByDescending { it.updatedAt }.take(160)
                mutableState.value = request.copy(
                    matches = matches,
                    loading = false,
                    canLoadMore = matches.size < 160 && (activeCursor != null || archivedCursor != null),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation == owner && repository.peerScope() == peer) {
                    mutableState.value = request.copy(loading = false, error = error.message ?: "暂时无法搜索原会话。")
                }
            } finally {
                if (generation == owner && repository.peerScope() != peer) {
                    mutableState.value = GlobalSearchState(request.query, request.filter)
                    loaded = false
                    activeCursor = null
                    archivedCursor = null
                }
            }
        }
    }

    private suspend fun search(value: String, archived: Boolean, cursor: String?): Page {
        val params = JSONObject().put("searchTerm", value.trim()).put("archived", archived).put("limit", 20)
            .put("sortKey", "updated_at").put("sortDirection", "desc")
        if (cursor != null) params.put("cursor", cursor)
        val result = repository.call("thread/search", params)
        val rows = Json.rows(result.optJSONArray("data")).mapNotNull { parseSearchMatch(it, archived) }
        val next = Json.string(result, "nextCursor").takeUnless { it.isBlank() || it == cursor }
        return Page(rows, next)
    }
}

internal fun parseSearchMatch(entry: JSONObject, archived: Boolean): SearchMatch? {
    val thread = entry.optJSONObject("thread") ?: return null
    val id = Json.string(thread, "id").ifBlank { return null }
    val title = Json.first(Json.string(thread, "name"), Json.first(Json.string(thread, "preview"), "未命名会话"))
    return SearchMatch(id, title, Json.string(thread, "projectId"), Json.string(thread, "cwd"),
        Json.string(entry, "snippet"), thread.optLong("updatedAt"), archived)
}
