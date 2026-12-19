package local.codex.remote.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.Image as ImageIcon
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import local.codex.remote.data.local.PromptTemplate
import local.codex.remote.data.model.AttachmentUiState
import local.codex.remote.data.model.ComposerUiState
import local.codex.remote.data.model.ResponseSpeed
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import local.codex.remote.ui.theme.FullScreenDialogBars

@Immutable
data class ChatComposerActions(
    val onTextChange: (String) -> Unit,
    val readDraft: () -> String,
    val onClearQuote: () -> Unit,
    val onAttachments: () -> Unit,
    val onRemoveAttachment: (String) -> Unit,
    val onPreviewAttachment: (String) -> Unit,
    val onCancelUpload: () -> Unit,
    val onChooseModel: () -> Unit,
    val onQueue: () -> Unit,
    val onSend: (SendMode) -> Unit,
    val onStop: () -> Unit,
    val onVoice: () -> Unit = {},
    val onTemplates: () -> Unit = {},
    val onPermissions: () -> Unit = {},
)

internal const val maxDraftCharacters = 24_000
internal const val draftLimitMessage = "粘贴内容超过 24,000 个字符，保留了原草稿。请缩短后重试。"

// Bound the editor by its actual scaled line height, without changing the user's type size.
// The field keeps scrolling internally and the full-screen draft editor remains unrestricted.
internal fun composerLineLimit(lineHeightDp: Float, keyboardVisible: Boolean, extraRows: Boolean): Int {
    val budget = when {
        !keyboardVisible -> 140f
        extraRows -> 68f
        else -> 88f
    }
    val maxLines = if (!keyboardVisible) 5 else if (extraRows) 2 else 3
    return (budget / lineHeightDp.coerceAtLeast(1f)).toInt().coerceIn(1, maxLines)
}

