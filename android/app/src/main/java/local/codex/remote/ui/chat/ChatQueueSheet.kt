package local.codex.remote.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.Timeline
import local.codex.remote.data.model.QueuedItemUiState
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.ui.components.StyledText
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

private enum class QueuePanel { ACTIONS, EDIT, REMOVE }

@Composable
fun ChatQueueSheet(
    state: SessionUiState,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onUpdate: (String, String) -> Unit,
    onMove: (String, Int) -> Unit,
    onDelete: (String) -> Unit,
    onStart: (String) -> Unit,
    onSteer: () -> Unit,
) {
    val queue = state.queue
    val colors = CodexTheme.colors
    val busy = queue.loading || !queue.actionInProgress.isNullOrBlank()
    val canAct = state.ready && !busy
    val idle = state.activeTurn.isEmpty() && !state.threadRunning && !Timeline.isRunningStatus(state.latestStatus)
    var expanded by rememberSaveable(state.threadId) { mutableStateOf<String?>(null) }
    LaunchedEffect(state.threadId) { if (!busy) onRefresh() }

    ChatSheet("待发送队列", onDismiss) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (!queue.complete && queue.items.isNotEmpty()) "当前显示 " + queue.items.size + " 条消息"
                else queue.items.size.toString() + " 条待发送消息",
                modifier = Modifier.weight(1f), style = CodexTypography.captionMeta, color = colors.textSecondary,
            )
            TextButton(onClick = onRefresh, enabled = canAct) { Text("刷新") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
        val feedback = if (queue.actionInProgress != null) "正在等待电脑确认队列操作" else queue.confirmation
        if (feedback.isNotBlank() && queue.error.isBlank()) {
            Text(feedback,
                modifier = Modifier.padding(vertical = CodexSpacing.grid).semantics { liveRegion = LiveRegionMode.Polite },
                style = CodexTypography.captionMeta, color = colors.textSecondary)
        }
        ChatSheetError(queue.error)
        if (state.activeTurn.isNotEmpty() && "turn/steer" in state.methods) {
            TextButton(onClick = onSteer) { Text("去输入框插队") }
        }
        if (!queue.complete && queue.items.isNotEmpty()) {
            Text(
                "完整读取队列后可调整顺序。", style = CodexTypography.captionMeta, color = colors.textSecondary,
                modifier = Modifier.padding(vertical = CodexSpacing.small),
            )
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(vertical = CodexSpacing.small),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
        ) {
            if (queue.items.isEmpty() && !busy && queue.error.isBlank()) item("empty") {
                Text("尚无待发送消息", style = CodexTypography.bodyDefault, color = colors.textSecondary,
                    modifier = Modifier.padding(vertical = CodexSpacing.compact))
            }
            itemsIndexed(queue.items, key = { _, item -> item.id }) { index, item ->
                val canReorder = canAct && queue.complete && "thread/queue/reorder" in state.methods
                QueuedMessageCard(
                    item = item, expanded = item.id == expanded,
                    onExpand = { expanded = if (expanded == item.id) null else item.id },
                    busy = busy,
                    update = if (item.editable && "thread/queue/update" in state.methods) onUpdate else null,
                    move = if (queue.complete && "thread/queue/reorder" in state.methods) onMove else null,
                    isFirst = index == 0,
                    isLast = index == queue.items.lastIndex,
                    remove = if ("thread/queue/delete" in state.methods) onDelete else null,
                    start = if (idle && "thread/queue/start" in state.methods) onStart else null,
                    canAct = canAct,
                    canReorder = canReorder,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QueuedMessageCard(
    item: QueuedItemUiState,
    expanded: Boolean,
    onExpand: () -> Unit,
    busy: Boolean,
    update: ((String, String) -> Unit)?,
    move: ((String, Int) -> Unit)?,
    isFirst: Boolean,
    isLast: Boolean,
    remove: ((String) -> Unit)?,
    start: ((String) -> Unit)?,
    canAct: Boolean,
    canReorder: Boolean,
) {
    val colors = CodexTheme.colors
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    var panel by rememberSaveable(item.id) { mutableStateOf(QueuePanel.ACTIONS) }
    var draft by rememberSaveable(item.id) { mutableStateOf(item.text) }
    var waitingForSave by rememberSaveable(item.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(item.text, busy) {
        val expected = waitingForSave
        if (expected != null && !busy && item.text == expected) {
            waitingForSave = null
            panel = QueuePanel.ACTIONS
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(), shape = CodexShapes.card, color = colors.surfaceElevated,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
    ) {
        Column(Modifier.padding(start = CodexSpacing.compact, end = CodexSpacing.small, bottom = CodexSpacing.small)) {
            val expandLabel = if (expanded) "收起队列操作" else "展开队列操作"
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = expandLabel, onClick = onExpand),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
            ) {
                Column(Modifier.weight(1f).padding(top = CodexSpacing.small)) {
                    Text(
                        if (expanded) "排队消息" else compactPreview(item.preview.ifBlank { item.text.ifBlank { "排队消息" } }),
                        style = CodexTypography.bodyDefault, color = colors.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    if (item.attachmentCount > 0) {
                        Text(item.attachmentCount.toString() + " 个附件", color = colors.textSecondary, style = CodexTypography.captionMeta)
                    }
                }
                Icon(
                    if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    expandLabel, Modifier.padding(horizontal = CodexSpacing.compact).size(21.dp),
                    tint = colors.textSecondary,
                )
            }
            AnimatedVisibility(expanded) {
                Column(Modifier.fillMaxWidth().padding(top = CodexSpacing.grid, end = CodexSpacing.grid)) {
                    when (panel) {
                        QueuePanel.ACTIONS -> {
                            val content = item.text.ifBlank { item.preview }
                            if (content.isNotBlank()) {
                                SelectionContainer {
                                    StyledText(content, streaming = false, literal = true, style = CodexTypography.bodyDefault)
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                                if (content.isNotBlank() && clipboard != null) {
                                    TextButton(onClick = { clipboard.setPrimaryClip(ClipData.newPlainText("排队消息", content)) }) {
                                        Text("复制")
                                    }
                                }
                                if (update != null) TextButton(
                                    onClick = {
                                        draft = item.text
                                        waitingForSave = null
                                        panel = QueuePanel.EDIT
                                    },
                                    enabled = canAct,
                                ) { Text("编辑") }
                                if (move != null && !isFirst) {
                                    TextButton(onClick = { move(item.id, 0) }, enabled = canReorder) { Text("移到队首") }
                                    TextButton(onClick = { move(item.id, -1) }, enabled = canReorder) { Text("上移") }
                                }
                                if (move != null && !isLast) {
                                    TextButton(onClick = { move(item.id, 1) }, enabled = canReorder) { Text("下移") }
                                }
                                if (remove != null) TextButton(
                                    onClick = { panel = QueuePanel.REMOVE }, enabled = canAct,
                                ) { Text("移除", color = if (canAct) colors.diffDelText else colors.textTertiary) }
                                if (start != null) Button(onClick = { start(item.id) }, enabled = canAct) { Text("现在发送") }
                            }
                        }
                        QueuePanel.EDIT -> {
                            OutlinedTextField(
                                value = draft,
                                onValueChange = { draft = it.take(24_000) },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !busy,
                                shape = CodexShapes.field,
                                label = { Text("编辑排队消息") },
                                minLines = 3, maxLines = 6,
                                textStyle = CodexTypography.bodyDefault,
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small, Alignment.End)) {
                                TextButton(onClick = { panel = QueuePanel.ACTIONS }, enabled = !busy) { Text("取消") }
                                Button(
                                    onClick = {
                                        val value = draft.trim()
                                        waitingForSave = value
                                        update?.invoke(item.id, value)
                                    },
                                    enabled = canAct && update != null && draft.isNotBlank() && draft.trim() != item.text,
                                ) { Text("保存") }
                            }
                        }
                        QueuePanel.REMOVE -> {
                            Text("从待发送队列移除此消息？", style = CodexTypography.bodyDefault, color = colors.diffDelText)
                            Spacer(Modifier.height(CodexSpacing.grid))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small, Alignment.End)) {
                                TextButton(onClick = { panel = QueuePanel.ACTIONS }) { Text("取消") }
                                Button(
                                    onClick = {
                                        panel = QueuePanel.ACTIONS
                                        remove?.invoke(item.id)
                                    },
                                    enabled = canAct && remove != null,
                                    colors = ButtonDefaults.buttonColors(containerColor = colors.statusDanger, contentColor = MaterialTheme.colorScheme.onError),
                                ) { Text("移除") }
                            }
                        }
                    }
                }
            }
        }
    }
}
