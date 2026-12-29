package local.codex.remote.data.remote

import android.content.Context
import local.codex.remote.ThreadAttention
import local.codex.remote.Timeline
import local.codex.remote.data.local.ResultInbox
import androidx.annotation.MainThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import local.codex.remote.ConnectionConfig
import local.codex.remote.EncryptedCache
import local.codex.remote.RemoteLink
import local.codex.remote.data.model.CachedThreadHistory
import local.codex.remote.data.model.ModelOptionUiState
import org.json.JSONObject
import java.util.Collections

data class ConnectionState(
    val state: RemoteLink.State = RemoteLink.State.UNPAIRED,
    val detail: String = "",
    val endpoint: String? = null,
    val lanMode: Boolean = false,
    val rttMs: Long? = null,
    val routeEndpoint: String? = null,
    val fallbackActive: Boolean = false,
    val profileId: String = "",
    val transitions: List<ConnectionTransition> = emptyList(),
)

data class ConnectionTransition(val timeMs: Long, val state: RemoteLink.State, val fallback: Boolean)

data class SynchronizationState(val epoch: String = "", val sequence: Long = 0, val ready: Boolean = false)

data class RemoteCapabilities(val methods: Set<String> = emptySet(), val features: JsonSnapshot? = null, val sidecar: Boolean = false)

data class OperationReceipt(val operationId: String, val result: JSONObject)

internal val recordedMethods = setOf("remote/permissions/set", "turn/start", "turn/steer", "turn/interrupt", "remote/queue",
    "thread/queue/add", "thread/queue/update", "thread/queue/delete", "thread/queue/reorder", "thread/queue/start",
    "thread/start", "thread/archive", "thread/unarchive", "thread/fork", "thread/revert", "thread/name/set",
    "thread/metadata/update", "thread/section/move", "thread/goal/set", "thread/goal/clear", "thread/compact/start",
    "remote/project/create", "remote/workspace/project/create", "remote/pending/respond", "remote/thread/pin", "review/start")
private val readMethods = setOf("remote/file/open", "remote/file/chunk", "model/list", "thread/list", "thread/read", "thread/turns/list", "thread/items/list", "remote/history/conversation",
    "thread/items/read", "thread/timeline/list", "thread/search", "thread/queue/list", "thread/goal/get", "project/list",
    "project/read", "remote/sidebar/get", "remote/pending/list", "remote/operation/status", "remote/workspace/list",
    "remote/project/files", "remote/project/file/read", "remote/project/git/status", "remote/project/git/diff",
    "remote/image/info", "remote/image/read", "remote/image/chunk", "remote/account/list", "remote/account/switch/status")
internal fun rejectionReason(method: String, sidecar: Boolean, failure: RemoteException?): String {
    val detail = failure?.message.orEmpty()
    return when {
        method == "turn/start" && detail.trim() == "参数无效：effort" ->
            "电脑桥接不识别这个推理档位，消息未发送。请更新电脑桥接并重开 Codex，或先选择其他档位。"
        detail.contains("already has an active writer", ignoreCase = true) ->
            "桌面端正在使用这个会话，消息未发送。请在任务结束后从草稿重试。若仍被占用，请重新打开电脑上的 Codex。"
        sidecar && method == "turn/start" && (failure == null || failure.code == "-32600") ->
            "备用连接未能接入这个会话，消息未发送。请刷新会话，核对桌面进度后从草稿重试。"
        failure?.code in setOf("REQUEST_FAILED", "INVALID_PARAMS", "ACCOUNT_THREAD_UNAVAILABLE") && detail.isNotBlank() ->
            detail.take(300)
        else -> "电脑未接受这项操作，请刷新会话后重试。"
    }
}

private val definiteFailures = setOf("NOT_SENT", "LOCAL_BUSY", "BRIDGE_BUSY", "INVALID_PARAMS", "ACCOUNT_BUSY", "ACCOUNT_CHANGED")
private const val operationStatus = "remote/operation/status"

