package local.codex.remote.ui.chat

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import local.codex.remote.RemoteLink
import local.codex.remote.SessionThreadActions
import local.codex.remote.Timeline
import local.codex.remote.data.local.PreferencesStore
import local.codex.remote.data.local.PromptTemplate
import local.codex.remote.data.local.builtInPrompts
import local.codex.remote.data.model.SessionTab
import local.codex.remote.ui.components.LocalMarkdownFileLink
import local.codex.remote.ui.components.MarkdownFileLinks
import local.codex.remote.ui.components.WorkspaceTab
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.components.relativeProjectPath
import local.codex.remote.ui.home.StatusDot
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import local.codex.remote.ui.workspace.InspectorPage
import local.codex.remote.ui.workspace.projectFilesMethod
import local.codex.remote.ui.workspace.projectGitStatusMethod
import org.json.JSONObject

private sealed interface ChatOverlay {
    data object More : ChatOverlay
    data object Attach : ChatOverlay
    data object Permissions : ChatOverlay
    data object Models : ChatOverlay
    data object Templates : ChatOverlay
    data object Export : ChatOverlay
    data object Queue : ChatOverlay
    data object Pending : ChatOverlay
    data object Switch : ChatOverlay
    data object Search : ChatOverlay
    data object Rename : ChatOverlay
    data object Project : ChatOverlay
    data object Section : ChatOverlay
    data object Goal : ChatOverlay
    data object Review : ChatOverlay
    data class Approval(val id: String) : ChatOverlay
    data class Confirm(val title: String, val body: String, val button: String, val execute: suspend () -> Unit) : ChatOverlay
}

