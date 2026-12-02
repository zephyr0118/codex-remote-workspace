package local.codex.remote.ui.chat

import android.os.SystemClock
import androidx.compose.animation.animateContentSize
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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ErrorOutline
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.Json
import local.codex.remote.Timeline
import kotlinx.coroutines.delay
import local.codex.remote.data.model.HistoryUiState
import local.codex.remote.data.model.ResponseTiming
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.ui.components.MarkdownRenderer
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

// Command & ANSI sanitization unified in MessageProjector.kt

private val chatItemTypes = setOf("agentMessage", "userMessage")
private val nonToolActivityTypes = setOf("reasoning", "commandExecution", "fileChange", "plan", "agentMessage")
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

internal fun activitySummary(rows: List<Timeline.RenderRow>): String {
    if (rows.isNotEmpty() && rows.all { it.type() == "agentMessage" }) return "过程消息（${rows.size}）"
    val commands = rows.count { it.type() == "commandExecution" }
    val files = rows.filter { it.type() == "fileChange" }
    val fileCount = files.flatMap { it.fileChanges() }.map { it.path() }.filter { it.isNotEmpty() }.distinct().size
    val tools = rows.count { it.type() !in nonToolActivityTypes }
    return buildList {
        if (rows.any { it.type() == "reasoning" }) add("思考摘要")
        if (rows.any { it.type() == "plan" }) add("执行计划")
        if (commands > 0) add("执行 $commands 条命令")
        if (fileCount > 0) add("修改 $fileCount 个文件") else if (files.isNotEmpty()) add("文件变更")
        if (tools > 0) add("调用 $tools 项工具")
    }.joinToString(" · ").ifEmpty { "执行过程" }
}

@Composable
internal fun TimelineActivityGroup(
    rows: List<Timeline.RenderRow>,
    activeTurn: String,
    actions: ChatMessageActions,
    focusedRow: String? = null,
    startedAt: Long? = null,
    thought: ResponseTiming? = null,
) {
    val colors = CodexTheme.colors
    val haptic = LocalHapticFeedback.current
    val ongoing = activeTurn.isNotEmpty() && rows.any { it.turnId() == activeTurn && !it.settled() }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var wasOngoing by remember { mutableStateOf(ongoing) }
    LaunchedEffect(ongoing) {
        if (wasOngoing && !ongoing) {
            // Turn just settled: auto-collapse if user had expanded it while running.
            expanded = false
        }
        wasOngoing = ongoing
    }
    LaunchedEffect(focusedRow) { if (focusedRow != null && rows.any { it.id() == focusedRow }) expanded = true }
    val failure = rows.lastOrNull { (it.exitCode() ?: 0) != 0 || it.status() == "failed" }
    val liveCommand = if (ongoing) rows.lastOrNull { it.type() == "commandExecution" && !it.settled() } else null
    val current = liveCommand?.detail()?.let(::compactCommandDisplay)
        ?: if (ongoing) rows.lastOrNull { it.type() == "reasoning" && it.text().isNotBlank() }?.text()?.lineSequence()?.lastOrNull { it.isNotBlank() }?.trim().orEmpty() else ""
    val reasoningTime = thought?.takeIf { value -> rows.any { it.turnId() == value.turnId && it.type() == "reasoning" } }
    val elapsed by produceState<Long?>(null, ongoing, startedAt) {
        value = null
        if (ongoing && startedAt != null) {
            while (true) {
                value = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0) / 1_000
                delay(1_000)
            }
        }
    }
    val summary = remember(rows) { activitySummary(rows) }
    val quietCollapsed = !ongoing && !expanded && failure == null
    Surface(
        Modifier.fillMaxWidth(),
        shape = CodexShapes.card,
        color = if (quietCollapsed) colors.bgCanvas else colors.surfaceBase,
        border = if (quietCollapsed) null else BorderStroke(
            CodexSpacing.hairline,
            if (ongoing) colors.statusRunning.copy(alpha = .42f) else colors.borderSubtle,
        ),
    ) {
        Column(Modifier.animateContentSize()) {
            Row(
                Modifier.fillMaxWidth()
                    .heightIn(min = if (quietCollapsed) 34.dp else 46.dp)
                    .clickable(role = Role.Button) {
                        expanded = !expanded
                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    }
                    .padding(
                        horizontal = if (quietCollapsed) 4.dp else CodexSpacing.compact,
                        vertical = if (quietCollapsed) 4.dp else CodexSpacing.small,
                    ),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (ongoing) {
                    CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp, color = colors.statusRunning)
                } else if (failure != null) {
                    Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(17.dp), tint = colors.diffDelText)
                } else if (!quietCollapsed) {
                    Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp), tint = colors.statusOnline)
                }
                Column(Modifier.weight(1f)) {
                    val timing = elapsed?.let { "${it}s" } ?: reasoningTime?.let { "已思考 ${it.elapsedSeconds}s" }
                    Text(
                        listOfNotNull(summary, "有失败步骤".takeIf { failure != null }, timing).joinToString(" · "),
                        style = CodexTypography.captionMeta,
                        color = if (quietCollapsed) colors.textSecondary else colors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (current.isNotEmpty()) Text(current, style = CodexTypography.codeBlock, color = colors.textSecondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(
                    if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    if (expanded) "收起执行过程" else "展开执行过程",
                    Modifier.size(18.dp),
                    tint = colors.textTertiary,
                )
            }
            if (expanded) {
                androidx.compose.material3.HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
                rows.forEach { row ->
                    ActivityItem(row, activeTurn, actions, expanded = row.id() == focusedRow || row.id() == liveCommand?.id())
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.compact, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (failure != null) {
                        Text(
                            "定位失败步骤",
                            style = CodexTypography.captionMeta,
                            color = colors.diffDelText,
                            modifier = Modifier.clickable(role = Role.Button) { actions.onOpenFailedActivity(failure.id()) }
                                .padding(vertical = 4.dp),
                        )
                    } else {
                        Box(Modifier.size(1.dp))
                    }
                    Text(
                        "完整执行过程 ›",
                        style = CodexTypography.captionMeta,
                        color = colors.accentPrimary,
                        modifier = Modifier.clickable(role = Role.Button, onClick = actions.onOpenActivity)
                            .padding(vertical = 4.dp),
                    )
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
