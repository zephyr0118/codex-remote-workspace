package local.codex.remote.ui.search

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import local.codex.remote.ui.components.WorkspaceTab
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

data class GlobalSearchActions(
    val onQueryChange: (String) -> Unit,
    val onFilterChange: (SearchFilter) -> Unit,
    val onSearch: () -> Unit,
    val onLoadMore: () -> Unit,
    val onRetry: () -> Unit,
    val onBack: () -> Unit,
    val onOpen: (SearchMatch) -> Unit,
)

@Composable
fun GlobalSearchScreen(
    state: GlobalSearchState,
    projectNames: Map<String, String>,
    actions: GlobalSearchActions,
    modifier: Modifier = Modifier,
    computer: String = "",
) {
    val colors = CodexTheme.colors
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val results = rememberLazyListState()

    val leave = {
        keyboard?.hide()
        actions.onBack()
    }
    BackHandler(onBack = leave)
    LaunchedEffect(focus) {
        withFrameNanos { }
        focus.requestFocus()
        keyboard?.show()
    }
    LaunchedEffect(state.query, state.filter) { results.scrollToItem(0) }
    LaunchedEffect(state.matches.size, state.canLoadMore, state.loading, state.error) {
        if (state.matches.isEmpty() || !state.canLoadMore || state.loading || state.error != null) return@LaunchedEffect
        val trigger = (state.matches.size - 3).coerceAtLeast(0)
        snapshotFlow { results.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }.first { it >= trigger }
        actions.onLoadMore()
    }

    Scaffold(modifier = modifier.fillMaxSize(), containerColor = colors.surfaceBase, contentWindowInsets = WindowInsets.safeDrawing) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 6.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = leave) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
                TextField(
                    value = state.query,
                    onValueChange = actions.onQueryChange,
                    modifier = Modifier.weight(1f).focusRequester(focus),
                    placeholder = { Text("搜索会话内容", style = CodexTypography.bodyDefault) },
                    singleLine = true,
                    shape = CodexShapes.field,
                    textStyle = CodexTypography.bodyDefault,
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = if (state.query.isEmpty()) null else {
                        {
                            IconButton(onClick = {
                                actions.onQueryChange("")
                                focus.requestFocus()
                                keyboard?.show()
                            }) { Icon(Icons.Rounded.Close, "清空搜索") }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        if (state.query.isNotBlank()) {
                            actions.onSearch()
                            focusManager.clearFocus()
                            keyboard?.hide()
                        }
                    }),
                    colors = TextFieldDefaults.colors(focusedContainerColor = colors.surfaceElevated,
                        unfocusedContainerColor = colors.surfaceElevated, focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent),
                )
            }
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                WorkspaceTab("全部", state.filter == SearchFilter.ALL, { actions.onFilterChange(SearchFilter.ALL) }, Modifier.weight(1f))
                WorkspaceTab("仅已归档", state.filter == SearchFilter.ARCHIVED_ONLY,
                    { actions.onFilterChange(SearchFilter.ARCHIVED_ONLY) }, Modifier.weight(1f))
            }
            HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
            if (state.query.isBlank()) {
                Text(
                    if (state.filter == SearchFilter.ARCHIVED_ONLY) "输入关键词，只查找已归档的会话。"
                    else "输入关键词，搜索这台电脑上的会话，包括已归档的内容。",
                    Modifier.padding(CodexSpacing.pageHorizontal),
                    color = colors.textSecondary, style = CodexTypography.bodyDefault,
                )
                return@Column
            }
            Text(
                if (state.limitReached) "已显示前 160 条，请缩小搜索范围。"
                else "${if (computer.isBlank()) "当前电脑" else computer} · 已找到 ${state.matches.size} 条",
                Modifier.padding(horizontal = CodexSpacing.pageHorizontal, vertical = CodexSpacing.compact),
                color = colors.textSecondary, style = CodexTypography.captionMeta,
            )
            if (state.matches.isEmpty() && state.error == null) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    if (state.loading) CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
                    else Text("未找到匹配的会话", color = colors.textSecondary, style = CodexTypography.bodyDefault,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            } else {
                LazyColumn(state = results, modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = CodexSpacing.pageHorizontal)) {
                    items(state.matches, key = { it.id }) { result ->
                        val project = projectNames[result.projectId].orEmpty().ifBlank {
                            result.cwd.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
                        }
                        SearchRow(result, state.query, project, state.filter == SearchFilter.ALL) {
                            keyboard?.hide()
                            actions.onOpen(result)
                        }
                    }
                    when {
                        state.error != null -> item(key = "search-error") {
                            Surface(color = colors.statusDangerBg, shape = CodexShapes.card, modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.small)) {
                                    Text(state.error, color = colors.diffDelText, style = CodexTypography.bodyDefault,
                                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                                    TextButton(onClick = actions.onRetry) { Text("重试失败的范围") }
                                    if (state.canLoadMore) TextButton(onClick = actions.onLoadMore) { Text("继续加载有效范围") }
                                }
                            }
                        }
                        state.loading -> item(key = "search-loading") {
                            Box(Modifier.fillMaxWidth().padding(CodexSpacing.pageHorizontal), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                            }
                        }
                        state.canLoadMore -> item(key = "search-more") {
                            TextButton(onClick = actions.onLoadMore, modifier = Modifier.fillMaxWidth()) { Text("加载更多") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchRow(result: SearchMatch, query: String, project: String, showArchive: Boolean, onOpen: () -> Unit) {
    val colors = CodexTheme.colors
    val highlight = SpanStyle(color = colors.accentPrimary, fontWeight = FontWeight.SemiBold, background = colors.accentSoftBg)
    val title = remember(result.title, query, highlight) {
        buildAnnotatedString {
            val visible = compactPreview(result.title, query)
            append(visible)
            matchedSearchRanges(visible, query).forEach { addStyle(highlight, it.first, it.last + 1) }
        }
    }
    val snippet = remember(result.snippet, query, highlight) {
        buildAnnotatedString {
            val visible = compactPreview(result.snippet, query)
            append(visible)
            matchedSearchRanges(visible, query).forEach { addStyle(highlight, it.first, it.last + 1) }
        }
    }
    Surface(onClick = onOpen, modifier = Modifier.fillMaxWidth(), color = colors.surfaceBase) {
        Column(Modifier.padding(vertical = CodexSpacing.compact),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
            Text(title, style = CodexTypography.listTitle, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
            if (snippet.isNotBlank()) {
                Text(snippet, color = colors.textSecondary, style = CodexTypography.bodyDefault,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (project.isNotEmpty() || showArchive && result.archived) {
                Row(horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically) {
                    if (project.isNotEmpty()) {
                        Surface(Modifier.weight(1f, fill = false), color = colors.surfaceElevated, contentColor = colors.textSecondary, shape = CodexShapes.badge) {
                            Row(Modifier.padding(horizontal = 6.dp, vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Folder, null, Modifier.size(13.dp))
                                Text(project, style = CodexTypography.captionMeta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    if (showArchive && result.archived) Text("已归档", color = colors.textSecondary, style = CodexTypography.captionMeta)
                }
            }
        }
    }
    HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
}

internal fun matchedSearchRanges(text: String, query: String): List<IntRange> {
    val phrase = query.trim()
    if (phrase.isEmpty()) return emptyList()
    fun occurrences(term: String): List<IntRange> = buildList {
        var start = text.indexOf(term, ignoreCase = true)
        while (start >= 0) {
            add(start until start + term.length)
            start = text.indexOf(term, start + term.length, ignoreCase = true)
        }
    }
    val exact = occurrences(phrase)
    if (exact.isNotEmpty()) return exact
    val matches = phrase.split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct().flatMap(::occurrences).sortedBy { it.first }
    return buildList {
        for (range in matches) {
            val previous = lastOrNull()
            if (previous != null && range.first <= previous.last) {
                this[lastIndex] = previous.first..maxOf(range.last, previous.last)
            } else add(range)
        }
    }
}
