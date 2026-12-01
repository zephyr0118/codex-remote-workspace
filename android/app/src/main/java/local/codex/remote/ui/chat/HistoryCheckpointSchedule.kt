package local.codex.remote.ui.chat

internal enum class HistoryChange(val waitMs: Long) {
    STREAM(3_000),
    CONTENT(950),
    TURN_END(250),
}

/** All state is owned by the chat's main-thread reducer. */
internal class HistoryCheckpointSchedule {
    private var revision = 0L
    private var pending: Long? = null
    private var writing: Long? = null
    private var failures = 0
    private var retryNotBefore = 0L

    val nextDeadline: Long?
        get() = if (writing == null && failures <= 2) pending?.coerceAtLeast(retryNotBefore) else null

    fun changed(change: HistoryChange, now: Long) {
        revision++
        val due = now + change.waitMs
        pending = minOf(pending ?: due, due)
    }

    fun beginWrite(now: Long, force: Boolean = false): Long? {
        if (pending == null || (!force && nextDeadline?.let { now >= it } != true)) return null
        // Lifecycle flushes enqueue after the previous write on EncryptedCache's serial executor.
        // Capturing here keeps the final snapshot ahead of any later session's writes.
        pending = null
        writing = revision
        return revision
    }

    fun complete(writtenRevision: Long, saved: Boolean, now: Long): Boolean {
        if (writtenRevision != writing) return false
        writing = null
        if (saved) {
            failures = 0
            retryNotBefore = 0
        } else {
            failures++
            pending = minOf(pending ?: now, now)
            retryNotBefore = now + 1_500L * failures
        }
        return true
    }

    fun reset() {
        writing = null
        pending = null
        failures = 0
        retryNotBefore = 0
    }
}
