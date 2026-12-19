package local.codex.remote.ui.chat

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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Toc
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import local.codex.remote.Json
import local.codex.remote.Timeline
import local.codex.remote.data.model.HistoryUiState
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.ui.components.MarkdownRenderer
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.home.StatusDot
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

// Command & ANSI sanitization unified in MessageProjector.kt

private val chatItemTypes = setOf("agentMessage", "userMessage")
internal fun Timeline.RenderRow.isChatMessage(): Boolean = type() in chatItemTypes

internal enum class ActivityFilter(val label: String) {
    ALL("全部"), COMMANDS("命令"), FILES("文件"), FAILED("失败");

    fun matches(row: Timeline.RenderRow) = when (this) {
        ALL -> true
        COMMANDS -> row.type() == "commandExecution"
        FILES -> row.type() == "fileChange"
        FAILED -> row.exitCode()?.let { it != 0 } == true || row.status().substringBefore(" · ") == "failed"
    }
}

@Composable
fun ChatActivityList(
    state: SessionUiState,
    actions: ChatMessageActions,
    modifier: Modifier = Modifier,
    focusRowId: String? = null,
    onFocusConsumed: () -> Unit = {},
) {
    val all = remember(state.rows) { state.rows.filterNot { it.isChatMessage() || isInternalDirectiveOnly(it.text()) } }
    var filter by rememberSaveable(state.threadId) { mutableStateOf(ActivityFilter.ALL) }
    val visible = if (focusRowId != null) ActivityFilter.ALL else filter
    val activities = remember(all, visible) {
        if (visible == ActivityFilter.ALL) all else all.filter(visible::matches)
    }
    val list = key(visible) { rememberLazyListState() }
    val historyOffset = if (state.history.hasEarlierMessagesControl()) 1 else 0
    LaunchedEffect(focusRowId, activities, historyOffset) {
        if (focusRowId != null) {
            filter = ActivityFilter.ALL
            val target = activities.indexOfFirst { it.id() == focusRowId }
            if (target >= 0) {
                list.scrollToItem(target + historyOffset)
                onFocusConsumed()
            }
        }
    }
    if (all.isEmpty() && state.history.loaded && !state.history.loading && !state.history.canLoadEarlier &&
        state.history.error.isEmpty()) {
        Box(modifier.fillMaxSize().padding(CodexSpacing.pageHorizontal), contentAlignment = Alignment.Center) {
            Text("当前会话暂无执行过程", style = CodexTypography.bodyDefault, color = CodexTheme.colors.textSecondary)
        }
    } else Column(modifier.fillMaxSize()) {
        val colors = CodexTheme.colors
        if (all.size > 1 || filter != ActivityFilter.ALL) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (choice in ActivityFilter.entries) {
                    val count = remember(all, choice) { all.count(choice::matches) }
                    FilterChip(selected = filter == choice, onClick = { filter = choice },
                        enabled = count > 0 || choice == ActivityFilter.ALL,
                        label = { Text("${choice.label} $count", style = CodexTypography.captionMeta) },
                        shape = CodexShapes.pill)
                }
            }
        }
        LazyColumn(state = list, modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(bottom = CodexSpacing.compact)) {
            if (historyOffset != 0) item(key = "activity-history") { EarlierMessages(state.history, actions) }
            if (activities.isEmpty() && filter != ActivityFilter.ALL) item {
                Text("已载入记录中没有匹配项", Modifier.padding(16.dp), color = colors.textSecondary)
            }
            items(activities, key = { it.id() }, contentType = { it.type() }) { row ->
                ActivityItem(row, state.activeTurn, actions)
                HorizontalDivider(Modifier.padding(horizontal = 14.dp), thickness = CodexSpacing.hairline, color = colors.borderSubtle)
            }
        }
    }
}

@Composable
internal fun ProcessMessages(
    group: ConversationEntry.Group,
    activeTurn: String,
    focusedRow: String?,
    onFocusHandled: () -> Unit = {},
    message: @Composable (Timeline.RenderRow) -> Unit,
) {
    val colors = CodexTheme.colors
    val running = group.isRunning(activeTurn)
    var expanded by rememberSaveable(group.key, running) { mutableStateOf(running) }
    LaunchedEffect(focusedRow) {
        if (focusedRow != null && group.rows.any { it.id() == focusedRow }) expanded = true
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(CodexShapes.card)
                .background(if (expanded) colors.surfaceBase else colors.bgCanvas)
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(horizontal = if (expanded) 4.dp else 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.AutoMirrored.Rounded.ViewList, null, Modifier.size(20.dp), tint = colors.textSecondary)
            Text("过程消息（${group.rows.size}）", Modifier.weight(1f),
                style = CodexTypography.tabLabel, color = colors.textSecondary, maxLines = 1)
            if (!expanded && running && group.rows.any { !it.settled() }) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = colors.statusRunning)
            }
            Icon(if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                if (expanded) "收起过程消息" else "展开过程消息", Modifier.size(20.dp), tint = colors.textSecondary)
        }
        if (expanded) group.rows.forEachIndexed { index, row ->
            key(row.id()) {
                ProcessMessageCard(row, index + 1, running && !row.settled(), focusedRow == row.id(), onFocusHandled, message)
            }
        }
    }
}

private val processTime = DateTimeFormatter.ofPattern("HH:mm:ss")

