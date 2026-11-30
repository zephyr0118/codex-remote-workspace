package local.codex.remote

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

internal object TemporaryFiles {
    private val started = AtomicBoolean()
    private const val day = 86_400_000L

    fun cleanAtStartup(cache: File, now: Long = System.currentTimeMillis()) {
        if (!started.compareAndSet(false, true)) return
        expiredUploads(cache, emptySet(), now)
        expiredExports(File(cache, "session_exports"), now)
    }

    fun expiredUploads(cache: File, keep: Set<File>, now: Long = System.currentTimeMillis()) {
        expire(cache, now - day) { it !in keep && it.name.startsWith("codex-upload-") && it.extension == "part" }
    }

    fun expiredExports(folder: File, now: Long = System.currentTimeMillis()) {
        expire(folder, now - 2 * day) { it.name.startsWith("Codex-") && it.extension == "md" }
    }

    private fun expire(folder: File, before: Long, eligible: (File) -> Boolean) {
        folder.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < before && eligible(file)) file.delete()
        }
    }
}
