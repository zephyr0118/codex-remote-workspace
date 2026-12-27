package local.codex.remote

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import local.codex.remote.data.remote.RemoteException
import local.codex.remote.data.remote.RemoteRepository
import org.json.JSONObject
import java.util.UUID
import kotlin.coroutines.resume

internal const val accountListMethod = "remote/account/list"
internal const val accountSwitchMethod = "remote/account/switch"
private const val statusMethod = "remote/account/switch/status"
private const val record = "account-switch-v1"
private val switchRejectedBeforeDispatch = setOf("NOT_SENT", "INVALID_PARAMS", "ACCOUNT_CHANGED", "ACCOUNT_BUSY")

internal fun isUsageLimitError(code: String, message: String = ""): Boolean =
    code.lowercase().filter(Char::isLetterOrDigit) in setOf("usagelimitexceeded", "insufficientquota", "quotaexceeded", "usagelimitreached")
        || message.lowercase().contains("you've hit your usage limit")

internal data class QuotaWindow(val usedPercent: Int?, val windowMinutes: Long?, val resetsAt: Long?,
    val key: String = "", val source: String = "", val sampledAtMs: Long? = null,
    val readAtMs: Long? = null, val historical: Boolean = false) {
    fun expired(nowMs: Long) = resetsAt != null && resetsAt * 1000 <= nowMs
}

internal fun quotaTime(value: Any?): Long? {
    val raw = (value as? Number)?.toLong() ?: return null
    return (if (raw >= 1_000_000_000_000) raw / 1000 else raw).takeIf { it in 1..253_402_300_799L }
}

internal data class DesktopAccount(
    val id: String,
    val label: String,
    val workspace: String,
    val available: Boolean,
    val quotaStatus: String,
    val usageAllowed: Boolean?,
    val windows: List<QuotaWindow>,
    val reason: String = "",
    val viaCockpit: Boolean = false,
    val syncing: Boolean = false,
    val issue: String = "",
)

private fun elapsedNanos(): Long = try {
    android.os.SystemClock.elapsedRealtimeNanos()
} catch (_: RuntimeException) {
    System.nanoTime() // JVM-only tests
}

internal data class DesktopAccounts(
    val currentId: String?,
    val accounts: List<DesktopAccount>,
    val service: String = "",
    val runningSwitch: Boolean = false,
    val running: Int = 0,
    val approvals: Int = 0,
    val bridgeNowMs: Long? = null,
    val receivedAtMs: Long = System.currentTimeMillis(),
    val receivedTick: Long = elapsedNanos(),
    val targetedQuota: Boolean = false,
    val localThreadHistory: Boolean? = null,
    val localThreadControl: Boolean = false,
) {
    fun now(tick: Long = elapsedNanos()) = (bridgeNowMs ?: receivedAtMs) +
        ((tick - receivedTick) / 1_000_000).coerceAtLeast(0)
    val retryable: Boolean get() = service in setOf("WORKER_OFFLINE", "WORKER_STARTING", "COCKPIT_UNAVAILABLE", "IDENTITY_UNVERIFIED", "QUEUE_BUSY")
    val current: DesktopAccount? get() = accounts.firstOrNull { it.id == currentId }

    companion object {
        fun from(response: JSONObject): DesktopAccounts {
            val accounts = Json.rows(response.optJSONArray("accounts")).take(100).mapNotNull { row ->
                val id = row.opt("id") as? String ?: return@mapNotNull null
                if (id.isEmpty() || id.length > 160) return@mapNotNull null
                val quota = row.optJSONObject("quota")
                val windows = Json.rows(quota?.optJSONArray("windows")).take(16).map { window ->
                    QuotaWindow((window.opt("usedPercent") as? Number)?.toDouble()?.takeIf { it in 0.0..100.0 }?.let { kotlin.math.ceil(it).toInt() },
                        (window.opt("windowMinutes") as? Number)?.toLong()?.takeIf { it > 0 },
                        quotaTime(window.opt("resetsAt")), Json.string(window, "key").take(80),
                        Json.string(window, "source").take(12), window.optLong("sampledAtMs").takeIf { it > 0 },
                        window.optLong("readAtMs").takeIf { it > 0 }, window.optBoolean("historical"))
                }
                DesktopAccount(id, Json.string(row, "label").trim().take(120).ifEmpty { "Codex 账号" },
                    Json.string(row, "workspace").trim().take(120), row.opt("available") == true && Json.string(row, "reason").isEmpty(),
                    quota?.optString("status").orEmpty(), quota?.opt("ordinaryUsageAllowed") as? Boolean, windows, Json.string(row, "reason").take(48),
                    row.opt("viaCockpit") == true, quota?.optBoolean("syncing") == true, Json.string(quota, "issue").take(24))
            }.distinctBy { it.id }
            return DesktopAccounts((response.opt("currentId") as? String)?.takeIf { it.isNotEmpty() && it.length <= 160 }, accounts,
                Json.string(response, "service").take(48), response.opt("runningSwitch") == true,
                response.optInt("running").coerceAtLeast(0), response.optInt("approvals").coerceAtLeast(0),
                response.optLong("bridgeNowMs").takeIf { it > 0 }, targetedQuota = response.optBoolean("targetedQuota"),
                localThreadHistory = response.opt("localThreadHistory") as? Boolean,
                localThreadControl = response.opt("localThreadHistory") == true && response.opt("localThreadControl") == true)
        }
    }
}

