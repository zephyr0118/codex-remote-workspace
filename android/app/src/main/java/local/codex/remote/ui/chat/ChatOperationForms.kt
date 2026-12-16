package local.codex.remote.ui.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import local.codex.remote.SessionThreadActions
import local.codex.remote.ThreadDestination
import local.codex.remote.data.model.MediaPreviewUiState
import local.codex.remote.data.model.OutputUiState
import local.codex.remote.data.model.PendingRequestKind
import local.codex.remote.data.model.PendingRequestUiState
import local.codex.remote.ui.components.MarkdownRenderer
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import local.codex.remote.ui.theme.FullScreenDialogBars

@Composable
internal fun ChatTextDialog(
    title: String,
    label: String,
    initial: String,
    button: String,
    maxLength: Int,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var value by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(value, { value = it.take(maxLength) }, modifier = Modifier.fillMaxWidth(),
                label = { Text(label) }, singleLine = true, shape = CodexShapes.field)
        },
        confirmButton = {
            TextButton(enabled = value.isNotBlank() && value.trim() != initial, onClick = { onSave(value.trim()) }) { Text(button) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun ChatConfirmDialog(title: String, text: String, button: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(button, color = CodexTheme.colors.statusDanger) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun ChatDestinationSheet(
    title: String, clearLabel: String, choices: List<ThreadDestination>, onDismiss: () -> Unit, onChoose: (String?) -> Unit,
) {
    ChatSheet(title, onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
            item("clear") { SheetButton(clearLabel) { onChoose(null) } }
            items(choices, key = { it.id }) { choice -> SheetButton(choice.name) { onChoose(choice.id) } }
        }
    }
}

@Composable
internal fun PendingRequestsSheet(requests: List<PendingRequestUiState>, onDismiss: () -> Unit, onOpen: (String) -> Unit) {
    ChatSheet("待你处理的请求", onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
            items(requests, key = { it.id }) { request ->
                val label = when (request.kind) {
                    PendingRequestKind.COMMAND -> "批准执行命令"
                    PendingRequestKind.FILE_CHANGES -> "查看文件变更"
                    PendingRequestKind.PERMISSIONS -> "查看权限请求"
                    PendingRequestKind.QUESTION -> request.questions.firstOrNull()?.question?.ifBlank { "回答 Codex" } ?: "回答 Codex"
                }
                SheetButton(label) { onOpen(request.id) }
            }
        }
    }
}

@Composable
internal fun ChatGoalDialog(operations: SessionThreadActions, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var objective by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(operations) {
        try { objective = operations.objective() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "无法读取原会话目标。" }
        finally { loading = false }
    }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("会话目标") },
        text = {
            when {
                loading -> CircularProgressIndicator()
                error.isNotEmpty() -> ChatSheetError(error)
                else -> OutlinedTextField(objective, { objective = it.take(4_000) }, Modifier.fillMaxWidth(),
                    label = { Text("目标") }, minLines = 3, maxLines = 6, shape = CodexShapes.field)
            }
        },
        confirmButton = {
            TextButton(enabled = !loading && error.isEmpty(), onClick = { onSave(objective.trim()) }) {
                Text(if (objective.isBlank()) "清除目标" else "保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
internal fun ChatReviewDialog(onDismiss: () -> Unit, onSubmit: (String, String) -> Unit) {
    val options = listOf("uncommittedChanges" to "未提交的改动", "baseBranch" to "相对于基准分支", "commit" to "指定提交")
    var kind by remember { mutableStateOf(options.first().first) }
    var reference by remember(kind) { mutableStateOf("") }
    val valid = when (kind) {
        "uncommittedChanges" -> true
        "commit" -> reference.trim().matches(Regex("[A-Fa-f0-9]{7,64}"))
        else -> reference.isNotBlank()
    }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("代码审查") },
        text = {
            Column(Modifier.selectableGroup()) {
                options.forEach { (id, name) ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(id == kind, role = Role.RadioButton, onClick = { kind = id }),
                        verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.RadioButton(selected = id == kind, onClick = null,
                            modifier = Modifier.padding(end = CodexSpacing.small))
                        Text(name)
                    }
                }
                if (kind != "uncommittedChanges") {
                    OutlinedTextField(reference, { reference = it.take(if (kind == "commit") 64 else 256) },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(if (kind == "commit") "提交 SHA" else "基准分支") })
                }
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = { onSubmit(kind, reference.trim()) }) { Text("开始审查") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Suppress("DEPRECATION")
@Composable
internal fun ChatOutputDialog(output: OutputUiState, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(output.text) { mutableStateOf(false) }
    val copy = {
        clipboard.setText(AnnotatedString(output.text))
        copied = true
    }
    if (output.markdown) {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            FullScreenDialogBars()
            val colors = CodexTheme.colors
            var raw by remember(output.itemId) { mutableStateOf(false) }
            val previewScroll = rememberScrollState()
            val rawScroll = rememberScrollState()
            Column(Modifier.fillMaxSize().background(colors.bgCanvas).windowInsetsPadding(WindowInsets.safeDrawing)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.small), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, "关闭完整回复") }
                    Text("完整回复", Modifier.weight(1f), style = CodexTypography.screenTitle,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { raw = !raw }) { Text(if (raw) "预览" else "源码") }
                    if (output.text.isNotBlank()) TextButton(onClick = copy) {
                        Icon(Icons.Rounded.ContentCopy, null, Modifier.size(17.dp))
                        Text(if (copied) " 已复制" else " 复制原文")
                    }
                }
                if (output.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                Column(Modifier.fillMaxSize().verticalScroll(if (raw) rawScroll else previewScroll).padding(CodexSpacing.pageHorizontal)) {
                    ChatSheetError(output.error)
                    if (raw) SelectionContainer {
                        Text(output.text, style = CodexTypography.codeBlock, color = colors.textPrimary)
                    } else MarkdownRenderer(output.text)
                }
            }
        }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        dismissButton = { if (output.text.isNotBlank()) TextButton(onClick = copy) { Text(if (copied) "已复制" else "复制原文") } },
        title = { Text(output.title.ifBlank { "完整输出" }, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            val colors = CodexTheme.colors
            Column(Modifier.fillMaxWidth().heightIn(max = 485.dp).verticalScroll(rememberScrollState())) {
                when {
                    output.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    output.error.isNotEmpty() -> ChatSheetError(output.error)
                    else -> SelectionContainer {
                        Text(output.text.ifBlank { "此条目没有可显示的输出。" },
                            Modifier.fillMaxWidth().background(colors.codeBg, CodexShapes.field).horizontalScroll(rememberScrollState())
                                .padding(CodexSpacing.compact),
                            style = CodexTypography.codeBlock, color = colors.textPrimary, softWrap = false)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
internal fun ChatMediaDialog(preview: MediaPreviewUiState, onDismiss: () -> Unit, onSave: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val colors = CodexTheme.colors
        var scale by remember(preview.bitmap) { mutableFloatStateOf(1f) }
        var translation by remember(preview.bitmap) { mutableStateOf(Offset.Zero) }
        val transform = rememberTransformableState { zoom, pan, _ ->
            scale = (scale * zoom).coerceIn(1f, 6f)
            translation = if (scale > 1f) translation + pan else Offset.Zero
        }
        Column(Modifier.fillMaxSize().background(colors.bgCanvas).windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = CodexSpacing.small),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, "关闭预览") }
                Text(preview.title, Modifier.weight(1f), style = CodexTypography.screenTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (preview.bitmap != null) {
                    TextButton(onClick = onSave) { Text("保存") }
                    IconButton(onClick = {
                        scale = (scale / 1.4f).coerceAtLeast(1f)
                        if (scale == 1f) translation = Offset.Zero
                    }, enabled = scale > 1f) { Icon(Icons.Rounded.Remove, "缩小") }
                    IconButton(onClick = { scale = (scale * 1.4f).coerceAtMost(6f) }, enabled = scale < 6f) {
                        Icon(Icons.Rounded.Add, "放大")
                    }
                }
            }
            if (preview.bitmap != null && preview.detail.isNotBlank()) {
                Text(preview.detail, Modifier.padding(horizontal = CodexSpacing.pageHorizontal),
                    style = CodexTypography.captionMeta, color = colors.textSecondary)
            }
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                val bitmap = preview.bitmap
                when {
                    bitmap != null -> Image(remember(bitmap) { bitmap.asImageBitmap() }, preview.title,
                        Modifier.fillMaxSize().transformable(transform).graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = translation.x
                            translationY = translation.y
                        }, contentScale = ContentScale.Fit)
                    preview.loading -> Column(horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                        Text("正在加载预览", color = colors.textSecondary, style = CodexTypography.bodyDefault)
                        val progress = preview.progress
                        if (progress == null) CircularProgressIndicator()
                        else LinearProgressIndicator(progress = { progress.coerceIn(0, 100) / 100f }, Modifier.fillMaxWidth(0.6f))
                    }
                    else -> Column(Modifier.fillMaxWidth().padding(CodexSpacing.pageHorizontal).verticalScroll(rememberScrollState())) {
                        if (preview.error.isNotEmpty()) ChatSheetError(preview.error)
                        if (preview.detail.isNotEmpty()) SelectionContainer { Text(preview.detail, color = colors.textSecondary) }
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetButton(label: String, onClick: () -> Unit) {
    val colors = CodexTheme.colors
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = CodexShapes.field, color = colors.surfaceElevated) {
        Text(label, Modifier.padding(CodexSpacing.compact), style = CodexTypography.bodyDefault,
            color = colors.textPrimary, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}