internal fun acceptsRemoteReply(expected: PeerScope, current: PeerScope, ready: Boolean, recordedWrite: Boolean): Boolean =
    expected == current && (ready || recordedWrite)

data class CatalogState(
    val snapshot: JsonSnapshot? = null,
    val projects: List<JsonSnapshot> = emptyList(),
    val threads: List<JsonSnapshot> = emptyList(),
    val archivedThreads: List<JsonSnapshot> = emptyList(),
    val threadStatuses: Map<String, String> = emptyMap(),
    val verified: Boolean = false,
    val loading: Boolean = false,
    val error: String = "",
    val limited: Boolean = false,
    val lastVerifiedAt: Long = 0L,
    val attention: Map<String, ThreadAttention> = emptyMap(),
)

sealed interface RemoteEvent {
    val method: String
    val epoch: String
    val sequence: Long
    val origin: PeerScope?
}

data class ControlEvent(
    override val method: String,
    override val epoch: String,
    override val sequence: Long,
    private val payload: JsonSnapshot,
    override val origin: PeerScope? = null,
) : RemoteEvent {
    fun params(): JSONObject = payload.toJson()
}

data class DeltaEvent(
    override val method: String,
    override val epoch: String,
    override val sequence: Long,
    val threadId: String,
    val turnId: String,
    val itemId: String,
    val delta: String,
    val summaryIndex: Int,
    override val origin: PeerScope? = null,
) : RemoteEvent

private val deltaMethods = setOf("item/agentMessage/delta", "item/reasoning/summaryTextDelta",
    "item/commandExecution/outputDelta", "item/fileChange/outputDelta", "item/plan/delta")

internal fun remoteEvent(method: String, epoch: String, sequence: Long, params: JSONObject, origin: PeerScope? = null): RemoteEvent {
    fun string(key: String) = (params.opt(key) as? String).orEmpty()
    return if (method in deltaMethods) DeltaEvent(method, epoch, sequence, string("threadId"), string("turnId"),
        string("itemId"), string("delta"), params.optInt("summaryIndex"), origin)
    else ControlEvent(method, epoch, sequence, JsonSnapshot.capture(params), origin)
}

data class RemoteCompletion(val scope: PeerScope, val thread: String, val turn: String, val failed: Boolean, val summary: String)

/** A defensive copy suitable for sharing with independent UI collectors. */
class JsonSnapshot private constructor(private val encoded: String) {
    fun toJson(): JSONObject = JSONObject(encoded)

    override fun equals(other: Any?): Boolean = other is JsonSnapshot && encoded == other.encoded
    override fun hashCode(): Int = encoded.hashCode()
    override fun toString(): String = "JsonSnapshot"

    internal companion object {
        fun capture(value: JSONObject): JsonSnapshot = JsonSnapshot(value.toString())
    }
}

class RemoteRepository internal constructor(private val application: Context) : RemoteLink.Listener {
    val link = RemoteLink(this)

    private val connectionState = MutableStateFlow(ConnectionState())
    val connection: StateFlow<ConnectionState> = connectionState.asStateFlow()

    private val syncState = MutableStateFlow(SynchronizationState())
    val synchronization: StateFlow<SynchronizationState> = syncState.asStateFlow()

    private val available = MutableStateFlow(RemoteCapabilities())
    val capabilities: StateFlow<RemoteCapabilities> = available.asStateFlow()

    private val catalogState = MutableStateFlow(CatalogState())
    val catalog: StateFlow<CatalogState> = catalogState.asStateFlow()

    private val pendingRequests = MutableStateFlow<List<JsonSnapshot>>(emptyList())
    val pending: StateFlow<List<JsonSnapshot>> = pendingRequests.asStateFlow()

