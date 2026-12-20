package local.codex.remote.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import local.codex.remote.DesktopSidebar
import local.codex.remote.ui.chat.isUntitled
import local.codex.remote.ui.chat.conversationTitle
import local.codex.remote.Json
import local.codex.remote.ThreadAttention
import local.codex.remote.Timeline
import local.codex.remote.data.model.CachedThreadHistory
import local.codex.remote.data.model.HomeDestination
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.PendingRequestUiState
import local.codex.remote.data.model.ProjectUiState
import local.codex.remote.data.model.SessionHistory
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.data.remote.ConnectionState
import local.codex.remote.data.remote.ControlEvent
import local.codex.remote.data.remote.JsonSnapshot
import local.codex.remote.data.remote.RemoteRepository
import local.codex.remote.data.remote.SynchronizationState
import local.codex.remote.ui.components.compactPreview
import org.json.JSONObject

class HomeViewModel(private val repository: RemoteRepository) : ViewModel() {
    private val mutableState = MutableStateFlow(HomeUiState(repository.connection.value, repository.synchronization.value.copy(sequence = 0)))
    val uiState = mutableState.asStateFlow()

    private var sidebar: DesktopSidebar? = null
    private var catalogSnapshot: JsonSnapshot? = null
    private var archiveCursor = ""
    private val sessionTitles = mutableMapOf<String, String>()

    internal fun rememberTitle(threadId: String, title: String) {
        if (isUntitled(title)) return
        val previous = sessionTitles.put(threadId, title)
        if (previous == title) return
        mutableState.update { state ->
            state.copy(threads = state.threads.map {
                if (it.id == threadId && (isUntitled(it.title) || it.title == previous)) it.copy(title = title) else it
            })
        }
    }

    private var fetchedArchive: List<ThreadUiState>? = null
    private var archiveJob: Job? = null
    private var refreshJob: Job? = null
    private var prefetchJob: Job? = null
    private val prefetchQueue = linkedMapOf<String, ThreadUiState>()
    private var prefetchVisible = false
    private val prefetchedAt = linkedMapOf<String, Long>()
    private var peerGeneration = repository.peerScope().generation

    private val outputPreviews = HomeOutputPreviews()

    private fun showPreview(threadId: String, preview: String) {
        mutableState.update { state ->
            state.copy(threads = state.threads.map {
                if (it.id == threadId && it.preview != preview) it.copy(preview = preview) else it
            })
        }
    }