@Composable
internal fun ChatComposer(
    threadId: String,
    composer: ComposerUiState,
    ready: Boolean,
    connection: ChatConnectionStatus,
    running: Boolean,
    activeTurn: String,
    methods: Set<String>,
    maxAttachments: Int,
    modelDisplayName: String?,
    focusRequested: Boolean,
    onFocusHandled: () -> Unit,
    actions: ChatComposerActions,
    modifier: Modifier = Modifier,
    dismissKeyboardAfterSend: Boolean = true,
    availableCommands: Set<SlashCommand> = emptySet(),
    promptTemplates: List<PromptTemplate> = emptyList(),
    onSlash: (SlashCommand) -> Unit = {},
    onUseTemplate: (PromptTemplate) -> Unit = {},
    error: String = "",
    onRetrySynchronization: (() -> Unit)? = null,
) {
    val colors = CodexTheme.colors
    val busy = composer.sending || composer.preparing || composer.upload != null
    val steerSupported = "turn/steer" in methods
    val canSteer = steerSupported && activeTurn.isNotEmpty()
    val canQueue = composer.canQueue
    val reason = when {
        composer.validation.isNotEmpty() -> composer.validation
        composer.preparing -> "正在准备附件"
        composer.upload != null -> "正在上传附件"
        composer.sending -> "正在等待电脑确认"
        !ready && connection == ChatConnectionStatus.SYNCING ->
            if (composer.text.isNotBlank() || composer.attachments.isNotEmpty()) "正在完成同步，稍候即可发送" else ""
        !ready || connection == ChatConnectionStatus.LIMITED -> connection.draftHint
        running && !canSteer && steerSupported &&
            (composer.text.isNotBlank() || composer.attachments.isNotEmpty()) ->
            if (canQueue) "正在核对当前轮，可以先排队。" else "正在核对当前轮。"
        running && !canQueue && !canSteer -> "当前会话暂时不能插队或排队。"
        !running && "turn/start" !in methods -> "当前电脑不支持发送。"
        else -> ""
    }
    val canSubmit = ready && !busy && composer.validation.isEmpty() &&
        (composer.text.isNotBlank() || composer.attachments.isNotEmpty())
    val canSend = canSubmit && "turn/start" in methods
    var toolsOpen by remember { mutableStateOf(false) }
    var expanded by rememberSaveable(threadId) { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val border by animateColorAsState(if (focused) colors.accentPrimary.copy(alpha = .65f) else colors.borderSubtle, tween(180), label = "输入框轮廓")
    val keyboard = LocalSoftwareKeyboardController.current
    var editor by remember(threadId) { mutableStateOf(TextFieldValue(composer.text, TextRange(composer.text.length))) }
    LaunchedEffect(composer.text, threadId) {
        val latest = actions.readDraft()
        if (editor.text != latest) editor = TextFieldValue(latest, TextRange(latest.length))
    }
    fun editField(value: TextFieldValue) {
        val textChanged = value.text != editor.text
        if (value.text.length <= maxDraftCharacters) editor = value
        if (textChanged) actions.onTextChange(value.text)
    }
    var observedSubmission by remember(threadId) { mutableStateOf(composer.acceptedSubmissions) }
    LaunchedEffect(composer.acceptedSubmissions) {
        if (observedSubmission != composer.acceptedSubmissions) {
            observedSubmission = composer.acceptedSubmissions
            if (dismissKeyboardAfterSend) keyboard?.hide()
        }
    }
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val editorFocus = remember(threadId) { FocusRequester() }
    LaunchedEffect(focusRequested) {
        if (focusRequested) {
            editorFocus.requestFocus()
            keyboard?.show()
            onFocusHandled()
        }
    }
    val haptics = LocalHapticFeedback.current
    Surface(
        modifier = modifier.fillMaxWidth()
            .padding(start = CodexSpacing.compact, end = CodexSpacing.compact, bottom = 10.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(22.dp), color = colors.bgCanvas,
        border = BorderStroke(1.dp, border),
    ) {
        Column {
            val hasInputNow = editor.text.isNotBlank() || composer.attachments.isNotEmpty()
            val showQueueActions = running && hasInputNow && (steerSupported || canQueue)
            val inputStyle = CodexTypography.bodyChat
            val lineHeightDp = with(LocalDensity.current) { inputStyle.lineHeight.toDp().value }
            // Keep input and actions reachable when previews, errors and the IME compete for space.
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                val slash = slashQuery(composer.text)
                AnimatedVisibility(slash != null && !busy) {
                    if (slash != null) SlashPromptPanel(slash, availableCommands, promptTemplates, onSlash, onUseTemplate)
                }
                if (composer.attachments.isNotEmpty() || composer.quote.isNotBlank()) {
                    val combined = keyboardVisible && composer.quote.isNotBlank() && composer.attachments.isNotEmpty()
                    if (composer.quote.isNotBlank() && !combined) {
                        QuotePreview(composer.quote, actions.onClearQuote, keyboardVisible,
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                    if (composer.attachments.isNotEmpty()) LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = CodexSpacing.small, vertical = CodexSpacing.grid),
                        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                    ) {
                        if (combined) item("quote") {
                            QuotePreview(composer.quote, actions.onClearQuote, true, Modifier.width(136.dp))
                        }
                        items(composer.attachments, key = { it.id }) { attachment ->
                            ComposerAttachment(
                                attachment, removable = !busy, compact = keyboardVisible,
                                onPreview = { actions.onPreviewAttachment(attachment.id) },
                                onRemove = { actions.onRemoveAttachment(attachment.id) },
                            )
                        }
                    }
                }
                val transferStatus = when {
                    connection == ChatConnectionStatus.PHONE_OFFLINE -> "等待网络恢复"
                    !ready -> "等待电脑重连"
                    else -> "正在上传"
                }
                ComposerTransfer(composer, transferStatus, actions.onCancelUpload)
                val charHint = if (editor.text.length >= 500) "${editor.text.length} / 24,000" else ""
                val feedback = error.ifBlank { if (composer.preparing || composer.upload != null) "" else reason.ifBlank { charHint } }
                if (onRetrySynchronization != null) Row(
                    Modifier.fillMaxWidth().padding(start = CodexSpacing.compact, end = CodexSpacing.grid),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("暂时无法核对会话，草稿已保留。", Modifier.weight(1f),
                        style = CodexTypography.captionMeta, color = colors.textSecondary)
                    TextButton(onClick = onRetrySynchronization) { Text("重试同步") }
                } else if (feedback.isNotBlank()) Text(feedback,
                    Modifier.padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.grid)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    style = CodexTypography.captionMeta,
                    color = if (error.isNotBlank() || composer.validation.isNotBlank()) colors.statusDanger else colors.textSecondary)
            }
            BasicTextField(
                value = editor,
                onValueChange = ::editField,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp).focusRequester(editorFocus).semantics { contentDescription = "给 Codex 发消息" },
                textStyle = inputStyle.copy(color = colors.textPrimary),
                cursorBrush = SolidColor(colors.accentPrimary),
                minLines = 1, maxLines = composerLineLimit(
                    lineHeightDp, keyboardVisible,
                    extraRows = showQueueActions || composer.quote.isNotBlank() || composer.attachments.isNotEmpty(),
                ),
                interactionSource = interaction,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                decorationBox = { inner ->
                    Box(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(top = 12.dp, bottom = 4.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (editor.text.isEmpty()) {
                            Text(
                                "给 Codex 发消息…",
                                color = colors.textSecondary, style = CodexTypography.bodyChat,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
            ComposerTools(composer, ready, methods, modelDisplayName, actions, !busy && maxAttachments > composer.attachments.size) {
                Box {
                    IconButton(onClick = { toolsOpen = true }) {
                        Icon(Icons.Rounded.MoreHoriz, "输入工具", Modifier.size(21.dp))
                    }
                    DropdownMenu(expanded = toolsOpen, onDismissRequest = { toolsOpen = false }) {
                        DropdownMenuItem(text = { Text("展开编辑") }, leadingIcon = { Icon(Icons.Rounded.Fullscreen, null) },
                            onClick = { toolsOpen = false; expanded = true })
                        DropdownMenuItem(text = { Text("语音输入") }, leadingIcon = { Icon(Icons.Rounded.Mic, null) },
                            onClick = { toolsOpen = false; actions.onVoice() })
                        DropdownMenuItem(text = { Text("会话权限") }, leadingIcon = { Icon(Icons.Rounded.Lock, null) },
                            onClick = { toolsOpen = false; actions.onPermissions() })
                        DropdownMenuItem(text = { Text("常用模板") }, leadingIcon = { Icon(Icons.Rounded.Bolt, null) },
                            onClick = { toolsOpen = false; actions.onTemplates() })
                    }
                }
                val showPrimaryStop = running && "turn/interrupt" in methods && (activeTurn.isNotEmpty() || hasInputNow)
                val showPrimaryVoice = !hasInputNow && !running && !busy
                when {
                    showPrimaryStop -> FilledIconButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            actions.onStop()
                        },
                        enabled = ready && activeTurn.isNotEmpty(),
                        shape = CodexShapes.pill,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = colors.statusDanger,
                            contentColor = colors.bgCanvas,
                        ),
                        modifier = Modifier.size(48.dp).padding(4.dp),
                    ) {
                        Icon(Icons.Rounded.Stop, "停止当前执行", Modifier.size(22.dp))
                    }
                    showPrimaryVoice -> FilledIconButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                            actions.onVoice()
                        },
                        shape = CodexShapes.pill,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = colors.surfaceElevated,
                            contentColor = colors.textPrimary,
                        ),
                        modifier = Modifier.size(48.dp).padding(4.dp),
                    ) {
                        Icon(Icons.Rounded.Mic, "语音输入", Modifier.size(21.dp))
                    }
                    !running -> FilledIconButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                            actions.onSend(SendMode.START)
                        },
                        enabled = canSend, shape = CodexShapes.pill,
                        modifier = Modifier.size(48.dp).padding(4.dp).semantics {
                            stateDescription = reason.ifBlank { if (canSend) "可发送" else "请输入消息或添加附件" }
                        },
                    ) {
                        Icon(Icons.Rounded.ArrowUpward, "发送消息", Modifier.size(23.dp))
                    }
                    else -> Unit
                }
            }
            if (showQueueActions) {
                Row(
                    Modifier.fillMaxWidth().padding(start = CodexSpacing.compact, end = CodexSpacing.compact, bottom = CodexSpacing.grid),
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small, Alignment.End),
                ) {
                    if (canQueue && steerSupported && canSteer && LocalDensity.current.fontScale <= 1.1f) {
                        Text("本轮仍在执行", Modifier.weight(1f), style = CodexTypography.captionMeta,
                            color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (canQueue) OutlinedButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                            actions.onSend(SendMode.QUEUE)
                        },
                        enabled = canSubmit,
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = CodexShapes.pill,
                    ) { Text("排队") }
                    if (steerSupported) Button(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                            actions.onSend(SendMode.STEER)
                        },
                        enabled = canSubmit && canSteer,
                        modifier = Modifier.heightIn(min = 48.dp),
                        shape = CodexShapes.pill,
                    ) { Text("插队") }
                }
            }
        }
    }
    if (expanded) ExpandedDraft(composer, editor, ::editField) { expanded = false }
}