internal data class AccountContinuation(val thread: String = "", val project: String = "")

internal data class AccountSwitchReceipt(
    val requestId: String,
    val state: String,
    val currentId: String?,
    val message: String,
    val targetId: String? = null,
) {
    fun confirmedAccountFor(pending: PendingAccountSwitch): String? = currentId?.takeIf {
        state == "succeeded" && requestId == pending.requestId && it.isNotBlank() && it != pending.expectedId &&
            (targetId == pending.targetId || it == pending.targetId)
    }

    companion object {
        fun from(response: JSONObject, requestId: String): AccountSwitchReceipt? {
            val state = Json.string(response, "state")
            if (Json.string(response, "requestId") != requestId || state !in setOf("pending", "succeeded", "failed", "unknown")) return null
            return AccountSwitchReceipt(requestId, state, response.opt("currentId") as? String,
                Json.string(response, "message").take(240), response.opt("targetId") as? String)
        }
    }
}

internal data class PendingAccountSwitch(
    val requestId: String,
    val targetId: String,
    val expectedId: String?,
    val continuation: AccountContinuation,
    val originalScope: String? = null,
) {
    fun json(): JSONObject = JSONObject().put("id", requestId).put("target", targetId)
        .put("expected", expectedId ?: JSONObject.NULL).put("thread", continuation.thread).put("project", continuation.project)
        .put("scope", originalScope ?: JSONObject.NULL)

    companion object {
        fun from(value: JSONObject?): PendingAccountSwitch? {
            if (value == null || !value.has("id")) return null
            return runCatching {
                val id = value.getString("id").also { require(UUID.fromString(it).toString() == it) }
                val target = value.getString("target").also { require(it.isNotBlank() && it.length <= 160) }
                PendingAccountSwitch(id, target, value.opt("expected") as? String, AccountContinuation(
                    Json.string(value, "thread").take(128), Json.string(value, "project").take(128)), value.opt("scope") as? String)
            }.getOrNull()
        }
    }
}

internal data class AccountSwitchUiState(
    val profile: String = "",
    val catalog: DesktopAccounts? = null,
    val loading: Boolean = false,
    val refreshError: String = "",
    val readyToSwitch: Boolean = false,
    val pending: String? = null,
    val checking: Boolean = false,
    val canEndReview: Boolean = false,
    val message: String = "",
)

internal data class AccountSwitchResolution(
    val profile: String,
    val accountScope: String,
    val continuation: AccountContinuation,
)

internal class AccountSwitchViewModel(private val repository: RemoteRepository) : ViewModel() {
    private val status = MutableStateFlow(AccountSwitchUiState())
    val uiState = status.asStateFlow()
    private val latestResolution = MutableStateFlow<AccountSwitchResolution?>(null)
    val resolution = latestResolution.asStateFlow()

    private var storage: EncryptedCache? = null
    private var generation = 0
    private var previousCatalogEpoch = ""
    private var storageReady = false
    private var pending: PendingAccountSwitch? = null
    private var loadJob: Job? = null
    private var queuedRefresh = false
    private var queuedTarget: String? = null
    private var loadMode = ""
    private var switchJob: Job? = null

    init {
        viewModelScope.launch {
            repository.synchronization.map { it.epoch to it.ready }.distinctUntilChanged().collect { (epoch, ready) ->
                if (!ready || !matchesDesktop(generation)) return@collect
                if (previousCatalogEpoch != epoch && available()) {
                    loadJob?.cancel()
                    loadJob = null
                    status.value = status.value.copy(catalog = null)
                    refresh()
                }
                if (pending != null) checkStatus()
            }
        }
    }

    fun bind(profile: String, cache: EncryptedCache?) {
        if (profile == status.value.profile && (storage?.samePairing(cache) == true || storage == null && cache == null)) return
        generation++
        loadJob?.cancel()
        switchJob?.cancel()
        loadJob = null
        switchJob = null
        storage = cache
        storageReady = false
        pending = null
        previousCatalogEpoch = ""
        latestResolution.value = null
        status.value = AccountSwitchUiState(profile)
        val marker = generation
        cache?.readConfirmed(record) { value, readable ->
            if (marker != generation) return@readConfirmed
            val saved = PendingAccountSwitch.from(value)
            storageReady = readable && (value == null || !value.has("id") || saved != null)
            pending = saved
            status.value = status.value.copy(readyToSwitch = storageReady, pending = saved?.requestId,
                message = if (!storageReady) "无法读取手机上的切换记录。" else "")
            if (saved != null) checkStatus()
        }
        if (matchesDesktop(marker) && available()) refresh()
    }

