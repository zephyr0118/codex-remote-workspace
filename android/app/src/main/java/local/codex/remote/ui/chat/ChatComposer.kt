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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Image as ImageIcon
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.data.local.PromptTemplate
import local.codex.remote.data.model.AttachmentUiState
import local.codex.remote.data.model.ComposerUiState
import local.codex.remote.data.model.ResponseSpeed
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

@Immutable
data class ChatComposerActions(
    val onTextChange: (String) -> Unit,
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
)

private const val maxDraftCharacters = 24_000

@Composable
internal fun ChatComposer(
    threadId: String,
    composer: ComposerUiState,
    ready: Boolean,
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
) {
    val colors = CodexTheme.colors
    val busy = composer.sending || composer.preparing || composer.upload != null
    val canSteer = activeTurn.isNotEmpty() && "turn/steer" in methods
    val canQueue = composer.canQueue
    val canSend = ready && !busy && (composer.text.isNotBlank() || composer.attachments.isNotEmpty()) &&
        if (running) canSteer || canQueue else "turn/start" in methods
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val border by animateColorAsState(if (focused) colors.accentPrimary else colors.borderSubtle, tween(180), label = "输入框轮廓")
    val keyboard = LocalSoftwareKeyboardController.current
    val editorFocus = remember(threadId) { FocusRequester() }
    LaunchedEffect(focusRequested) {
        if (focusRequested) {
            editorFocus.requestFocus()
            keyboard?.show()
            onFocusHandled()
        }
    }
    val haptics = LocalHapticFeedback.current
    fun send(mode: SendMode) {
        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
        if (dismissKeyboardAfterSend) keyboard?.hide()
        actions.onSend(mode)
    }

    Surface(
        modifier = modifier.fillMaxWidth()
            .padding(start = CodexSpacing.compact, end = CodexSpacing.compact, bottom = CodexSpacing.small),
        shape = CodexShapes.composer, color = colors.surfaceBase,
        border = BorderStroke(CodexSpacing.hairline, border), shadowElevation = 2.dp,
    ) {
        Column {
            val slash = slashQuery(composer.text)
            AnimatedVisibility(slash != null && !busy) {
                if (slash != null) SlashPromptPanel(slash, availableCommands, promptTemplates, onSlash, onUseTemplate)
            }
            ComposerTools(composer, ready, methods, modelDisplayName, actions)
            AnimatedVisibility(composer.quote.isNotBlank()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.small).clip(CodexShapes.card)
                        .background(colors.accentSoftBg).padding(start = CodexSpacing.compact),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(composer.quote, Modifier.weight(1f), style = CodexTypography.captionMeta,
                        color = colors.textSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = actions.onClearQuote) {
                        Icon(Icons.Rounded.Close, "移除引用", Modifier.size(18.dp), tint = colors.textSecondary)
                    }
                }
            }
            AnimatedVisibility(composer.attachments.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = CodexSpacing.small, vertical = CodexSpacing.grid),
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                ) {
                    items(composer.attachments, key = { it.id }) { attachment ->
                        ComposerAttachment(
                            attachment, removable = !busy,
                            onPreview = { actions.onPreviewAttachment(attachment.id) },
                            onRemove = { actions.onRemoveAttachment(attachment.id) },
                        )
                    }
                }
            }
            ComposerTransfer(composer, actions.onCancelUpload)
            Row(
                Modifier.fillMaxWidth().padding(start = CodexSpacing.grid, end = CodexSpacing.grid, bottom = CodexSpacing.grid),
                verticalAlignment = Alignment.Bottom,
            ) {
                IconButton(
                    onClick = actions.onAttachments,
                    enabled = !busy && maxAttachments > composer.attachments.size,
                ) {
                    Icon(Icons.Rounded.Add, "添加附件", Modifier.size(23.dp))
                }
                BasicTextField(
                    value = composer.text,
                    onValueChange = { actions.onTextChange(it.take(maxDraftCharacters)) },
                    modifier = Modifier.weight(1f).focusRequester(editorFocus).semantics { contentDescription = "给 Codex 发消息" },
                    textStyle = CodexTypography.bodyChat.copy(color = colors.textPrimary),
                    cursorBrush = SolidColor(colors.accentPrimary),
                    minLines = 1, maxLines = 5,
                    interactionSource = interaction,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                    decorationBox = { inner ->
                        Box(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = CodexSpacing.small),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (composer.text.isEmpty()) {
                                Text(
                                    if (running) "插队或排队…" else "给 Codex 发消息…",
                                    color = colors.textSecondary, style = CodexTypography.bodyDefault,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                )
                if (running && "turn/interrupt" in methods) {
                    FilledIconButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                            actions.onStop()
                        },
                        enabled = ready && activeTurn.isNotEmpty(),
                        shape = CodexShapes.card,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = colors.statusDangerBg, contentColor = colors.diffDelText,
                        ),
                    ) {
                        Icon(Icons.Rounded.Stop, "停止当前执行", Modifier.size(22.dp))
                    }
                }
                if (composer.text.isBlank() && !busy) {
                    IconButton(onClick = actions.onVoice) { Icon(Icons.Rounded.Mic, "语音输入", Modifier.size(21.dp)) }
                }
                if (running && canSend) {
                    if (canSteer) QuickSend("插队", emphasized = true) { send(SendMode.STEER) }
                    if (canQueue) QuickSend("排队", emphasized = !canSteer) { send(SendMode.QUEUE) }
                } else if (!running) {
                    FilledIconButton(onClick = { send(SendMode.START) }, enabled = canSend, shape = CodexShapes.pill) {
                        Icon(Icons.AutoMirrored.Rounded.Send, "发送消息", Modifier.size(21.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickSend(label: String, emphasized: Boolean, onClick: () -> Unit) {
    val colors = CodexTheme.colors
    Surface(onClick = onClick, modifier = Modifier.padding(start = 3.dp, bottom = 3.dp), shape = CodexShapes.pill,
        color = if (emphasized) colors.accentSoftBg else colors.surfaceElevated, contentColor = colors.accentPrimary) {
        Box(Modifier.heightIn(min = 42.dp).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Text(label, style = CodexTypography.captionMeta, maxLines = 1)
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
) {
    val colors = CodexTheme.colors
    val modelName = modelDisplayName
        ?: composer.model.ifBlank { "沿用桌面设置" }
    val label = listOfNotNull(modelName,
        composer.effort.takeIf { it.isNotBlank() }?.let(::chatEffortLabel),
        composer.speed.takeUnless { it == ResponseSpeed.DESKTOP }?.label,
    ).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = CodexSpacing.compact),
        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier.clip(CodexShapes.pill).background(colors.surfaceElevated)
                    .clickable(enabled = ready && "model/list" in methods,
                        onClickLabel = "选择模型与推理强度", onClick = actions.onChooseModel)
                    .padding(horizontal = 8.dp, vertical = CodexSpacing.grid),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid), verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(14.dp), tint = colors.accentPrimary)
                Text(label, style = CodexTypography.captionMeta, color = colors.textSecondary,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if ("model/list" in methods) {
                    Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(14.dp), tint = colors.textSecondary)
                }
            }
        }
        if (composer.queueCount > 0) {
            Text(
                "队列 (" + composer.queueCount + ")",
                modifier = Modifier.clip(CodexShapes.pill).background(colors.accentSoftBg)
                    .clickable(enabled = ready && "thread/queue/list" in methods,
                        onClickLabel = "管理待发送队列", onClick = actions.onQueue)
                    .padding(horizontal = 8.dp, vertical = CodexSpacing.grid),
                style = CodexTypography.captionMeta, color = colors.accentPrimary, maxLines = 1,
            )
        }
        IconButton(onClick = actions.onTemplates, modifier = Modifier.size(36.dp)) {
            Icon(Icons.Rounded.Bolt, "常用模板", Modifier.size(19.dp), tint = colors.textSecondary)
        }
    }
}

@Composable
private fun ComposerTransfer(composer: ComposerUiState, onCancel: () -> Unit) {
    val progress = composer.upload
    val colors = CodexTheme.colors
    AnimatedVisibility(composer.preparing || progress != null) {
        val fraction by animateFloatAsState(progress?.fraction ?: 0f, tween(180), label = "附件上传")
        Column(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.compact)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (progress == null) "正在准备附件…" else
                        "正在上传 " + chatAttachmentSize(progress.sentBytes) + " / " + chatAttachmentSize(progress.totalBytes),
                    modifier = Modifier.weight(1f).semantics { contentDescription = "附件传输进度" },
                    style = CodexTypography.captionMeta, color = colors.textSecondary,
                )
                TextButton(onClick = onCancel) { Text("取消") }
            }
            val bar = Modifier.fillMaxWidth().height(3.dp)
            if (progress != null && progress.totalBytes > 0) {
                LinearProgressIndicator(progress = { fraction }, modifier = bar, trackColor = colors.surfaceElevated)
            } else LinearProgressIndicator(modifier = bar, trackColor = colors.surfaceElevated)
        }
    }
}

@Composable
private fun ComposerAttachment(
    attachment: AttachmentUiState, removable: Boolean, onPreview: () -> Unit, onRemove: () -> Unit,
) {
    val colors = CodexTheme.colors
    if (attachment.image) {
        val bitmap = attachment.thumbnail
        Box(
            Modifier.width(106.dp).height(76.dp).clip(CodexShapes.card).background(colors.surfaceElevated)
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
                Modifier.heightIn(min = 62.dp).padding(start = CodexSpacing.small), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
            ) {
                Icon(Icons.Rounded.Description, null, Modifier.size(20.dp), tint = colors.accentPrimary)
                Column(Modifier.weight(1f)) {
                    Text(attachment.name, style = CodexTypography.bodyDefault, color = colors.textPrimary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(attachment.details.ifBlank { chatAttachmentSize(attachment.bytes) }, style = CodexTypography.captionMeta,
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
