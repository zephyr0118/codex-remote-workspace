package local.codex.remote.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.rounded.Code
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.codex.remote.ui.theme.CodexColors
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.FullScreenDialogBars
import local.codex.remote.ui.theme.CodexTypography

@Composable
fun CodeBlockCard(
    code: String, language: String?, modifier: Modifier = Modifier, streaming: Boolean = false, firstLine: Int = 1,
) {
    val colors = CodexTheme.colors
    val syntax = remember { CodeSyntax() }
    val highlighted by produceState(emptyList(), code, language) {
        value = withContext(Dispatchers.Default) { syntax.update(code, language.orEmpty()) }
    }
    val name = language.orEmpty().ifBlank { "代码" }
    var wrap by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    val folded = highlighted.size > 28 && !expanded
    val shown = if (folded) highlighted.take(22) else highlighted
    Surface(modifier.fillMaxWidth(), color = colors.codeBg, shape = CodexShapes.card,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle)) {
        Column {
            Row(Modifier.fillMaxWidth().background(colors.codeHeaderBg).padding(start = CodexSpacing.compact),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Code, null, Modifier.size(18.dp), tint = colors.textSecondary)
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.padding(start = 6.dp).weight(1f, fill = false), style = CodexTypography.tabLabel,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${highlighted.size.coerceAtLeast(1)} 行", Modifier.padding(start = 8.dp),
                        style = CodexTypography.captionMeta, color = colors.textSecondary, maxLines = 1)
                }
                WrapCodeButton(wrap) { wrap = !wrap }
                IconButton(onClick = { fullscreen = true }) { Icon(Icons.Rounded.Fullscreen, "全屏阅读代码", Modifier.size(21.dp), tint = colors.textSecondary) }
                CopyCodeButton(code)
            }
            CodeLines(shown, wrap, firstLine = firstLine, lastIsLive = streaming && !folded, modifier = Modifier.padding(vertical = 10.dp).heightIn(min = 28.dp, max = 520.dp))
            if (highlighted.size > 28) {
                TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth().background(colors.codeHeaderBg)) {
                    Text(if (folded) "展开全部 ${highlighted.size} 行" else "收起代码")
                }
            }
        }
    }
    if (fullscreen) CodeReader(name, code, highlighted, wrap, firstLine, onWrap = { wrap = !wrap }, onClose = { fullscreen = false })
}

@Composable
private fun WrapCodeButton(wrap: Boolean, onClick: () -> Unit) {
    val colors = CodexTheme.colors
    IconButton(onClick = onClick, modifier = Modifier.semantics {
        stateDescription = if (wrap) "换行已开启" else "换行已关闭"
    }) { Icon(Icons.AutoMirrored.Rounded.WrapText, "自动换行", Modifier.size(20.dp), tint = if (wrap) colors.accentPrimary else colors.textSecondary) }
}

@Suppress("DEPRECATION")
@Composable
private fun CopyCodeButton(code: String) {
    val clipboard = LocalClipboardManager.current
    val colors = CodexTheme.colors
    var copied by remember { mutableStateOf(0) }
    LaunchedEffect(copied) { if (copied > 0) { delay(1_500); copied = 0 } }
    IconButton(onClick = {
        clipboard.setText(AnnotatedString(code))
        copied++
    }) {
        Icon(if (copied > 0) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            if (copied > 0) "已复制代码" else "复制代码",
            Modifier.size(20.dp), tint = if (copied > 0) colors.statusOnline else colors.textSecondary)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CodeReader(name: String, code: String, lines: List<CodeLine>, wrap: Boolean, firstLine: Int, onWrap: () -> Unit, onClose: () -> Unit) {
    val colors = CodexTheme.colors
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var scale by rememberSaveable { mutableFloatStateOf(1f) }
    var selectedLine by rememberSaveable { mutableIntStateOf(-1) }
    var selectedQuery by rememberSaveable { mutableStateOf("") }
    var showLineDialog by rememberSaveable { mutableStateOf(false) }
    val found by produceState<Pair<String, List<Int>>?>(null, lines, query) {
        if (query.isNotBlank()) delay(160)
        val indices = withContext(Dispatchers.Default) {
            if (query.isBlank()) emptyList() else lines.indices.filter { lines[it].text.contains(query, ignoreCase = true) }
        }
        value = query to indices
    }
    val matches = found?.takeIf { it.first == query }?.second
    val selected = matches?.binarySearch(selectedLine)?.coerceAtLeast(0) ?: 0
    LaunchedEffect(query, matches) {
        if (matches != null && (selectedQuery != query || matches.binarySearch(selectedLine) < 0)) {
            selectedQuery = query
            selectedLine = matches.firstOrNull() ?: -1
            if (selectedLine >= 0) list.scrollToItem(selectedLine)
        }
    }
    fun moveMatch(direction: Int) {
        val indices = matches ?: return
        if (indices.size < 2) return
        val next = indices[(selected + direction + indices.size) % indices.size]
        selectedLine = next
        scope.launch { list.scrollToItem(next) }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        FullScreenDialogBars()
        Surface(Modifier.fillMaxSize(), color = colors.codeBg) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().background(colors.codeHeaderBg).padding(horizontal = CodexSpacing.small),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "关闭全屏代码") }
                    Text(name, Modifier.weight(1f), style = CodexTypography.bodyDefault, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    WrapCodeButton(wrap, onWrap)
                    CopyCodeButton(code)
                }
                OutlinedTextField(query, { query = it.take(128) }, label = { Text("查找代码") }, singleLine = true,
                    trailingIcon = if (query.isEmpty()) null else {
                        { IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "清除代码搜索") } }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.compact))
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.compact),
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                    TextButton(onClick = { scale = (scale - .1f).coerceAtLeast(.8f) }) { Text("缩小") }
                    TextButton(onClick = { scale = (scale + .1f).coerceAtMost(1.8f) }) { Text("放大") }
                    if (lines.size > 1) TextButton(onClick = { showLineDialog = true }) { Text("跳到行") }
                    if (lines.size > 100) {
                        TextButton(onClick = { scope.launch { list.scrollToItem(lines.lastIndex) } }) { Text("末行") }
                    }
                }
                if (query.isNotBlank()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.compact),
                        verticalAlignment = Alignment.CenterVertically) {
                        val resultLabel = when {
                            matches == null -> "查找中…"
                            matches.isEmpty() -> "无匹配"
                            else -> "${selected + 1} / ${matches.size}"
                        }
                        Text(resultLabel, Modifier.weight(1f),
                            style = CodexTypography.captionMeta, color = colors.textSecondary)
                        val hasMore = (matches?.size ?: 0) > 1
                        TextButton(enabled = hasMore, onClick = { moveMatch(-1) }) { Text("上一项") }
                        TextButton(enabled = hasMore, onClick = { moveMatch(1) }) { Text("下一项") }
                    }
                }
                SelectionContainer(Modifier.weight(1f)) {
                    CodeLines(lines, wrap, scale = scale, query = query, list = list, firstLine = firstLine, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
    if (showLineDialog && lines.isNotEmpty()) {
        CodeLineDialog(firstLine, lines.size, onClose = { showLineDialog = false }) { index ->
            showLineDialog = false
            scope.launch { list.scrollToItem(index) }
        }
    }
}

internal fun codeLineIndex(input: String, firstLine: Int, count: Int): Int? {
    val number = input.trim().toLongOrNull() ?: return null
    if (number < firstLine || number >= firstLine.toLong() + count) return null
    return (number - firstLine).toInt()
}

@Composable
private fun CodeLineDialog(firstLine: Int, count: Int, onClose: () -> Unit, onChoose: (Int) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    val target = codeLineIndex(input, firstLine, count)
    fun jump() { target?.let(onChoose) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("跳到行") },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("行号") },
                supportingText = { Text("第 $firstLine–${firstLine.toLong() + count - 1} 行") },
                isError = input.isNotBlank() && target == null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { jump() }),
            )
        },
        confirmButton = { TextButton(enabled = target != null, onClick = ::jump) { Text("跳转") } },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
    )
}

