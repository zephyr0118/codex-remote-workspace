package local.codex.remote

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalFocusManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import local.codex.remote.data.local.PreferencesStore
import local.codex.remote.data.local.AppearancePreferences
import local.codex.remote.data.local.ThemeMode
import local.codex.remote.data.model.ComposerUiState
import local.codex.remote.data.model.HomeDestination
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.data.model.ProjectUiState
import local.codex.remote.data.remote.ControlEvent
import local.codex.remote.data.remote.PeerScope
import local.codex.remote.ui.chat.ChatScreen
import local.codex.remote.ui.chat.ChatViewModel
import local.codex.remote.ui.home.HomeActions
import local.codex.remote.ui.home.CockpitAccountDialog
import local.codex.remote.ui.home.HomeScreen
import local.codex.remote.ui.home.HomeViewModel
import local.codex.remote.ui.home.ProjectSelectionSheet
import local.codex.remote.ui.home.WorkspaceFolderSheet
import local.codex.remote.ui.home.WorkspaceNavigationDrawer
import local.codex.remote.ui.pairing.DesktopProfileSummary
import local.codex.remote.ui.pairing.PairingActions
import local.codex.remote.ui.pairing.PairingScreen
import local.codex.remote.ui.pairing.PairingValues
import local.codex.remote.ui.search.GlobalSearchActions
import local.codex.remote.ui.search.GlobalSearchScreen
import local.codex.remote.ui.search.GlobalSearchViewModel
import local.codex.remote.ui.search.SearchFilter
import local.codex.remote.ui.theme.AppearanceSheet
import local.codex.remote.ui.theme.CodexRemoteTheme
import local.codex.remote.ui.theme.CodexTypography
import local.codex.remote.ui.theme.LocalCodexColors
import local.codex.remote.ui.workspace.InspectorPage
import local.codex.remote.ui.workspace.InspectorRequest
import local.codex.remote.ui.workspace.WorkspaceInspectorScreen
import local.codex.remote.ui.workspace.projectFilesMethod
import org.json.JSONObject