@Composable
internal fun ChatScreen(
    viewModel: ChatViewModel,
    operations: SessionThreadActions,
    openRequest: Int,
    openRequestId: String? = null,
    onConsumeRequest: () -> Unit,
    onBack: () -> Unit,
    onNewThread: () -> Unit,
    onOpenThread: (JSONObject) -> Unit,
    sessionPicker: @Composable (() -> Unit) -> Unit,
    onCamera: () -> Unit,
    onGallery: () -> Unit,
    onDocuments: () -> Unit,
    showBack: Boolean = true,
    dismissKeyboardAfterSend: Boolean = true,
    projectId: String = "",
    projectRoot: String = "",
    unreadTurn: String? = null,
    onResultSeen: (String) -> Unit = {},
    onTitle: (String, String) -> Unit = { _, _ -> },
    onOpenInspector: (InspectorPage, String, Int?) -> Unit = { _, _, _ -> },
    onSwitchAccount: (() -> Unit)? = null,
    otherWaiting: Int = 0,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.checkDesktopTitle() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(viewModel, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { viewModel.watchVisibleHistory() }
    }
    LaunchedEffect(viewModel, state.title) { onTitle(state.threadId, state.title) }
    val tabs = rememberSaveableStateHolder()
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val colors = CodexTheme.colors
    val snackbar = remember { SnackbarHostState() }
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    val preferences = remember(context) { PreferencesStore.get(context) }
    val customPrompts by preferences.customPrompts.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var sheet by remember { mutableStateOf<ChatOverlay?>(null) }
    var jumpToLatest by remember(state.threadId) { mutableStateOf(false) }
    var revealRow by remember { mutableStateOf<String?>(null) }
    var revealFile by remember { mutableStateOf<String?>(null) }
    val diffPaths = remember(state.diffDocument) { state.diffDocument.files.map { it.path }.toSet() }
    val canInspect = state.ready && projectId.isNotBlank() && projectFilesMethod in state.methods
    val canUseGit = canInspect && projectGitStatusMethod in state.methods
    val download = rememberPhoneDownload(viewModel)
    val fileLinks = remember(download, diffPaths, viewModel, canInspect, onOpenInspector, projectRoot) {
        fun target(path: String) = relativeProjectPath(path, projectRoot)
        MarkdownFileLinks({ turn, part -> download(PhoneFile("", part.name(), media = part, turn = turn)) },
            { path, name -> download(PhoneFile(path, name)) }, { path -> target(path)?.let { it in diffPaths || canInspect } == true }) { file ->
            val path = target(file.path) ?: return@MarkdownFileLinks
            viewModel.dismissOutput()
            if (path in diffPaths && (file.line == null || !canInspect)) {
                revealFile = path
                viewModel.selectTab(SessionTab.DIFF)
            } else if (canInspect) onOpenInspector(InspectorPage.FILES, path, file.line)
        }
    }
    var focusComposer by remember { mutableStateOf(false) }
    val openThread by rememberUpdatedState(onOpenThread)
    val handleComposerFocus = remember { { focusComposer = false } }
    val changedFiles = state.diffDocument.files.size
    val running = state.activeTurn.isNotEmpty() || state.threadRunning || Timeline.isRunningStatus(state.latestStatus)
    val readyToSend = state.ready && state.connection.state == RemoteLink.State.ONLINE
    val connection = chatConnectionStatus(state.connection.state, readyToSend, running, state.sidecar)

    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val speech = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
            if (speech.isNotBlank()) {
                viewModel.appendDraft(speech)
                focusComposer = true
            }
        }
    }
    fun startVoice() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, java.util.Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "说出要发给 Codex 的消息")
        }
        try { voice.launch(intent) }
        catch (_: ActivityNotFoundException) { scope.launch { snackbar.showSnackbar("此设备没有可用的系统语音识别。") } }
    }
    fun useTemplate(template: PromptTemplate) {
        sheet = null
        if (slashQuery(viewModel.uiState.value.composer.text) != null) viewModel.editDraft(template.prompt)
        else viewModel.appendDraft(template.prompt)
        focusComposer = true
    }

    fun openSheet(next: ChatOverlay) {
        focus.clearFocus()
        sheet = next
    }

    fun closeSheet() { sheet = null }

    fun openPending() {
        val first = state.pending.firstOrNull() ?: return
        openSheet(if (state.pending.size == 1) ChatOverlay.Approval(first.id) else ChatOverlay.Pending)
    }

    fun runAction(success: String? = null, execute: suspend () -> Unit) {
        scope.launch {
            try {
                execute()
                if (success != null) snackbar.showSnackbar(success)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unknown: local.codex.remote.data.remote.OutcomeUnknown) {
                viewModel.showUncertainOperation(unknown)
            } catch (failure: Exception) {
                snackbar.showSnackbar(failure.message?.take(500) ?: "操作未完成。")
            }
        }
    }

    LaunchedEffect(openRequest, openRequestId, state.pending.map { it.id }) {
        if (openRequest > 0 && state.pending.isNotEmpty()) {
            if (openRequestId == null) {
                openPending()
                onConsumeRequest()
            } else if (state.pending.any { it.id == openRequestId }) {
                openSheet(ChatOverlay.Approval(openRequestId))
                onConsumeRequest()
            }
        }
        val current = sheet as? ChatOverlay.Approval
        if (current != null && state.pending.none { it.id == current.id }) closeSheet()
    }
    LaunchedEffect(state.speedNotice) {
        if (state.speedNotice.isNotBlank()) {
            snackbar.showSnackbar(state.speedNotice)
            viewModel.clearSpeedNotice()
        }
    }
    LaunchedEffect(state.actionError) {
        if (state.actionError.isNotEmpty() && sheet !is ChatOverlay.Approval) {
            snackbar.showSnackbar(state.actionError)
            viewModel.clearActionError()
        }
    }
    LaunchedEffect(state.history.cacheNotice) {
        if (state.history.cacheNotice.isNotBlank()) snackbar.showSnackbar(state.history.cacheNotice)
    }

    val messages = remember(viewModel, operations, scope, focus) {
        val onFork: (String) -> Unit = { turn -> runAction { openThread(operations.fork(turn)) } }
        val onRevert: (String) -> Unit = { turn ->
            openSheet(ChatOverlay.Confirm("回退到这一轮之前", "桌面原会话将恢复到这轮开始前的状态。", "回退") {
                operations.revert(turn)
                viewModel.refreshAfterRevert()
            })
        }
        ChatMessageActions(
            onQuote = {
                viewModel.quote(it)
                focusComposer = true
            },
            onEdit = {
                viewModel.editDraft(it)
                focusComposer = true
            },
            onBranch = onFork,
            onRevert = onRevert,
            onAnswer = viewModel::answerMessage,
            onLoadEarlier = viewModel::loadEarlier,
            onOpenOutput = { viewModel.loadOutput(it.id()) },
            onOpenImage = { viewModel.previewDesktopImage(it.id()) },
            onOpenAttachedImage = viewModel::previewAttachedImage,
            onRetryHistory = viewModel::refresh,
            onOpenDiffFile = { path -> revealFile = path; viewModel.selectTab(SessionTab.DIFF) },
            onStarterPrompt = { prompt -> viewModel.editDraft(prompt); focusComposer = true },
        )
    }
    val composer = remember(viewModel, focus, voice) {
        ChatComposerActions(
            onTextChange = viewModel::editDraft,
            readDraft = { viewModel.uiState.value.composer.text },
            onClearQuote = { viewModel.quote("") },
            onAttachments = { openSheet(ChatOverlay.Attach) },
            onRemoveAttachment = viewModel::removeAttachment,
            onPreviewAttachment = viewModel::previewAttachment,
            onCancelUpload = viewModel::cancelAttachmentWork,
            onChooseModel = {
                viewModel.loadModels()
                openSheet(ChatOverlay.Models)
            },
            onQueue = {
                viewModel.refreshQueue()
                openSheet(ChatOverlay.Queue)
            },
            onSend = viewModel::send,
            onVoice = ::startVoice,
            onTemplates = { openSheet(ChatOverlay.Templates) },
            onPermissions = { openSheet(ChatOverlay.Permissions) },
            onStop = {
                openSheet(ChatOverlay.Confirm("停止这一轮", "Codex 当前正在桌面上执行。", "停止", viewModel::stopCurrentTurn))
            },
        )
    }

    fun openCompact() {
        openSheet(ChatOverlay.Confirm("整理上下文", "Codex 会压缩原会话的上下文。", "开始整理", operations::compact))
    }

    val slashActions = buildSet {
        add(SlashCommand.DIFF)
        if (canInspect) add(SlashCommand.FILES)
        if (canUseGit) add(SlashCommand.GIT)
        if (state.ready && "model/list" in state.methods) add(SlashCommand.MODEL)
        if (state.ready && "thread/queue/list" in state.methods) add(SlashCommand.QUEUE)
        if (state.ready && !running && "review/start" in state.methods) add(SlashCommand.REVIEW)
        if (state.ready && !running && "thread/compact/start" in state.methods) add(SlashCommand.COMPACT)
    }
    fun runSlash(command: SlashCommand) {
        if (command !in slashActions) return
        viewModel.editDraft("")
        when (command) {
            SlashCommand.REVIEW -> openSheet(ChatOverlay.Review)
            SlashCommand.COMPACT -> openCompact()
            SlashCommand.DIFF -> { focus.clearFocus(); viewModel.selectTab(SessionTab.DIFF) }
            SlashCommand.FILES -> { focus.clearFocus(); onOpenInspector(InspectorPage.FILES, "", null) }
            SlashCommand.GIT -> { focus.clearFocus(); onOpenInspector(InspectorPage.GIT, "", null) }
            SlashCommand.QUEUE -> composer.onQueue()
            SlashCommand.MODEL -> composer.onChooseModel()
        }
    }

    Column(
        Modifier.fillMaxSize().background(colors.surfaceBase)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .navigationBarsPadding().imePadding(),
    ) {
        ChatTopBar(remember(state.title) { compactPreview(state.title) }, state.projectName, connection, readyToSend && "thread/start" in state.methods,
            onBack, onNewThread, showBack, onTitle = {
                revealRow = null
                jumpToLatest = true
                viewModel.selectTab(SessionTab.CONVERSATION)
            }) { openSheet(ChatOverlay.More) }
        ChatTabs(state.tab, running, changedFiles, otherWaiting, viewModel::selectTab,
            onSearch = { openSheet(ChatOverlay.Search) }, onSwitch = { openSheet(ChatOverlay.Switch) })
        androidx.compose.material3.HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
        Box(Modifier.fillMaxWidth().weight(1f)) {
            tabs.SaveableStateProvider(state.tab.name) {
                when (state.tab) {
                    SessionTab.CONVERSATION -> CompositionLocalProvider(LocalMarkdownFileLink provides fileLinks) {
                        ChatMessageList(state, messages, Modifier.fillMaxSize(), focusRowId = revealRow, onFocusConsumed = { revealRow = null },
                            jumpToLatest = jumpToLatest, onJumpHandled = { jumpToLatest = false },
                            unreadTurn = unreadTurn.takeIf { sheet == null && state.output == null && state.mediaPreview == null },
                            onResultSeen = onResultSeen)
                    }
                    SessionTab.ACTIVITY -> CompositionLocalProvider(LocalMarkdownFileLink provides fileLinks) {
                        ChatActivityList(state, messages, Modifier.fillMaxSize(), focusRowId = revealRow, onFocusConsumed = { revealRow = null })
                    }
                    SessionTab.DIFF -> DiffScreen(
                        state = state,
                        modifier = Modifier.fillMaxSize(),
                        focusFile = revealFile,
                        onFocusConsumed = { revealFile = null },
                        onAskAboutFile = { path ->
                            val prefix = "@$path "
                            val current = viewModel.uiState.value.composer.text
                            viewModel.editDraft(if (current.isBlank()) prefix else "$prefix\n$current")
                            viewModel.selectTab(SessionTab.CONVERSATION)
                            focusComposer = true
                        },
                    )
                }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
        state.pending.firstOrNull()?.let { request ->
            PendingApprovalCard(
                request = request, enabled = state.ready, onOpen = ::openPending, onDecision = viewModel::resolveApproval,
                submitting = state.resolvingRequestId == request.id,
                additionalCount = (state.pending.size - 1).coerceAtLeast(0),
                compact = keyboardVisible,
                modifier = Modifier.padding(horizontal = CodexSpacing.pageHorizontal),
            )
        }
        if (state.tab == SessionTab.CONVERSATION && state.history.error.isNotBlank() &&
            !state.history.loading && state.rows.isNotEmpty() && state.ready) {
            Row(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal),
                verticalAlignment = Alignment.CenterVertically) {
                Text("消息可能未同步完整", Modifier.weight(1f),
                    style = CodexTypography.captionMeta, color = colors.statusPending)
                androidx.compose.material3.TextButton(onClick = viewModel::refresh) { Text("重新同步") }
            }
        }
        if (state.uncertainOperationId != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal),
                verticalAlignment = Alignment.CenterVertically) {
                Text("上一项操作待确认。请先核对原会话。", Modifier.weight(1f),
                    style = CodexTypography.captionMeta, color = colors.textSecondary)
                androidx.compose.material3.TextButton(onClick = {
                    openSheet(ChatOverlay.Confirm("结束回执等待", "请确认你已检查桌面原会话的执行结果。",
                        "我已核对", viewModel::acknowledgeUncertainOperation))
                }) { Text("核对结果") }
            }
        }
        if (state.draftNotice.isNotEmpty()) {
            Text(state.draftNotice, Modifier.padding(horizontal = CodexSpacing.pageHorizontal),
                style = CodexTypography.captionMeta, color = colors.statusPending)
        }
        if (state.quotaExhausted && onSwitchAccount != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal),
                verticalAlignment = Alignment.CenterVertically) {
                Text("当前账号额度已用尽", Modifier.weight(1f), color = colors.statusPending, style = CodexTypography.captionMeta)
                androidx.compose.material3.TextButton(onClick = onSwitchAccount) { Text("切换账号") }
            }
        }
        if (state.tab == SessionTab.CONVERSATION) {
            ChatComposer(
                threadId = state.threadId, composer = state.composer, ready = readyToSend, running = running,
                connection = connection,
                activeTurn = state.activeTurn, methods = state.methods, maxAttachments = state.attachmentLimits.maxCount,
                modelDisplayName = state.models.items.firstOrNull { it.id == state.composer.model }?.title,
                focusRequested = focusComposer, onFocusHandled = handleComposerFocus, actions = composer,
                dismissKeyboardAfterSend = dismissKeyboardAfterSend,
                availableCommands = slashActions, promptTemplates = customPrompts + builtInPrompts,
                onSlash = ::runSlash, onUseTemplate = ::useTemplate,
                error = state.actionError.takeIf { sheet !is ChatOverlay.Approval }.orEmpty(),
                onRetrySynchronization = if (connection == ChatConnectionStatus.SYNCING &&
                    (state.threadSyncError.isNotBlank() || state.history.error.isNotBlank())) viewModel::refresh else null,
            )
        }
    }

    when (val current = sheet) {
        ChatOverlay.Switch -> sessionPicker(::closeSheet)
        ChatOverlay.More -> {
            fun action(kind: ChatActionKind, label: String, method: String? = null, idle: Boolean = false, run: () -> Unit): ChatAction {
                val enabled = (method == null || state.ready && method in state.methods) && (!idle || !running)
                return ChatAction(kind, label, run, enabled)
            }
            val archived = operations.archived
            val available = listOfNotNull(
                unreadTurn?.let { turn -> action(ChatActionKind.MARK_READ, "标为已读") { onResultSeen(turn) } },
                action(ChatActionKind.REFRESH, "刷新会话") { closeSheet(); viewModel.refresh() },
                action(ChatActionKind.PERMISSIONS, "会话权限") { openSheet(ChatOverlay.Permissions) },
                action(ChatActionKind.SEARCH, "查找会话内容") { openSheet(ChatOverlay.Search) },
                ChatAction(ChatActionKind.EXPORT, "导出为 Markdown", { openSheet(ChatOverlay.Export) },
                    enabled = state.history.loaded && state.rows.isNotEmpty()),
                ChatAction(ChatActionKind.WORKSPACE, "代码与 Git", {
                    closeSheet()
                    onOpenInspector(InspectorPage.FILES, "", null)
                }, enabled = canInspect),
                action(ChatActionKind.QUEUE, "待发送队列", "thread/queue/list", run = composer.onQueue),
                action(ChatActionKind.REVIEW, "代码审查", "review/start", idle = true) { openSheet(ChatOverlay.Review) },
                action(ChatActionKind.RENAME, "重命名会话", "thread/name/set") { openSheet(ChatOverlay.Rename) },
                action(ChatActionKind.PIN, if (operations.pinned) "取消置顶" else "置顶会话", "remote/thread/pin") {
                    closeSheet()
                    runAction { operations.pin(!operations.pinned) }
                },
                action(ChatActionKind.MOVE_PROJECT, "移动到项目", "thread/metadata/update") { openSheet(ChatOverlay.Project) },
                action(ChatActionKind.MOVE_SECTION, "移动到会话分组", "thread/section/move") { openSheet(ChatOverlay.Section) },
                action(ChatActionKind.GOAL, "会话目标", "thread/goal/get") { openSheet(ChatOverlay.Goal) },
                action(ChatActionKind.FORK, "从当前分支新建", "thread/fork") {
                    closeSheet()
                    runAction { onOpenThread(operations.fork()) }
                },
                action(ChatActionKind.COMPACT, "整理上下文", "thread/compact/start", idle = true, run = ::openCompact),
                action(if (archived) ChatActionKind.RESTORE else ChatActionKind.ARCHIVE,
                    if (archived) "恢复会话" else "归档会话", if (archived) "thread/unarchive" else "thread/archive", idle = true) {
                    val verb = if (archived) "恢复" else "归档"
                    openSheet(ChatOverlay.Confirm(verb + "原会话", "此操作会同步到桌面。", verb) {
                        operations.archive(!archived)
                        if (!archived) onBack()
                    })
                },
            )
            val accountAction = onSwitchAccount?.let { handler -> action(ChatActionKind.ACCOUNT, "切换 Codex 账号", run = handler) }
            ChatActionsSheet((listOfNotNull(accountAction) + available)
                .filter { it.kind != ChatActionKind.WORKSPACE || projectId.isNotBlank() && projectFilesMethod in state.methods }, ::closeSheet)
        }
        ChatOverlay.Attach -> ChatAttachmentSheet(state, ::closeSheet,
            { closeSheet(); onCamera() }, { closeSheet(); onGallery() }, { closeSheet(); onDocuments() })
        ChatOverlay.Templates -> PromptTemplatesSheet(customPrompts, preferences::setCustomPrompts, ::useTemplate, ::closeSheet)
        ChatOverlay.Export -> ChatExportDialog(context, viewModel::exportSource, ::closeSheet)
        ChatOverlay.Permissions -> {
            val supported = permissionRead in state.methods && permissionWrite in state.methods
            LaunchedEffect(viewModel, state.ready, supported) {
                if (state.ready && supported) viewModel.loadPermissions()
            }
            val permissions by viewModel.permissions.collectAsState()
            PermissionSheet(permissions, state.ready, supported, ::closeSheet, viewModel::loadPermissions, viewModel::setPermissions)
        }
        ChatOverlay.Models -> ChatModelSheet(state, ::closeSheet, viewModel::loadModels) { model, effort, speed ->
            viewModel.selectModel(model, effort, speed)
            closeSheet()
        }
        ChatOverlay.Queue -> ChatQueueSheet(state, ::closeSheet, viewModel::refreshQueue,
            viewModel::updateQueue, viewModel::moveQueue, viewModel::deleteQueue, viewModel::startQueue) {
            closeSheet()
            viewModel.selectTab(SessionTab.CONVERSATION)
            focusComposer = true
        }
        ChatOverlay.Pending -> PendingRequestsSheet(state.pending, ::closeSheet) { id -> openSheet(ChatOverlay.Approval(id)) }
        is ChatOverlay.Approval -> state.pending.firstOrNull { it.id == current.id }?.let { request ->
            ApprovalSheet(request, state.ready, onDismiss = { viewModel.clearActionError(); closeSheet() },
                viewModel::resolveApproval, viewModel::resolveQuestions,
                submitting = state.resolvingRequestId == request.id, error = state.actionError,
                computer = viewModel.currentComputerName(), project = state.projectName,
                onDenyAndSteer = { requestId, guidance ->
                    viewModel.resolveApproval(requestId, "decline")
                    if (guidance.isNotBlank()) {
                        viewModel.editDraft(guidance)
                        focusComposer = true
                    }
                    closeSheet()
                })
        }
        ChatOverlay.Search -> ChatHistorySearchSheet(state.rows, state.history, state.ready,
            viewModel::loadEarlierForSearch, ::closeSheet) { row ->
            closeSheet()
            revealRow = row.id()
            val fromConversation = row.type() in setOf("userMessage", "agentMessage")
            viewModel.selectTab(if (fromConversation) SessionTab.CONVERSATION else SessionTab.ACTIVITY)
        }
        ChatOverlay.Rename -> ChatTextDialog("重命名会话", "会话标题", state.title, "保存", 240, ::closeSheet) { name ->
            closeSheet()
            runAction {
                operations.rename(name)
                viewModel.renamed(name)
            }
        }
        ChatOverlay.Project -> ChatDestinationSheet("移动到项目", "移出项目", operations.projects(), ::closeSheet) { id ->
            closeSheet()
            runAction("已更新会话项目") { operations.moveToProject(id) }
        }
        ChatOverlay.Section -> ChatDestinationSheet("移动到会话分组", "移出分组", operations.sections(), ::closeSheet) { id ->
            closeSheet()
            runAction("已更新会话分组") { operations.moveToSection(id) }
        }
        ChatOverlay.Goal -> ChatGoalDialog(operations, ::closeSheet) { objective ->
            closeSheet()
            runAction { operations.saveObjective(objective) }
        }
        ChatOverlay.Review -> ChatReviewDialog(::closeSheet) { kind, ref ->
            closeSheet()
            runAction("已启动代码审查") { operations.review(kind, ref) }
        }
        is ChatOverlay.Confirm -> ChatConfirmDialog(current.title, current.body, current.button, ::closeSheet) {
            closeSheet()
            runAction(execute = current.execute)
        }
        null -> Unit
    }
    state.output?.let {
        CompositionLocalProvider(LocalMarkdownFileLink provides fileLinks) { ChatOutputDialog(it, viewModel::dismissOutput) }
    }
    state.mediaPreview?.let { preview ->
        ChatMediaDialog(preview, viewModel::dismissMediaPreview) {
            download(PhoneFile("", preview.title.substringBeforeLast('.') + ".png", preview.bitmap))
        }
    }
    DownloadStatus(viewModel.downloads, download)
}