@Composable
private fun CodeLines(
    lines: List<CodeLine>,
    wrap: Boolean,
    modifier: Modifier = Modifier,
    scale: Float = 1f,
    query: String = "",
    lastIsLive: Boolean = false,
    firstLine: Int = 1,
    list: LazyListState = rememberLazyListState(),
) {
    val colors = CodexTheme.colors
    val style = CodexTypography.codeBlock.let { it.copy(fontSize = it.fontSize * scale, lineHeight = it.lineHeight * scale) }
    val gutterWidth = ((firstLine + lines.size).toString().length * 9 + 22).dp * scale
    val widthUnits = remember(lines) { lines.maxOfOrNull { it.widthTenthsOfEm } ?: 0 }
    val sideways = rememberScrollState()
    val density = LocalDensity.current
    val desired = with(density) {
        // Very wide text wraps at the layout boundary instead of clipping or creating an unbounded child.
        (gutterWidth + style.fontSize.toDp() * (widthUnits / 10f) + 16.dp).coerceAtMost(12_000.toDp())
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val width = if (wrap) maxWidth else maxOf(maxWidth, desired)
        Box(Modifier.then(if (wrap) Modifier else Modifier.horizontalScroll(sideways))) {
            LazyColumn(Modifier.width(width).heightIn(min = 25.dp), state = list) {
                itemsIndexed(lines) { index, line ->
                    val live = lastIsLive && index == lines.lastIndex
                    val colored = remember(line, query, colors, live) { styleCodeLine(line, query, live, colors) }
                    Row(Modifier.fillMaxWidth().padding(end = CodexSpacing.small)) {
                        DisableSelection {
                            Text("${index + firstLine}", Modifier.width(gutterWidth).padding(end = CodexSpacing.small),
                                style = style, color = colors.textSecondary, textAlign = TextAlign.End)
                        }
                        Text(colored, Modifier.weight(1f), style = style, color = colors.textPrimary)
                    }
                }
            }
        }
    }
}

private fun styleCodeLine(line: CodeLine, query: String, live: Boolean, colors: CodexColors): AnnotatedString = buildAnnotatedString {
    append(line.text.ifEmpty { " " })
    line.spans.forEach { span ->
        val tint = when (span.token) {
            CodeToken.COMMENT -> colors.textSecondary
            CodeToken.ADD, CodeToken.STRING -> colors.diffAddText
            CodeToken.DELETE -> colors.diffDelText
            CodeToken.NUMBER, CodeToken.ANNOTATION -> colors.statusPending
            CodeToken.KEY, CodeToken.TYPE, CodeToken.TAG, CodeToken.KEYWORD, CodeToken.HUNK -> colors.accentPrimary
        }
        addStyle(SpanStyle(color = tint), span.start, span.end)
    }
    if (query.isNotBlank()) {
        var next = line.text.indexOf(query, ignoreCase = true)
        while (next >= 0) {
            addStyle(SpanStyle(background = colors.statusPending.copy(alpha = .30f)), next, next + query.length)
            next = line.text.indexOf(query, startIndex = next + query.length, ignoreCase = true)
        }
    }
    if (live) {
        pushStyle(SpanStyle(color = colors.accentPrimary))
        append("▏")
        pop()
    }
}
