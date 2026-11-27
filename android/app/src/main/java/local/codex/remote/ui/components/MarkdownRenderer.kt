package local.codex.remote.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import local.codex.remote.ui.theme.CodexColors
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

@Composable
fun MarkdownRenderer(source: String, streaming: Boolean = false, modifier: Modifier = Modifier) {
    val document = remember { StreamingMarkdownDocument() }
    val blocks = remember(document, source) { document.update(source) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
        SelectionContainer {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                blocks.forEachIndexed { index, block ->
                    key(index) {
                        MarkdownBlockContent(block, streaming && index == blocks.lastIndex)
                    }
                }
            }
        }
        if (streaming) StreamPulse(Modifier.padding(vertical = CodexSpacing.grid))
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
        is MarkdownBlock.Paragraph -> StyledText(block.text, partial)
        is MarkdownBlock.Heading -> StyledText(block.text, partial,
            style = when (block.level) {
                1 -> CodexTypography.displayTitle
                2 -> CodexTypography.screenTitle
                else -> CodexTypography.bodyChat.copy(fontWeight = FontWeight.SemiBold)
            }, modifier = Modifier.semantics { heading() })
        is MarkdownBlock.Quote -> StyledText(block.text, partial,
            modifier = Modifier.fillMaxWidth().drawBehind {
                val width = 3.dp.toPx()
                val start = if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - width
                drawRoundRect(colors.accentPrimary, Offset(start, 0f), Size(width, size.height), CornerRadius(width / 2f))
            }.padding(start = CodexSpacing.compact + 3.dp), color = colors.textSecondary)
        is MarkdownBlock.ListItems -> Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
            block.entries.forEachIndexed { position, entry ->
                Row(Modifier.fillMaxWidth().padding(start = (entry.indentation * 3).coerceAtMost(44).dp),
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    val marker = when (entry.checked) { true -> "☑"; false -> "☐"; null -> entry.marker }
                    Text(marker, color = colors.textSecondary, style = CodexTypography.bodyChat)
                    StyledText(entry.text, partial && position == block.entries.lastIndex, modifier = Modifier.weight(1f))
                }
            }
        }
        is MarkdownBlock.Code -> CodeBlockCard(block.text, block.language)
        is MarkdownBlock.Table -> MarkdownTable(block, partial)
        MarkdownBlock.Rule -> HorizontalDivider(color = colors.borderSubtle)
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
private fun StyledText(
    source: String,
    streaming: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = CodexTypography.bodyChat,
    color: Color = CodexTheme.colors.textPrimary,
) {
    val colors = CodexTheme.colors
    val styled = remember(source, streaming, colors) { spanMarkdown(source, streaming, colors) }
    Text(styled, modifier = modifier, style = style, color = color)
}

private fun spanMarkdown(source: String, streaming: Boolean, colors: CodexColors): AnnotatedString = buildAnnotatedString {
    appendTokens(inlineMarkdown(source, streaming), colors)
}

private fun AnnotatedString.Builder.appendTokens(tokens: List<MarkdownInline>, colors: CodexColors) {
    for (token in tokens) when (token) {
        is MarkdownInline.Plain -> append(token.text)
        is MarkdownInline.Code -> {
            pushStyle(SpanStyle(background = colors.surfaceElevated, fontFamily = FontFamily.Monospace))
            append(token.text)
            pop()
        }
        is MarkdownInline.Emphasis -> {
            pushStyle(SpanStyle(fontWeight = if (token.bold) FontWeight.Bold else null,
                fontStyle = if (token.italic) FontStyle.Italic else null,
                textDecoration = if (token.strike) TextDecoration.LineThrough else null))
            appendTokens(token.content, colors)
            pop()
        }
        is MarkdownInline.Link -> {
            pushLink(LinkAnnotation.Url(token.url, TextLinkStyles(style = SpanStyle(
                color = colors.accentPrimary, textDecoration = TextDecoration.Underline))))
            append(token.label)
            pop()
        }
    }
}