internal enum class ChatConnectionStatus(val label: String, val draftHint: String = "") {
    PHONE_OFFLINE("手机已断网", "手机网络已断开，草稿会保存在手机。"),
    CONNECTING("正在连接", "正在连接电脑，草稿会保存在手机。"),
    RECONNECTING("正在重连", "正在重连电脑，草稿会保存在手机。"),
    WAITING_FOR_PC("等待电脑上线", "等待电脑上线，草稿会保存在手机。"),
    REJECTED("连接验证失败", "连接验证失败，草稿会保存在手机。"),
    UNPAIRED("未连接电脑", "未连接电脑，草稿会保存在手机。"),
    SYNCING("正在同步"),
    LIMITED("备用连接", "桌面正在使用的会话可能无法发送，请等任务结束后重启 Codex。"),
    CONNECTED("桌面已连接"),
    RUNNING("执行中"),
}

internal fun chatConnectionStatus(state: RemoteLink.State, ready: Boolean, running: Boolean, sidecar: Boolean = false) = when (state) {
    RemoteLink.State.NO_NETWORK -> ChatConnectionStatus.PHONE_OFFLINE
    RemoteLink.State.RETRYING -> ChatConnectionStatus.RECONNECTING
    RemoteLink.State.CONNECTING -> ChatConnectionStatus.CONNECTING
    RemoteLink.State.PEER_OFFLINE -> ChatConnectionStatus.WAITING_FOR_PC
    RemoteLink.State.REJECTED -> ChatConnectionStatus.REJECTED
    RemoteLink.State.UNPAIRED -> ChatConnectionStatus.UNPAIRED
    RemoteLink.State.ONLINE -> when {
        !ready -> ChatConnectionStatus.SYNCING
        running -> ChatConnectionStatus.RUNNING
        sidecar -> ChatConnectionStatus.LIMITED
        else -> ChatConnectionStatus.CONNECTED
    }
}

