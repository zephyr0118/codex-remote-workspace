package local.codex.remote.ui.chat

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.Json
import local.codex.remote.Timeline
import local.codex.remote.data.model.HistoryUiState
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.ui.components.MarkdownRenderer
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

// Command & ANSI sanitization unified in MessageProjector.kt

private val chatItemTypes = setOf("agentMessage", "userMessage")
internal fun Timeline.RenderRow.isChatMessage(): Boolean = type() in chatItemTypes

@Composable
fun ChatActivityList(
    state: SessionUiState,
    actions: ChatMessageActions,
    modifier: Modifier = Modifier,
    focusRowId: String? = null,
    onFocusConsumed: () -> Unit = {},
) {
    val activities = remember(state.rows) { state.rows.filterNot { it.isChatMessage() || isInternalDirectiveOnly(it.text()) } }
    val list = rememberLazyListState()
    val historyOffset = if (state.history.hasEarlierMessagesControl()) 1 else 0
    LaunchedEffect(focusRowId, activities, historyOffset) {
        if (focusRowId != null) {
            val target = activities.indexOfFirst { it.id() == focusRowId }
            if (target >= 0) {
                list.scrollToItem(target + historyOffset)
                onFocusConsumed()
            }
        }
    }
    if (activities.isEmpty() && state.history.loaded && !state.history.loading && !state.history.canLoadEarlier &&
        state.history.error.isEmpty()) {
        Box(modifier.fillMaxSize().padding(CodexSpacing.pageHorizontal), contentAlignment = Alignment.Center) {
            Text("当前会话暂无执行过程", style = CodexTypography.bodyDefault, color = CodexTheme.colors.textSecondary)
        }
    } else LazyColumn(state = list, modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = CodexSpacing.pageHorizontal, vertical = CodexSpacing.small),
        verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
        if (historyOffset != 0) item(key = "activity-history") { EarlierMessages(state.history, actions) }
        items(activities, key = { it.id() }, contentType = { it.type() }) { row ->
            Surface(Modifier.fillMaxWidth(), shape = CodexShapes.card, color = CodexTheme.colors.surfaceBase,
                border = BorderStroke(CodexSpacing.hairline, CodexTheme.colors.borderSubtle)) {
                ActivityItem(row, state.activeTurn, actions, expanded = true)
            }
        }
    }
}