    init {
        viewModelScope.launch {
            val synchronization = repository.synchronization.map { it.copy(sequence = 0) }.distinctUntilChanged()
            combine(repository.connection, synchronization, repository.capabilities, repository.accountChanges) { connection, sync, capabilities, _ ->
                Triple(connection, sync, capabilities.methods)
            }.collect { (connection, sync, methods) ->
                if (connection.profileId != repository.connection.value.profileId) return@collect
                val old = uiState.value
                updateConnection(connection, sync, methods)
                if (!sync.ready || old.synchronization.epoch != sync.epoch) stopPrefetch()
                if (sync.ready && (!old.synchronization.ready || old.synchronization.epoch != sync.epoch ||
                    old.methods != methods || old.connection.lanMode != connection.lanMode ||
                    old.connection.fallbackActive != connection.fallbackActive)) scheduleSilentPrefetch()
            }
        }
        viewModelScope.launch {
            repository.catalog.collectLatest { catalog ->
                val owner = repository.peerScope()
                val connection = repository.connection.value
                val sync = repository.synchronization.value.copy(sequence = 0)
                if (peerGeneration != owner.generation || shouldResetHomeDesktop(uiState.value, connection, sync)) {
                    updateConnection(connection, sync, repository.capabilities.value.methods)
                }
                val existingSidebar = sidebar.takeIf { catalog.snapshot == catalogSnapshot }
                val savedArchive = fetchedArchive
                val (parsed, normalized) = withContext(Dispatchers.Default) {
                    val current = existingSidebar ?: catalog.snapshot?.toJson()?.let { snapshot ->
                        runCatching { DesktopSidebar.parse(snapshot) }.getOrNull()
                    }
                    current to normalize(current, catalog.threads.map { it.toJson() }, catalog.archivedThreads.map { it.toJson() },
                        catalog.projects.map { it.toJson() }, emptyList(), savedArchive, catalog.threadStatuses,
                        catalog.attention, catalog.verified)
                }
                if (owner != repository.peerScope() || catalog !== repository.catalog.value) return@collectLatest
                sidebar = parsed
                catalogSnapshot = catalog.snapshot
                mutableState.update { state ->
                    val counts = state.pending.groupingBy { it.threadId }.eachCount()
                    val active = normalized.active.map { original ->
                        val title = sessionTitles[original.id]
                        val row = if (title != null && isUntitled(original.title)) original.copy(title = title) else original
                        val preview = outputPreviews.preview(row)
                        val count = counts[row.id] ?: 0
                        if (preview == row.preview && count == row.pendingCount) row
                        else row.copy(preview = preview, pendingCount = count)
                    }
                    state.copy(threads = active, archivedThreads = fetchedArchive ?: normalized.archived,
                        desktopFolders = normalized.folders, projects = normalized.projects,
                        loading = catalog.loading, verifiedCatalog = catalog.verified, warning = parsed?.warning().orEmpty(),
                        catalogError = catalog.error.orEmpty(), catalogLimited = catalog.limited, lastVerifiedAt = catalog.lastVerifiedAt)
                }
                scheduleSilentPrefetch()
            }
        }
        viewModelScope.launch {
            repository.unreadResults.collect { results ->
                mutableState.update { state ->
                    if (state.connection.profileId == results.profileId) state.copy(unreadResultIds = results.turns.keys)
                    else state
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
                if (event.origin != null && event.origin != repository.peerScope()) return@collect
                if (peerGeneration != repository.peerScope().generation) return@collect
                if (uiState.value.connection.profileId != repository.connection.value.profileId ||
                    event.epoch.isNotEmpty() && event.epoch != repository.synchronization.value.epoch) return@collect
                outputPreviews.observe(event)?.let { (threadId, preview) -> showPreview(threadId, preview) }
                if (event is ControlEvent && (event.method == "thread/archived" || event.method == "thread/unarchived")) {
                    val params = event.params()
                    applyArchiveEvent(Json.string(params, "threadId"), params.optJSONObject("thread"), event.method == "thread/archived")
                }
            }
        }
    }

    private fun updateConnection(connection: ConnectionState, sync: SynchronizationState, methods: Set<String>) {
        val old = uiState.value
        val generation = repository.peerScope().generation
        if (peerGeneration != generation || shouldResetHomeDesktop(old, connection, sync)) {
            peerGeneration = generation
            sidebar = null
            catalogSnapshot = null
            fetchedArchive = null
            outputPreviews.clear()
            sessionTitles.clear()
            archiveCursor = ""
            archiveJob?.cancel()
            refreshJob?.cancel()
            prefetchJob?.cancel()
            archiveJob = null
            refreshJob = null
            prefetchJob = null
            prefetchQueue.clear()
            prefetchedAt.clear()
            val unread = repository.unreadResults.value.takeIf { it.profileId == connection.profileId }
            mutableState.value = HomeUiState(connection, sync, methods, destination = old.destination,
                unreadResultIds = unread?.turns?.keys.orEmpty())
        } else mutableState.update { it.copy(connection = connection, synchronization = sync, methods = methods) }
    }

    fun selectFilter(filter: HomeFilter) {
        mutableState.update { it.copy(filter = filter, selectedProject = "", drawerOpen = false) }
        scheduleSilentPrefetch()
        if (filter == HomeFilter.ARCHIVED && fetchedArchive == null) loadArchive()
        if (filter == HomeFilter.RUNNING) refreshCatalog()
    }

    fun selectProject(id: String, filter: HomeFilter = HomeFilter.ALL) {
        val scope = if (filter == HomeFilter.RUNNING || filter == HomeFilter.UNREAD) filter else HomeFilter.ALL
        mutableState.update { it.copy(selectedProject = id, filter = scope, drawerOpen = false) }
        scheduleSilentPrefetch()
    }

    fun showDrawer(open: Boolean) { mutableState.update { it.copy(drawerOpen = open) } }

    fun navigate(destination: HomeDestination) {
        mutableState.update { it.copy(destination = destination, drawerOpen = false) }
    }

    fun editQuery(query: String) { mutableState.update { it.copy(query = query) } }


    fun setPrefetchVisible(visible: Boolean) {
        prefetchVisible = visible
        if (visible) scheduleSilentPrefetch() else stopPrefetch()
    }

    private fun stopPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
        prefetchQueue.clear()
    }