@Composable
private fun ExpandedDraft(composer: ComposerUiState, editor: TextFieldValue, onChange: (TextFieldValue) -> Unit, onClose: () -> Unit) {
    val colors = CodexTheme.colors
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    Dialog(onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        FullScreenDialogBars()
        LaunchedEffect(Unit) {
            focus.requestFocus()
            keyboard?.show()
        }
        Surface(Modifier.fillMaxSize(), color = colors.bgCanvas) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(CodexSpacing.pageHorizontal)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("编辑消息", Modifier.weight(1f), style = CodexTypography.screenTitle)
                    TextButton(onClick = onClose) { Text("完成") }
                }
                androidx.compose.material3.OutlinedTextField(
                    editor, onChange, Modifier.fillMaxWidth().weight(1f).focusRequester(focus),
                    label = { Text("消息草稿") },
                    isError = composer.validation.isNotBlank(),
                )
                Text(composer.validation.ifBlank { "${composer.text.length} / 24,000" },
                    Modifier.padding(top = CodexSpacing.small).semantics { liveRegion = LiveRegionMode.Polite },
                    style = CodexTypography.captionMeta, color = colors.textSecondary)
            }
        }
    }
}

@Composable
private fun ComposerTools(
    composer: ComposerUiState,
    ready: Boolean,
    methods: Set<String>,
    modelDisplayName: String?,
    actions: ChatComposerActions,
    canAttach: Boolean,
    trailing: @Composable () -> Unit,
) {
    val colors = CodexTheme.colors
    val modelName = modelDisplayName
        ?: composer.model.ifBlank { "沿用桌面设置" }
    val settings = listOfNotNull(
        composer.effort.takeIf { it.isNotBlank() }?.let { "推理 " + chatEffortLabel(it) },
        composer.speed.takeUnless { it == ResponseSpeed.DESKTOP }?.label,
    ).joinToString(" · ")
    val canChoose = ready && "model/list" in methods
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = actions.onAttachments, enabled = canAttach) {
            Icon(Icons.Rounded.Add, "添加附件", Modifier.size(24.dp))
        }
        // This is the width left after the queue, attachments, tools and primary action.
        BoxWithConstraints(Modifier.weight(1f)) {
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val iconOnly = maxWidth < 64.dp * scale
            val showSettings = maxWidth >= 156.dp * scale
            val showArrow = canChoose && maxWidth >= 104.dp * scale
            val summary = if (settings.isBlank()) modelName else "$modelName · $settings"
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(CodexShapes.card)
                    .clickable(enabled = canChoose, role = Role.Button,
                        onClickLabel = "选择模型与推理强度", onClick = actions.onChooseModel)
                    .padding(end = CodexSpacing.grid, top = CodexSpacing.grid, bottom = CodexSpacing.grid)
                    .padding(horizontal = CodexSpacing.small, vertical = CodexSpacing.grid),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showSettings || iconOnly) {
                    Icon(Icons.Rounded.Tune, if (iconOnly) summary else null,
                        Modifier.size(18.dp), tint = if (canChoose) colors.accentPrimary else colors.textSecondary)
                }
                if (!iconOnly) Column(Modifier.weight(1f)) {
                    Text(modelName, style = CodexTypography.captionMeta, color = colors.textPrimary,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    if (settings.isNotBlank()) Text(settings,
                        style = CodexTypography.captionMeta, color = colors.textSecondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (showArrow) Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(16.dp), tint = colors.textSecondary)
            }
        }
        if (composer.queueCount > 0) {
            Surface(
                onClick = actions.onQueue,
                enabled = ready && "thread/queue/list" in methods,
                shape = CodexShapes.pill,
                color = colors.accentSoftBg,
                contentColor = colors.accentPrimary,
            ) {
                Text(
                    "待发 ${composer.queueCount}",
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    style = CodexTypography.captionMeta,
                    maxLines = 1,
                )
            }
        }
        trailing()
    }
}