@Composable
internal fun ChatTopBar(
    title: String, projectName: String, status: ChatConnectionStatus, canStart: Boolean,
    onBack: () -> Unit, onNewThread: () -> Unit,
    showBack: Boolean, onTitle: () -> Unit, onMore: () -> Unit,
) {
    val colors = CodexTheme.colors
    val dotColor = when (status) {
        ChatConnectionStatus.CONNECTED -> colors.statusOnline
        ChatConnectionStatus.RUNNING, ChatConnectionStatus.SYNCING -> colors.statusRunning
        ChatConnectionStatus.REJECTED -> colors.statusDanger
        else -> colors.statusPending
    }
    Surface(color = colors.surfaceBase) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = CodexSpacing.small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showBack) IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = colors.textPrimary)
            }
            Column(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(CodexShapes.card).clickable(
                    onClickLabel = "回到会话最新消息", onClick = onTitle,
                ).padding(horizontal = CodexSpacing.small, vertical = CodexSpacing.grid),
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
            ) {
                Text(title.ifBlank { "未命名会话" }, Modifier.semantics { heading() },
                    color = colors.textPrimary, style = CodexTypography.screenTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
                    ) {
                        StatusDot(dotColor, status == ChatConnectionStatus.RUNNING, 6.dp)
                        Text(status.label, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = CodexTypography.captionMeta, color = colors.textSecondary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (projectName.isNotBlank()) {
                        Text("·", style = CodexTypography.captionMeta, color = colors.textTertiary)
                        Text(projectName, Modifier.weight(1f), style = CodexTypography.captionMeta,
                            color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    }
                }
            }
            IconButton(onClick = onNewThread, enabled = canStart) {
                Icon(Icons.Rounded.EditNote, "新建会话", tint = if (canStart) colors.textPrimary else colors.textTertiary)
            }
            IconButton(onClick = onMore) { Icon(Icons.Rounded.MoreHoriz, "会话操作", tint = colors.textPrimary) }
        }
    }
}

