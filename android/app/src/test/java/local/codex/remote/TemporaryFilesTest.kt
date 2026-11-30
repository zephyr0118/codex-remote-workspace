package local.codex.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TemporaryFilesTest {
    @get:Rule val sandbox = TemporaryFolder()

    @Test fun expiryKeepsActiveUploadsAndUserFiles() {
        val time = System.currentTimeMillis()
        val expired = time - 4 * 86_400_000L
        val uploads = sandbox.newFolder("cache")
        val exports = sandbox.newFolder("session_exports")
        fun file(folder: File, name: String, modified: Long) = File(folder, name).apply {
            writeText("fixture")
            check(setLastModified(modified))
        }
        val active = file(uploads, "codex-upload-active.part", expired)
        val orphan = file(uploads, "codex-upload-orphan.part", expired)
        val fresh = file(uploads, "codex-upload-fresh.part", time)
        val oldExport = file(exports, "Codex-finished.md", expired)
        val otherMarkdown = file(exports, "user-file.md", expired)
        TemporaryFiles.expiredUploads(uploads, setOf(active), time)
        TemporaryFiles.expiredExports(exports, time)
        assertTrue(active.exists() && fresh.exists() && otherMarkdown.exists())
        assertFalse(orphan.exists() || oldExport.exists())
    }
}
