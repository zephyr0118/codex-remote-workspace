package local.codex.remote.ui.home

import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.ThreadUiState

/** Bound speculative traffic even for very large desktop catalogs. Never scan the archive. */
internal fun warmupCandidates(state: HomeUiState): List<ThreadUiState> {
    if (state.filter == HomeFilter.ARCHIVED || state.filter == HomeFilter.RUNNING ||
        !state.synchronization.ready || state.query.isNotBlank()) return emptyList()
    val limit = if (state.connection.lanMode && !state.connection.fallbackActive) 4 else 2
    val newest = ArrayList<ThreadUiState>(limit + 1)
    val rank = compareByDescending<ThreadUiState> { it.pendingCount > 0 }
        .thenByDescending { state.hasUnreadResult(it) }.thenByDescending { it.updatedAt }
    for (row in state.threads) {
        if (row.archived || row.running || state.selectedProject.isNotEmpty() && row.projectId != state.selectedProject ||
            state.filter == HomeFilter.UNREAD && !state.hasUnreadResult(row)) continue
        if (newest.size == limit && rank.compare(row, newest.last()) >= 0) continue
        val at = newest.indexOfFirst { rank.compare(row, it) < 0 }
        if (at < 0) newest.add(row) else newest.add(at, row)
        if (newest.size > limit) newest.removeAt(limit)
    }
    return newest
}