    private fun scheduleSilentPrefetch() {
        if (!prefetchVisible || !readyFor("thread/items/list")) return
        val scope = repository.peerScope()
        val epoch = scope.epoch
        prefetchQueue.clear()
        for (row in warmupCandidates(uiState.value)) {
            if (prefetchedAt[row.id] != row.updatedAt) prefetchQueue[row.id] = row
        }
        if (prefetchQueue.isEmpty() || prefetchJob?.isActive == true) return
        prefetchJob = viewModelScope.launch {
            delay(350L)
            while (prefetchQueue.isNotEmpty()) {
                if (scope != repository.peerScope() || !isCurrentDesktop(scope.profileId, epoch) ||
                    !repository.synchronization.value.ready) return@launch
                val thread = prefetchQueue.entries.first().value
                prefetchQueue.remove(thread.id)
                if (prefetchedAt[thread.id] == thread.updatedAt) continue
                try {
                    if (repository.getMemoryThreadCache(scope, thread.id) != null) continue
                    val storage = repository.accountCache
                    val key = "chat-${thread.id}"
                    val (disk, modified) = if (storage == null) null to -1L else
                        suspendCancellableCoroutine<Pair<CachedThreadHistory?, Long>> { continuation ->
                            storage.readForPrefetch(key, CachedThreadHistory::fromDisk) { entry, stamp ->
                                if (continuation.isActive) continuation.resume(entry to stamp)
                            }
                        }
                    // Never replace a previously opened thread with a partial background read.
                    if (scope != repository.peerScope()) return@launch
                    if (repository.getMemoryThreadCache(scope, thread.id) != null) continue
                    if (disk != null) {
                        repository.putMemoryThreadCache(scope, thread.id, disk)
                        markPrefetched(thread)
                        continue
                    }
                    val methods = repository.capabilities.value.methods
                    val record = withContext(Dispatchers.Default) {
                        val timeline = Timeline()
                        val history = SessionHistory(thread.id, timeline, methods::contains) { method, args ->
                            repository.readForPeer(scope, method, args)
                        }
                        // Persist the first batch with its cursor. Only the opened chat fills older pages.
                        history.refresh()
                        val snapshot = timeline.conversationSnapshot()
                        CachedThreadHistory(history.checkpoint(snapshot)
                            .put("version", 1).put("threadId", thread.id).put("title", thread.title)
                            .put("seenEpoch", epoch).put("seenSequence", 0)
                            .put("catalogUpdatedAt", thread.updatedAt), snapshot)
                    }
                    if (scope != repository.peerScope() || !isCurrentDesktop(scope.profileId, epoch) ||
                        !repository.synchronization.value.ready) return@launch
                    if (record.snapshot.retainedCharacters() > 0 && repository.getMemoryThreadCache(scope, thread.id) == null) {
                        repository.putMemoryThreadCache(scope, thread.id, record)
                        storage?.writePrefetchedChat(key, modified, record::diskRecord)
                    }
                    markPrefetched(thread)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Opening the conversation can retry a failed background download.
                }
                delay(150L)
            }
        }
    }

