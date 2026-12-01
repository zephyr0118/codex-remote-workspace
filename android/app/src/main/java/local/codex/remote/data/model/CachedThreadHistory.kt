package local.codex.remote.data.model

import local.codex.remote.Timeline
import org.json.JSONObject

/** Keeps the bounded message snapshot separate from the small pagination envelope. */
internal class CachedThreadHistory(header: JSONObject, val snapshot: Timeline.Snapshot) {
    private val envelope = header.toString()
    val retainedCharacters: Long get() = envelope.length + snapshot.retainedCharacters()

    fun header(): JSONObject = JSONObject(envelope)

    fun diskRecord(): JSONObject = header().put("history", snapshot.json())

    companion object {
        fun fromDisk(record: JSONObject): CachedThreadHistory? {
            // The decrypted record belongs to this read. Only retain its pagination envelope.
            val history = record.remove("history") as? JSONObject ?: return null
            return CachedThreadHistory(record, Timeline.Snapshot.read(history))
        }
    }
}