@Composable
private fun ChatTabs(active: SessionTab, running: Boolean, files: Int, otherWaiting: Int, onSelect: (SessionTab) -> Unit,
                     onSearch: () -> Unit, onSwitch: () -> Unit) {
    val colors = CodexTheme.colors
    val scale = LocalDensity.current.fontScale
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
        val showSearch = maxWidth >= 316.dp * scale.coerceAtLeast(1f)
        Row(Modifier.fillMaxWidth().background(colors.surfaceBase), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onSwitch) {
                Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    val label = if (otherWaiting > 0) "切换会话，其他会话有 $otherWaiting 项待处理" else "切换会话"
                    Icon(Icons.Rounded.SwapHoriz, label, Modifier.size(21.dp),
                        tint = if (otherWaiting > 0) colors.statusPending else colors.textSecondary)
                    if (otherWaiting > 0) Box(Modifier.align(Alignment.TopEnd).size(8.dp)
                        .background(colors.statusPending, CodexShapes.pill))
                }
            }
            Row(Modifier.selectableGroup().weight(1f)) {
                SessionTab.entries.forEach { tab ->
                    val title = when (tab) {
                        SessionTab.CONVERSATION -> "对话"
                        SessionTab.ACTIVITY -> "执行过程"
                        SessionTab.DIFF -> "文件变更"
                    }
                    WorkspaceTab(
                        label = title, selected = active == tab, onClick = { onSelect(tab) },
                        modifier = Modifier.weight(1f),
                        leading = {
                            if (tab == SessionTab.ACTIVITY && running) StatusDot(colors.statusRunning, true, 6.dp)
                        },
                        trailing = {
                            if (tab == SessionTab.DIFF && files > 0 && LocalDensity.current.fontScale <= 1.15f) {
                                Text(if (files > 99) "99+" else files.toString(),
                                    Modifier.background(colors.accentSoftBg, CodexShapes.badge).padding(horizontal = 5.dp, vertical = 1.dp),
                                    style = CodexTypography.captionMeta, color = colors.accentPrimary, maxLines = 1)
                            }
                        },
                    )
                }
            }
            if (showSearch) IconButton(onClick = onSearch) {
                Icon(Icons.Rounded.Search, "在对话中查找", Modifier.size(20.dp), tint = colors.textSecondary)
            }
        }
    }
}
