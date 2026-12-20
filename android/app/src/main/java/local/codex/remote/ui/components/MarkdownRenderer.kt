package local.codex.remote.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.codex.remote.ui.theme.CodexColors
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import local.codex.remote.ui.theme.FullScreenDialogBars

internal data class MarkdownFileLinks(val attachment: (String, local.codex.remote.Timeline.MessageMedia) -> Unit, val download: (String, String) -> Unit, val available: (String) -> Boolean, val open: (MarkdownInline.FilePath) -> Unit)
internal val LocalMarkdownFileLink = staticCompositionLocalOf<MarkdownFileLinks?> { null }

@Composable
fun MarkdownRenderer(source: String, streaming: Boolean = false, modifier: Modifier = Modifier) {
    val parsed by produceState<Pair<String, List<MarkdownBlock>>?>(null, source) {
        value = source to withContext(Dispatchers.Default) { StreamingMarkdownDocument().update(source) }
    }
    val blocks = parsed?.takeIf { it.first == source }?.second
    if (blocks == null) {
        Text(compactPreview(source.take(800)).dropLastWhile { it.isHighSurrogate() }, modifier = modifier.fillMaxWidth(),
            style = CodexTypography.bodyChat, color = CodexTheme.colors.textSecondary, maxLines = 8)
    } else SelectableMarkdownReply(blocks, streaming, modifier)
}

@Composable
internal fun SelectableMarkdownReply(blocks: List<MarkdownBlock>, streaming: Boolean, modifier: Modifier = Modifier) {
    SelectionContainer(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
            blocks.forEachIndexed { index, block ->
                key(index) { MarkdownBlockContent(block, streaming && index == blocks.lastIndex) }
            }
        }
    }
}

@Composable
internal fun SelectableMarkdownBlock(block: MarkdownBlock, partial: Boolean) {
    SelectionContainer { MarkdownBlockContent(block, partial) }
}

@Composable
private fun MarkdownBlockContent(block: MarkdownBlock, partial: Boolean) {
    val colors = CodexTheme.colors
    when (block) {
        is MarkdownMath -> DisplayMath(block)
        is MarkdownBlock.Paragraph -> StyledText(block.text, partial)
        is MarkdownBlock.Heading -> StyledText(block.text, partial,
            style = when (block.level) {
                1 -> CodexTypography.displayTitle
                2 -> CodexTypography.screenTitle
                else -> CodexTypography.bodyChat.copy(fontWeight = FontWeight.SemiBold)
            }, modifier = Modifier.padding(top = if (block.level <= 2) 6.dp else 2.dp).semantics { heading() })
        is MarkdownBlock.Quote -> StyledText(block.text, partial,
            modifier = Modifier.fillMaxWidth().drawBehind {
                drawLine(colors.accentPrimary.copy(alpha = .55f), androidx.compose.ui.geometry.Offset.Zero,
                    androidx.compose.ui.geometry.Offset(0f, size.height), strokeWidth = 3.dp.toPx())
            }.padding(start = 14.dp, top = 3.dp, bottom = 3.dp), color = colors.textSecondary)
        is MarkdownBlock.Callout -> MarkdownCallout(block, partial)
        is MarkdownBlock.ListItems -> Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
            block.entries.forEachIndexed { position, entry ->
                Row(Modifier.fillMaxWidth().padding(start = (entry.indentation * 3).coerceAtMost(44).dp),
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    val marker = when (entry.checked) { true -> "☑"; false -> "☐"; null -> entry.marker }
                    Text(marker, color = if (entry.checked == true) colors.statusOnline else colors.textSecondary,
                        style = CodexTypography.bodyChat)
                    StyledText(entry.text, partial && position == block.entries.lastIndex, modifier = Modifier.weight(1f))
                }
            }
        }
        is MarkdownBlock.Code -> CodeBlockCard(block.text, block.language, streaming = partial && !block.closed)
        is MarkdownBlock.Table -> MarkdownTable(block, partial)
        MarkdownBlock.Rule -> HorizontalDivider(color = colors.borderSubtle)
    }
}

