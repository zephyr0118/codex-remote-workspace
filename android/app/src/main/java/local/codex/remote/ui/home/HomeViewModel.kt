package local.codex.remote.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.codex.remote.DesktopSidebar
import local.codex.remote.Json
import local.codex.remote.Timeline
import local.codex.remote.data.model.HomeDestination
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.PendingRequestUiState
import local.codex.remote.data.model.ProjectUiState
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.data.remote.JsonSnapshot
import local.codex.remote.data.remote.RemoteRepository
import local.codex.remote.data.remote.ControlEvent
import local.codex.remote.data.remote.ConnectionState
import local.codex.remote.data.remote.SynchronizationState
import org.json.JSONObject

class HomeViewModel(private val repository: RemoteRepository) : ViewModel() {
    private val mutableState = MutableStateFlow(HomeUiState(repository.connection.value, repository.synchronization.value.copy(sequence = 0)))
    val uiState = mutableState.asStateFlow()

    private var sidebar: DesktopSidebar? = null
    private var catalogSnapshot: JsonSnapshot? = null
    private var archiveCursor = ""
    private var fetchedArchive: List<ThreadUiState>? = null
    private var archiveJob: Job? = null
    private var refreshJob: Job? = null
    private var prefetchJob: Job? = null

    private val latestPreview = linkedMapOf<String, String>()
    private val readyAttentionThreads = linkedSetOf<String>()

    fun markThreadOpened(threadId: String) {
        if (threadId.isEmpty() || !readyAttentionThreads.remove(threadId)) return
        mutableState.update { state ->
            state.copy(threads = state.threads.map { if (it.id == threadId) it.copy(readyAttention = false) else it })
        }
    }

    private fun rememberPreview(threadId: String, preview: String) {
        if (threadId.isEmpty() || preview.isBlank()) return
        latestPreview.remove(threadId)
        latestPreview[threadId] = preview
        if (latestPreview.size > 1_000) latestPreview.remove(latestPreview.keys.first())
        mutableState.update { state ->
            state.copy(threads = state.threads.map { if (it.id == threadId) it.copy(preview = preview) else it })
        }
    }

