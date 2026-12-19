package local.codex.remote.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.PendingRequestKind
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.ui.chat.ChatSheet
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

@Composable
internal fun SessionSummary(state: HomeUiState, threads: List<ThreadUiState>, actions: HomeActions) {
    val colors = CodexTheme.colors
    val pinned = remember(threads) { threads.count { it.pinned } }
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        val count = if (state.catalogLimited || state.hasOlderArchive && state.filter == HomeFilter.ARCHIVED) "已载入 " else ""
        val pin = if (pinned > 0) "  ·  $pinned 置顶" else ""
        Text("$count${threads.size} 个会话$pin", Modifier.weight(1f), style = CodexTypography.captionMeta, color = colors.textTertiary)
        if (state.projects.size > 8 && state.filter != HomeFilter.ARCHIVED) {
            TextButton(onClick = { actions.onDrawerChange(true) }) {
                Text("所有项目", style = CodexTypography.captionMeta)
                Icon(Icons.Rounded.ChevronRight, null, Modifier.size(16.dp))
            }
        }
    }
    HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
}

@Composable
internal fun PendingInbox(state: HomeUiState, actions: HomeActions, dismiss: () -> Unit) {
    val threads = remember(state.threads, state.archivedThreads) {
        (state.archivedThreads + state.threads).associateBy { it.id }
    }
    ChatSheet("待处理 · ${state.pending.size}", dismiss) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
            items(state.pending, key = { it.id }) { request ->
                val row = threads[request.threadId]
                val kind = when (request.kind) {
                    PendingRequestKind.COMMAND -> "命令审批"
                    PendingRequestKind.FILE_CHANGES -> "文件变更"
                    PendingRequestKind.PERMISSIONS -> "访问权限"
                    PendingRequestKind.QUESTION -> "待回答"
                }
                val hint = request.questions.firstOrNull()?.question ?: request.reason.ifBlank { request.command }
                NavigatorRow(row?.title ?: "会话 · ${request.threadId.takeLast(8)}",
                    row?.projectName.orEmpty().ifBlank { request.workingDirectory }, kind, hint, true) {
                    dismiss()
                    actions.onPending(request.threadId, request.id)
                }
            }
        }
    }
}

internal fun switchTargets(state: HomeUiState, current: String, recent: List<String>, query: String): List<ThreadUiState> {
    val term = query.trim()
    val rows = state.threads.filter { row ->
        row.id != current && !row.archived && (term.isEmpty() || row.matchesLocal(term))
    }
    if (term.isNotEmpty()) return rows
    val rank = recent.withIndex().associate { it.value to it.index }
    // Keep the original desktop order inside each group. A peer change discards recent IDs.
    val (visited, rest) = rows.partition { it.id in rank }
    val (attention, others) = rest.partition { it.pendingCount > 0 || it.running || state.hasUnreadResult(it) }
    return visited.sortedBy { rank[it.id] } + attention + others
}

internal fun ThreadUiState.matchesLocal(term: String): Boolean =
    title.contains(term, true) || projectName.contains(term, true) || preview.contains(term, true) ||
        workingDirectory.replace('\\', '/').contains(term.replace('\\', '/'), true)

@Composable
internal fun SessionSwitcher(
    state: HomeUiState, current: String, recent: List<String>, drafts: Set<String>,
    dismiss: () -> Unit, open: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val colors = CodexTheme.colors
    val rows = remember(state.threads, state.unreadResultIds, recent, current, query) {
        switchTargets(state, current, recent, query)
    }
    val now = remember { System.currentTimeMillis() }
    val collisions = remember(state.threads) {
        state.threads.groupingBy { it.title }.eachCount().filterValues { it > 1 }.keys
    }
    ChatSheet("切换会话", dismiss) {
        OutlinedTextField(query, { query = it.take(160) }, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp), shape = CodexShapes.field,
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            placeholder = { Text("标题、项目、路径或消息摘要") },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                Icon(Icons.Rounded.Close, "清空搜索")
            } })
        if (rows.isEmpty()) {
            Text(if (query.isBlank()) "没有其他会话" else "本机目录中没有匹配项",
                Modifier.padding(vertical = 20.dp), style = CodexTypography.bodyDefault, color = colors.textSecondary)
        } else key(query) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(rows, key = { it.id }) { row ->
                    val label = listOfNotNull(
                        if (row.id in drafts) "草稿" else null,
                        when {
                            row.pendingCount > 0 -> "待处理"
                            row.running -> "执行中"
                            state.hasUnreadResult(row) -> "新结果"
                            row.id in recent -> "最近打开"
                            else -> null
                        }
                    ).joinToString(" · ")
                    val project = row.projectName.ifBlank { row.workingDirectory }
                    val detail = listOf(project, relativeTime(row.updatedAt, now),
                        if (row.title in collisions) "#${row.id.takeLast(6)}" else "")
                        .filter(String::isNotBlank).joinToString(" · ")
                    NavigatorRow(row.title, detail, label,
                        if (row.title in collisions || query.isNotBlank() && row.preview.contains(query.trim(), true))
                            row.preview.takeUnless { it == row.title }.orEmpty() else "",
                        row.pendingCount > 0) { dismiss(); open(row.id) }
                }
            }
        }
    }
}

@Composable
private fun NavigatorRow(title: String, context: String, state: String, preview: String, pending: Boolean, open: () -> Unit) {
    val colors = CodexTheme.colors
    Column(Modifier.fillMaxWidth().clickable(onClick = open).heightIn(min = 60.dp).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically)) {
        Text(compactPreview(title), color = colors.textPrimary, style = CodexTypography.listTitle,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (preview.isNotBlank()) Text(preview, color = colors.textSecondary, style = CodexTypography.preview,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(context, Modifier.weight(1f), style = CodexTypography.captionMeta, color = colors.textSecondary,
                maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            if (state.isNotBlank()) Text(state, style = CodexTypography.captionMeta,
                color = if (pending) colors.statusPending else colors.accentPrimary)
        }
    }
    HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
}