@Composable
private fun MarkdownCallout(block: MarkdownBlock.Callout, partial: Boolean) {
    val colors = CodexTheme.colors
    val (label, tint) = when (block.kind) {
        CalloutKind.NOTE -> "说明" to colors.accentPrimary
        CalloutKind.WARNING -> "注意" to colors.statusPending
        CalloutKind.TIP -> "提示" to colors.statusOnline
    }
    Surface(Modifier.fillMaxWidth(), color = tint.copy(alpha = .10f), shape = CodexShapes.card,
        border = BorderStroke(CodexSpacing.hairline, tint.copy(alpha = .32f))) {
        Column(Modifier.padding(CodexSpacing.compact), verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
            Text(label, style = CodexTypography.sectionLabel, color = tint)
            if (block.text.isNotBlank() || partial) StyledText(block.text, partial)
        }
    }
}

@Composable
internal fun StreamPulse(modifier: Modifier = Modifier, color: Color = CodexTheme.colors.statusRunning) {
    val transition = rememberInfiniteTransition(label = "stream")
    val fade by transition.animateFloat(initialValue = .35f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(650), RepeatMode.Reverse), label = "pulse alpha")
    Box(modifier.size(7.dp).graphicsLayer { alpha = fade }.clip(CircleShape).background(color))
}

@Composable
internal fun StyledText(
    source: String,
    streaming: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = CodexTypography.bodyChat,
    color: Color = CodexTheme.colors.textPrimary,
    literal: Boolean = false,
    conflicts: Set<String>? = null,
    cellWidth: Dp? = null,
) {
    val colors = CodexTheme.colors
    val openFile = LocalMarkdownFileLink.current
    val tokens = if (source.length <= 384) remember(source, streaming, literal) { inlineMarkdown(source, streaming, literal = literal) }
    else {
        val parsed by produceState<Triple<String, Boolean, List<MarkdownInline>>?>(null, source, streaming, literal) {
            value = Triple(source, streaming, withContext(Dispatchers.Default) { inlineMarkdown(source, streaming, literal = literal) })
        }
        parsed?.takeIf { it.first == source && it.second == streaming }?.third
    }
    var inspectedPath by remember { mutableStateOf<InspectedLocalPath?>(null) }
    val onInspect: (InspectedLocalPath) -> Unit = { inspectedPath = it }
    val styled = remember(tokens, source, colors, conflicts, openFile) {
        if (tokens == null) AnnotatedString(source) else buildAnnotatedString {
            appendTokens(tokens, colors, conflicts ?: pathConflicts(tokens.asSequence()), onInspect, openFile != null)
        }
    }
    val math = remember(tokens) { tokens?.equations().orEmpty() }
    when {
        math.isEmpty() -> Text(styled, modifier = modifier, style = style, color = color)
        // Tables use intrinsic heights, so use the known cell width without subcomposition.
        cellWidth != null -> Text(styled, modifier = modifier, style = style, color = color,
            inlineContent = inlineEquations(math, style.fontSize, color, cellWidth))
        else -> BoxWithConstraints(modifier) {
            Text(styled, style = style, color = color,
                inlineContent = inlineEquations(math, style.fontSize, color, maxWidth))
        }
    }
    inspectedPath?.let { target ->
        LocalPathInspectDialog(
            target = target,
            canOpen = openFile?.available?.invoke(target.fileToken.path) == true,
            onOpen = {
                val tok = target.fileToken
                inspectedPath = null
                openFile?.open(tok)
            },
            onDismiss = { inspectedPath = null },
        )
    }
}

private data class InspectedLocalPath(
    val shortLabel: String,
    val fullPath: String,
    val fileToken: MarkdownInline.FilePath,
)