    init {
        viewModelScope.launch {
            val synchronization = repository.synchronization.map { it.copy(sequence = 0) }.distinctUntilChanged()
            combine(repository.connection, synchronization, repository.capabilities) { connection, sync, capabilities ->
                Triple(connection, sync, capabilities.methods)
            }.collect { (connection, sync, methods) ->
                if (connection.profileId != repository.connection.value.profileId) return@collect
                updateConnection(connection, sync, methods)
            }
        }
        viewModelScope.launch {
            repository.catalog.collectLatest { catalog ->
                val owner = repository.peerScope()
                val connection = repository.connection.value
                val sync = repository.synchronization.value.copy(sequence = 0)
                if (shouldResetHomeDesktop(uiState.value, connection, sync)) {
                    updateConnection(connection, sync, repository.capabilities.value.methods)
                }
                val existingSidebar = sidebar.takeIf { catalog.snapshot == catalogSnapshot }
                val savedArchive = fetchedArchive
                val (parsed, normalized) = withContext(Dispatchers.Default) {
                    val current = existingSidebar ?: catalog.snapshot?.toJson()?.let { snapshot ->
                        runCatching { DesktopSidebar.parse(snapshot) }.getOrNull()
                    }
                    current to normalize(current, catalog.threads.map { it.toJson() }, catalog.archivedThreads.map { it.toJson() },
                        catalog.projects.map { it.toJson() }, emptyList(), savedArchive)
                }
                if (owner != repository.peerScope() || catalog !== repository.catalog.value) return@collectLatest
                sidebar = parsed
                catalogSnapshot = catalog.snapshot
                mutableState.update { state ->
                    val counts = state.pending.groupingBy { it.threadId }.eachCount()
                    val active = normalized.active.map { row ->
                        val preview = latestPreview[row.id] ?: row.preview
                        val count = counts[row.id] ?: 0
                        val readyAtt = row.id in readyAttentionThreads && !row.running
                        if (preview == row.preview && count == row.pendingCount && readyAtt == row.readyAttention) row
                        else row.copy(preview = preview, pendingCount = count, readyAttention = readyAtt)
                    }
                    state.copy(threads = active, archivedThreads = fetchedArchive ?: normalized.archived,
                        desktopFolders = normalized.folders, projects = normalized.projects,
                        loading = catalog.loading, verifiedCatalog = catalog.verified, warning = parsed?.warning().orEmpty(),
                        catalogError = catalog.error.orEmpty(), catalogLimited = catalog.limited, lastVerifiedAt = catalog.lastVerifiedAt)
                }
                scheduleSilentPrefetch(normalized.active)
            }
        }
        viewModelScope.launch {
            var seenCompletions = repository.completions.value.toSet()
            repository.completions.collect { entries ->
                val newlyFinished = entries.filterNot { it in seenCompletions }
                seenCompletions = entries.toSet()
                if (newlyFinished.isEmpty()) return@collect
                var changed = false
                for (item in newlyFinished) {
                    if (item.scope == repository.peerScope() && item.thread.isNotEmpty() && !item.failed) {
                        if (readyAttentionThreads.add(item.thread)) changed = true
                    }
                }
                if (changed) {
                    mutableState.update { state ->
                        state.copy(threads = state.threads.map { row ->
                            if (row.id in readyAttentionThreads && !row.running) row.copy(readyAttention = true) else row
                        })
                    }
                }
            }
        }
        viewModelScope.launch {
            repository.pending.collectLatest { pending ->
                val owner = repository.peerScope()
                val requests = withContext(Dispatchers.Default) { pending.mapNotNull { PendingRequestUiState.from(it.toJson()) } }
                if (owner != repository.peerScope() || pending !== repository.pending.value) return@collectLatest
                val counts = requests.groupingBy { it.threadId }.eachCount()
                mutableState.update { state ->
                    state.copy(pending = requests, threads = state.threads.map { row ->
                        val count = counts[row.id] ?: 0
                        if (count == row.pendingCount) row else row.copy(pendingCount = count)
                    })
                }
            }
        }
        viewModelScope.launch {
            repository.events.collect { event ->
                if (event !is ControlEvent) return@collect
                if (event.origin != null && event.origin != repository.peerScope()) return@collect
                if (uiState.value.connection.profileId != repository.connection.value.profileId ||
                    event.epoch.isNotEmpty() && event.epoch != repository.synchronization.value.epoch) return@collect
                val params = event.params()
                val threadId = Json.string(params, "threadId")
                if (event.method == "item/started" || event.method == "item/completed") {
                    val item = params.optJSONObject("item")
                    if (item != null) {
                        val excerpt = when (Json.string(item, "type")) {
                            "agentMessage" -> if (event.method == "item/completed") Json.string(item, "text") else ""
                            "commandExecution" -> if (event.method == "item/started") Json.string(item, "command") else ""
                            "userMessage" -> Json.rows(item.optJSONArray("content")).firstOrNull { Json.string(it, "type") == "text" }
                                ?.let { Json.string(it, "text") }.orEmpty()
                            else -> ""
                        }
                        rememberPreview(threadId, previewLine(excerpt))
                    }
                }
                val status = when (event.method) {
                    "thread/status/changed" -> Json.string(params.optJSONObject("status"), "type")
                    "turn/started" -> "inProgress"
                    "turn/completed" -> Json.string(params.optJSONObject("turn"), "status").ifEmpty { "completed" }
                    else -> ""
                }
                if (threadId.isNotEmpty() && status.isNotEmpty()) {
                    mutableState.update { state ->
                        state.copy(threads = state.threads.map { if (it.id == threadId) it.copy(status = status) else it })
                    }
                }
                if (event.method == "thread/archived" || event.method == "thread/unarchived") applyArchiveEvent(threadId,
                    params.optJSONObject("thread"), event.method == "thread/archived")
            }
        }
    }

    private fun updateConnection(connection: ConnectionState, sync: SynchronizationState, methods: Set<String>) {
        val old = uiState.value
        if (shouldResetHomeDesktop(old, connection, sync)) {
            sidebar = null
            catalogSnapshot = null
            fetchedArchive = null
            latestPreview.clear()
            archiveCursor = ""
            archiveJob?.cancel()
            refreshJob?.cancel()
            prefetchJob?.cancel()
            archiveJob = null
            refreshJob = null
            prefetchJob = null
            mutableState.value = HomeUiState(connection, sync, methods, destination = old.destination)
        } else mutableState.update { it.copy(connection = connection, synchronization = sync, methods = methods) }
    }