@Composable
private fun ComposerTransfer(composer: ComposerUiState, status: String, onCancel: () -> Unit) {
    val progress = composer.upload
    val colors = CodexTheme.colors
    AnimatedVisibility(composer.preparing || progress != null) {
        val fraction by animateFloatAsState(progress?.fraction ?: 0f, tween(180), label = "附件上传")
        Column(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.compact)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (progress == null) "正在准备附件…" else
                        "$status " + chatAttachmentSize(progress.sentBytes) + " / " + chatAttachmentSize(progress.totalBytes) +
                            (progress.averageBytesPerSecond?.takeIf { status == "正在上传" }
                                ?.let { " · 平均 " + chatAttachmentSize(it) + "/秒" }.orEmpty()),
                    modifier = Modifier.weight(1f),
                    style = CodexTypography.captionMeta, color = colors.textSecondary,
                )
                TextButton(onClick = onCancel) { Text("取消") }
            }
            val bar = Modifier.fillMaxWidth().height(3.dp).semantics { contentDescription = "附件传输进度" }
            if (progress != null && progress.totalBytes > 0) {
                LinearProgressIndicator(progress = { fraction }, modifier = bar, trackColor = colors.surfaceElevated)
            } else LinearProgressIndicator(modifier = bar, trackColor = colors.surfaceElevated)
        }
    }
}