    private val acceptedEvents = MutableSharedFlow<RemoteEvent>(extraBufferCapacity = 512)
    val events: SharedFlow<RemoteEvent> = acceptedEvents.asSharedFlow()
    private val eventLoss = MutableStateFlow(0L)
    val eventGaps = eventLoss.asStateFlow()
    private val accountChange = MutableStateFlow(0L)
    val accountChanges = accountChange.asStateFlow()
    private val activeAccountScope = MutableStateFlow<String?>(null)
    val accountScope = activeAccountScope.asStateFlow()
    internal var legacyDraftCache: EncryptedCache? = null
        private set
    internal var accountCache: EncryptedCache? = null
        private set
    private val finishedTurns = MutableStateFlow<List<RemoteCompletion>>(emptyList())
    val completions = finishedTurns.asStateFlow()
    private val resultInbox = ResultInbox(
        application.getSharedPreferences("remote-workspace-result-inbox", Context.MODE_PRIVATE),
    )
    internal val unreadResults = resultInbox.unread
    private val replyExcerpts = linkedMapOf<Pair<String, String>, String>()

    private val published = EventWatermark()
    private var pairing: ConnectionConfig? = null
    private var sessionCoordinator: RemoteLink.Listener? = null
    private var peerGeneration = 0L
    private var outbox: OutboundJournal? = null


    @MainThread
    fun attachSessionCoordinator(observer: RemoteLink.Listener) {
        if (sessionCoordinator === observer) return
        check(sessionCoordinator == null)
        sessionCoordinator = observer
        val current = connectionState.value
        observer.onState(current.state, current.detail)
    }

    @MainThread
    fun connect(config: ConnectionConfig?) {
        if (pairing === config || (config != null && config.samePairing(pairing))) {
            pairing = config
            if (config != null && link.state() == RemoteLink.State.REJECTED) reconnect()
            return
        }
        pairing = config
        peerGeneration++
        clearPeerMemory()
        outbox = null
        accountCache = null
        legacyDraftCache = null
        activeAccountScope.value = null
        connectionState.value = ConnectionState(endpoint = config?.endpoint(), profileId = config?.id().orEmpty())
        resultInbox.select("")
        published.reset()
        syncState.value = SynchronizationState()
        available.value = RemoteCapabilities()
        catalogState.value = CatalogState()
        pendingRequests.value = emptyList()
        finishedTurns.value = emptyList()
        replyExcerpts.clear()
        link.connect(config)
    }

    @MainThread
    fun reconnect() {
        link.forceReconnect()
    }

    override fun onState(state: RemoteLink.State, detail: String) {
        val current = pairing
        if (state != RemoteLink.State.ONLINE) {
            syncState.value = syncState.value.copy(ready = false)
            catalogState.value = catalogState.value.copy(verified = false)
        }
        val linkState = connectionState.value
        val transitions = if (linkState.state == state && linkState.transitions.isNotEmpty()) linkState.transitions
            else (linkState.transitions + ConnectionTransition(System.currentTimeMillis(), state, linkState.fallbackActive)).takeLast(10)
        connectionState.value = linkState.copy(state = state, detail = detail, endpoint = current?.endpoint(),
            profileId = current?.id().orEmpty(), transitions = transitions)
        sessionCoordinator?.onState(state, detail)
    }

    override fun onEvent(event: JSONObject) {
        // The session coordinator reconciles bridge restarts, gaps, and replay before publishing.
        sessionCoordinator?.onEvent(event)
    }

    @MainThread
    override fun onSessionInvalidated() {
        sessionCoordinator?.onSessionInvalidated()
    }

    override fun onRoute(endpoint: String?, lan: Boolean, fallback: Boolean) {
        connectionState.value = connectionState.value.copy(routeEndpoint = endpoint, lanMode = lan, fallbackActive = fallback)
    }

    override fun onRoundTrip(milliseconds: Long) {
        connectionState.value = connectionState.value.copy(rttMs = milliseconds.takeIf { it >= 0 })
    }