    fun selectFilter(filter: HomeFilter) {
        mutableState.update { it.copy(filter = filter, selectedProject = "", drawerOpen = false) }
        if (filter == HomeFilter.ARCHIVED && fetchedArchive == null) loadArchive()
    }

    fun selectProject(id: String) {
        mutableState.update { it.copy(selectedProject = id, filter = HomeFilter.ALL, drawerOpen = false) }
    }

    fun showDrawer(open: Boolean) { mutableState.update { it.copy(drawerOpen = open) } }

    fun navigate(destination: HomeDestination) {
        mutableState.update { it.copy(destination = destination, drawerOpen = false) }
    }

    fun editQuery(query: String) { mutableState.update { it.copy(query = query) } }


    private fun scheduleSilentPrefetch(threads: List<ThreadUiState>) {
        if (!readyFor("thread/items/list") || threads.isEmpty()) return
        val scope = repository.peerScope()
        val epoch = repository.synchronization.value.epoch
        val candidates = threads
            .asSequence()
            .filter { !it.archived && !repository.hasMemoryThreadCache(scope, it.id) }
            .sortedByDescending { it.updatedAt }
            .take(6)
            .toList()
        if (candidates.isEmpty()) return
        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch {
            delay(600L)
            for (thread in candidates) {
                if (!isCurrentDesktop(scope.profileId, epoch) || !repository.synchronization.value.ready) return@launch
                if (repository.hasMemoryThreadCache(scope, thread.id)) continue
                runCatching {
                    val args = Json.of(
                        "threadId", thread.id,
                        "sortDirection", "desc",
                        "limit", 12,
                        "deferOutput", Json.of("commandExecution", true, "mcpToolCall", true),
                    )
                    val response = withTimeout(5_000L) { repository.call("thread/items/list", args) }
                    val rows = Json.rows(response.optJSONArray("data"))
                    if (rows.isNotEmpty()) {
                        val timeline = Timeline()
                        val merged = timeline.mergeEntries(rows, "", timeline.revision())
                        val record = local.codex.remote.data.model.SessionHistory.buildPrefetchRecord(
                            thread.id, thread.title, epoch, response, timeline, merged.oldest(),
                        )
                        repository.putMemoryThreadCache(scope, thread.id, record)
                    }
                }
                delay(300L)
            }
        }
    }

    fun clearActionError() { mutableState.update { it.copy(actionError = "") } }

    fun refreshCatalog() {
        if (uiState.value.filter == HomeFilter.ARCHIVED) { loadArchive(); return }
        if (refreshJob?.isActive == true || !readyFor(DesktopSidebar.GET)) return
        val profile = repository.connection.value.profileId
        val epoch = repository.synchronization.value.epoch
        refreshJob = viewModelScope.launch {
            if (!isCurrentDesktop(profile, epoch)) return@launch
            mutableState.update { it.copy(refreshing = true, actionError = "") }
            try {
                val response = withTimeout(8_000L) { repository.call(DesktopSidebar.GET) }
                if (!isCurrentDesktop(profile, epoch)) return@launch
                val catalog = repository.catalog.value
                val initialPending = uiState.value.pending
                val archive = fetchedArchive
                val (current, normalized) = withContext(Dispatchers.Default) {
                    val parsed = DesktopSidebar.parse(response)
                    parsed to normalize(parsed, catalog.threads.map { it.toJson() }, catalog.archivedThreads.map { it.toJson() },
                        catalog.projects.map { it.toJson() }, initialPending, archive)
                }
                if (!isCurrentDesktop(profile, epoch) || catalog !== repository.catalog.value) return@launch
                sidebar = current
                mutableState.update { state ->
                    val counts = state.pending.groupingBy { it.threadId }.eachCount()
                    state.copy(threads = normalized.active.map { it.copy(preview = latestPreview[it.id] ?: it.preview,
                        pendingCount = counts[it.id] ?: 0) }, desktopFolders = normalized.folders,
                        projects = normalized.projects, verifiedCatalog = true, warning = current.warning())
                }
            } catch (_: TimeoutCancellationException) {
                if (isCurrentDesktop(profile, epoch)) mutableState.update { it.copy(actionError = "刷新桌面目录超时，请稍后重试。") }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (isCurrentDesktop(profile, epoch)) fail(failure, "无法刷新桌面目录。") }
            finally { if (profile == repository.connection.value.profileId) mutableState.update { it.copy(refreshing = false) } }
        }
    }

