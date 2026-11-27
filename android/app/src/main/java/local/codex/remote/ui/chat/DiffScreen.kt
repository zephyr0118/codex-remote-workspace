package local.codex.remote.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.data.model.DiffFile
import local.codex.remote.data.model.PatchLine
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

@Suppress("DEPRECATION")
@Composable
fun DiffScreen(state: SessionUiState, modifier: Modifier = Modifier) {
    val data = state.diffDocument
    val colors = CodexTheme.colors
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    if (data.files.isEmpty()) {
        Box(modifier.fillMaxSize().padding(CodexSpacing.pageHorizontal), contentAlignment = Alignment.Center) {
            Text("当前轮暂无文件变更", style = CodexTypography.bodyDefault, color = colors.textSecondary)
        }
        return
    }
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = CodexSpacing.pageHorizontal, end = CodexSpacing.small),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
            Column(Modifier.weight(1f)) {
                Text("共修改 ${data.files.size} 个文件", style = CodexTypography.bodyDefault.copy(fontWeight = FontWeight.SemiBold))
                DiffCounts(data.added, data.removed)
            }
            if (data.patch.isNotEmpty()) TextButton(onClick = {
                clipboard.setText(AnnotatedString(data.patch))
                haptic.performHapticFeedback(HapticFeedbackType.Confirm)
            }) {
                Icon(Icons.Rounded.ContentCopy, null, Modifier.size(16.dp))
                Text("复制全部 Patch", Modifier.padding(start = CodexSpacing.grid))
            }
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = CodexSpacing.pageHorizontal, vertical = CodexSpacing.small),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
            itemsIndexed(data.files, key = { index, file -> "${file.path}#$index" }) { index, file ->
                DiffFileCard(file, initiallyExpanded = index == 0)
            }
        }
    }
}

@Composable
private fun DiffFileCard(file: DiffFile, initiallyExpanded: Boolean) {
    val colors = CodexTheme.colors
    val haptic = LocalHapticFeedback.current
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    Surface(Modifier.fillMaxWidth(), color = colors.surfaceBase, shape = CodexShapes.card,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle)) {
        Column(Modifier.animateContentSize()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).clickable(role = Role.Button) {
                expanded = !expanded
                haptic.performHapticFeedback(HapticFeedbackType.Confirm)
            }.padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.small),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    val folder = file.path.substringBeforeLast('/', "")
                    if (folder.isNotEmpty()) Text(folder, style = CodexTypography.captionMeta,
                        color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(file.path.substringAfterLast('/'), style = CodexTypography.bodyDefault.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                DiffCounts(file.added, file.removed)
                Icon(if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                    if (expanded) "收起文件差异" else "展开文件差异", Modifier.size(20.dp))
            }
            if (expanded) {
                if (file.patch.isBlank()) Text("原会话未提供此文件的补丁", Modifier.padding(CodexSpacing.compact),
                    color = colors.textSecondary, style = CodexTypography.bodyDefault)
                else PatchBlock(file)
            }
        }
    }
}

@Composable
private fun DiffCounts(added: Int, removed: Int) {
    val colors = CodexTheme.colors
    Row(horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
        Text("+$added", color = colors.diffAddText, style = CodexTypography.captionMeta)
        Text("−$removed", color = colors.diffDelText, style = CodexTypography.captionMeta)
    }
}

@Composable
private fun PatchBlock(file: DiffFile) {
    val colors = CodexTheme.colors
    val colored = remember(file.patch, file.lines, colors) {
        buildAnnotatedString {
            append(file.patch)
            var offset = 0
            file.patch.lineSequence().forEachIndexed { index, line ->
                val color = when (file.lines.getOrElse(index) { PatchLine.DEFAULT }) {
                    PatchLine.ADD -> colors.diffAddText
                    PatchLine.DELETE -> colors.diffDelText
                    PatchLine.HUNK -> colors.accentPrimary
                    PatchLine.DEFAULT -> Color.Unspecified
                }
                if (color != Color.Unspecified && line.isNotEmpty()) addStyle(SpanStyle(color = color), offset, offset + line.length)
                offset += line.length + 1
            }
        }
    }
    var layout by remember(file.patch) { mutableStateOf<TextLayoutResult?>(null) }
    BoxWithConstraints(Modifier.fillMaxWidth().background(colors.codeBg)) {
        val viewport = maxWidth
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Text(colored, softWrap = false, style = CodexTypography.codeBlock, color = colors.textPrimary,
                modifier = Modifier.widthIn(min = viewport).drawBehind {
                    val measured = layout ?: return@drawBehind
                    for (index in 0 until minOf(file.lines.size, measured.lineCount)) {
                        val fill = when (file.lines[index]) {
                            PatchLine.ADD -> colors.diffAddBg
                            PatchLine.DELETE -> colors.diffDelBg
                            PatchLine.HUNK -> colors.accentSoftBg
                            PatchLine.DEFAULT -> Color.Transparent
                        }
                        if (fill == Color.Transparent) continue
                        val top = measured.getLineTop(index)
                        drawRect(fill, topLeft = Offset(0f, top), size = Size(size.width, measured.getLineBottom(index) - top))
                    }
                }.padding(horizontal = CodexSpacing.small), onTextLayout = { layout = it })
        }
    }
}
