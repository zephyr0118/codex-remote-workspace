package local.codex.remote.data.remote

import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

open class RemoteException(message: String, val code: String = "RPC_REJECTED") : Exception(message)

internal suspend fun <T : Any> awaitCancellableReply(dispatch: ((T?, String?, String?) -> Unit) -> Runnable): T =
    suspendCancellableCoroutine { continuation ->
        if (!continuation.isActive) return@suspendCancellableCoroutine
        val completed = AtomicBoolean()
        try {
            val cancel = dispatch { result, error, code ->
                if (completed.compareAndSet(false, true) && continuation.isActive) {
                    if (error == null && result != null) continuation.resume(result)
                    else continuation.resumeWithException(RemoteException(error ?: "电脑没有返回操作结果。", code ?: "RPC_REJECTED"))
                }
            }
            continuation.invokeOnCancellation { cancel.run() }
        } catch (error: RuntimeException) {
            if (completed.compareAndSet(false, true) && continuation.isActive) continuation.resumeWithException(error)
        }
    }

internal suspend fun <T : Any> awaitRemoteReply(dispatch: ((T?, String?) -> Unit) -> Unit): T =
    suspendCancellableCoroutine { continuation ->
        if (!continuation.isActive) return@suspendCancellableCoroutine
        val completed = AtomicBoolean()
        try {
            dispatch { result, error ->
                if (completed.compareAndSet(false, true) && continuation.isActive) {
                    when {
                        error != null -> continuation.resumeWithException(RemoteException(error))
                        result != null -> continuation.resume(result)
                        else -> continuation.resumeWithException(RemoteException("电脑没有返回操作结果。"))
                    }
                }
            }
        } catch (error: RuntimeException) {
            if (completed.compareAndSet(false, true)) continuation.resumeWithException(error)
        }
    }

/** Preserves the accepted-event high watermark when a recreated screen replays the same epoch. */
internal class EventWatermark {
    private var epoch = ""
    private var sequence = 0L

    fun reset() {
        epoch = ""
        sequence = 0
    }

    fun begin(nextEpoch: String) {
        if (nextEpoch.isNotEmpty() && epoch != nextEpoch) {
            epoch = nextEpoch
            sequence = 0
        }
    }

    fun accept(eventEpoch: String, eventSequence: Long): Boolean {
        if (epoch.isEmpty()) begin(eventEpoch)
        if (eventEpoch.isNotEmpty() && epoch != eventEpoch) return false
        if (eventSequence <= 0) return true
        if (eventSequence <= sequence) return false
        sequence = eventSequence
        return true
    }
}
