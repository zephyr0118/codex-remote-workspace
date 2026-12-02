package local.codex.remote

import android.content.Context
import android.content.ContextWrapper
import android.util.Base64
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import local.codex.remote.data.model.CachedThreadHistory
import local.codex.remote.data.remote.RemoteRepository
import local.codex.remote.ui.chat.ChatViewModel
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class SessionCacheIsolationTest {
    private val runner = InstrumentationRegistry.getInstrumentation()

    @Test fun closingOldChatAfterDesktopSwitchCannotPopulateNewDesktopCache() = withRepositoryOnMain { repository ->
        val first = pairing(39121, "电脑 A")
        val second = pairing(39122, "电脑 B")
        val thread = UUID.randomUUID().toString()
        repository.connect(first)
        val store = ViewModelStore()
        openWithHistory(store, repository, thread, "A 的历史")

        repository.connect(second)
        val newDesktop = repository.peerScope()
        assertEquals(second.id(), newDesktop.profileId)
        store.clear()

        assertNull("电脑 B 的同一会话 ID 不应看到 A 的历史", repository.getMemoryThreadCache(newDesktop, thread))
        val next = ViewModelStore()
        openWithHistory(next, repository, thread, "B 的历史")
        next.clear()
        val record = repository.getMemoryThreadCache(newDesktop, thread)
        assertNotNull("关闭当前电脑的会话仍应保留缓存", record)
        assertTrue(record!!.diskRecord().toString().contains("B 的历史"))
    }

    @Test fun closingChatAfterAccountChangeCannotPopulateNewAccountCache() = withRepositoryOnMain { repository ->
        repository.connect(pairing(39123, "测试电脑"))
        val thread = UUID.randomUUID().toString()
        val store = ViewModelStore()
        openWithHistory(store, repository, thread, "退出账户的历史")

        repository.publishAccountStorage("account-b-test-scope", null, true)
        val newAccount = repository.peerScope()
        store.clear()

        assertNull("新账户不应看到已经退出的账户历史", repository.getMemoryThreadCache(newAccount, thread))
    }

    @Test fun encryptedDraftsUseBothDesktopAndAccountIdentity() {
        val context = runner.targetContext
        val desktop = pairing(39125, "测试电脑 A")
        val otherDesktop = pairing(39126, "测试电脑 B")
        val first = checkNotNull(EncryptedCache.forAccount(context, desktop, "account-scope-a"))
        val second = checkNotNull(EncryptedCache.forAccount(context, desktop, "account-scope-b"))
        val other = checkNotNull(EncryptedCache.forAccount(context, otherDesktop, "account-scope-a"))
        val reopened = checkNotNull(EncryptedCache.forAccount(context, desktop, "account-scope-a"))
        val key = "composer-${UUID.randomUUID()}"
        try {
            val written = CountDownLatch(1)
            var saved = false
            onMain {
                first.writeConfirmed(key, { Json.of("text", "账号 A 的草稿") }) {
                    saved = it
                    written.countDown()
                }
            }
            assertTrue(written.await(3, TimeUnit.SECONDS))
            assertTrue(saved)
            fun read(cache: EncryptedCache): String? {
                val ready = CountDownLatch(1)
                var text: String? = null
                onMain { cache.read(key) { text = it?.optString("text"); ready.countDown() } }
                assertTrue(ready.await(3, TimeUnit.SECONDS))
                return text
            }
            assertNull(read(second))
            assertNull(read(other))
            assertEquals("账号 A 的草稿", read(reopened))
        } finally {
            onMain { first.clear(); second.clear(); other.clear() }
        }
    }

    @Test fun reopeningCachedChatBeforeBridgeEpochKeepsItsDraftAndHistory() = withRepository { repository ->
        val thread = UUID.randomUUID().toString()
        val store = ViewModelStore()
        val cached = "此电脑先前加载的历史"
        val draft = "尚未发送的草稿"
        val chat = onMain {
            val desktop = pairing(39124, "重连测试电脑")
            repository.connect(desktop)
            val encrypted = checkNotNull(EncryptedCache.forPairing(runner.targetContext, desktop))
            repository.putMemoryThreadCache(repository.peerScope(), thread, CachedThreadHistory(
                Json.of("version", 1, "threadId", thread, "seenEpoch", "prior-bridge"),
                Timeline.Snapshot.read(history(cached)),
            ))
            val factory = ChatViewModel.factory(repository, thread, "重连测试", initialDraft = draft, cache = encrypted)
            ViewModelProvider(store, factory)[ChatViewModel::class.java]
        }
        try {
            runner.waitForIdleSync()
            onMain {
                assertEquals("", repository.synchronization.value.epoch)
                assertEquals(draft, chat.uiState.value.composer.text)
                assertEquals(cached, chat.uiState.value.rows.single().text())
            }
        } finally {
            onMain { store.clear() }
        }
    }

    private fun openWithHistory(store: ViewModelStore, repository: RemoteRepository, thread: String, message: String) {
        val chat = ViewModelProvider(store, ChatViewModel.factory(repository, thread, "缓存测试"))[ChatViewModel::class.java]
        chat.restoreTimeline(history(message))
        assertEquals(message, chat.uiState.value.rows.single().text())
    }

    private fun history(message: String) = Json.of("rows", JSONArray().put(Json.of(
        "id", UUID.randomUUID().toString(), "turn", "test-turn", "type", "agentMessage",
        "text", message, "seen", true, "settled", true,
    )))

    private fun pairing(port: Int, name: String): ConnectionConfig {
        val secret = Base64.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes), Base64.NO_WRAP)
        return ConnectionConfig("ws://127.0.0.1:$port/ws", UUID.randomUUID().toString(), secret, false, "", name)
    }

    private fun withRepositoryOnMain(test: (RemoteRepository) -> Unit) =
        withRepository { repository -> onMain { test(repository) } }

    private fun withRepository(test: (RemoteRepository) -> Unit) {
        val context = runner.targetContext
        val preferences = "qa-session-ownership-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int) = super.getSharedPreferences(preferences, mode)
        }
        try {
            val repository = onMain { RemoteRepository(isolated) }
            try { test(repository) } finally { onMain { repository.connect(null) } }
        } finally {
            context.deleteSharedPreferences(preferences)
        }
    }

    private fun <T> onMain(block: () -> T): T {
        var outcome: Result<T>? = null
        runner.runOnMainSync { outcome = runCatching(block) }
        return checkNotNull(outcome).getOrThrow()
    }
}
