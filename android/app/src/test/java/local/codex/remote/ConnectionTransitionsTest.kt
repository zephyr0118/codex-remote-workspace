package local.codex.remote

import local.codex.remote.RemoteLink.State
import local.codex.remote.WorkspaceConnection.RefreshAction
import local.codex.remote.WorkspaceConnection.SyncPhase
import local.codex.remote.data.model.AttachmentUiState
import local.codex.remote.data.model.ComposerUiState
import local.codex.remote.data.model.UploadProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionTransitionsTest {
    @Test fun manualRefreshRetriesFailedSyncWithoutRestartingAnActiveRequest() {
        assertEquals(RefreshAction.SYNCHRONIZE, SyncPhase.RETRY_WAIT.refreshAction(State.ONLINE))
        assertEquals(RefreshAction.SYNCHRONIZE, SyncPhase.IDLE.refreshAction(State.ONLINE))
        assertEquals(RefreshAction.WAIT, SyncPhase.RUNNING.refreshAction(State.ONLINE))
        assertEquals(RefreshAction.RELOAD, SyncPhase.READY.refreshAction(State.ONLINE))
        assertEquals(RefreshAction.WAIT, SyncPhase.IDLE.refreshAction(State.CONNECTING))
        assertEquals(RefreshAction.RECONNECT, SyncPhase.RETRY_WAIT.refreshAction(State.PEER_OFFLINE))
    }

    @Test fun delayedRetryCannotAdvanceTheCursorPastMissingEvents() {
        assertTrue(SyncPhase.RUNNING.buffersEvents())
        assertTrue(SyncPhase.RETRY_WAIT.buffersEvents())
        assertFalse(SyncPhase.READY.buffersEvents())
    }

    @Test fun cachedChatsBlockSwitchingOnlyDuringAnActiveTransfer() {
        val idle = ComposerUiState(text = "草稿")
        val saved = idle.copy(attachments = listOf(AttachmentUiState("a", "a.txt", 1L, false)))
        assertFalse(blocksPeerChange(emptySequence()))
        assertFalse(blocksPeerChange(sequenceOf(idle, saved)))
        assertTrue(blocksPeerChange(sequenceOf(idle, saved.copy(preparing = true))))
        assertTrue(blocksPeerChange(sequenceOf(idle, saved.copy(upload = UploadProgress(1L, 2L)))))
        assertTrue(blocksPeerChange(sequenceOf(idle.copy(sending = true), saved)))
    }
}
