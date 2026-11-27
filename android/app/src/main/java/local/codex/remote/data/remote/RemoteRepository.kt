package local.codex.remote.data.remote

import android.content.Context
import androidx.annotation.MainThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import local.codex.remote.ConnectionConfig
import local.codex.remote.RemoteLink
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

data class RemoteCapabilities(val methods: Set<String> = emptySet(), val features: JsonSnapshot? = null)

data class CatalogState(
    val snapshot: JsonSnapshot? = null,
    val projects: List<JsonSnapshot> = emptyList(),
    val threads: List<JsonSnapshot> = emptyList(),
    val archivedThreads: List<JsonSnapshot> = emptyList(),
    val verified: Boolean = false,
    val loading: Boolean = false,
    val error: String = "",
)

sealed interface RemoteEvent {
    val method: String
    val epoch: String
    val sequence: Long
}

data class ControlEvent(
    override val method: String,
    override val epoch: String,
    override val sequence: Long,
    private val payload: JsonSnapshot,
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
) : RemoteEvent

private val deltaMethods = setOf("item/agentMessage/delta", "item/reasoning/summaryTextDelta",
    "item/commandExecution/outputDelta", "item/fileChange/outputDelta", "item/plan/delta")

internal fun remoteEvent(method: String, epoch: String, sequence: Long, params: JSONObject): RemoteEvent {
    fun string(key: String) = (params.opt(key) as? String).orEmpty()
    return if (method in deltaMethods) DeltaEvent(method, epoch, sequence, string("threadId"), string("turnId"),
        string("itemId"), string("delta"), params.optInt("summaryIndex"))
    else ControlEvent(method, epoch, sequence, JsonSnapshot.capture(params))
}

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

class RemoteRepository private constructor(private val application: Context) : RemoteLink.Listener {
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

    // A lagging screen can re-read its transcript when it detects a gap in the sequence.
    private val acceptedEvents = MutableSharedFlow<RemoteEvent>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<RemoteEvent> = acceptedEvents.asSharedFlow()

    private val published = EventWatermark()
    private var pairing: ConnectionConfig? = null
    private var sessionCoordinator: RemoteLink.Listener? = null

    fun loadSavedPairing(): ConnectionConfig? = ConnectionConfig.load(application)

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
        connectionState.value = ConnectionState(endpoint = config?.endpoint(), profileId = config?.id().orEmpty())
        published.reset()
        syncState.value = SynchronizationState()
        available.value = RemoteCapabilities()
        catalogState.value = CatalogState()
        pendingRequests.value = emptyList()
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
        available.value = RemoteCapabilities(Collections.unmodifiableSet(methods), result.optJSONObject("features")?.let { JsonSnapshot.capture(it) })
    }

    @MainThread
    fun publishCatalog(
        snapshot: JSONObject?,
        projects: Collection<JSONObject>,
        threads: Collection<JSONObject>,
        archivedThreads: Collection<JSONObject>,
        verified: Boolean,
        loading: Boolean,
        error: String,
    ) {
        catalogState.value = CatalogState(snapshot?.let { JsonSnapshot.capture(it) }, snapshots(projects), snapshots(threads),
            snapshots(archivedThreads), verified, loading, error)
    }

    @MainThread
    fun publishPending(requests: Collection<JSONObject>) {
        pendingRequests.value = snapshots(requests)
    }

    @MainThread
    fun publishEvent(frame: JSONObject) {
        val method = frame.opt("method") as? String ?: return
        val epoch = (frame.opt("epoch") as? String).orEmpty()
        val sequence = frame.optLong("seq")
        if (method.isEmpty() || !published.accept(epoch, sequence)) return
        val current = syncState.value
        if (sequence > current.sequence) syncState.value = current.copy(sequence = sequence)
        if (acceptedEvents.subscriptionCount.value > 0) {
            acceptedEvents.tryEmit(remoteEvent(method, epoch, sequence, frame.optJSONObject("params") ?: JSONObject()))
        }
    }

    suspend fun call(method: String, params: JSONObject = JSONObject()): JSONObject = withContext(Dispatchers.Main.immediate) {
        if (!syncState.value.ready) throw RemoteException("电脑尚未连接或正在同步。")
        val request = JSONObject(params.toString())
        awaitRemoteReply { reply -> link.call(method, request) { result, error -> reply(result, error) } }
    }

    private fun snapshots(values: Collection<JSONObject>): List<JsonSnapshot> =
        if (values.isEmpty()) emptyList() else Collections.unmodifiableList(values.map { JsonSnapshot.capture(it) })

    companion object {
        @Volatile private var instance: RemoteRepository? = null

        @JvmStatic
        fun get(context: Context): RemoteRepository = instance ?: synchronized(this) {
            instance ?: RemoteRepository(context.applicationContext).also { instance = it }
        }
    }
}