    @MainThread
    fun publishSynchronization(epoch: String, sequence: Long, ready: Boolean) {
        val previous = syncState.value
        val currentEpoch = epoch.ifEmpty { previous.epoch }
        val currentSequence = if (previous.epoch == currentEpoch) maxOf(previous.sequence, sequence, 0) else maxOf(sequence, 0)
        published.begin(currentEpoch)
        if (previous.epoch != currentEpoch) {
            finishedTurns.value = emptyList()
            replyExcerpts.clear()
        }
        syncState.value = SynchronizationState(currentEpoch, currentSequence, ready && link.state() == RemoteLink.State.ONLINE)
    }

    @MainThread
    fun publishCapabilities(result: JSONObject) {
        val methods = linkedSetOf<String>()
        result.optJSONArray("methods")?.let { array ->
            for (index in 0 until array.length()) {
                val method = array.opt(index) as? String ?: continue
                if (method.isNotEmpty()) methods.add(method)
            }
        }
        available.value = RemoteCapabilities(Collections.unmodifiableSet(methods), result.optJSONObject("features")?.let { JsonSnapshot.capture(it) },
            sidecar = result.optString("bridgeMode") == "sidecar")
    }

    // WorkspaceConnection publishes a new immutable JSON object only on a directory change.
    private var directorySource: JSONObject? = null
    private var directorySnapshot: JsonSnapshot? = null

    @MainThread
    fun publishCatalog(
        snapshot: JSONObject?,
        projects: Collection<JSONObject>,
        threads: Collection<JSONObject>,
        archivedThreads: Collection<JSONObject>,
        threadStatuses: Map<String, String>,
        attention: Map<String, ThreadAttention>,
        verified: Boolean,
        loading: Boolean,
        error: String,
        limited: Boolean,
    ) {
        if (directorySource !== snapshot) {
            directorySnapshot = snapshot?.let { JsonSnapshot.capture(it) }
            directorySource = snapshot
        }
        val sidebar = directorySnapshot
        val old = catalogState.value
        val verifiedAt = if (verified && syncState.value.ready && (!old.verified || sidebar != old.snapshot))
            System.currentTimeMillis() else old.lastVerifiedAt
        catalogState.value = CatalogState(sidebar, snapshots(projects), snapshots(threads),
            snapshots(archivedThreads), threadStatuses, verified, loading, error, limited,
            verifiedAt, attention)
    }

    @MainThread
    fun publishPending(requests: Collection<JSONObject>) {
        pendingRequests.value = snapshots(requests)
    }

    @MainThread
    fun publishAccountStorage(scope: String?, cache: EncryptedCache?, changed: Boolean,
                              ownerCache: EncryptedCache? = cache, contentScope: String? = scope) {
        legacyDraftCache = ownerCache.takeIf { scope != contentScope }
        accountCache = cache
        if (changed) {
            peerGeneration++
            clearPeerMemory()
            if (activeAccountScope.value == "" && scope == "") resultInbox.clear()
            catalogState.value = CatalogState()
            pendingRequests.value = emptyList()
            finishedTurns.value = emptyList()
            replyExcerpts.clear()
        }
        activeAccountScope.value = scope
        outbox = ownerCache?.let(::OutboundJournal)
        resultInbox.select(if (scope == null) "" else connection.value.profileId, contentScope.orEmpty())
        if (changed) accountChange.value++
    }

    @MainThread
    fun publishEvent(frame: JSONObject) {
        val method = frame.opt("method") as? String ?: return
        val epoch = (frame.opt("epoch") as? String).orEmpty()
        val sequence = frame.optLong("seq")
        if (method.isEmpty() || !published.accept(epoch, sequence)) return
        val current = syncState.value
        if (sequence > current.sequence) syncState.value = current.copy(sequence = sequence)
        val params = frame.optJSONObject("params") ?: JSONObject()
        val origin = peerScope()
        if (method == "turn/started") resultInbox.track(params.optString("threadId"), params.optJSONObject("turn")?.optString("id").orEmpty())
        if (method == "item/completed" || method == "turn/completed") observeCompletion(method, origin, sequence, params)
        if (acceptedEvents.subscriptionCount.value > 0) {
            if (!acceptedEvents.tryEmit(remoteEvent(method, epoch, sequence, params, origin))) eventLoss.value++
        }
    }