internal class DashboardHost(
    private val activity: ComponentActivity,
    private val workspace: WorkspaceConnection,
    restored: Bundle?,
) {
    private val repository = workspace.repository()
    private val navigation = ViewModelProvider(activity)[WorkspaceNavigation::class.java]
    private val home = ViewModelProvider(activity, HomeViewModel.factory(repository))[HomeViewModel::class.java]
    private val search = ViewModelProvider(activity, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            GlobalSearchViewModel(repository) as T
    })[GlobalSearchViewModel::class.java]
    private val preferences = PreferencesStore.get(activity)
    private val accounts = ViewModelProvider(activity, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            AccountSwitchViewModel(repository) as T
    })[AccountSwitchViewModel::class.java]
    private val restoredDesktop = restored?.takeIf {
        ownsSavedDesktopState(it.getString("desktop-profile"), workspace.pairing()?.id())
    }
    private val sheet = MutableStateFlow<Sheet?>(null)
    private val pairing = MutableStateFlow(PairingValues())
    private val pairingError = MutableStateFlow("")
    private val desktopProfiles = MutableStateFlow(workspace.pairings().map { DesktopProfileSummary(it.id(), it.name()) })

    private fun refreshProfiles() {
        desktopProfiles.value = workspace.pairings().map { DesktopProfileSummary(it.id(), it.name()) }
    }
    private val notificationPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) preferences.setBackgroundConnection(true)
        else notify("允许通知后即可开启后台保持连接。")
    }

    private val device = WorkspaceDeviceRequests(
        activity, workspace, restoredDesktop,
        onPair = { config -> applyPairing(config).takeIf { it.isNotEmpty() }?.let(::notify) },
        onAttachment = { threadId, uris, images, cleanup ->
            val chat = navigation.chat.value?.takeIf(::currentChat)?.viewModel
            if (chat?.threadId == threadId) chat.attach(uris, images, cleanup) else cleanup.run()
        },
        notify = ::notify,
    )
    private var desktopGeneration = 0L
    private var startThreadJob: Job? = null
    private var desktopFolderJob: Job? = null

    init {
        bindAccounts()
        activity.lifecycleScope.launch {
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(repository.synchronization, repository.accountScope) { sync, account ->
                    if (sync.ready && account != null) repository.peerScope() else null
                }.distinctUntilChanged().collectLatest { peer ->
                    if (peer != null) {
                        repository.reconcileTracked(peer)
                        kotlinx.coroutines.delay(12_000)
                        repository.reconcileTracked(peer)
                    }
                }
            }
        }
        if (restoredDesktop != null && !navigation.restored && restoredDesktop.containsKey("account-scope")) {
            val revision = navigation.revision
            activity.lifecycleScope.launch {
                val scope = repository.accountScope.first { it != null }
                if (revision != navigation.revision || restoredDesktop.getString("account-scope") != scope) return@launch
                val project = restoredDesktop.getString("selected-project").orEmpty()
                val filter = HomeFilter.entries.firstOrNull { it.name == restoredDesktop.getString("home-filter") } ?: HomeFilter.ALL
                if (project.isNotEmpty()) home.selectProject(project, filter) else home.selectFilter(filter)
                val restoredThread = restoredDesktop.getString("chat-thread").orEmpty()
                if (restoredThread.isNotEmpty()) {
                    val seed = Json.of("id", restoredThread, "projectId", restoredDesktop.getString("chat-project").orEmpty())
                    showChat(seed, restoredDesktop.getBoolean("chat-archived"))
                }
            }
        }
        navigation.restored = true
        activity.lifecycleScope.launch {
            var observed = repository.accountChanges.value
            repository.accountChanges.collect { change ->
                if (change != observed) {
                    observed = change
                    val keepAccountSheet = accounts.uiState.value.pending != null && sheet.value == Sheet.Accounts
                    resetPairingContext()
                    showHome()
                    if (keepAccountSheet) sheet.value = Sheet.Accounts
                }
            }
        }
        activity.lifecycleScope.launch {
            workspace.draftsVersion.collect {
                val chat = navigation.chat.value?.viewModel ?: return@collect
                val opened = navigation.chat.value ?: return@collect
                if (!currentChat(opened)) return@collect
                chat.restoreDraft(workspace.draft(chat.threadId))
            }
        }
        activity.lifecycleScope.launch {
            accounts.resolution.collectLatest { outcome ->
                if (outcome != null) finishAccountSwitch(outcome)
            }
        }
    }

    private sealed interface Sheet {
        data object Appearance : Sheet
        data class Inspect(val request: InspectorRequest, val peer: PeerScope) : Sheet
        data object ChooseProject : Sheet
        data object Accounts : Sheet
        data class ContinueAccount(val outcome: AccountSwitchResolution, val hasProject: Boolean) : Sheet
        data class ChooseFolder(val canPickOnPhone: Boolean, val canPickOnDesktop: Boolean) : Sheet
        data class ManageProject(val id: String) : Sheet
    }

    fun save(state: Bundle) {
        val desktop = workspace.pairing()?.id()
        state.putString("desktop-profile", desktop)
        repository.accountScope.value?.let { state.putString("account-scope", it) }
        val homeState = home.uiState.value
        if (homeState.connection.profileId == desktop) {
            state.putString("home-filter", homeState.filter.name)
            state.putString("selected-project", homeState.selectedProject)
        }
        navigation.chat.value?.takeIf(::currentChat)?.let { chat ->
            state.putString("chat-thread", chat.viewModel.threadId)
            state.putString("chat-project", Json.string(chat.record, "projectId"))
            state.putBoolean("chat-archived", workspace.isArchived(chat.viewModel.threadId))
        }
        device.save(state)
    }

    fun flush() {
        navigation.chat.value?.viewModel?.let { model ->
            model.flushComposerDraft()
            model.flushCache()
        }
        workspace.flush()
    }

    private fun showHome() {
        navigation.closeChat()
        home.navigate(HomeDestination.HOME)
        home.editQuery("")
    }

    private fun resetPairingContext() {
        desktopGeneration++
        startThreadJob?.cancel()
        desktopFolderJob?.cancel()
        startThreadJob = null
        desktopFolderJob = null
        navigation.clearPeer()
        sheet.value = null
        home.editQuery("")
        home.selectFilter(HomeFilter.ALL)
        search.changeQuery("")
        search.changeFilter(SearchFilter.ALL)
        device.resetAttachmentRequests()
    }

    private fun bindAccounts() {
        val config = workspace.pairing()
        accounts.bind(config?.id().orEmpty(), EncryptedCache.forPairing(activity, config))
    }

    private fun openAccounts() {
        if (accountSwitchMethod !in repository.capabilities.value.methods && accounts.uiState.value.pending == null) return
        sheet.value = Sheet.Accounts
        accounts.refresh()
    }

    private fun preparePeerChange(): String? {
        if (navigation.hasActiveTransfer()) return "正在发送消息或处理附件，请稍后再试。"
        if (startThreadJob?.isActive == true) return "正在新建会话，请稍后再试。"
        flush()
        return null
    }

    private fun requestAccountSwitch(account: DesktopAccount, expected: String?) {
        val opened = navigation.chat.value?.takeIf(::currentChat)
        if (opened?.viewModel?.hasPendingAttachments() == true) {
            notify("请先处理当前会话的发送或附件任务。")
            return
        }
        preparePeerChange()?.let { notify(it); return }
        accounts.switchTo(account, AccountContinuation(opened?.viewModel?.threadId.orEmpty(),
            Json.string(opened?.record, "projectId").ifEmpty { home.uiState.value.selectedProject }), expected)
    }

    private fun stillSameAccount(outcome: AccountSwitchResolution): Boolean =
        workspace.pairing()?.id() == outcome.profile && repository.accountScope.value == outcome.accountScope

    private suspend fun finishAccountSwitch(outcome: AccountSwitchResolution) {
        if (!stillSameAccount(outcome)) {
            accounts.consumeResolution()
            return
        }
        sheet.value = null
        val continuation = outcome.continuation
        if (continuation.thread.isNotEmpty()) {
            val navigationRevision = navigation.revision
            val catalog = withTimeoutOrNull(8_000L) {
                combine(repository.catalog, repository.accountScope, repository.synchronization) { catalog, scope, sync ->
                    catalog.takeIf { scope == outcome.accountScope && sync.ready && it.verified && it.snapshot != null }
                }.first { it != null }
            }
            if (stillSameAccount(outcome) && navigationRevision == navigation.revision) {
                val sidebar = catalog?.snapshot?.toJson()?.let { runCatching { DesktopSidebar.parse(it) }.getOrNull() }
                val original = sidebar?.thread(continuation.thread)
                if (original != null) {
                    showChat(Json.of("id", original.threadId(), "name", original.label(), "projectId", original.projectId()))
                    notify("账号已切换，已返回原会话。")
                } else {
                    val hasProject = continuation.project.isNotEmpty() && (continuation.project in sidebar?.projects().orEmpty() ||
                        catalog?.projects?.any { Json.string(it.toJson(), "id") == continuation.project } == true)
                    sheet.value = Sheet.ContinueAccount(outcome, hasProject)
                }
            }
        } else notify("账号已切换。")
        accounts.consumeResolution()
    }

    private fun currentChat(chat: WorkspaceNavigation.Chat): Boolean {
        val current = repository.peerScope()
        return chat.desktopProfile == workspace.pairing()?.id() && chat.peerGeneration == current.generation
    }

    private fun selectProject(id: String) {
        home.selectProject(id)
        showHome()
    }

    private fun setDrawer(open: Boolean) {
        if (!open) home.editQuery("")
        home.showDrawer(open)
    }

    fun showPairing() {
        navigation.advance()
        pairing.value = workspace.pairing().toValues()
        pairingError.value = workspace.pairingProblem()
        home.editQuery("")
        home.navigate(HomeDestination.PAIRING)
    }

    private fun applyPairing(config: ConnectionConfig): String {
        val previous = workspace.pairing()
        val changed = previous == null || !previous.samePairing(config)
        if (changed) preparePeerChange()?.let { return it }
        return try {
            workspace.applyPairing(config)
            if (changed) {
                resetPairingContext()
                bindAccounts()
            }
            pairing.value = workspace.pairing().toValues()
            refreshProfiles()
            ""
        } catch (error: IllegalArgumentException) {
            error.message ?: "请核对配对信息。"
        } catch (_: Exception) {
            "配对信息无法写入本机安全存储。"
        }
    }

    private fun selectDesktop(id: String) {
        if (workspace.pairing()?.id() == id) {
            pairing.value = workspace.pairing().toValues()
            return
        }
        preparePeerChange()?.let { notify(it); return }
        try {
            workspace.activatePairing(id)
            resetPairingContext()
            bindAccounts()
            pairing.value = workspace.pairing().toValues()
            pairingError.value = ""
            refreshProfiles()
            setDrawer(false)
        } catch (failure: Exception) {
            val message = failure.message ?: "无法切换到这台电脑。"
            pairingError.value = message
            notify(message)
        }
    }

    fun openAlert(intent: android.content.Intent?) {
        if (intent?.action != openAlertAction) return
        val profile = intent.getStringExtra("profile").orEmpty()
        val thread = intent.getStringExtra("thread").orEmpty()
        val request = intent.getStringExtra("request").orEmpty()
        if (thread.isEmpty() || thread.length > 128 || profile != workspace.pairing()?.id()) return
        val epoch = intent.getStringExtra("epoch").orEmpty()
        if (epoch.isEmpty() || epoch != repository.synchronization.value.epoch) return
        showThread(thread, pending = request.isNotEmpty(), requestId = request.takeIf(String::isNotEmpty))
    }

    fun handleSharedIntent(intent: android.content.Intent?) {
        if (intent?.action != android.content.Intent.ACTION_SEND || intent.type?.startsWith("text/") != true) return
        val sharedText = intent.getStringExtra(android.content.Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (sharedText.isEmpty()) return
        val active = navigation.chat.value
        if (active != null) {
            active.viewModel.appendDraft(sharedText.take(24_000))
            notify("已将分享内容填入当前会话草稿。")
        } else {
            val recent = home.uiState.value.threads.firstOrNull()
            if (recent != null) {
                workspace.rememberDraft(recent.id, sharedText.take(24_000))
                showThread(recent.id)
                notify("已将分享内容填入最近会话草稿。")
            } else {
                notify("请先连接电脑并打开或新建一个会话。")
            }
        }
    }

    private fun leavePairing() {
        pairing.value = PairingValues()
        pairingError.value = ""
        home.navigate(HomeDestination.HOME)
    }

    private fun openSearch() {
        navigation.advance()
        home.editQuery("")
        home.navigate(HomeDestination.SEARCH)
        search.searchNow()
    }

    private fun showThread(id: String, pending: Boolean = false, requestId: String? = null) {
        val state = home.uiState.value
        if (state.synchronization.epoch != repository.synchronization.value.epoch) return
        val thread = if (state.connection.profileId == workspace.pairing()?.id()) {
            state.threads.firstOrNull { it.id == id } ?: state.archivedThreads.firstOrNull { it.id == id }
        } else null
        val seed = thread?.threadRecord() ?: Json.of("id", id)
        showChat(seed, thread?.archived == true, pending, requestId)
    }

    private fun showChat(seed: JSONObject, archived: Boolean = false, pending: Boolean = false, requestId: String? = null) {
        val accountScope = repository.accountScope.value
        if (accountScope == null && !repository.synchronization.value.ready) return
        val id = Json.string(seed, "id").ifBlank { return }
        val profile = workspace.pairing()?.id().orEmpty()
        val generation = desktopGeneration
        val peerGeneration = repository.peerScope().generation
        val previous = navigation.chat.value
        if (previous != null && previous.viewModel.threadId == id && currentChat(previous)) {
            if (pending) navigation.chat.value = previous.copy(openRequest = previous.openRequest + 1, openRequestId = requestId)
        } else {
            val record = workspace.threadRecord(seed, archived)
            val name = Json.first(Json.string(seed, "name"), WorkspaceConnection.threadName(record))
            val homeState = home.uiState.value
            val project = homeState.projects.takeIf { homeState.connection.profileId == profile }
                ?.firstOrNull { it.id == Json.string(record, "projectId") }?.title
                ?: workspace.projectName(record)
            val factory = ChatViewModel.factory(
                repository = repository, threadId = id, title = name, projectName = project,
                initialDraft = workspace.draft(id), persistDraft = {
                    if (desktopGeneration == generation && workspace.pairing()?.id() == profile &&
                        repository.peerScope().generation == peerGeneration) workspace.rememberDraft(id, it)
                },
                attachmentContext = activity.applicationContext, cache = workspace.cache(),
            )
            navigation.openChat(record, factory, profile, peerGeneration, accountScope.orEmpty(), pending, requestId)
        }
        home.navigate(HomeDestination.HOME)
        home.editQuery("")
    }


    private fun notify(message: String) {
        if (!activity.isDestroyed) Toast.makeText(activity, message.take(220), Toast.LENGTH_SHORT).show()
    }

    private fun setBackgroundConnection(enabled: Boolean) {
        if (enabled && Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else preferences.setBackgroundConnection(enabled)
    }

    private fun reconnect() {
        if (workspace.pairing() == null) showPairing()
        else if (!workspace.refresh()) notify("正在连接或同步，请稍候。")
    }

    private fun ensureReady(message: String): Boolean {
        if (workspace.ready() && home.uiState.value.connection.profileId == workspace.pairing()?.id()) return true
        if (workspace.pairing() == null) showPairing() else notify(message)
        return false
    }

    private fun createThread() {
        if (!ensureReady("电脑上线后即可新建会话。")) return
        val active = navigation.chat.value
        val project = if (active == null) home.uiState.value.selectedProject else Json.string(active.record, "projectId")
        if (project.isEmpty()) sheet.value = Sheet.ChooseProject else startThread(project)
    }

    private fun openInspector(projectId: String, page: InspectorPage = InspectorPage.FILES, path: String = "", line: Int? = null) {
        if (projectId.isBlank() || !workspace.supports(projectFilesMethod)) return
        if (!ensureReady("电脑上线后即可浏览代码。")) return
        val project = home.uiState.value.projects.firstOrNull { it.id == projectId }?.title.orEmpty()
        sheet.value = Sheet.Inspect(InspectorRequest(projectId, project, page, path, line), repository.peerScope())
    }

    private fun useFileReference(projectId: String, reference: String) {
        sheet.value = null
        val chat = navigation.chat.value
        if (chat != null && Json.string(chat.record, "projectId") == projectId) {
            chat.viewModel.appendDraft(reference)
            chat.viewModel.selectTab(local.codex.remote.data.model.SessionTab.CONVERSATION)
        } else startThread(projectId, reference + " ")
    }

    private fun startThread(projectId: String, initialDraft: String = "") {
        if (!ensureReady("电脑上线后即可新建会话。") || startThreadJob?.isActive == true) return
        if (!workspace.supports("thread/start")) {
            notify("这台电脑的桥接暂不支持新建会话。")
            return
        }
        val source = navigation.revision
        val desktop = desktopGeneration
        startThreadJob = activity.lifecycleScope.launch {
            try {
                if (desktop != desktopGeneration) return@launch
                val result = repository.call("thread/start", Json.of("projectId", projectId))
                if (desktop != desktopGeneration) return@launch
                val thread = requireNotNull(result.optJSONObject("thread")) { "电脑未返回新会话。" }
                workspace.appendThread(thread)
                val id = Json.string(thread, "id")
                if (id.isNotEmpty() && initialDraft.isNotEmpty()) workspace.rememberDraft(id, initialDraft)
                if (navigation.revision == source) showChat(thread)
                else notify("会话已创建，可在项目中打开。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (desktop == desktopGeneration) notify(failure.message ?: "无法新建会话。")
            }
        }
    }

    private fun createProject() {
        if (!ensureReady("电脑上线后即可新增项目。")) return
        if (desktopFolderJob?.isActive == true) {
            notify("请在电脑弹出的窗口中选择文件夹。")
            return
        }
        val phone = workspace.supports("remote/fs/list") && workspace.supports("remote/project/createFromPath")
        val desktop = workspace.supports("remote/project/create")
        if (phone || desktop) sheet.value = Sheet.ChooseFolder(phone, desktop)
        else notify("请更新电脑桥接后新增项目。")
    }

    private fun acceptProject(project: JSONObject) {
        val id = workspace.rememberProject(project)
        if (id.isNotEmpty() && navigation.chat.value == null) selectProject(id)
        if (id.isNotEmpty()) notify("项目已添加到电脑。")
    }

    private fun createProjectOnDesktop(name: String) {
        if (desktopFolderJob?.isActive == true || !ensureReady("电脑上线后即可新增项目。")) return
        val source = navigation.revision
        val desktop = desktopGeneration
        desktopFolderJob = activity.lifecycleScope.launch {
            try {
                val result = desktopProjectResult(name)
                if (desktop != desktopGeneration) return@launch
                when {
                    result == null -> notify("尚未收到项目结果，请在电脑上选择文件夹。")
                    result.optBoolean("ok") -> {
                        val project = requireNotNull(result.optJSONObject("project")) { "电脑未返回新增项目。" }
                        val id = workspace.rememberProject(project)
                        if (id.isNotEmpty() && navigation.revision == source && navigation.chat.value == null) selectProject(id)
                        notify("项目已添加到电脑。")
                    }
                    result.optBoolean("cancelled") -> notify("已取消新增项目。")
                    else -> notify(Json.first(Json.string(result, "error"), "未能添加项目。"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (desktop == desktopGeneration) notify(failure.message ?: "未能在电脑打开文件夹选择器。")
            }
        }
    }

    private suspend fun desktopProjectResult(name: String): JSONObject? = coroutineScope {
        val results = Channel<JSONObject>(8)
        val epoch = repository.synchronization.value.epoch
        val events = launch(start = CoroutineStart.UNDISPATCHED) {
            repository.events.collect { event ->
                if (event is ControlEvent && event.method == "remote/project/create/result" && event.epoch == epoch) {
                    results.trySend(event.params())
                }
            }
        }
        try {
            val ack = repository.call("remote/project/create", Json.of("name", name))
            val requestId = Json.string(ack, "requestId")
            require(ack.optBoolean("pending") && requestId.isNotEmpty()) { "未能在电脑打开文件夹选择器。" }
            notify("请在电脑弹出的窗口中选择文件夹。")
            withTimeoutOrNull(150_000L) {
                var result: JSONObject
                do { result = results.receive() } while (Json.string(result, "requestId") != requestId)
                result
            }
        } finally {
            events.cancel()
            results.close()
        }
    }

    private fun renameProject(id: String, name: String) {
        if (!ensureReady("电脑上线后即可重命名项目。")) return
        val desktop = desktopGeneration
        activity.lifecycleScope.launch {
            try {
                if (desktop != desktopGeneration) return@launch
                val previous = workspace.projectChoices().firstOrNull { Json.string(it, "id") == id }
                val result = repository.call("project/update", Json.of("projectId", id, "name", name))
                if (desktop != desktopGeneration) return@launch
                val updated = result.optJSONObject("project")?.takeIf { Json.string(it, "id") == id }
                    ?: Json.of("id", id, "name", name, "roots", previous?.optJSONArray("roots"))
                workspace.rememberProject(updated)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (desktop == desktopGeneration) notify(failure.message ?: "未能重命名项目。")
            }
        }
    }

    private val homeActions = HomeActions(
        onDrawerChange = ::setDrawer,
        onAppearance = {
            setDrawer(false)
            sheet.value = Sheet.Appearance
        },
        onPairing = ::showPairing,
        onReconnect = ::reconnect,
        onSearch = ::openSearch,
        onNewThread = {
            setDrawer(false)
            createThread()
        },
        onNewProject = {
            setDrawer(false)
            createProject()
        },
        onFilter = {
            home.editQuery("")
            home.selectFilter(it)
            showHome()
        },
        onProject = ::selectProject,
        onProjectFilter = { home.selectProject(it, home.uiState.value.filter) },
        onRefresh = {
            if (home.uiState.value.filter == HomeFilter.ARCHIVED) home.loadArchive()
            else reconnect()
        },
        onThread = { showThread(it) },
        onPin = { id, pinned -> home.setThreadPinned(id, pinned) },
        onArchive = { id, archived -> home.setThreadArchived(id, archived) },
        onMarkRead = { profile, thread ->
            val inbox = repository.unreadResults.value
            if (inbox.profileId == profile) {
                inbox.turns[thread]?.let { turn -> repository.markResultSeen(profile, thread, turn) }
            }
        },
        onPending = { thread, request ->
            if (home.uiState.value.pending.any { it.id == request && it.threadId == thread }) {
                showThread(thread, pending = true, requestId = request)
            }
        },
        onLoadOlderArchive = { home.loadArchive(earlier = true) },
        onDrawerQuery = home::editQuery,
        onInspector = { openInspector(it) },
        onManageProject = {
            setDrawer(false)
            sheet.value = Sheet.ManageProject(it)
        },
    )

    private val pairingActions = PairingActions(
        onBack = ::leavePairing,
        onScan = device::scanPairing,
        onPaste = {
            device.pastePairing()?.let {
                pairing.value = it.toValues()
                pairingError.value = ""
                notify("已读取配对信息，点按保存并连接。")
            }
        },
        onImport = device::pickPairing,
        onSave = {
            pairingError.value = applyPairing(ConnectionConfig(it.endpoint, it.token, it.key, it.lanMode, it.fallback, it.name).withIdentity(it.id))
        },
        onUnpair = unpair@{
            preparePeerChange()?.let { pairingError.value = it; return@unpair }
            try {
                workspace.forgetPairing()
                resetPairingContext()
                bindAccounts()
                pairing.value = workspace.pairing().toValues()
                pairingError.value = ""
                refreshProfiles()
            } catch (failure: Exception) {
                pairingError.value = failure.message ?: "无法移除电脑档案。"
            }
        },
        onReconnect = ::reconnect,
        onSelectProfile = ::selectDesktop,
        onNewProfile = { pairing.value = PairingValues(); pairingError.value = "" },
    )

    private val searchActions = GlobalSearchActions(
        onQueryChange = search::changeQuery,
        onFilterChange = search::changeFilter,
        onSearch = search::searchNow,
        onLoadMore = search::loadMore,
        onRetry = search::retry,
        onBack = { home.navigate(HomeDestination.HOME) },
        onOpen = { result ->
            showChat(result.threadRecord(), result.archived)
        },
    )

    @Composable
    fun Content() {
        val appearance by preferences.appearance.collectAsStateWithLifecycle()
        val mode = appearance.theme
        val profiles by desktopProfiles.collectAsStateWithLifecycle()
        val state by home.uiState.collectAsStateWithLifecycle()
        val activeChat by navigation.chat.collectAsStateWithLifecycle()
        val accountState by accounts.uiState.collectAsStateWithLifecycle()
        val accountScope by repository.accountScope.collectAsStateWithLifecycle()
        val synchronization by repository.synchronization.collectAsStateWithLifecycle()
        val showChat = activeChat != null
        val modal by sheet.collectAsStateWithLifecycle()
        val focus = LocalFocusManager.current
        LaunchedEffect(state.drawerOpen) { if (state.drawerOpen) focus.clearFocus() }
        val dark = when (mode) {
            ThemeMode.SYSTEM -> isSystemInDarkTheme()
            ThemeMode.DARK, ThemeMode.OLED -> true
            ThemeMode.LIGHT -> false
        }
        val homeState = rememberSaveableStateHolder()
        val chatState = rememberSaveableStateHolder()
        val recentChatKeys = remember { mutableListOf<String>() }
        val chatKey = activeChat?.key
        activeChat?.takeIf { currentChat(it) && it.desktopProfile == state.connection.profileId &&
            it.accountScope == accountScope.orEmpty() && state.synchronization.epoch == synchronization.epoch
        }?.let { opened ->
            val context by opened.viewModel.projectContext.collectAsStateWithLifecycle()
            val id = opened.viewModel.threadId
            val leaf = workspace.verifiedSidebarThread(id)
            val row = state.threads.firstOrNull { it.id == id } ?: state.archivedThreads.firstOrNull { it.id == id }
            val project = resolveChatProject(state.projects, leaf?.projectId(),
                row?.projectId.orEmpty().ifBlank { context.first }.ifBlank { Json.string(opened.record, "projectId") },
                context.second.ifBlank { row?.workingDirectory.orEmpty() }.ifBlank { Json.string(opened.record, "cwd") })
            LaunchedEffect(opened, project) {
                if (navigation.chat.value !== opened || !currentChat(opened)) return@LaunchedEffect
                opened.viewModel.updateProjectName(project.second)
                if (project.first != Json.string(opened.record, "projectId")) {
                    val record = JSONObject(opened.record.toString()).put("projectId", project.first)
                    navigation.chat.value = opened.copy(record = record)
                }
            }
        }
        val accountKey = "${state.connection.profileId}/${accountScope.orEmpty()}/"
        LaunchedEffect(chatKey, accountKey) {
            recentChatKeys.filter { !it.startsWith(accountKey) }.forEach {
                chatState.removeState(it)
                recentChatKeys.remove(it)
            }
            if (chatKey != null) {
                recentChatKeys.remove(chatKey)
                recentChatKeys.add(chatKey)
                while (recentChatKeys.size > 8) chatState.removeState(recentChatKeys.removeAt(0))
            }
        }
        val homeScope = "home/$accountKey"
        androidx.lifecycle.compose.LifecycleStartEffect(home, showChat, state.destination) {
            home.setPrefetchVisible(!showChat && state.destination == HomeDestination.HOME)
            onStopOrDispose { home.setPrefetchVisible(false) }
        }
        val accountAction = if (accountState.profile == state.connection.profileId &&
            (accountSwitchMethod in state.methods || accountState.pending != null)) ::openAccounts else null
        val accountLabel = accountState.catalog?.current?.label.orEmpty()
        LaunchedEffect(state.filter, state.synchronization.ready, state.methods) {
            if (state.filter == HomeFilter.ARCHIVED && state.synchronization.ready &&
                "thread/list" in state.methods && state.archivedThreads.isEmpty()) home.loadArchive()
        }
        val backToHome = !showChat && (state.filter != HomeFilter.ALL || state.selectedProject.isNotEmpty())
        val shouldHandleBack = modal != null || state.drawerOpen || state.destination != HomeDestination.HOME || showChat || backToHome
        var backProgress by remember { mutableFloatStateOf(0f) }
        val backScale by animateFloatAsState(1f - backProgress * .035f, tween(120), label = "返回预览")
        PredictiveBackHandler(enabled = shouldHandleBack) { events ->
            try {
                events.collect { backProgress = it.progress }
            } finally {
                backProgress = 0f
            }
            when {
                modal != null -> sheet.value = null
                state.drawerOpen -> setDrawer(false)
                state.destination == HomeDestination.PAIRING -> leavePairing()
                state.destination == HomeDestination.SEARCH -> home.navigate(HomeDestination.HOME)
                showChat -> showHome()
                else -> home.selectFilter(HomeFilter.ALL)
            }
        }
        val activeRunning = if (appearance.keepScreenWhileRunning) activeChat?.let { opened ->
            val running = remember(opened.viewModel) {
                opened.viewModel.uiState.map { it.activeTurn.isNotEmpty() }.distinctUntilChanged()
            }
            running.collectAsStateWithLifecycle(initialValue = false).value
        } ?: false else false
        val keepScreen = appearance.keepScreenWhileRunning && (activeRunning || state.threads.any { it.running })
        DisposableEffect(keepScreen) {
            val window = activity.window
            if (keepScreen) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            onDispose { if (keepScreen) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        val pairingVisible = state.destination == HomeDestination.PAIRING
        DisposableEffect(pairingVisible) {
            val window = activity.window
            val flag = WindowManager.LayoutParams.FLAG_SECURE
            val owned = pairingVisible && window.attributes.flags and flag == 0
            if (owned) window.addFlags(flag)
            onDispose { if (owned) window.clearFlags(flag) }
        }
        CodexRemoteTheme(darkTheme = dark, appearance = appearance) {
            Box(Modifier.fillMaxSize().background(LocalCodexColors.current.bgCanvas)) {
                AnimatedContent(state.destination, modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = backScale
                    scaleY = backScale
                }, transitionSpec = {
                    val direction = if (targetState == HomeDestination.HOME) -1 else 1
                    if (targetState == HomeDestination.PAIRING || initialState == HomeDestination.PAIRING) {
                        (fadeIn(tween(180)) + slideInVertically(tween(220)) { it * direction / 12 })
                            .togetherWith(fadeOut(tween(120)) + slideOutVertically(tween(180)) { -it * direction / 12 })
                    } else paneTransition(direction)
                }, label = "工作台页面") { destination ->
                    when (destination) {
                    HomeDestination.PAIRING -> {
                        val fields by pairing.collectAsStateWithLifecycle()
                        val error by pairingError.collectAsStateWithLifecycle()
                        val backgroundConnection by preferences.backgroundConnection.collectAsStateWithLifecycle()
                        val privacy by preferences.privateNotifications.collectAsStateWithLifecycle()
                        val shortcuts by preferences.approvalShortcuts.collectAsStateWithLifecycle()
                        val capabilities by repository.capabilities.collectAsStateWithLifecycle()
                        val compression = capabilities.features?.toJson()?.optJSONArray("compression")?.optString(0) == "gzip"
                        PairingScreen(state.connection, state.synchronization, fields, pairingActions, error = error,
                            backgroundConnection = backgroundConnection, onBackgroundConnection = ::setBackgroundConnection,
                            profiles = profiles, methods = capabilities.methods, compression = compression,
                            privateNotifications = privacy, onPrivateNotifications = preferences::setPrivateNotifications,
                            approvalShortcuts = shortcuts, onApprovalShortcuts = preferences::setApprovalShortcuts)
                    }
                    HomeDestination.SEARCH -> {
                        val results by search.uiState.collectAsStateWithLifecycle()
                        val names = remember(state.projects) { state.projects.associate { it.id to it.title } }
                        val titles = remember(state.threads, state.archivedThreads) {
                            (state.threads + state.archivedThreads).associate { it.id to it.title }
                        }
                        val visibleResults = remember(results, titles) {
                            results.copy(matches = results.matches.map { match ->
                                titles[match.id]?.let { match.copy(title = it) } ?: match
                            })
                        }
                        GlobalSearchScreen(visibleResults, names, searchActions, computer = repository.peerName())
                    }
                    HomeDestination.HOME -> WorkspaceNavigationDrawer(state, mode, homeActions, profiles, ::selectDesktop) {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            if (maxWidth >= 840.dp) {
                                val sidebarWidth = (maxWidth * .37f).coerceIn(300.dp, 420.dp)
                                Row(Modifier.fillMaxSize()) {
                                    homeState.SaveableStateProvider(homeScope) {
                                        HomeScreen(state, homeActions, Modifier.width(sidebarWidth).fillMaxHeight(),
                                            activeChat?.viewModel?.threadId, repository.peerName(),
                                            profiles = profiles, activeProfileId = state.connection.profileId, onSelectProfile = ::selectDesktop,
                                            accountLabel = accountLabel, accountSwitchPending = accountState.pending != null,
                                            onSwitchAccount = accountAction)
                                    }
                                    VerticalDivider()
                                    Box(Modifier.weight(1f).fillMaxHeight()) {
                                        ChatPaneTransition(activeChat) { opened ->
                                            if (opened != null) chatState.SaveableStateProvider(opened.key) {
                                                ChatPane(opened, false, appearance, modal == null && !state.drawerOpen, accountAction, state.projects,
                                                    state.waiting.count { it.threadId != opened.viewModel.threadId })
                                            }
                                            else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                                Text("选择会话", style = CodexTypography.bodyDefault, color = LocalCodexColors.current.textSecondary)
                                            }
                                        }
                                    }
                                }
                            } else ChatPaneTransition(activeChat) { opened ->
                                if (opened != null) chatState.SaveableStateProvider(opened.key) {
                                    ChatPane(opened, true, appearance, modal == null && !state.drawerOpen, accountAction, state.projects,
                                                    state.waiting.count { it.threadId != opened.viewModel.threadId })
                                }
                                else homeState.SaveableStateProvider(homeScope) {
                                    HomeScreen(state, homeActions, computer = repository.peerName(),
                                        profiles = profiles, activeProfileId = state.connection.profileId, onSelectProfile = ::selectDesktop,
                                        accountLabel = accountLabel, accountSwitchPending = accountState.pending != null,
                                        onSwitchAccount = accountAction)
                                }
                            }
                        }
                    }
                    }
                }
                when (val current = modal) {
                    is Sheet.Inspect -> if (state.connection.profileId == current.peer.profileId &&
                        state.synchronization.epoch == current.peer.epoch && repository.peerScope() == current.peer) {
                        WorkspaceInspectorScreen(current.request, repository,
                            canUseReference = state.synchronization.ready &&
                                (Json.string(activeChat?.record, "projectId") == current.request.projectId || "thread/start" in state.methods),
                            onUseReference = { if (repository.peerScope() == current.peer) useFileReference(current.request.projectId, it) },
                            onClose = { sheet.value = null })
                    } else LaunchedEffect(current) { if (sheet.value == current) sheet.value = null }
                    Sheet.Appearance -> AppearanceSheet(appearance, dark, preferences::setAppearance) { sheet.value = null }
                    Sheet.ChooseProject -> ProjectSelectionSheet(
                        projects = state.projects,
                        onChoose = { id ->
                            sheet.value = null
                            startThread(id)
                        },
                        onCreate = ::createProject,
                        onDismiss = { sheet.value = null },
                    )
                    is Sheet.ChooseFolder -> WorkspaceFolderSheet(
                        repository = repository,
                        onCreated = ::acceptProject,
                        onDismiss = { sheet.value = null },
                        onDesktopFallback = if (current.canPickOnDesktop) ::createProjectOnDesktop else null,
                        desktopOnly = !current.canPickOnPhone,
                    )
                    is Sheet.ManageProject -> ManageProject(current.id)
                    Sheet.Accounts -> CockpitAccountDialog(
                        desktop = repository.peerName().ifBlank { "当前电脑" },
                        state = accountState,
                        online = state.synchronization.ready && accountState.profile == state.connection.profileId,
                        hasUnsentAttachments = activeChat?.viewModel?.let { viewModel ->
                            val chatState by viewModel.uiState.collectAsStateWithLifecycle()
                            chatState.composer.attachments.isNotEmpty() || chatState.composer.preparing || chatState.composer.sending
                        } ?: false,
                        onSwitch = ::requestAccountSwitch,
                        onRefresh = accounts::manualRefresh, onRefreshAccount = accounts::refreshAccount,
                        onResumePanel = accounts::refresh, onDue = accounts::refreshDue, onPoll = accounts::poll,
                        onCheck = accounts::checkStatus,
                        onEndReview = accounts::endReview,
                        onDismiss = { sheet.value = null },
                    )
                    is Sheet.ContinueAccount -> if (stillSameAccount(current.outcome)) AlertDialog(
                        onDismissRequest = { sheet.value = null },
                        title = { Text("账号已切换") },
                        text = { Text("目前无法在新账号下打开原会话。原账号的草稿和会话已保留。") },
                        confirmButton = {
                            if (current.hasProject) TextButton(onClick = {
                                sheet.value = null
                                if (stillSameAccount(current.outcome)) startThread(current.outcome.continuation.project)
                            }) { Text("在同一项目新建会话") }
                        },
                        dismissButton = { TextButton(onClick = { sheet.value = null }) { Text("返回会话列表") } },
                    )
                    null -> Unit
                }
            }
        }
    }

    @Composable
    private fun ChatPaneTransition(
        chat: WorkspaceNavigation.Chat?,
        content: @Composable (WorkspaceNavigation.Chat?) -> Unit,
    ) {
        AnimatedContent(chat, contentKey = { it?.key.orEmpty() }, modifier = Modifier.fillMaxSize(),
            transitionSpec = { paneTransition(if (targetState == null) -1 else 1) }, label = "会话切换") { opened ->
            content(opened)
        }
    }

    @Composable
    private fun ChatPane(
        opened: WorkspaceNavigation.Chat,
        showBack: Boolean,
        appearance: AppearancePreferences,
        resultVisible: Boolean,
        onSwitchAccount: (() -> Unit)?,
        projects: List<local.codex.remote.data.model.ProjectUiState>,
        otherWaiting: Int,
    ) {
        if (!currentChat(opened)) return
        val unread by repository.unreadResults.collectAsStateWithLifecycle()
        val threadId = opened.viewModel.threadId
        val operations = remember(opened.viewModel, opened.record) { SessionThreadActions(workspace, opened.record) }
        val projectId = Json.string(opened.record, "projectId")
        ChatScreen(
            viewModel = opened.viewModel,
            onTitle = { id, title -> if (currentChat(opened)) home.rememberTitle(id, title) },
            operations = operations,
            openRequest = opened.openRequest,
            openRequestId = opened.openRequestId,
            onConsumeRequest = { navigation.consumeRequest(opened.viewModel.threadId, opened.openRequest) },
            onBack = ::showHome,
            onNewThread = ::createThread,
            otherWaiting = otherWaiting,
            sessionPicker = { dismiss ->
                val catalog by home.uiState.collectAsStateWithLifecycle()
                if (currentChat(opened) && catalog.connection.profileId == opened.desktopProfile) {
                    val recent = navigation.recentSessions(opened)
                    local.codex.remote.ui.home.SessionSwitcher(catalog, threadId, recent.keys.toList(),
                        recent.filterValues { it }.keys, dismiss) { id ->
                        if (currentChat(opened) && home.uiState.value.threads.any { it.id == id }) showThread(id)
                    }
                }
            },
            onOpenThread = { thread ->
                if (currentChat(opened)) {
                    workspace.appendThread(thread)
                    showChat(thread)
                }
            },
            onCamera = { device.photo(opened.viewModel.threadId) },
            onGallery = { device.gallery(opened.viewModel.threadId) },
            onDocuments = { device.documents(opened.viewModel.threadId) },
            showBack = showBack,
            dismissKeyboardAfterSend = appearance.dismissKeyboardAfterSend,
            projectId = projectId,
            projectRoot = projects.firstOrNull { it.id == projectId }?.roots?.firstOrNull().orEmpty(),
            unreadTurn = unread.turns[threadId].takeIf { resultVisible && unread.profileId == opened.desktopProfile },
            onResultSeen = { turn ->
                if (currentChat(opened) && navigation.chat.value?.viewModel === opened.viewModel && sheet.value == null &&
                    home.uiState.value.destination == HomeDestination.HOME && !home.uiState.value.drawerOpen) {
                    repository.markResultSeen(opened.desktopProfile, threadId, turn)
                }
            },
            onOpenInspector = { tab, file, line -> openInspector(projectId, tab, file, line) },
            onSwitchAccount = onSwitchAccount,
        )
    }

    @Composable
    private fun ManageProject(id: String) {
        val details = remember(id) { workspace.projectDetails(id) }
        val title = Json.string(details, "name")
        val path = Json.string(details, "path")
        val canRename = workspace.ready() && workspace.supports("project/update")
        var name by remember(id) { mutableStateOf(title) }
        AlertDialog(
            onDismissRequest = { sheet.value = null },
            title = { Text(if (canRename) "重命名项目" else title) },
            text = {
                if (canRename) {
                    OutlinedTextField(name, { name = it.take(120) }, label = { Text("项目名称") },
                        supportingText = if (path.isEmpty()) null else ({ Text(path) }), singleLine = true)
                } else if (path.isNotEmpty()) Text(path)
            },
            confirmButton = {
                if (canRename) TextButton(
                    enabled = name.isNotBlank() && name.trim() != title,
                    onClick = {
                        sheet.value = null
                        renameProject(id, name.trim())
                    },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { sheet.value = null }) { Text("关闭") } },
        )
    }
}


internal class WorkspaceNavigation : ViewModel() {
    data class Chat(val record: JSONObject, val viewModel: ChatViewModel, val desktopProfile: String,
                    val peerGeneration: Long, val accountScope: String, val openRequest: Int = 0, val openRequestId: String? = null) {
        val key: String get() = "$desktopProfile/$accountScope/$peerGeneration/${viewModel.threadId}"
    }

    val chat = MutableStateFlow<Chat?>(null)
    var revision = 0L
        private set
    var restored = false
    private data class SessionKey(val profile: String, val generation: Long, val thread: String)
    private data class SavedSession(val store: ViewModelStore, val model: ChatViewModel)
    private val sessions = LinkedHashMap<SessionKey, SavedSession>(16, .75f, true)

    // Sessions can still be uploading after the user returns to the drawer.
    fun hasActiveTransfer() = blocksPeerChange(sessions.values.asSequence().map { it.model.uiState.value.composer })

    fun recentSessions(opened: Chat): Map<String, Boolean> = buildMap {
        for ((key, saved) in sessions.entries.toList().asReversed()) {
            if (key.profile != opened.desktopProfile || key.generation != opened.peerGeneration) continue
            val draft = saved.model.uiState.value.composer
            put(key.thread, draft.text.isNotBlank() || draft.quote.isNotBlank() || draft.attachments.isNotEmpty())
        }
    }

    fun advance() { revision++ }

    fun openChat(record: JSONObject, factory: ViewModelProvider.Factory, desktopProfile: String, generation: Long,
                 accountScope: String, pending: Boolean, requestId: String?) {
        closeChat()
        val key = SessionKey(desktopProfile, generation, Json.string(record, "id"))
        val model = sessions.getOrPut(key) {
            val store = ViewModelStore()
            SavedSession(store, ViewModelProvider(store, factory)[ChatViewModel::class.java])
        }.model
        chat.value = Chat(record, model, desktopProfile, generation, accountScope, if (pending) 1 else 0, requestId)
        val idle = sessions.entries.filter { it.key != key && !it.value.model.hasUnfinishedComposerWork() }
        for (entry in idle.take((sessions.size - 8).coerceAtLeast(0))) sessions.remove(entry.key)?.store?.clear()
    }

    fun consumeRequest(threadId: String, request: Int) {
        val opened = chat.value ?: return
        if (opened.viewModel.threadId == threadId && opened.openRequest == request) chat.value = opened.copy(openRequest = 0, openRequestId = null)
    }

    fun closeChat() {
        advance()
        chat.value?.viewModel?.let { model ->
            model.flushComposerDraft()
            model.flushCache()
            model.closeMediaPreview()
        }
        chat.value = null
    }

    fun clearPeer() {
        closeChat()
        sessions.values.forEach { it.store.clear() }
        sessions.clear()
    }

    override fun onCleared() { clearPeer() }
}

internal fun blocksPeerChange(composers: Sequence<ComposerUiState>): Boolean =
    composers.any { it.preparing || it.sending || it.upload != null }

internal fun ownsSavedDesktopState(savedProfile: String?, activeProfile: String?): Boolean =
    !savedProfile.isNullOrEmpty() && savedProfile == activeProfile

private fun paneTransition(direction: Int) =
    (fadeIn(tween(165)) + slideInHorizontally(tween(220)) { it * direction / 10 })
        .togetherWith(fadeOut(tween(120)) + slideOutHorizontally(tween(180)) { -it * direction / 10 })

private fun ConnectionConfig?.toValues() = if (this == null) PairingValues()
else PairingValues(endpoint, token, encodedKey(), isLanEndpoint, fallbackEndpoint(), name(), id())

private fun ThreadUiState.threadRecord() =
    Json.of("id", id, "name", title, "projectId", projectId, "cwd", workingDirectory, "updatedAt", updatedAt)

// A missing sidebar row is different from a verified row with no project.
// A directory match supplies a label only, never authority for file actions.
internal fun resolveChatProject(projects: List<ProjectUiState>, sidebarId: String?, fallbackId: String,
                                cwd: String): Pair<String, String> {
    val id = sidebarId ?: fallbackId
    if (sidebarId == "") return "" to "未归入项目"
    projects.firstOrNull { it.id == id && id.isNotBlank() }?.let { return id to it.title }
    fun path(raw: String): String {
        val value = raw.replace('\\', '/').trimEnd('/')
        return if (value.getOrNull(1) == ':' || value.startsWith("//")) value.lowercase() else value
    }
    val directory = path(cwd)
    val match = projects.filter { project -> directory.isNotEmpty() && project.roots.any { path(it) == directory } }.singleOrNull()
    return id to (match?.title ?: if (id.isEmpty()) "正在同步项目" else "正在同步项目名称")
}