@Suppress("DEPRECATION")
@Composable
fun CodeBlockCard(code: String, language: String?, modifier: Modifier = Modifier) {
    val colors = CodexTheme.colors
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    var copied by remember { mutableStateOf(0) }
    LaunchedEffect(copied) { if (copied > 0) { delay(1_500); copied = 0 } }
    val styled = remember(code, language, colors) { colorCode(code, language.orEmpty(), colors) }
    Surface(modifier = modifier.fillMaxWidth(), color = colors.codeBg, shape = CodexShapes.card,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle)) {
        Column {
            Row(Modifier.fillMaxWidth().background(colors.codeHeaderBg).heightIn(min = 34.dp).padding(start = CodexSpacing.compact),
                verticalAlignment = Alignment.CenterVertically) {
                Text(language.orEmpty().ifBlank { "代码" }, style = CodexTypography.captionMeta,
                    color = colors.textSecondary, modifier = Modifier.weight(1f))
                Row(Modifier.heightIn(min = 40.dp).clickable(role = Role.Button) {
                    clipboard.setText(AnnotatedString(code))
                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    copied++
                }.padding(horizontal = CodexSpacing.compact), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                    Icon(if (copied > 0) Icons.Rounded.Check else Icons.Rounded.ContentCopy, null,
                        Modifier.size(16.dp), tint = colors.textSecondary)
                    Text(if (copied > 0) "已复制" else "复制代码", style = CodexTypography.captionMeta, color = colors.textSecondary)
                }
            }
            Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(CodexSpacing.compact)) {
                Text(styled, style = CodexTypography.codeBlock, color = colors.textPrimary, softWrap = false)
            }
        }
    }
}

@Composable
private fun MarkdownTable(table: MarkdownBlock.Table, streaming: Boolean) {
    val colors = CodexTheme.colors
    val widths = remember(table) { table.header.indices.map { index ->
        val largest = maxOf(table.header[index].length, table.rows.maxOfOrNull { it[index].length } ?: 0)
        (largest * 8 + 24).coerceIn(88, 288).dp
    } }
    Surface(Modifier.fillMaxWidth(), shape = CodexShapes.card, color = colors.surfaceBase,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle)) {
        Column(Modifier.horizontalScroll(rememberScrollState())) {
            val rows = listOf(table.header) + table.rows
            rows.forEachIndexed { rowIndex, row ->
                if (rowIndex > 0) HorizontalDivider(color = colors.borderSubtle)
                Row(Modifier.background(if (rowIndex == 0) colors.surfaceElevated else colors.surfaceBase).height(IntrinsicSize.Min)) {
                    row.forEachIndexed { index, cell ->
                        if (index > 0) Box(Modifier.width(CodexSpacing.hairline).fillMaxHeight().background(colors.borderSubtle))
                        StyledText(cell, streaming && rowIndex == rows.lastIndex,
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
        }
    }
}

private val codeKeywords = "abstract|async|await|break|case|catch|class|companion|const|continue|data|def|do|else|enum|export|extends|false|finally|for|from|fun|function|if|impl|import|in|interface|internal|let|match|new|null|object|package|private|protected|public|raise|return|sealed|static|struct|suspend|switch|throw|trait|true|try|type|use|val|var|void|when|while|yield|True|False|None"
private val quotedCode = "\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'|`(?:\\\\.|[^`\\\\\\n])*`"
private val codeNumber = "\\b(?:0[xX][0-9a-fA-F]+|[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)\\b"
private val syntaxByComment = listOf("//[^\\n]*", "#[^\\n]*", "--[^\\n]*").map { comment ->
    Regex("(?<comment>$comment)|(?<string>$quotedCode)|(?<number>$codeNumber)|(?<keyword>\\b(?:$codeKeywords)\\b)")
}
private val hashLanguages = setOf("python", "py", "sh", "bash", "zsh", "shell", "powershell", "ps1", "yaml", "yml", "toml", "ruby", "rb")
private val dashLanguages = setOf("sql", "lua", "haskell", "hs")

private fun colorCode(code: String, language: String, colors: CodexColors): AnnotatedString = buildAnnotatedString {
    append(code)
    val type = language.lowercase()
    val syntax = syntaxByComment[if (type in hashLanguages) 1 else if (type in dashLanguages) 2 else 0]
    syntax.findAll(code).forEach { part ->
        val tint = when {
            part.groups["comment"] != null -> colors.textSecondary
            part.groups["string"] != null -> colors.diffAddText
            part.groups["number"] != null -> colors.statusPending
            else -> colors.accentPrimary
        }
        addStyle(SpanStyle(color = tint), part.range.first, part.range.last + 1)
    }
}
