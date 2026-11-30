package local.codex.remote.data.remote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import local.codex.remote.EncryptedCache
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.resume

data class PeerScope(val profileId: String, val epoch: String, val generation: Long)

internal data class OutboundOperation(
    val id: String,
    val epoch: String,
    val lane: String,
    val method: String,
    val digest: String,
    val createdAt: Long,
) {
    fun toJson() = JSONObject().put("id", id).put("epoch", epoch).put("lane", lane)
        .put("method", method).put("digest", digest).put("createdAt", createdAt)

    companion object {
        fun fromJson(row: JSONObject) = OutboundOperation(
            row.getString("id").also { UUID.fromString(it) }, row.getString("epoch"), row.getString("lane"),
            row.getString("method"), row.getString("digest"), row.getLong("createdAt"),
        ).also { require(it.epoch.isNotBlank() && it.lane.isNotBlank() && it.digest.matches(Regex("[0-9a-f]{64}"))) }
    }
}

internal data class OutboundClaim(val record: OutboundOperation, val recovering: Boolean)

class OutcomeUnknown(message: String, val operationId: String) : RemoteException(message, "OUTCOME_UNKNOWN")

/** A partition contains only operation fingerprints and identifiers. The composer owns the draft content. */
internal class OutboundJournal(private val cache: EncryptedCache) {
    private val record = "outbox-v1"
    private val loaded = CompletableDeferred<Boolean>()
    private val mutex = Mutex()
    private val entries = linkedMapOf<String, OutboundOperation>()
    private val active = mutableSetOf<String>()

    init {
        cache.readConfirmed(record) { value, readable ->
            val parsed = readable && runCatching {
                val rows = value?.getJSONArray("entries") ?: JSONArray()
                require(rows.length() <= 128)
                for (index in 0 until rows.length()) {
                    val operation = OutboundOperation.fromJson(rows.getJSONObject(index))
                    require(entries.put(operation.lane, operation) == null)
                }
            }.isSuccess
            loaded.complete(parsed)
        }
    }

    suspend fun claim(scope: PeerScope, lane: String, method: String, digest: String, suggested: String?): OutboundClaim {
        requireStorage()
        return mutex.withLock {
            val previous = entries[lane]
            if (previous != null) {
                if (previous.id in active) throw OutcomeUnknown("这项操作正在等待电脑确认。", previous.id)
                if (previous.epoch != scope.epoch || previous.method != method || previous.digest != digest) {
                    throw OutcomeUnknown("上一次操作还未确认。请先在原会话中核对，再确认结束等待。", previous.id)
                }
                active.add(previous.id)
                return@withLock OutboundClaim(previous, recovering = true)
            }
            if (entries.size >= 128) throw RemoteException("待确认操作已达上限，请先核对已有操作。", "OUTBOX_FULL")
            val next = OutboundOperation(suggested ?: UUID.randomUUID().toString(), scope.epoch, lane, method, digest, System.currentTimeMillis())
            entries[lane] = next
            if (!persist()) {
                entries.remove(lane)
                throw RemoteException("无法保存发送记录，消息尚未发送。", "OUTBOX_UNAVAILABLE")
            }
            active.add(next.id)
            OutboundClaim(next, recovering = false)
        }
    }

    fun release(operation: OutboundOperation) { active.remove(operation.id) }

    suspend fun unfinishedIn(lane: String): String? {
        requireStorage()
        return mutex.withLock { entries[lane]?.id?.takeUnless(active::contains) }
    }

    suspend fun reconcile(operationId: String): Boolean {
        requireStorage()
        return mutex.withLock {
            val operation = entries.values.firstOrNull { it.id == operationId } ?: return@withLock true
            entries.remove(operation.lane)
            if (persist()) true else {
                entries[operation.lane] = operation
                false
            }
        }
    }

    suspend fun acknowledgeAfterChecking(operationId: String): Boolean = if (operationId in active) false else reconcile(operationId)

    private suspend fun requireStorage() {
        if (!loaded.await()) throw RemoteException("无法读取发送记录，请先核对原会话。", "OUTBOX_UNAVAILABLE")
    }

    private suspend fun persist(): Boolean = withContext(NonCancellable) {
        val snapshot = JSONObject().put("entries", JSONArray(entries.values.map(OutboundOperation::toJson)))
        suspendCancellableCoroutine { continuation ->
            cache.writeConfirmed(record, { snapshot }) { saved -> continuation.resume(saved) }
        }
    }
}

internal fun operationFingerprint(method: String, params: JSONObject): String {
    fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") {
            JSONObject.quote(it) + ":" + canonical(value.opt(it))
        }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.opt(it)) }
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> "null"
    }
    val payload = JSONObject(params.toString()).apply { remove("clientUserMessageId") }
    val bytes = MessageDigest.getInstance("SHA-256").digest("${method}\n${canonical(payload)}".toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { b -> (b.toInt() and 255).toString(16).padStart(2, '0') }
}
