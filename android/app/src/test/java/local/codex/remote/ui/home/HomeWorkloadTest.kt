package local.codex.remote.ui.home

import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.data.remote.ConnectionState
import local.codex.remote.data.remote.SynchronizationState
import org.junit.Assert.*
import org.junit.Test

class HomeWorkloadTest {
    private val state = HomeUiState(ConnectionState(lanMode = true), SynchronizationState(ready = true),
        threads = List(10_000) { i -> ThreadUiState("t$i", "同名", "p" + i % 2, updatedAt = i.toLong(),
            workingDirectory = "D:\\Work\\repo-$i", preview = "检查第" + i + "轮") },
        unreadResultIds = setOf("t5"))

    @Test fun boundsRespectSelectedScope() {
        assertEquals(listOf("t5", "t9999", "t9998", "t9997"), warmupCandidates(state).map { it.id })
        val fallback = state.copy(connection = state.connection.copy(fallbackActive = true))
        assertEquals(listOf("t9998", "t9996"), warmupCandidates(fallback.copy(selectedProject = "p0")).map { it.id })
        assertTrue(warmupCandidates(state.copy(filter = HomeFilter.ARCHIVED)).isEmpty())
        assertTrue(warmupCandidates(state.copy(synchronization = SynchronizationState())).isEmpty())
        assertEquals(listOf("t5"), warmupCandidates(state.copy(filter = HomeFilter.UNREAD)).map { it.id })
        val running = state.threads.last().copy(status = "active")
        assertTrue(warmupCandidates(state.copy(threads = listOf(running))).isEmpty())
    }

    @Test fun switchUsesOnlyCurrentCatalogAndKeepsOrderWithinGroups() {
        val recent = listOf("missing", "t2", "t9", "t1")
        assertEquals(listOf("t9", "t1", "t5", "t0"),
            switchTargets(state, "t2", recent, "").take(4).map { it.id })
        assertEquals("t8181", switchTargets(state, "t2", recent, "WORK/repo-8181").single().id)
        assertEquals("t42", switchTargets(state, "t2", recent, "第42轮").single().id)
        assertTrue(switchTargets(state, "t42", recent, "第42轮").isEmpty())
    }
}