@Composable
private fun ProcessMessageCard(
    row: Timeline.RenderRow,
    number: Int,
    streaming: Boolean,
    focused: Boolean,
    onFocusHandled: () -> Unit,
    message: @Composable (Timeline.RenderRow) -> Unit,
) {
    val colors = CodexTheme.colors
    val time = remember(row.startedAtMs()) {
        row.startedAtMs().takeIf { it > 0 }?.let { processTime.format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())) }
    }
    var open by rememberSaveable(row.id()) { mutableStateOf(true) }
    val header = remember { BringIntoViewRequester() }
    LaunchedEffect(focused) {
        if (focused) {
            open = true
            header.bringIntoView()
            onFocusHandled()
        }
    }
    val toggle = if (open) "收起第 ${number} 条过程消息" else "展开第 ${number} 条过程消息"
    Surface(
        modifier = Modifier.fillMaxWidth(), shape = CodexShapes.card,
        color = if (streaming) colors.accentSoftBg.copy(alpha = .55f) else colors.bgCanvas,
        border = if (streaming) BorderStroke(1.dp, colors.accentPrimary.copy(alpha = .28f)) else null,
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().bringIntoViewRequester(header).heightIn(min = 48.dp)
                    .semantics { stateDescription = if (open) "已展开" else "已收起" }
                    .clickable(role = Role.Button, onClickLabel = toggle) { open = !open }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.size(28.dp).background(if (streaming) colors.accentPrimary else colors.surfaceHover, CodexShapes.badge),
                    contentAlignment = Alignment.Center) {
                    Text(number.toString().padStart(2, '0'), style = CodexTypography.captionMeta,
                        color = if (streaming) androidx.compose.material3.MaterialTheme.colorScheme.onPrimary else colors.textSecondary)
                }
                val label = if (open) time.orEmpty() else remember(row.text(), time) {
                    compactPreview(stripInternalDirectives(row.text()).trim().lineSequence().first()).trimStart('#', ' ', '*', '`')
                        .ifBlank { time.orEmpty() }
                }
                Text(label, Modifier.weight(1f), style = if (open) CodexTypography.captionMeta else CodexTypography.preview,
                    color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (streaming) {
                    StatusDot(colors.statusRunning, pulsating = true, size = 6.dp)
                    Text("输出中", style = CodexTypography.captionMeta, color = colors.statusRunning)
                }
                Icon(if (open) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    toggle, Modifier.size(18.dp), tint = colors.textTertiary)
            }
            if (open) Box(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) {
                message(row)
            }
        }
    }
}

@Composable
private fun ActivityItem(row: Timeline.RenderRow, activeTurn: String, actions: ChatMessageActions) {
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
            .padding(horizontal = 14.dp, vertical = 12.dp)
    } else {
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)
    }
    val symbol = when (type) {
        "commandExecution" -> Icons.Rounded.Terminal
        "fileChange" -> Icons.Rounded.Description
        "imageView" -> Icons.Rounded.Image
        "plan" -> Icons.AutoMirrored.Rounded.Toc
        "reasoning" -> Icons.Rounded.AccountTree
        else -> Icons.Rounded.Tune
    }
    Column(rowModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(symbol, null, Modifier.size(20.dp), tint = if (active) colors.accentPrimary else colors.textSecondary)
            Text(row.title(), style = CodexTypography.tabLabel.copy(fontWeight = FontWeight.SemiBold),
                color = colors.textPrimary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (active) Text("执行中", style = CodexTypography.captionMeta, color = colors.accentPrimary)
            else if (subtitle.isNotEmpty()) Text(Json.mapStatus(subtitle), style = CodexTypography.captionMeta, color = colors.textSecondary)
            row.exitCode()?.let { result ->
                Text("退出码 $result", style = CodexTypography.captionMeta,
                    color = if (result == 0) colors.diffAddText else colors.diffDelText,
                    modifier = Modifier.background(if (result == 0) colors.diffAddBg else colors.diffDelBg, CodexShapes.badge)
                        .padding(horizontal = 6.dp, vertical = 1.dp))
            }
            if (openable) {
                Icon(Icons.Rounded.ChevronRight, if (openImage) "预览截图" else "查看输出",
                    Modifier.size(16.dp), tint = colors.textTertiary)
            }
        }
        val detailText = remember(type, row.detail()) {
            if (type == "commandExecution") compactCommandDisplay(row.detail()) else compactPreview(row.detail())
        }
        if (detailText.isNotBlank()) Text(detailText, style = if (type == "commandExecution") CodexTypography.codeBlock else CodexTypography.captionMeta,
            color = colors.textSecondary, maxLines = 4, overflow = TextOverflow.Ellipsis)
        if ((type == "reasoning" || type == "plan" || type == "agentMessage") && row.text().isNotBlank()) {
            val cleaned = remember(row.text()) { stripInternalDirectives(row.text()) }
            if (cleaned.isNotBlank()) MarkdownRenderer(cleaned)
        } else if (row.text().isNotBlank()) {
            val cleaned = remember(row.text()) { stripAnsiCodes(row.text()) }
            if (type == "commandExecution" && active) LiveCommandOutput(cleaned)
            else Text(cleaned.take(600), Modifier.fillMaxWidth().background(colors.codeBg, CodexShapes.badge).padding(10.dp),
                color = colors.textSecondary, style = CodexTypography.codeBlock,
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