    @MainThread
    internal fun observeHistory(scope: PeerScope, thread: String, turn: String, status: String) {
        if (scope != peerScope() || !synchronization.value.ready || turn.isBlank()) return
        if (Timeline.isRunningStatus(status)) resultInbox.track(thread, turn)
        if (!Timeline.terminal(status) || !resultInbox.release(thread, turn)) return
        if (status == "completed" || status == "failed") {
            observeCompletion("turn/completed", scope, 0, JSONObject().put("threadId", thread)
                .put("turn", JSONObject().put("id", turn).put("status", status)))
        }
    }

    internal suspend fun reconcileTracked(scope: PeerScope) {
        if ("thread/turns/list" !in capabilities.value.methods) return
        for ((thread, turn) in resultInbox.tracked()) {
            if (scope != peerScope() || !synchronization.value.ready) return
            val page = try {
                readForPeer(scope, "thread/turns/list", JSONObject().put("threadId", thread).put("limit", 8)
                    .put("itemsView", "notLoaded").put("sortDirection", "desc"))
            } catch (_: RemoteException) { continue }
            val turns = page.optJSONArray("data") ?: continue
            for (i in 0 until turns.length()) {
                val record = turns.optJSONObject(i) ?: continue
                if (record.optString("id") != turn) continue
                observeHistory(scope, thread, turn, Timeline.historyStatus(record))
                break
            }
        }
    }

    private fun observeCompletion(method: String, scope: PeerScope, sequence: Long, params: JSONObject) {
        val thread = params.optString("threadId")
        if (thread.isEmpty() || scope.profileId.isEmpty() || scope.epoch.isEmpty()) return
        if (method == "item/completed") {
            val item = params.optJSONObject("item") ?: return
            val turn = params.optString("turnId")
            if (turn.isEmpty() || item.optString("type") != "agentMessage") return
            replyExcerpts[thread to turn] = item.optString("text").trim().take(80)
            while (replyExcerpts.size > 40) replyExcerpts.remove(replyExcerpts.keys.first())
            return
        }
        val turn = params.optJSONObject("turn") ?: return
        val id = turn.optString("id")
        val status = turn.optString("status")
        if (Timeline.terminal(status)) resultInbox.release(thread, id)
        val excerpt = replyExcerpts.remove(thread to id).orEmpty()
        if (id.isEmpty() || status !in setOf("completed", "failed")) return
        val summary = if (status == "failed") turn.optJSONObject("error")?.optString("message").orEmpty().take(80) else excerpt
        val entry = RemoteCompletion(scope, thread, id, status == "failed", summary)
        if (finishedTurns.value.none { it.scope == scope && it.thread == thread && it.turn == id }) {
            finishedTurns.value = (finishedTurns.value + entry).takeLast(64)
            resultInbox.finish(scope.profileId, thread, id, scope.epoch, sequence)
        }
    }

    @MainThread
    internal fun markResultSeen(profile: String, thread: String, turn: String) {
        resultInbox.markSeen(profile, thread, turn)
    }

    fun peerScope(): PeerScope = PeerScope(connection.value.profileId, synchronization.value.epoch, peerGeneration)
    fun peerName(): String = pairing?.name().orEmpty()

    suspend fun call(method: String, params: JSONObject = JSONObject()): JSONObject = withContext(Dispatchers.Main.immediate) {
        if (method in recordedMethods) recordedCall(method, params).result
        else request(peerScope(), method, JSONObject(params.toString()))
    }

    internal suspend fun readForPeer(scope: PeerScope, method: String, params: JSONObject): JSONObject =
        withContext(Dispatchers.Main.immediate) {
            require(method in readMethods)
            request(scope, method, JSONObject(params.toString()))
        }

