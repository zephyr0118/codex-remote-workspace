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
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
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
                Box(Modifier.size(7.dp).background(colors.accentPrimary, CircleShape))
                Column(Modifier.weight(1f).padding(start = CodexSpacing.small)) {
                    Text(name, style = CodexTypography.captionMeta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${highlighted.size.coerceAtLeast(1)} 行", style = CodexTypography.captionMeta, color = colors.textSecondary)
                }
                WrapCodeButton(wrap) { wrap = !wrap }
                IconButton(onClick = { fullscreen = true }) { Icon(Icons.Rounded.Fullscreen, "全屏阅读代码") }
                CopyCodeButton(code)
            }
            CodeLines(shown, wrap, firstLine = firstLine, lastIsLive = streaming && !folded, modifier = Modifier.heightIn(min = 28.dp, max = 520.dp))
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
    }) { Icon(Icons.AutoMirrored.Rounded.WrapText, "自动换行", tint = if (wrap) colors.accentPrimary else colors.textSecondary) }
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

@Composable
private fun CodeReader(name: String, code: String, lines: List<CodeLine>, wrap: Boolean, firstLine: Int, onWrap: () -> Unit, onClose: () -> Unit) {
    val colors = CodexTheme.colors
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var scale by rememberSaveable { mutableFloatStateOf(1f) }
    var selected by rememberSaveable { mutableStateOf(0) }
    val matches by produceState(emptyList(), lines, query) {
        if (query.isNotBlank()) delay(160)
        value = withContext(Dispatchers.Default) {
            if (query.isBlank()) emptyList() else lines.indices.filter { lines[it].text.contains(query, ignoreCase = true) }
        }
    }
    LaunchedEffect(matches) {
        selected = 0
        matches.firstOrNull()?.let { list.scrollToItem(it) }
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
                    modifier = Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.compact))
                Row(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.compact), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                    TextButton(onClick = { scale = (scale - .1f).coerceAtLeast(.8f) }) { Text("缩小") }
                    TextButton(onClick = { scale = (scale + .1f).coerceAtMost(1.8f) }) { Text("放大") }
                    if (query.isBlank() && lines.size > 100) {
                        TextButton(onClick = { scope.launch { list.scrollToItem(lines.lastIndex) } }) { Text("末行") }
                    }
                    if (query.isNotBlank()) {
                        Text(if (matches.isEmpty()) "无匹配" else "${selected + 1} / ${matches.size}", Modifier.weight(1f),
                            style = CodexTypography.captionMeta, color = colors.textSecondary)
                        TextButton(enabled = matches.size > 1, onClick = {
                            selected = (selected + 1) % matches.size
                            scope.launch { list.animateScrollToItem(matches[selected]) }
                        }) { Text("下一项") }
                    }
                }
                SelectionContainer(Modifier.weight(1f)) {
                    CodeLines(lines, wrap, scale = scale, query = query, list = list, firstLine = firstLine, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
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
    val longest = remember(lines) { (lines.maxOfOrNull { it.text.length } ?: 0).coerceAtMost(1400) }
    val sideways = rememberScrollState()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val width = if (wrap) maxWidth else maxOf(maxWidth, gutterWidth + (longest * style.fontSize.value * .70f + 16).dp)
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
                        Text(colored, Modifier.weight(1f), style = style, color = colors.textPrimary, softWrap = wrap)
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
