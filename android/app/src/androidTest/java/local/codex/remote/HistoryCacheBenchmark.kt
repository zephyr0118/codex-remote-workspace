package local.codex.remote

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import local.codex.remote.data.model.CachedThreadHistory
import local.codex.remote.data.remote.RemoteRepository
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class HistoryCacheBenchmark {
    @Test fun warmLongHistorySaveAndRestore() {
        val runner = InstrumentationRegistry.getInstrumentation()
        assumeTrue(Build.HARDWARE == "ranchu" &&
            InstrumentationRegistry.getArguments().getString("historyCacheBenchmark") == "true")
        val context = runner.targetContext
        val prefsName = "qa-history-cache-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int) = super.getSharedPreferences(prefsName, mode)
        }
        val timeline = Timeline()
        val body = "正文包含中文、空格、引号 \"quoted\" 和 Markdown。\n".repeat(12)
        val entries = (5_000 downTo 1).map { index ->
            Json.of("turnId", "turn-$index", "completedAtMs", index.toLong(),
                "item", Json.of("id", "reply-$index", "type", "agentMessage", "text", "$index $body"))
        }
        timeline.mergeEntries(entries, "", timeline.revision())
        val saves = mutableListOf<Long>()
        val reads = mutableListOf<Long>()
        val warmup = 10
        val samples = 40
        var outcome: Result<Unit>? = null
        try {
            runner.runOnMainSync {
                outcome = runCatching {
                    val repository = RemoteRepository(isolated)
                    val scope = repository.peerScope()
                    val threadId = "cache-benchmark"
                    repeat(warmup + samples) { iteration ->
                        val started = SystemClock.elapsedRealtimeNanos()
                        val record = CachedThreadHistory(Json.of("version", 1, "threadId", threadId), timeline.snapshot())
                        repository.putMemoryThreadCache(scope, threadId, record)
                        val saved = SystemClock.elapsedRealtimeNanos()
                        val restored = Timeline()
                        val cached = checkNotNull(repository.getMemoryThreadCache(scope, threadId))
                        assertEquals(threadId, cached.header().optString("threadId"))
                        restored.restore(cached.snapshot)
                        val rows = restored.view().rows()
                        val read = SystemClock.elapsedRealtimeNanos()
                        assertEquals(200, rows.size)
                        assertEquals("reply-4801", rows.first().id())
                        assertEquals("reply-5000", rows.last().id())
                        if (iteration >= warmup) {
                            saves.add(saved - started)
                            reads.add(read - saved)
                        }
                    }
                }
            }
            checkNotNull(outcome).getOrThrow()
            Log.i("HistoryCacheBench", "save-ns=${saves.joinToString(",")}")
            Log.i("HistoryCacheBench", "restore-ns=${reads.joinToString(",")}")
        } finally {
            context.deleteSharedPreferences(prefsName)
        }
    }
}
