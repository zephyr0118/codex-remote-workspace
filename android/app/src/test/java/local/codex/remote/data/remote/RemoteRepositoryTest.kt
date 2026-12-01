package local.codex.remote.data.remote

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteRepositoryTest {
    @Test fun confirmedQueueMutationsUseTheSameReceiptPathAsSending() {
        val queueWrites = listOf("thread/queue/add", "thread/queue/update", "thread/queue/delete",
            "thread/queue/reorder", "thread/queue/start")
        assertTrue(queueWrites.all(recordedMethods::contains))
        assertFalse("thread/queue/list" in recordedMethods)
    }

    @Test fun writeReplyCanSettleDuringRefreshOnlyInTheOriginalPeerScope() {
        val scope = PeerScope("desktop-a", "epoch-a", 3)
        assertTrue(acceptsRemoteReply(scope, scope, ready = false, recordedWrite = true))
        assertFalse(acceptsRemoteReply(scope, scope, ready = false, recordedWrite = false))
        assertTrue(acceptsRemoteReply(scope, scope, ready = true, recordedWrite = false))
        assertFalse(acceptsRemoteReply(scope, scope.copy(profileId = "desktop-b"), ready = true, recordedWrite = true))
        assertFalse(acceptsRemoteReply(scope, scope.copy(epoch = "epoch-b"), ready = true, recordedWrite = true))
        assertFalse(acceptsRemoteReply(scope, scope.copy(generation = 4), ready = true, recordedWrite = true))
    }

    @Test fun streamingMethodsRetainAllRoutingFields() {
        val methods = listOf("item/agentMessage/delta", "item/reasoning/summaryTextDelta", "item/commandExecution/outputDelta",
            "item/fileChange/outputDelta", "item/plan/delta")
        val params = JSONObject().put("threadId", "thread").put("turnId", "turn").put("itemId", "item")
            .put("summaryIndex", 2).put("delta", " A\n中 ")
        methods.forEach { method ->
            assertEquals(DeltaEvent(method, "current", 19, "thread", "turn", "item", " A\n中 ", 2),
                remoteEvent(method, "current", 19, params))
        }
    }

    @Test fun repeatingReplayNeverRepublishesAnAcceptedSequence() {
        val watermark = EventWatermark()
        watermark.begin("active-bridge")
        assertTrue(watermark.accept("active-bridge", 8))
        watermark.begin("")
        watermark.begin("active-bridge")
        assertFalse(watermark.accept("active-bridge", 7))
        assertFalse(watermark.accept("active-bridge", 8))
        assertFalse(watermark.accept("old-bridge", 100))
        assertTrue(watermark.accept("active-bridge", 9))
    }

    @Test fun newEpochAndPairingAllowTheirOwnSequences() {
        val watermark = EventWatermark()
        assertTrue(watermark.accept("first-bridge", 50))
        watermark.begin("second-bridge")
        assertTrue(watermark.accept("second-bridge", 1))
        assertFalse(watermark.accept("first-bridge", 51))
        watermark.reset()
        assertTrue(watermark.accept("third-bridge", 1))
        assertTrue(watermark.accept("", 0))
        assertFalse(watermark.accept("third-bridge", 1))
    }

    @Test fun oneDispatchAndOneCompletion() = runBlocking {
        var dispatched = 0
        val result = awaitRemoteReply<String> { complete ->
            dispatched++
            complete("response", null)
            complete("duplicate", null)
        }
        assertEquals("response", result)
        assertEquals(1, dispatched)
    }

    @Test fun cancelledRecipientIgnoresAnAcknowledgedOperation() = runBlocking {
        lateinit var complete: (String?, String?) -> Unit
        var dispatched = 0
        var returned = false
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitRemoteReply<String> { callback ->
                dispatched++
                complete = callback
            }
            returned = true
        }
        job.cancelAndJoin()
        complete("late response", null)
        assertFalse(returned)
        assertEquals(1, dispatched)
    }

    @Test fun aBridgeFailureIsReportedAsAnOperationError() = runBlocking {
        val error = runCatching { awaitRemoteReply<String> { it(null, "桌面拒绝操作") } }.exceptionOrNull()
        assertTrue(error is RemoteException)
        assertEquals("桌面拒绝操作", error?.message)
    }
}
