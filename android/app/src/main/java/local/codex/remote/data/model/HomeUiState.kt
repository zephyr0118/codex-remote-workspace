package local.codex.remote.data.model

import local.codex.remote.DesktopSidebar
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
) {
    val running: Boolean get() = Timeline.isRunningStatus(status)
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
    fun hasUnreadResult(thread: ThreadUiState): Boolean = !thread.running && thread.id in unreadResultIds

    val visibleThreads: List<ThreadUiState>
        get() {
            val source = if (filter == HomeFilter.ARCHIVED) archivedThreads else threads
            val term = query.trim()
            if (term.isEmpty() && selectedProject.isEmpty() && filter != HomeFilter.UNREAD && filter != HomeFilter.RUNNING) return source
            return source.filter { thread ->
                (filter != HomeFilter.RUNNING || thread.running) &&
                    (filter != HomeFilter.UNREAD || hasUnreadResult(thread)) &&
                    (selectedProject.isEmpty() || thread.projectId == selectedProject) &&
                    (term.isEmpty() || thread.title.contains(term, ignoreCase = true) ||
                        thread.projectName.contains(term, ignoreCase = true) ||
                        thread.workingDirectory.contains(term, ignoreCase = true))
            }
        }
}
