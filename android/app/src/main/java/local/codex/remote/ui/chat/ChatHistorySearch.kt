package local.codex.remote.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import local.codex.remote.Timeline
import local.codex.remote.data.model.HistoryUiState
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

internal data class ChatSearchHit(val row: Timeline.RenderRow, val snippet: String, val match: IntRange)

internal suspend fun findChatHistory(rows: List<Timeline.RenderRow>, term: String): List<ChatSearchHit> = buildList {
    require(term.isNotEmpty())
    for (row in rows.asReversed()) {
        coroutineContext.ensureActive()
        val text = when (row.type()) {
            "userMessage" -> cleanUserPromptText(row.text())
            "agentMessage" -> stripInternalDirectives(row.text())
            else -> continue
        }
        val candidate = if (text.length <= 2048 && text.contains(term, ignoreCase = true)) compactPreview(text, term) else text
        val hit = candidate.searchHit(row, term)
        if (hit != null) add(hit)
    }
}

private fun String.searchHit(row: Timeline.RenderRow, term: String): ChatSearchHit? {
    val at = indexOf(term, ignoreCase = true)
    if (at < 0) return null
    var start = (at - 24).coerceAtLeast(0)
    if (start > 0 && this[start].isLowSurrogate()) start--
    var end = (start + 140).coerceAtMost(length)
    if (end < length && this[end].isLowSurrogate()) end--
    val prefix = if (start == 0) "" else "…"
    val suffix = if (end == length) "" else "…"
    val snippet = prefix + substring(start, end).replace('\n', ' ').replace('\r', ' ') + suffix
    return ChatSearchHit(row, snippet, (prefix.length + at - start) until (prefix.length + minOf(end, at + term.length) - start))
}

private data class ChatSearchResults(val term: String, val hits: List<ChatSearchHit>)

@Composable
internal fun ChatHistorySearchSheet(
    rows: List<Timeline.RenderRow>,
    history: HistoryUiState,
    ready: Boolean,
    onLoadEarlier: () -> Unit,
    onDismiss: () -> Unit,
    onOpen: (Timeline.RenderRow) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val term = query.trim()
    val searchTerm by produceState("", term) {
        if (term.isNotEmpty()) delay(140)
        value = term
    }
    val result by produceState<ChatSearchResults?>(null, searchTerm, rows) {
        value = searchTerm.takeIf(String::isNotEmpty)?.let { keyword ->
            ChatSearchResults(keyword, withContext(Dispatchers.Default) { findChatHistory(rows, keyword) })
        }
    }
    val matches = result?.takeIf { it.term == term }?.hits
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val list = rememberLazyListState()
    val colors = CodexTheme.colors

    LaunchedEffect(focus) {
        withFrameNanos { }
        focus.requestFocus()
        keyboard?.show()
    }
    LaunchedEffect(term) { list.requestScrollToItem(0) }

    ChatSheet("查找会话内容", onDismiss) {
        OutlinedTextField(
            query, { query = it.take(500) },
            modifier = Modifier.fillMaxWidth().focusRequester(focus),
            label = { Text("输入关键词") }, singleLine = true, shape = CodexShapes.field,
            trailingIcon = if (query.isEmpty()) null else {
                { IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "清除关键词") } }
            },
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val status = when {
                history.loading -> "正在载入会话记录…"
                term.isEmpty() -> ""
                matches == null -> "正在查找…"
                matches.isNotEmpty() -> "找到 ${matches.size} 条消息"
                history.canLoadEarlier -> "已载入的消息中无匹配"
                else -> "未找到匹配消息"
            }
            Text(status, Modifier.weight(1f), color = colors.textSecondary, style = CodexTypography.captionMeta)
            if (history.canLoadEarlier && ready && term.isNotEmpty()) {
                TextButton(onClick = { keyboard?.hide(); onLoadEarlier() }, enabled = !history.loading,
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (history.error.isNotEmpty()) "重试载入" else "查找更早")
                }
            }
        }
        if (history.error.isNotEmpty()) ChatSheetError(history.error)
        else if (!ready && history.canLoadEarlier) {
            Text("连接电脑后可查找较早的消息", Modifier.padding(bottom = CodexSpacing.small),
                color = colors.textSecondary, style = CodexTypography.captionMeta)
        }
        LazyColumn(
            Modifier.fillMaxWidth().heightIn(max = 360.dp), state = list,
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
        ) {
            items(matches.orEmpty(), key = { it.row.id() }) { hit ->
                Surface(onClick = { keyboard?.hide(); onOpen(hit.row) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), color = colors.surfaceBase) {
                    val label = buildAnnotatedString {
                        append(hit.snippet)
                        addStyle(SpanStyle(color = colors.accentPrimary, fontWeight = FontWeight.SemiBold),
                            hit.match.first, hit.match.last + 1)
                    }
                    androidx.compose.foundation.layout.Column {
                        androidx.compose.material3.HorizontalDivider(color = colors.borderSubtle, thickness = CodexSpacing.hairline)
                        val source = when {
                            hit.row.type() == "userMessage" -> "你"
                            hit.row.phase() in listOf("commentary", "partial_answer", "partialAnswer") -> "执行过程"
                            else -> "Codex"
                        }
                        Text(source, Modifier.padding(top = 10.dp), color = colors.textSecondary, style = CodexTypography.captionMeta)
                        Text(label, Modifier.padding(top = 4.dp, bottom = 10.dp), style = CodexTypography.bodyDefault,
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
