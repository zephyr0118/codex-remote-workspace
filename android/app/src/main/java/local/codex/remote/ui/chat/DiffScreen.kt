package local.codex.remote.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import kotlinx.coroutines.delay
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.data.model.DiffFile
import local.codex.remote.data.model.DiffStatus
import local.codex.remote.data.model.PatchLine
import local.codex.remote.data.model.PatchRow
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

private val autoCollapsedDiffFiles = Regex("(?i)(?:^|/)(?:package-lock\\.json|pnpm-lock\\.yaml|yarn\\.lock|cargo\\.lock|gradle\\.lockfile|podfile\\.lock|composer\\.lock|.*\\.min\\.(?:js|css)|.*\\.map)$")

internal fun isAutoCollapsedDiffFile(path: String): Boolean = autoCollapsedDiffFiles.containsMatchIn(path)

@Composable
fun DiffScreen(
    state: SessionUiState,
    modifier: Modifier = Modifier,
    focusFile: String? = null,
    onFocusConsumed: () -> Unit = {},
    onAskAboutFile: ((String) -> Unit)? = null,
) {
    val data = state.diffDocument
    val colors = CodexTheme.colors
    val list = rememberLazyListState()
    var expansion by rememberSaveable(state.latestTurn) { mutableStateOf(hashMapOf<String, Boolean>()) }
    var expandAll by rememberSaveable(state.latestTurn) { mutableStateOf<Boolean?>(null) }
    var query by rememberSaveable(state.latestTurn) { mutableStateOf("") }
    val visibleFiles = remember(data.files, query) { data.files.filter { it.path.contains(query.trim(), ignoreCase = true) } }
    LaunchedEffect(focusFile, visibleFiles) {
        if (focusFile == null) return@LaunchedEffect
        if (query.isNotBlank() && data.files.any { it.path == focusFile } && visibleFiles.none { it.path == focusFile }) {
            query = ""
            return@LaunchedEffect
        }
        val index = visibleFiles.indexOfFirst { it.path == focusFile }
        if (index >= 0) {
            expansion = HashMap(expansion).apply { put(focusFile, true) }
            list.scrollToItem(index)
            onFocusConsumed()
        }
    }
    if (data.files.isEmpty()) {
        Box(modifier.fillMaxSize().padding(CodexSpacing.pageHorizontal), contentAlignment = Alignment.Center) {
            Text("当前轮暂无文件变更", style = CodexTypography.bodyDefault, color = colors.textSecondary)
        }
        return
    }
    Column(modifier.fillMaxSize().background(colors.bgCanvas)) {
        Column(Modifier.fillMaxWidth().background(colors.surfaceBase).padding(horizontal = CodexSpacing.pageHorizontal)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                Text("本轮 · ${data.files.size} 个文件", Modifier.weight(1f),
                    style = CodexTypography.bodyDefault.copy(fontWeight = FontWeight.SemiBold))
                DiffCounts(data.added, data.removed)
                if (data.patch.isNotEmpty()) CopyPatch(data.patch, "复制全部 Patch")
            }
            if (data.files.size >= 5) androidx.compose.material3.OutlinedTextField(
                query, { query = it.take(240) }, Modifier.fillMaxWidth(),
                label = { Text("筛选变更路径") }, singleLine = true)
            val total = data.added + data.removed
            if (total > 0) Row(Modifier.fillMaxWidth().height(5.dp).clip(CodexShapes.pill)) {
                if (data.added > 0) Box(Modifier.weight(data.added.toFloat()).fillMaxHeight().background(colors.diffAddText))
                if (data.removed > 0) Box(Modifier.weight(data.removed.toFloat()).fillMaxHeight().background(colors.diffDelText))
            }
            if (data.files.size > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { expansion = hashMapOf(); expandAll = true }) { Text("全部展开") }
                TextButton(onClick = { expansion = hashMapOf(); expandAll = false }) { Text("全部收起") }
            }
        }
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(horizontal = CodexSpacing.pageHorizontal, vertical = CodexSpacing.small),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
            if (visibleFiles.isEmpty()) item { Text("没有匹配的变更路径", color = colors.textSecondary) }
            itemsIndexed(visibleFiles, key = { index, file -> "${file.path}#$index" }) { index, file ->
                val expanded = expansion[file.path] ?: expandAll ?: (index == 0 && file.displayRows.size <= 400 && !isAutoCollapsedDiffFile(file.path))
                DiffFileCard(file, expanded, onAskAboutFile = onAskAboutFile) { expansion = HashMap(expansion).apply { put(file.path, !expanded) } }
            }
        }
    }
}

