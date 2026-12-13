package local.codex.remote

import local.codex.remote.data.model.PendingRequestKind
import local.codex.remote.data.model.PendingRequestUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationApprovalTest {
    @Test fun acceptOnlyFileChangesAndNeverAnswerQuestionsFromANotification() {
        for (kind in PendingRequestKind.values()) {
            assertFalse(approvalShortcutAllowed(false, kind, "accept"))
            assertFalse(approvalShortcutAllowed(false, kind, "decline"))
            assertFalse(approvalShortcutAllowed(true, kind, "acceptForSession"))
            assertFalse(approvalShortcutAllowed(true, kind, "cancel"))
            if (kind == PendingRequestKind.FILE_CHANGES) assertTrue(approvalShortcutAllowed(true, kind, "accept"))
            else assertFalse(approvalShortcutAllowed(true, kind, "accept"))
            if (kind == PendingRequestKind.QUESTION) assertFalse(approvalShortcutAllowed(true, kind, "decline"))
            else assertTrue(approvalShortcutAllowed(true, kind, "decline"))
        }
    }

    @Test fun decisionsRequireTheCurrentProfileEpochRequestAndThread() {
        val target = AlertTarget("my-pc", "live-epoch", "chat-one", "approval-id")
        val command = PendingRequestUiState("approval-id", "chat-one", PendingRequestKind.COMMAND,
            "", "fixture", "", "", "", listOf("accept", "decline"), emptyList())
        assertTrue(approvalStillValid(target, "accept", "my-pc", "live-epoch", listOf(command)))
        assertTrue(approvalStillValid(target, "decline", "my-pc", "live-epoch", listOf(command)))
        assertFalse(approvalStillValid(target, "accept", "another-pc", "live-epoch", listOf(command)))
        assertFalse(approvalStillValid(target, "accept", "my-pc", "old-epoch", listOf(command)))
        assertFalse(approvalStillValid(target, "accept", "my-pc", "live-epoch", listOf(command.copy(threadId = "chat-two"))))
        assertFalse(approvalStillValid(target, "cancel", "my-pc", "live-epoch", listOf(command)))
        assertFalse(approvalStillValid(target, "accept", "my-pc", "live-epoch",
            listOf(command.copy(kind = PendingRequestKind.QUESTION))))
    }
}
