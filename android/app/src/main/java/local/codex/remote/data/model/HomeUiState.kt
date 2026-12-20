package local.codex.remote.data.model

import local.codex.remote.DesktopSidebar
import local.codex.remote.ThreadAttention
import local.codex.remote.Timeline
import local.codex.remote.data.remote.ConnectionState
import local.codex.remote.data.remote.SynchronizationState

enum class HomeFilter { ALL, UNREAD, RUNNING, DESKTOP, ARCHIVED }

enum class HomeDestination { HOME, PAIRING, SEARCH }

data class ProjectUiState(
    val id: String,
    val title: String,
    val threadCount: Int,
    val roots: List<String> = emptyList(),
) {
    fun matches(query: String): Boolean = title.contains(query, ignoreCase = true) || matchingRoot(query) != null

    fun matchingRoot(query: String): String? {
        val path = query.replace('\\', '/')
        return roots.firstOrNull { it.replace('\\', '/').contains(path, ignoreCase = true) }
    }
}

data class ThreadUiState(
    val id: String,
    val title: String,
    val projectId: String = "",
    val projectName: String = "",
    val workingDirectory: String = "",
    val status: String = "",
    val updatedAt: Long = 0,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val pendingCount: Int = 0,
    val preview: String = "",
    val attention: ThreadAttention = ThreadAttention.NONE,
) {
    val running: Boolean get() = Timeline.isRunningStatus(status)
}

// A status-only hint can navigate to its thread, never authorize a response.
data class WaitingItem(val threadId: String, val question: Boolean, val request: PendingRequestUiState? = null) {
    val label: String get() = if (question) "待回答" else "待审批"
    val hint: String get() = when {
        request == null -> "电脑正在等待处理，暂未同步请求详情"
        question -> request.questions.firstOrNull()?.question.orEmpty().ifBlank { "需要你的回答" }
        else -> request.reason.ifBlank {
            when (request.kind) {
                PendingRequestKind.FILE_CHANGES -> "请求修改文件"
                PendingRequestKind.PERMISSIONS -> "请求访问权限"
                else -> "请求执行命令"
            }
        }
    }
}

data class HomeUiState(
    val connection: ConnectionState,
    val synchronization: SynchronizationState,
    val methods: Set<String> = emptySet(),
    val filter: HomeFilter = HomeFilter.ALL,
    val destination: HomeDestination = HomeDestination.HOME,
    val drawerOpen: Boolean = false,
    val query: String = "",
    val selectedProject: String = "",
    val projects: List<ProjectUiState> = emptyList(),
    val threads: List<ThreadUiState> = emptyList(),
    val archivedThreads: List<ThreadUiState> = emptyList(),
    val desktopFolders: List<DesktopSidebar.Node> = emptyList(),
    val pending: List<PendingRequestUiState> = emptyList(),
    val unreadResultIds: Set<String> = emptySet(),
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val loadingArchive: Boolean = false,
    val hasOlderArchive: Boolean = false,
    val verifiedCatalog: Boolean = false,
    val warning: String = "",
    val catalogError: String = "",
    val catalogLimited: Boolean = false,
    val lastVerifiedAt: Long = 0L,
    val actionError: String = "",
) {
    val waiting: List<WaitingItem> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (!synchronization.ready) return@lazy emptyList()
        val requests = pending.map { WaitingItem(it.threadId, it.kind == PendingRequestKind.QUESTION, it) }
        val covered = requests.mapTo(hashSetOf()) { it.threadId to it.question }
        buildList {
            addAll(requests)
            for (thread in threads) {
                if (!thread.running || thread.attention == ThreadAttention.NONE) continue
                if (thread.attention != ThreadAttention.QUESTION && covered.add(thread.id to false))
                    add(WaitingItem(thread.id, false))
                if (thread.attention != ThreadAttention.APPROVAL && covered.add(thread.id to true))
                    add(WaitingItem(thread.id, true))
            }
        }
    }
    private val waitingByThread by lazy(LazyThreadSafetyMode.PUBLICATION) { waiting.groupBy { it.threadId } }
    fun waitingFor(thread: ThreadUiState) = waitingByThread[thread.id].orEmpty()
    fun inProgress(thread: ThreadUiState) = thread.running || waitingFor(thread).isNotEmpty()
    fun hasUnreadResult(thread: ThreadUiState): Boolean = thread.id in unreadResultIds && !inProgress(thread)

    val visibleThreads: List<ThreadUiState>
        get() {
            val source = if (filter == HomeFilter.ARCHIVED) archivedThreads else threads
            val term = query.trim()
            if (term.isEmpty() && selectedProject.isEmpty() && filter != HomeFilter.UNREAD && filter != HomeFilter.RUNNING) return source
            return source.filter { thread ->
                (filter != HomeFilter.RUNNING || inProgress(thread)) &&
                    (filter != HomeFilter.UNREAD || hasUnreadResult(thread)) &&
                    (selectedProject.isEmpty() || thread.projectId == selectedProject) &&
                    (term.isEmpty() || thread.title.contains(term, ignoreCase = true) ||
                        thread.projectName.contains(term, ignoreCase = true) ||
                        thread.workingDirectory.contains(term, ignoreCase = true))
            }
        }
}