    fun refresh() = requestCatalog("")
    fun manualRefresh() = requestCatalog("refresh")
    fun refreshAccount(id: String) = requestCatalog("refresh", id)
    fun refreshDue() = requestCatalog("due")
    fun poll() = requestCatalog("poll")

    private fun requestCatalog(mode: String, targetId: String? = null) {
        val marker = generation
        if (!matchesDesktop(marker) || !available() || pending != null) return
        if (loadJob?.isActive == true) {
            if (mode == "refresh" && loadMode != "refresh") {
                queuedRefresh = true
                queuedTarget = targetId
            }
            return
        }
        queuedRefresh = false
        loadMode = mode
        val peer = repository.peerScope()
        val args = if (mode.isEmpty()) JSONObject() else Json.of(mode, true)
        if (targetId != null) args.put("targetId", targetId)
        loadJob = viewModelScope.launch {
            status.value = status.value.copy(loading = mode != "poll")
            try {
                val result = DesktopAccounts.from(repository.call(accountListMethod, args))
                if (matchesDesktop(marker) && peer == repository.peerScope() && pending == null) {
                    previousCatalogEpoch = repository.synchronization.value.epoch
                    status.value = status.value.copy(catalog = result, refreshError = "")
                    if (result.currentId != null && result.currentId != repository.accountScope.value) {
                        repository.onSessionInvalidated()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: RemoteException) {
                if (matchesDesktop(marker) && peer == repository.peerScope() && pending == null) status.value = status.value.copy(
                    refreshError = failure.message?.take(160).orEmpty().ifBlank { "账号状态刷新失败，请重试。" })
            } finally {
                if (marker == generation) {
                    status.value = status.value.copy(loading = false)
                    if (queuedRefresh && matchesDesktop(marker) && peer == repository.peerScope()) {
                        loadJob = null
                        requestCatalog("refresh", queuedTarget)
                    }
                }
            }
        }
    }

    fun switchTo(account: DesktopAccount, continuation: AccountContinuation, expectedId: String?) {
        val marker = generation
        val active = status.value.catalog ?: return
        if (!matchesDesktop(marker) || !available() || !storageReady || pending != null || switchJob?.isActive == true ||
            status.value.loading || status.value.refreshError.isNotEmpty() ||
            active.approvals > 0 || active.currentId != expectedId || active.currentId == account.id || active.accounts.none { it == account && it.available }) return
        val row = PendingAccountSwitch(UUID.randomUUID().toString(), account.id, expectedId, continuation, repository.accountScope.value)
        loadJob?.cancel()
        pending = row
        status.value = status.value.copy(pending = row.requestId, checking = true, canEndReview = false,
            message = "正在向当前电脑提交切换请求…")
        switchJob = viewModelScope.launch {
            try {
                if (!persist(row)) {
                    if (marker == generation) {
                        pending = null
                        status.value = status.value.copy(pending = null, message = "无法保存切换记录。")
                    }
                    return@launch
                }
                if (!matchesDesktop(marker)) return@launch
                val args = JSONObject().put("accountId", row.targetId).put("expectedAccountId", row.expectedId ?: JSONObject.NULL)
                    .put("requestId", row.requestId)
                if (active.runningSwitch) args.put("allowRunning", true).put("viaCockpit", account.viaCockpit)
                try {
                    val result = repository.call(accountSwitchMethod, args)
                    if (!matchesDesktop(marker)) return@launch
                    if (applyReceipt(marker, row, AccountSwitchReceipt.from(result, row.requestId))) return@launch
                } catch (failure: RemoteException) {
                    if (!matchesDesktop(marker)) return@launch
                    if (failure.code in switchRejectedBeforeDispatch) {
                        finish(marker, row, failure.message.orEmpty())
                        return@launch
                    }
                    status.value = status.value.copy(message = "正在核对电脑上的切换结果…")
                }
                follow(marker, row)
            } finally {
                if (marker == generation) status.value = status.value.copy(checking = false)
            }
        }
    }

    fun checkStatus() {
        val row = pending ?: return
        val marker = generation
        if (!matchesDesktop(marker) || switchJob?.isActive == true) return
        switchJob = viewModelScope.launch {
            status.value = status.value.copy(checking = true, canEndReview = false)
            try { follow(marker, row) }
            finally { if (marker == generation) status.value = status.value.copy(checking = false) }
        }
    }

    private suspend fun follow(marker: Int, row: PendingAccountSwitch) {
        var lastReceiptMissing = false
        // The desktop worker can take up to 170 seconds to restart and verify Cockpit.
        repeat(144) {
            if (!matchesDesktop(marker)) return
            if (!repository.synchronization.value.ready) {
                status.value = status.value.copy(message = "等待这台电脑重新连接…")
                repository.synchronization.first { it.ready }
            }
            if (!matchesDesktop(marker)) return
            val reply = try {
                withTimeoutOrNull(3_500L) { repository.call(statusMethod, Json.of("requestId", row.requestId)) }
                    ?.let { AccountSwitchReceipt.from(it, row.requestId) }
            } catch (_: RemoteException) { null }
            if (!matchesDesktop(marker)) return
            if (applyReceipt(marker, row, reply)) return
            lastReceiptMissing = false
            if (reply?.state == "unknown") {
                val catalog = try {
                    withTimeoutOrNull(3_500L) { DesktopAccounts.from(repository.call(accountListMethod)) }
                }
                    catch (_: RemoteException) { null }
                if (!matchesDesktop(marker)) return
                if (catalog != null) status.value = status.value.copy(catalog = catalog)
                if (catalog?.currentId == row.targetId && finish(marker, row, "已确认目标账号生效。", row.targetId)) return
                lastReceiptMissing = catalog != null && catalog.currentId == row.expectedId
            }
            status.value = status.value.copy(message = reply?.message?.takeIf { it.isNotEmpty() } ?: "正在核对电脑上的切换结果…")
            delay(1_250L)
        }
        if (matchesDesktop(marker)) status.value = status.value.copy(canEndReview = lastReceiptMissing,
            message = "电脑暂未确认结果，可稍后再次核对。")
    }

    private suspend fun applyReceipt(marker: Int, row: PendingAccountSwitch, reply: AccountSwitchReceipt?): Boolean {
        if (reply == null) return false
        if (reply.state == "failed") return finish(marker, row, reply.message.ifEmpty { "电脑未完成账号切换。" })
        val confirmed = reply.confirmedAccountFor(row) ?: return false
        return finish(marker, row, reply.message.ifEmpty { "账号已切换。" }, confirmed)
    }

    private suspend fun finish(marker: Int, row: PendingAccountSwitch, text: String, confirmed: String? = null): Boolean {
        if (confirmed != null && repository.accountScope.value != confirmed) {
            repository.onSessionInvalidated()
            return false
        }
        val saved = persist(null)
        if (!matchesDesktop(marker) || pending != row) return true
        if (!saved) {
            status.value = status.value.copy(message = "手机未能更新切换记录，请稍后核对。")
            return false
        }
        pending = null
        status.value = status.value.copy(pending = null, canEndReview = false, message = text)
        if (confirmed != null) latestResolution.value = AccountSwitchResolution(status.value.profile, confirmed, row.continuation)
        if (confirmed != null) manualRefresh() else refresh()
        return true
    }

    fun consumeResolution() { latestResolution.value = null }

    fun endReview() {
        val row = pending ?: return
        val marker = generation
        if (!status.value.canEndReview || !matchesDesktop(marker) || !available() || switchJob?.isActive == true) return
        switchJob = viewModelScope.launch {
            status.value = status.value.copy(checking = true)
            try {
                val reply = AccountSwitchReceipt.from(repository.call(statusMethod, Json.of("requestId", row.requestId)), row.requestId)
                if (!matchesDesktop(marker) || applyReceipt(marker, row, reply)) return@launch
                if (reply?.state == "unknown") {
                    val catalog = DesktopAccounts.from(repository.call(accountListMethod))
                    if (!matchesDesktop(marker)) return@launch
                    if (catalog.currentId == row.expectedId) {
                        finish(marker, row, "已保留当前账号并结束核对。")
                        return@launch
                    }
                }
                status.value = status.value.copy(canEndReview = false, message = "电脑上的账号状态已变化，请再次核对。")
            } catch (failure: RemoteException) {
                if (matchesDesktop(marker)) status.value = status.value.copy(message = failure.message.orEmpty())
            } finally {
                if (marker == generation) status.value = status.value.copy(checking = false)
            }
        }
    }

    private fun matchesDesktop(marker: Int): Boolean =
        marker == generation && status.value.profile.isNotEmpty() && status.value.profile == repository.connection.value.profileId

    private fun available(): Boolean =
        repository.synchronization.value.ready && accountSwitchMethod in repository.capabilities.value.methods

    private suspend fun persist(row: PendingAccountSwitch?): Boolean {
        val cache = storage ?: return false
        return suspendCancellableCoroutine { continuation ->
            cache.writeConfirmed(record, { row?.json() ?: JSONObject() }) { if (continuation.isActive) continuation.resume(it) }
        }
    }
}