@Composable
private fun QuotePreview(text: String, onClear: () -> Unit, compact: Boolean, modifier: Modifier) {
    val colors = CodexTheme.colors
    Row(
        modifier.clip(CodexShapes.card).background(colors.accentSoftBg).padding(start = CodexSpacing.compact),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(remember(text) { compactPreview(text) }, Modifier.weight(1f), style = CodexTypography.captionMeta, color = colors.textSecondary,
            maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = onClear) {
            Icon(Icons.Rounded.Close, "移除引用", Modifier.size(18.dp), tint = colors.textSecondary)
        }
    }
}

@Composable
private fun ComposerAttachment(
    attachment: AttachmentUiState, removable: Boolean, compact: Boolean, onPreview: () -> Unit, onRemove: () -> Unit,
) {
    val colors = CodexTheme.colors
    if (attachment.image) {
        val bitmap = attachment.thumbnail
        Box(
            Modifier.width(106.dp).height(if (compact) 48.dp else 76.dp).clip(CodexShapes.card).background(colors.surfaceElevated)
                .clickable(onClickLabel = "预览附件", onClick = onPreview),
        ) {
            if (bitmap != null && !bitmap.isRecycled) {
                Image(
                    remember(bitmap) { bitmap.asImageBitmap() }, attachment.name,
                    modifier = Modifier.matchParentSize(), contentScale = ContentScale.Crop,
                )
            } else {
                Icon(Icons.Rounded.ImageIcon, attachment.name, Modifier.align(Alignment.Center).size(26.dp), tint = colors.accentPrimary)
            }
            RemoveAttachmentButton(attachment.name, removable, onRemove, Modifier.align(Alignment.TopEnd))
        }
    } else {
        Surface(
            onClick = onPreview, modifier = Modifier.width(186.dp), shape = CodexShapes.card, color = colors.surfaceElevated,
        ) {
            Row(
                Modifier.heightIn(min = if (compact) 48.dp else 62.dp).padding(start = CodexSpacing.small), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
            ) {
                Icon(Icons.Rounded.Description, null, Modifier.size(20.dp), tint = colors.accentPrimary)
                Column(Modifier.weight(1f)) {
                    Text(attachment.name, style = CodexTypography.bodyDefault, color = colors.textPrimary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!compact) Text(attachment.details.ifBlank { chatAttachmentSize(attachment.bytes) }, style = CodexTypography.captionMeta,
                        color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                RemoveAttachmentButton(attachment.name, removable, onRemove)
            }
        }
    }
}

@Composable
private fun RemoveAttachmentButton(name: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = CodexTheme.colors
    IconButton(onClick = onClick, enabled = enabled, modifier = modifier.size(48.dp)) {
        Box(
            Modifier.size(24.dp).background(colors.surfaceBase, CodexShapes.pill),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.Close, "移除附件 $name", Modifier.size(16.dp),
                tint = if (enabled) colors.textSecondary else colors.textTertiary)
        }
    }
}