@Composable
internal fun ProcessMessages(
    group: ConversationEntry.Group,
    activeTurn: String,
    focusedRow: String?,
    message: @Composable (Timeline.RenderRow) -> Unit,
) {
    val colors = CodexTheme.colors
    val running = group.isRunning(activeTurn)
    var expanded by remember(running) { mutableStateOf(running) }
    LaunchedEffect(focusedRow) {
        if (focusedRow != null && group.rows.any { it.id() == focusedRow }) expanded = true
    }
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp)
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = CodexSpacing.grid),
            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (running && group.rows.any { !it.settled() }) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = colors.statusRunning)
            }
            Text("过程消息（${group.rows.size}）", Modifier.weight(1f),
                style = CodexTypography.captionMeta, color = colors.textSecondary, maxLines = 1)
            Icon(if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                if (expanded) "收起过程消息" else "展开过程消息", Modifier.size(18.dp), tint = colors.textTertiary)
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.grid, vertical = CodexSpacing.small),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                group.rows.forEach { row ->
                    key(row.id()) {
                        val marker = if (running && !row.settled()) colors.accentPrimary.copy(alpha = .60f)
                            else colors.borderStrong.copy(alpha = .75f)
                        Column(Modifier.fillMaxWidth().drawBehind {
                            val stroke = 2.dp.toPx()
                            val inset = minOf(5.dp.toPx(), size.height / 4)
                            drawLine(marker, Offset(stroke / 2, inset), Offset(stroke / 2, size.height - inset),
                                strokeWidth = stroke, cap = StrokeCap.Round)
                        }.padding(start = 14.dp, top = 2.dp, bottom = 2.dp)) {
                            message(row)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActivityItem(row: Timeline.RenderRow, activeTurn: String, actions: ChatMessageActions, expanded: Boolean) {
    val colors = CodexTheme.colors
    val type = row.type()
    val active = activeTurn.isNotEmpty() && activeTurn == row.turnId() && !row.settled()
    val canShow = row.text().isNotBlank() || row.outputDeferred() || row.clipped()
    val openImage = (type == "imageView") && row.turnId().isNotEmpty()
    val subtitle = if (row.exitCode() == null) row.status() else row.status().substringBeforeLast(" · ")
    val openable = openImage || (canShow && type != "reasoning" && type != "plan")
    val rowModifier = if (openable) {
        Modifier.fillMaxWidth()
            .clickable(role = Role.Button) {
                if (openImage) actions.onOpenImage(row) else actions.onOpenOutput(row)
            }
            .padding(horizontal = CodexSpacing.compact, vertical = 7.dp)
    } else {
        Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.compact, vertical = 7.dp)
    }
    Column(rowModifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
            verticalAlignment = Alignment.CenterVertically) {
            Text(row.title(), style = CodexTypography.captionMeta.copy(fontWeight = FontWeight.SemiBold),
                color = colors.textPrimary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (active) Text("执行中", style = CodexTypography.captionMeta, color = colors.accentPrimary)
            else if (subtitle.isNotEmpty()) Text(Json.mapStatus(subtitle), style = CodexTypography.captionMeta, color = colors.textSecondary)
            row.exitCode()?.let { result ->
                Text(result.toString(), style = CodexTypography.captionMeta,
                    color = if (result == 0) colors.diffAddText else colors.diffDelText,
                    modifier = Modifier.background(if (result == 0) colors.diffAddBg else colors.diffDelBg, CodexShapes.badge)
                        .padding(horizontal = 6.dp, vertical = 1.dp))
            }
            if (openable) {
                Icon(Icons.Rounded.ChevronRight, if (openImage) "预览截图" else "查看输出",
                    Modifier.size(16.dp), tint = colors.textTertiary)
            }
        }
        val detailText = if (type == "commandExecution") compactCommandDisplay(row.detail()) else row.detail()
        if (detailText.isNotBlank()) Text(detailText, style = if (type == "commandExecution") CodexTypography.codeBlock else CodexTypography.captionMeta,
            color = colors.textSecondary, maxLines = if (expanded) 4 else 1, overflow = TextOverflow.Ellipsis)
        if ((type == "reasoning" || type == "plan" || type == "agentMessage") && row.text().isNotBlank()) {
            val cleaned = remember(row.text()) { stripInternalDirectives(row.text()) }
            if (cleaned.isNotBlank()) MarkdownRenderer(cleaned)
        } else if (expanded && row.text().isNotBlank()) {
            val cleaned = remember(row.text()) { stripAnsiCodes(row.text()) }
            if (type == "commandExecution" && active) LiveCommandOutput(cleaned)
            else Text(cleaned.take(600), color = colors.textSecondary, style = CodexTypography.codeBlock,
                maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun LiveCommandOutput(output: String) {
    val colors = CodexTheme.colors
    val scroll = rememberScrollState()
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(scroll, follow) {
        if (follow) {
            snapshotFlow { scroll.maxValue }.collect { end ->
                if (end != Int.MAX_VALUE) scroll.scrollTo(end)
            }
        }
    }
    SelectionContainer {
        Box(Modifier.fillMaxWidth().heightIn(max = 135.dp).background(colors.codeBg, CodexShapes.field)
            .verticalScroll(scroll).padding(CodexSpacing.small)) {
            Text(output.takeLast(12_000), style = CodexTypography.codeBlock, color = colors.textPrimary)
        }
    }
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    Row(horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
        TextButton(onClick = { follow = !follow }) { Text(if (follow) "暂停终端滚动" else "跟随终端输出") }
        TextButton(onClick = { clipboard.setText(AnnotatedString(output.takeLast(12_000))) }) { Text("复制输出") }
    }
}

internal fun HistoryUiState.hasEarlierMessagesControl(): Boolean =
    error.isNotEmpty() || loading && !loaded || canLoadEarlier

@Composable
internal fun EarlierMessages(history: HistoryUiState, actions: ChatMessageActions) {
    val colors = CodexTheme.colors
    when {
        history.error.isNotEmpty() -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(history.error, style = CodexTypography.bodyDefault, color = colors.diffDelText)
            TextButton(onClick = actions.onRetryHistory) { Text("重试") }
        }
        history.loading && !history.loaded -> Box(Modifier.fillMaxWidth().padding(CodexSpacing.pageHorizontal), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        }
        history.canLoadEarlier -> Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(if (history.loading) "正在同步历史消息…" else "连接后自动补齐历史消息",
                modifier = Modifier.padding(vertical = CodexSpacing.small),
                style = CodexTypography.captionMeta, color = colors.textSecondary)
        }
    }
}