    fun loadArchive(earlier: Boolean = false) {
        if (!readyFor("thread/list") || archiveJob?.isActive == true || (earlier && archiveCursor.isEmpty())) return
        val profile = repository.connection.value.profileId
        val epoch = repository.synchronization.value.epoch
        archiveJob = viewModelScope.launch {
            if (!isCurrentDesktop(profile, epoch)) return@launch
            val cursor = if (earlier) archiveCursor else ""
            val args = Json.of("limit", 80, "archived", true)
            if (cursor.isNotEmpty()) args.put("cursor", cursor)
            mutableState.update { it.copy(loadingArchive = true, actionError = "") }
            try {
                val response = repository.call("thread/list", args)
                if (!isCurrentDesktop(profile, epoch)) return@launch
                val data = response.optJSONArray("data") ?: error("电脑返回的归档列表格式无效。")
                val labels = uiState.value.projects.associate { it.id to it.title }
                val rows = Json.rows(data).mapNotNull { fromNative(it, labels, archived = true) }
                val next = Json.string(response, "nextCursor")
                archiveCursor = next.takeIf { it != cursor }.orEmpty()
                val combined = ((if (earlier) fetchedArchive.orEmpty() else emptyList()) + rows).distinctBy { it.id }
                fetchedArchive = combined
                mutableState.update { it.copy(archivedThreads = combined, hasOlderArchive = archiveCursor.isNotEmpty()) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (isCurrentDesktop(profile, epoch)) fail(failure, "无法读取已归档的会话。") }
            finally { if (profile == repository.connection.value.profileId) mutableState.update { it.copy(loadingArchive = false) } }
        }
    }

    fun setThreadPinned(id: String, pinned: Boolean) = runAction("remote/thread/pin", Json.of("threadId", id, "pinned", pinned)) {
        mutableState.update { state -> state.copy(threads = state.threads.map { if (it.id == id) it.copy(pinned = pinned) else it }) }
    }

    fun setThreadArchived(id: String, archived: Boolean) = runAction(if (archived) "thread/archive" else "thread/unarchive",
        Json.of("threadId", id)) { result -> applyArchiveEvent(id, result.optJSONObject("thread"), archived) }

    private fun applyArchiveEvent(threadId: String, metadata: JSONObject?, archived: Boolean) {
        val id = threadId.ifEmpty { Json.string(metadata, "id") }.ifEmpty { return }
        mutableState.update { state ->
            val existing = (state.threads + state.archivedThreads).find { it.id == id }
            val labels = state.projects.associate { it.id to it.title }
            val thread = existing?.copy(archived = archived) ?: metadata?.let { fromNative(it, labels, archived) }
            if (thread == null) return@update state
            var active = state.threads.filterNot { it.id == id }
            var archive = state.archivedThreads.filterNot { it.id == id }
            if (archived) archive = listOf(thread) + archive else active = listOf(thread) + active
            state.copy(threads = active, archivedThreads = archive)
        }
        if (fetchedArchive != null) fetchedArchive = uiState.value.archivedThreads
    }

    private fun runAction(method: String, args: JSONObject, completed: (JSONObject) -> Unit) {
        if (!readyFor(method)) return
        val profile = repository.connection.value.profileId
        val epoch = repository.synchronization.value.epoch
        viewModelScope.launch {
            if (!isCurrentDesktop(profile, epoch)) return@launch
            mutableState.update { it.copy(actionError = "") }
            try {
                val result = repository.call(method, args)
                if (isCurrentDesktop(profile, epoch)) completed(result)
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (isCurrentDesktop(profile, epoch)) fail(failure, "会话操作未完成。") }
        }
    }

    private fun isCurrentDesktop(profile: String, epoch: String) =
        repository.connection.value.profileId == profile && repository.synchronization.value.epoch == epoch

    private fun readyFor(method: String) = repository.synchronization.value.ready &&
        isCurrentDesktop(uiState.value.connection.profileId, uiState.value.synchronization.epoch) &&
        method in repository.capabilities.value.methods

    private fun fail(failure: Exception, fallback: String) {
        mutableState.update { it.copy(actionError = failure.message?.take(800) ?: fallback) }
    }

    companion object {
        fun factory(repository: RemoteRepository) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == HomeViewModel::class.java)
                return HomeViewModel(repository) as T
            }
        }
    }
}