    suspend fun recordedCall(method: String, params: JSONObject, suggestedId: String? = null): OperationReceipt =
        withContext(Dispatchers.Main.immediate) {
            val scope = peerScope()
            checkPeer(scope)
            val journal = outbox ?: throw RemoteException("无法保存发送记录。", "OUTBOX_UNAVAILABLE")
            val request = JSONObject(params.toString())
            val lane = operationLane(method, request)
            val claim = journal.claim(scope, lane, method, operationFingerprint(method, request), suggestedId)
            val operation = claim.record
            try {
                if (method == "turn/start" || method == "turn/steer") request.put("clientUserMessageId", operation.id)
                val result = if (claim.recovering) awaitReceipt(scope, operation, request, allowOriginalSend = true)
                    else try {
                        request(scope, method, request, operation.id)
                    } catch (failure: RemoteException) {
                        if (failure.code in definiteFailures) {
                            journal.reconcile(operation.id)
                            throw failure
                        }
                        awaitReceipt(scope, operation, request, allowOriginalSend = true, failure = failure)
                    }
                if (!journal.reconcile(operation.id)) {
                    throw OutcomeUnknown("电脑已接收操作，但手机无法更新回执记录。请先核对原会话。", operation.id)
                }
                OperationReceipt(operation.id, result)
            } catch (failure: RemoteException) {
                if (failure.code == "OPERATION_REJECTED") journal.reconcile(operation.id)
                throw failure
            } finally { journal.release(operation) }
        }

    suspend fun acknowledgeOperation(operationId: String): Boolean = withContext(Dispatchers.Main.immediate) {
        outbox?.acknowledgeAfterChecking(operationId) == true
    }

    suspend fun unfinishedTurn(threadId: String): String? = withContext(Dispatchers.Main.immediate) {
        val current = outbox
        val id = current?.unfinishedIn("turn:$threadId")
        id.takeIf { current === outbox }
    }

    private suspend fun awaitReceipt(scope: PeerScope, operation: OutboundOperation, payload: JSONObject,
        allowOriginalSend: Boolean, failure: RemoteException? = null): JSONObject {
        val unknown = OutcomeUnknown("电脑可能已收到操作。请先核对原会话，或用相同内容重新查询回执。", operation.id)
        if (scope != peerScope()) throw unknown
        if (!synchronization.value.ready) {
            val connected = withTimeoutOrNull(6_000) { synchronization.first { it.ready || peerScope() != scope } }
            if (connected?.ready != true || peerScope() != scope) throw unknown
        }
        if (operationStatus !in capabilities.value.methods) throw unknown
        repeat(4) { attempt ->
            val query = JSONObject().put("operationId", operation.id).put("operationEpoch", operation.epoch)
            val receipt = try { request(scope, operationStatus, query) } catch (_: RemoteException) { throw unknown }
            when (receipt.optString("state")) {
                "accepted" -> return receipt.optJSONObject("receipt") ?: JSONObject().put("reconciled", true)
                "rejected" -> throw RemoteException(rejectionReason(operation.method, capabilities.value.sidecar, failure), "OPERATION_REJECTED")
                "missing" -> if (allowOriginalSend) {
                    return try { request(scope, operation.method, payload, operation.id) }
                    catch (retry: RemoteException) { awaitReceipt(scope, operation, payload, allowOriginalSend = false, failure = retry) }
                } else throw unknown
                "pending" -> if (attempt < 3) delay(450L * (attempt + 1))
                else -> throw unknown
            }
        }
        throw unknown
    }