@Composable
internal fun DiffFileCard(file: DiffFile, expanded: Boolean, onAskAboutFile: ((String) -> Unit)? = null, onToggle: () -> Unit) {
    val colors = CodexTheme.colors
    var wrap by rememberSaveable(file.path) { mutableStateOf(false) }
    val statusColor = when (file.status) {
        DiffStatus.ADDED -> colors.diffAddText
        DiffStatus.DELETED -> colors.diffDelText
        DiffStatus.MODIFIED -> colors.statusPending
        DiffStatus.RENAMED -> colors.accentPrimary
    }
    Surface(Modifier.fillMaxWidth(), color = colors.surfaceBase, shape = CodexShapes.card,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle)) {
        Column {
            Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(start = CodexSpacing.compact),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).heightIn(min = 54.dp).clickable(role = Role.Button, onClick = onToggle)
                    .padding(vertical = CodexSpacing.small), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val folder = file.path.substringBeforeLast('/', "")
                        Text(file.path.substringAfterLast('/'), style = CodexTypography.tabLabel.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                        if (folder.isNotEmpty()) Text(folder, style = CodexTypography.captionMeta,
                            color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        Row(verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                            val change = when (file.status) {
                                DiffStatus.ADDED -> "新增"
                                DiffStatus.MODIFIED -> "修改"
                                DiffStatus.DELETED -> "删除"
                                DiffStatus.RENAMED -> "重命名"
                            }
                            Text(change, Modifier.background(statusColor.copy(alpha = .12f), CodexShapes.badge)
                                .padding(horizontal = 5.dp, vertical = 1.dp), style = CodexTypography.captionMeta, color = statusColor)
                            DiffCounts(file.added, file.removed)
                        }
                    }
                    Icon(if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        if (expanded) "收起文件差异" else "展开文件差异", Modifier.size(20.dp))
                }
                if (onAskAboutFile != null) {
                    IconButton(onClick = { onAskAboutFile(file.path) }) {
                        Icon(Icons.Rounded.ChatBubbleOutline, "针对此文件追问", Modifier.size(18.dp), tint = colors.accentPrimary)
                    }
                }
                if (file.patch.isNotEmpty()) CopyPatch(file.patch, "复制文件补丁")
            }
            if (!expanded && file.displayRows.size > 400) {
                Text("${file.displayRows.size} 行补丁已折叠", Modifier.padding(start = CodexSpacing.compact, bottom = CodexSpacing.small),
                    style = CodexTypography.captionMeta, color = colors.textSecondary)
            }
            if (expanded) {
                if (file.patch.isBlank()) Text("原会话未提供此文件的补丁", Modifier.padding(CodexSpacing.compact),
                    color = colors.textSecondary, style = CodexTypography.bodyDefault)
                else {
                    Row(Modifier.fillMaxWidth().background(colors.codeHeaderBg).padding(start = CodexSpacing.small),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("旧行 / 新行", Modifier.weight(1f), style = CodexTypography.captionMeta, color = colors.textSecondary)
                        IconButton(onClick = { wrap = !wrap }, modifier = Modifier.semantics {
                            stateDescription = if (wrap) "换行已开启" else "换行已关闭"
                        }) { Icon(Icons.AutoMirrored.Rounded.WrapText, "补丁自动换行", tint = if (wrap) colors.accentPrimary else colors.textSecondary) }
                    }
                    PatchBlock(file, wrap)
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun CopyPatch(patch: String, label: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    IconButton(onClick = {
        clipboard.setText(AnnotatedString(patch))
        copied = true
    }) {
        Icon(
            if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
            label,
            Modifier.size(19.dp),
            tint = if (copied) CodexTheme.colors.statusOnline else CodexTheme.colors.textSecondary,
        )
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
private fun PatchBlock(file: DiffFile, wrap: Boolean) {
    val colors = CodexTheme.colors
    val style = CodexTypography.codeBlock
    val length = remember(file) { (file.displayRows.maxOfOrNull { it.text.length } ?: 0).coerceAtMost(1400) }
    BoxWithConstraints(Modifier.fillMaxWidth().heightIn(min = 24.dp, max = 440.dp).background(colors.codeBg)) {
        val width = if (wrap) maxWidth else maxOf(maxWidth, (102 + length * style.fontSize.value * .70f).dp)
        SelectionContainer {
            Box(if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())) {
                LazyColumn(Modifier.width(width)) {
                    items(file.displayRows) { patch -> PatchLineRow(patch, wrap) }
                }
            }
        }
    }
}

@Composable
private fun PatchLineRow(patch: PatchRow, wrap: Boolean) {
    val colors = CodexTheme.colors
    val (ink, fill) = when (patch.kind) {
        PatchLine.ADD -> colors.diffAddText to colors.diffAddBg
        PatchLine.DELETE -> colors.diffDelText to colors.diffDelBg
        PatchLine.HUNK -> colors.accentPrimary to colors.accentSoftBg
        PatchLine.DEFAULT -> colors.textPrimary to Color.Transparent
    }
    val styled = remember(patch, ink) {
        buildAnnotatedString {
            append(patch.text.ifEmpty { " " })
            patch.changedWords?.let { addStyle(SpanStyle(background = ink.copy(alpha = .24f), fontWeight = FontWeight.Bold), it.first, it.last + 1) }
        }
    }
    Row(Modifier.fillMaxWidth().background(fill).padding(end = CodexSpacing.small)) {
        DisableSelection {
            for (number in listOf(patch.oldLine, patch.newLine)) {
                Text(number?.toString().orEmpty(), Modifier.width(45.dp).padding(end = CodexSpacing.grid),
                    style = CodexTypography.codeBlock, color = colors.textSecondary, textAlign = TextAlign.End,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Text(styled, Modifier.weight(1f).padding(start = CodexSpacing.small), style = CodexTypography.codeBlock, color = ink, softWrap = wrap)
    }
}