internal fun shouldResetHomeDesktop(old: HomeUiState, connection: ConnectionState, sync: SynchronizationState): Boolean =
    old.connection.profileId != connection.profileId ||
        old.synchronization.epoch.isNotEmpty() && sync.epoch.isEmpty() ||
        old.connection.endpoint != null && old.connection.endpoint != connection.endpoint

internal data class NormalizedHomeCatalog(
    val active: List<ThreadUiState>,
    val archived: List<ThreadUiState>,
    val projects: List<ProjectUiState>,
    val folders: List<DesktopSidebar.Node>,
    val pending: List<PendingRequestUiState>,
)

internal fun normalize(
    sidebar: DesktopSidebar?, active: List<JSONObject>, archived: List<JSONObject>, nativeProjects: List<JSONObject>,
    pending: List<PendingRequestUiState>, fetchedArchive: List<ThreadUiState>? = null,
): NormalizedHomeCatalog {
    val projectLabels = LinkedHashMap<String, String>()
    sidebar?.projects()?.let(projectLabels::putAll)
    nativeProjects.forEach { project ->
        val id = Json.string(project, "id")
        if (id.isNotEmpty()) projectLabels[id] = Json.string(project, "name").ifEmpty { "项目" }
    }
    val pendingCount = pending.groupingBy { it.threadId }.eachCount()
    val fallbacks = active.mapNotNull { fromNative(it, projectLabels, archived = false) }.associateBy { it.id }
    val pins = sidebar?.roots()?.filterIsInstance<DesktopSidebar.Folder>()?.firstOrNull { it.key() == "pinned" }
        ?.children()?.filterIsInstance<DesktopSidebar.Thread>()?.map { it.threadId() }?.toSet().orEmpty()
    val desktopRows = sidebar?.recent().orEmpty().map { native ->
        val metadata = fallbacks[native.threadId()]
        val projectId = native.projectId().ifEmpty { metadata?.projectId.orEmpty() }
        ThreadUiState(native.threadId(), native.label().ifEmpty { metadata?.title ?: "未命名会话" }, projectId,
            projectLabels[projectId].orEmpty(), metadata?.workingDirectory.orEmpty(),
            native.status().ifEmpty { metadata?.status.orEmpty() }, native.updatedAt().takeIf { it > 0 } ?: metadata?.updatedAt ?: 0,
            native.threadId() in pins, preview = metadata?.preview.orEmpty())
    }
    val desktopIds = desktopRows.mapTo(HashSet()) { it.id }
    val archiveRows = fetchedArchive ?: archived.mapNotNull { fromNative(it, projectLabels, archived = true) }
    val archivedIds = archiveRows.mapTo(HashSet()) { it.id }
    val rows = (fallbacks.values.filterNot { it.id in desktopIds } + desktopRows).filterNot { it.id in archivedIds }
    val counts = rows.groupingBy { it.projectId }.eachCount()
    val projects = projectLabels.map { (id, label) -> ProjectUiState(id, label, counts[id] ?: 0) }
    return NormalizedHomeCatalog(rows.map { it.copy(pendingCount = pendingCount[it.id] ?: 0) }, archiveRows, projects,
        sidebar?.roots().orEmpty(), pending)
}

private fun fromNative(thread: JSONObject, labels: Map<String, String>, archived: Boolean): ThreadUiState? {
    val id = Json.string(thread, "id").ifEmpty { return null }
    val projectId = Json.string(thread, "projectId")
    val status = Json.string(thread.optJSONObject("status"), "type")
    val title = Json.string(thread, "name").ifEmpty { Json.string(thread, "preview").ifEmpty { "未命名会话" } }
    val rawUpdatedAt = thread.optLong("recencyAt", thread.optLong("updatedAt", thread.optLong("createdAt"))).coerceAtLeast(0)
    val updatedAt = if (rawUpdatedAt < 100_000_000_000L) rawUpdatedAt * 1000 else rawUpdatedAt
    return ThreadUiState(id, title, projectId, labels[projectId].orEmpty(), Json.string(thread, "cwd"), status, updatedAt,
        pinned = thread.optBoolean("pinned"), archived = archived,
        preview = previewLine(Json.string(thread, "lastMessagePreview").ifBlank { Json.string(thread, "preview") }))
}


private val previewWhitespace = Regex("\\s+")
internal fun previewLine(value: String): String = value.take(1_000).trim().replace(previewWhitespace, " ").take(160)