    private suspend fun request(scope: PeerScope, method: String, params: JSONObject, id: String? = null): JSONObject {
        checkPeer(scope)
        val result = try {
            awaitCancellableReply<JSONObject> { reply ->
                link.request(method, params, id, method in readMethods) { value, error, code -> reply(value, error, code) }
            }
        } catch (error: RemoteException) {
            if (error.code == "-32601" && scope == peerScope()) {
                available.value = available.value.copy(methods = available.value.methods - method)
            }
            throw error
        }
        // An authenticated write receipt is still decisive during a refresh of the same peer.
        if (!acceptsRemoteReply(scope, peerScope(), syncState.value.ready, method in recordedMethods)) {
            throw RemoteException("收到回执前电脑连接已变化。", "RESPONSE_SCOPE_CHANGED")
        }
        return result
    }

    private fun checkPeer(scope: PeerScope) {
        if (scope != peerScope()) throw RemoteException("电脑连接已变化，请重新打开当前页面。", "OPERATION_SCOPE_CHANGED")
        if (!syncState.value.ready) throw RemoteException("电脑尚未连接或正在同步。", "NOT_SENT")
    }

    private fun operationLane(method: String, params: JSONObject): String {
        val thread = params.optString("threadId")
        val request = params.optString("requestId")
        return when {
            request.isNotEmpty() -> "request:$request"
            thread.isNotEmpty() && (method.startsWith("turn/") || method.startsWith("thread/queue/") || method == "remote/queue") -> "turn:$thread"
            thread.isNotEmpty() -> "$method:$thread"
            else -> "$method:${params.optString("projectId")}"
        }
    }

    private fun snapshots(values: Collection<JSONObject>): List<JsonSnapshot> =
        if (values.isEmpty()) emptyList() else Collections.unmodifiableList(values.map { JsonSnapshot.capture(it) })


    private data class CachedModels(val scope: PeerScope, val items: List<ModelOptionUiState>, val savedAtMs: Long)
    private val memoryLock = Any()
    private data class MemoryThreadKey(val scope: PeerScope, val threadId: String)
    private val memoryThreads = LinkedHashMap<MemoryThreadKey, CachedThreadHistory>(24, 0.75f, true)

    private fun clearPeerMemory() {
        synchronized(memoryLock) { memoryThreads.clear() }
        cachedModels = null
        directorySnapshot = null
        directorySource = null
    }
    @Volatile private var cachedModels: CachedModels? = null

    internal fun getMemoryThreadCache(scope: PeerScope, threadId: String): CachedThreadHistory? {
        if (threadId.isEmpty()) return null
        return synchronized(memoryLock) { memoryThreads[MemoryThreadKey(scope, threadId)] }
    }

    @MainThread
    internal fun putMemoryThreadCache(scope: PeerScope, threadId: String, record: CachedThreadHistory) {
        if (threadId.isEmpty() || scope != peerScope()) return
        synchronized(memoryLock) {
            val key = MemoryThreadKey(scope, threadId)
            // An oversized replacement must invalidate the older, now stale memory hit.
            memoryThreads.remove(key)
            if (record.retainedCharacters > 1_200_000) return
            memoryThreads[key] = record
            var retained = memoryThreads.values.sumOf { it.retainedCharacters }
            val oldest = memoryThreads.entries.iterator()
            while (memoryThreads.size > 16 || retained > 4_000_000) {
                retained -= oldest.next().value.retainedCharacters
                oldest.remove()
            }
        }
    }

    fun getCachedModels(scope: PeerScope, maxAgeMs: Long = 600_000L): List<ModelOptionUiState>? {
        val current = cachedModels ?: return null
        if (current.scope != scope) return null
        if (System.currentTimeMillis() - current.savedAtMs > maxAgeMs) return null
        return current.items
    }

    fun putCachedModels(scope: PeerScope, items: List<ModelOptionUiState>) {
        if (items.isEmpty()) return
        cachedModels = CachedModels(scope, items, System.currentTimeMillis())
    }

    companion object {
        @Volatile private var instance: RemoteRepository? = null

        @JvmStatic
        fun get(context: Context): RemoteRepository = instance ?: synchronized(this) {
            instance ?: RemoteRepository(context.applicationContext).also { instance = it }
        }
    }
}