private fun AnnotatedString.Builder.appendTokens(
    tokens: List<MarkdownInline>,
    colors: CodexColors,
    conflicts: Set<String>,
    onInspect: (InspectedLocalPath) -> Unit,
    downloadable: Boolean,
) {
    for (token in tokens) when (token) {
        is MarkdownMath -> appendInlineContent(token.source, token.source.replace('\n', ' '))
        is MarkdownInline.Plain -> append(token.text)
        is MarkdownInline.Code -> {
            pushStyle(SpanStyle(background = colors.surfaceElevated, fontFamily = FontFamily.Monospace))
            append(token.text)
            pop()
        }
        is MarkdownInline.FilePath -> {
            val label = token.label(conflicts)
            val chip = SpanStyle(background = colors.accentSoftBg, color = colors.accentPrimary,
                fontWeight = FontWeight.Medium)
            pushLink(LinkAnnotation.Clickable(token.path, TextLinkStyles(style = chip)) {
                onInspect(InspectedLocalPath(label, token.path, token))
            })
            append(" $label ")
            pop()
        }
        is MarkdownInline.Emphasis -> {
            pushStyle(SpanStyle(fontWeight = if (token.bold) FontWeight.Bold else null,
                fontStyle = if (token.italic) FontStyle.Italic else null,
                textDecoration = if (token.strike) TextDecoration.LineThrough else null))
            appendTokens(token.content, colors, conflicts, onInspect, downloadable)
            pop()
        }
        is MarkdownInline.Link -> {
            if (downloadable && downloadableUrl(token.url)) {
                pushLink(LinkAnnotation.Clickable(token.url, TextLinkStyles(style = SpanStyle(
                    color = colors.accentPrimary, textDecoration = TextDecoration.Underline))) {
                    onInspect(InspectedLocalPath(token.label, token.url, MarkdownInline.FilePath(token.label, token.url, null)))
                })
            } else pushLink(LinkAnnotation.Url(token.url, TextLinkStyles(style = SpanStyle(
                color = colors.accentPrimary, textDecoration = TextDecoration.Underline))))
            append(token.label)
            pop()
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun LocalPathInspectDialog(
    target: InspectedLocalPath,
    canOpen: Boolean,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = CodexTheme.colors
    val clipboard = LocalClipboardManager.current
    val links = LocalMarkdownFileLink.current
    val web = target.fullPath.startsWith("https://", true)
    val handler = androidx.compose.ui.platform.LocalUriHandler.current
    val fileName = if (web) android.net.Uri.parse(target.fullPath).lastPathSegment ?: target.shortLabel
        else target.fullPath.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
    var copied by remember(target.fullPath) { mutableStateOf(false) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = CodexShapes.composer,
            color = colors.surfaceBase,
            border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
            shadowElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier.padding(CodexSpacing.comfortable),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(38.dp).background(colors.accentSoftBg, CodexShapes.card),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Description, null, Modifier.size(21.dp), tint = colors.accentPrimary)
                    }
                    Column(Modifier.weight(1f).padding(start = CodexSpacing.small)) {
                        val filename = fileName
                        Text(filename, style = CodexTypography.listTitle, color = colors.textPrimary,
                            maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                        val line = target.fileToken.line
                        val caption = if (line != null) "第 $line 行" else target.shortLabel.takeIf { it != filename }
                        if (caption != null) Text(caption, style = CodexTypography.captionMeta, color = colors.textSecondary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, "关闭") }
                }
                Text(if (web) "下载地址" else "完整本机路径", style = CodexTypography.captionMeta, color = colors.textSecondary)
                SelectionContainer(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = CodexShapes.card,
                        color = colors.codeBg,
                        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
                    ) {
                        Text(
                            target.fullPath,
                            modifier = Modifier.padding(CodexSpacing.compact),
                            style = CodexTypography.bodyDefault.copy(lineBreak = LineBreak.Paragraph),
                            color = colors.textPrimary,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small, Alignment.End),
                ) {
                    OutlinedButton(modifier = Modifier.weight(1f), onClick = {
                        clipboard.setText(AnnotatedString(target.fullPath))
                        copied = true
                    }) {
                        Text(if (copied) "已复制路径" else "复制路径", style = CodexTypography.tabLabel)
                    }
                    if (web || canOpen) {
                        OutlinedButton(modifier = Modifier.weight(1f), onClick = {
                            if (web) handler.openUri(target.fullPath) else onOpen()
                        }) { Text(if (web) "浏览器打开" else "打开文件", style = CodexTypography.tabLabel) }
                    }
                }
                if (links != null) {
                    Button(modifier = Modifier.fillMaxWidth(), onClick = {
                        onDismiss()
                        links.download(target.fullPath, fileName)
                    }) { Text("下载到手机") }
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun MarkdownTable(table: MarkdownBlock.Table, streaming: Boolean) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val colors = CodexTheme.colors
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val rows = remember(table) { listOf(table.header) + table.rows }
    val (conflicts, preferredWidths) = remember(table) {
        val cells = rows.map { row -> row.map { inlineMarkdown(it) } }
        val conflicts = pathConflicts(cells.asSequence().flatten().flatten())
        fun renderedLen(cell: List<MarkdownInline>): Int = cell.sumOf { tok ->
            when (tok) {
                is MarkdownMath -> tok.tex.length
                is MarkdownInline.Plain -> tok.text.length
                is MarkdownInline.Code -> tok.text.length
                is MarkdownInline.FilePath -> tok.label(conflicts).length + 2
                is MarkdownInline.Link -> tok.label.length
                is MarkdownInline.Emphasis -> tok.content.size * 6
            }
        }
        conflicts to table.header.indices.map { index ->
            val largest = cells.maxOf { renderedLen(it[index]) }
            (largest * 9 + 24).coerceIn(80, 260).dp
        }
    }
    val available = maxWidth
    val widths = remember(preferredWidths, available) {
        fitTableColumns(preferredWidths, available)
    }
    var full by rememberSaveable { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth(), shape = CodexShapes.card, color = colors.surfaceBase,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle)) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = CodexSpacing.compact),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (table.rows.size > 12) "预览 12 / ${table.rows.size} 行" else "表格 · ${table.rows.size} 行", Modifier.weight(1f),
                    style = CodexTypography.captionMeta, color = colors.textSecondary)
                IconButton(onClick = { full = true }) { Icon(Icons.Rounded.Fullscreen, "全屏查看表格") }
            }
            Column(Modifier.horizontalScroll(rememberScrollState())) {
                rows.take(13).forEachIndexed { index, row ->
                    MarkdownTableRow(row, index, table, widths, conflicts, streaming && index == rows.lastIndex)
                }
            }
            if (table.rows.size > 12) {
                TextButton(onClick = { full = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("查看全部 ${table.rows.size} 行")
                }
            }
        }
    }
    if (full) {
        Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            FullScreenDialogBars()
            Surface(Modifier.fillMaxSize(), color = colors.surfaceBase) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { full = false }) { Icon(Icons.Rounded.Close, "关闭全屏表格") }
                        Text("表格", Modifier.weight(1f), style = CodexTypography.screenTitle)
                        IconButton(onClick = {
                            scope.launch {
                                clipboard.setText(AnnotatedString(withContext(Dispatchers.Default) { table.asTsv() }))
                            }
                        }) { Icon(Icons.Rounded.ContentCopy, "复制已加载表格为 TSV") }
                    }
                    SelectionContainer(Modifier.weight(1f)) {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            val fullWidth = maxWidth
                            val fullColumns = remember(preferredWidths, fullWidth) { fitTableColumns(preferredWidths, fullWidth) }
                            Box(Modifier.fillMaxSize().horizontalScroll(rememberScrollState())) {
                                LazyColumn(Modifier.width(tableWidth(fullColumns))) {
                                    itemsIndexed(rows) { index, row -> MarkdownTableRow(row, index, table, fullColumns, conflicts, false) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun tableWidth(columns: List<Dp>): Dp =
    columns.fold(0.dp) { width, column -> width + column } + CodexSpacing.hairline * (columns.size - 1)

private fun fitTableColumns(columns: List<Dp>, available: Dp): List<Dp> {
    val occupied = tableWidth(columns)
    if (available <= occupied) return columns
    val extra = (available - occupied) / columns.size
    return columns.map { it + extra }
}

@Composable
private fun MarkdownTableRow(
    row: List<String>,
    rowIndex: Int,
    table: MarkdownBlock.Table,
    widths: List<Dp>,
    conflicts: Set<String>,
    streaming: Boolean,
) {
    val colors = CodexTheme.colors
    if (rowIndex > 0) HorizontalDivider(color = colors.borderSubtle)
    Row(Modifier.background(if (rowIndex == 0) colors.surfaceElevated else colors.surfaceBase).height(IntrinsicSize.Min)) {
        row.forEachIndexed { index, cell ->
            if (index > 0) Box(Modifier.width(CodexSpacing.hairline).fillMaxHeight().background(colors.borderSubtle))
            StyledText(cell, streaming && index == row.lastIndex, conflicts = conflicts,
                cellWidth = widths[index] - CodexSpacing.compact * 2,
                modifier = Modifier.width(widths[index]).padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.small),
                style = CodexTypography.bodyDefault.copy(
                    fontWeight = if (rowIndex == 0) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = when (table.alignment[index]) {
                        TableAlignment.START -> TextAlign.Start
                        TableAlignment.CENTER -> TextAlign.Center
                        TableAlignment.END -> TextAlign.End
                    }))
        }
    }
}