    private fun markPrefetched(thread: ThreadUiState) {
        prefetchedAt[thread.id] = thread.updatedAt
        if (prefetchedAt.size > 64) prefetchedAt.remove(prefetchedAt.keys.first())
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
                val base = sidebar
                val catalog = repository.catalog.value
                val response = withTimeout(32_000L) {
                    repository.call(DesktopSidebar.GET, base?.let { Json.of("revision", it.revision()) } ?: JSONObject())
                }
                if (!isCurrentDesktop(profile, epoch)) return@launch
                if (catalog !== repository.catalog.value || sidebar !== base) return@launch
                val initialPending = uiState.value.pending
                val archive = fetchedArchive
                val (current, normalized) = withContext(Dispatchers.Default) {
                    val parsed = DesktopSidebar.apply(base, response)
                    parsed to normalize(parsed, catalog.threads.map { it.toJson() }, catalog.archivedThreads.map { it.toJson() },
                        catalog.projects.map { it.toJson() }, initialPending, archive, catalog.threadStatuses, catalog.attention)
                }
                if (!isCurrentDesktop(profile, epoch) || catalog !== repository.catalog.value) return@launch
                sidebar = current
                mutableState.update { state ->
                    val counts = state.pending.groupingBy { it.threadId }.eachCount()
                    state.copy(threads = normalized.active.map { it.copy(preview = outputPreviews.preview(it),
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
    threadStatuses: Map<String, String> = emptyMap(),
    attention: Map<String, ThreadAttention> = emptyMap(), verifiedSidebar: Boolean = true,
): NormalizedHomeCatalog {
    val projectLabels = LinkedHashMap<String, String>()
    val projectRoots = HashMap<String, List<String>>()
    sidebar?.projects()?.let(projectLabels::putAll)
    nativeProjects.forEach { project ->
        val id = Json.string(project, "id")
        if (id.isNotEmpty()) {
            projectLabels[id] = Json.string(project, "name").ifEmpty { projectLabels[id] ?: "项目" }
            projectRoots[id] = Json.rows(project.optJSONArray("roots")).mapNotNull { root ->
                Json.string(root, "path").takeIf { it.isNotBlank() }
            }.distinct()
        }
    }
    val pendingCount = pending.groupingBy { it.threadId }.eachCount()
    val fallbacks = active.mapNotNull { fromNative(it, projectLabels, archived = false) }.associateBy { it.id }
    val pins = sidebar?.roots()?.filterIsInstance<DesktopSidebar.Folder>()?.firstOrNull { it.key() == "pinned" }
        ?.children()?.filterIsInstance<DesktopSidebar.Thread>()?.map { it.threadId() }?.toSet().orEmpty()
    val desktopRows = sidebar?.recent().orEmpty().map { native ->
        val metadata = fallbacks[native.threadId()]
        val projectId = native.projectId().ifEmpty { metadata?.projectId.orEmpty() }
        ThreadUiState(native.threadId(), native.label().takeUnless(::isUntitled) ?: (metadata?.title ?: "未命名会话"), projectId,
            projectLabels[projectId].orEmpty(), metadata?.workingDirectory.orEmpty(),
            native.status().ifEmpty { metadata?.status.orEmpty() }, native.updatedAt().takeIf { it > 0 } ?: metadata?.updatedAt ?: 0,
            native.threadId() in pins, preview = metadata?.preview.orEmpty(),
            attention = when {
                !verifiedSidebar -> ThreadAttention.NONE
                native.status().isEmpty() -> metadata?.attention ?: ThreadAttention.NONE
                else -> native.attention()
            })
    }
    val desktopIds = desktopRows.mapTo(HashSet()) { it.id }
    val archiveRows = fetchedArchive ?: archived.mapNotNull { fromNative(it, projectLabels, archived = true) }
    val archivedIds = archiveRows.mapTo(HashSet()) { it.id }
    val rows = (fallbacks.values.filterNot { it.id in desktopIds } + desktopRows).filterNot { it.id in archivedIds }
    val counts = rows.groupingBy { it.projectId }.eachCount()
    val projects = projectLabels.map { (id, label) -> ProjectUiState(id, label, counts[id] ?: 0, projectRoots[id].orEmpty()) }
    return NormalizedHomeCatalog(rows.map {
        val live = threadStatuses[it.id]
        it.copy(status = live ?: it.status, pendingCount = pendingCount[it.id] ?: 0,
            attention = if (live == null) it.attention else attention[it.id] ?: ThreadAttention.NONE)
    }, archiveRows, projects,
        sidebar?.roots().orEmpty(), pending)
}

private fun fromNative(thread: JSONObject, labels: Map<String, String>, archived: Boolean): ThreadUiState? {
    val id = Json.string(thread, "id").ifEmpty { return null }
    val projectId = Json.string(thread, "projectId")
    val status = Json.string(thread.optJSONObject("status"), "type")
    val title = conversationTitle("未命名会话", Json.string(thread, "name"), Json.string(thread, "preview"))
    val rawUpdatedAt = thread.optLong("recencyAt", thread.optLong("updatedAt", thread.optLong("createdAt"))).coerceAtLeast(0)
    val updatedAt = if (rawUpdatedAt < 100_000_000_000L) rawUpdatedAt * 1000 else rawUpdatedAt
    return ThreadUiState(id, title, projectId, labels[projectId].orEmpty(), Json.string(thread, "cwd"), status, updatedAt,
        pinned = thread.optBoolean("pinned"), archived = archived,
        attention = if (archived) ThreadAttention.NONE else ThreadAttention.from(thread.optJSONObject("status")),
        preview = previewLine(Json.string(thread, "lastMessagePreview").ifBlank { Json.string(thread, "preview") }))
}


private val previewWhitespace = Regex("\\s+")
internal fun previewLine(value: String): String = compactPreview(value.take(1_000).trim()).replace(previewWhitespace, " ").take(160)
