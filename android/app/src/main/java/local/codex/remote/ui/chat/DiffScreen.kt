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
import java.io.ByteArrayOutputStream
import local.codex.remote.Timeline
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

internal enum class PatchLine { DEFAULT, ADD, DELETE, HUNK }
internal data class DiffFile(val path: String, val patch: String, val lines: List<PatchLine>) {
    val added = lines.count { it == PatchLine.ADD }
    val removed = lines.count { it == PatchLine.DELETE }
}
internal data class DiffDocument(val patch: String, val files: List<DiffFile>) {
    val added = files.sumOf { it.added }
    val removed = files.sumOf { it.removed }
}

@Composable
fun changedFileCount(state: SessionUiState): Int = rememberDiffDocument(state).files.size

@Composable
private fun rememberDiffDocument(state: SessionUiState): DiffDocument {
    val rows = if (state.diff.isNotBlank()) emptyList() else state.rows.filter {
        it.type() == "fileChange" && (state.latestTurn.isEmpty() || it.turnId() == state.latestTurn)
    }
    return remember(state.diff, rows) { diffDocument(state.diff, rows) }
}

@Suppress("DEPRECATION")
@Composable
fun DiffScreen(state: SessionUiState, modifier: Modifier = Modifier) {
    val data = rememberDiffDocument(state)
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

private fun diffDocument(combined: String, rows: List<Timeline.RenderRow>): DiffDocument {
    val changes = rows.asSequence().flatMap { row ->
        if (row.fileChanges().isNotEmpty()) row.fileChanges().asSequence()
        else {
            val text = row.text()
            val first = text.substringBefore('\n').trim()
            if (first.isEmpty()) emptySequence()
            else if (first.startsWith("diff --git ") || first.startsWith("--- ")) parseDiff(text, emptyList()).files.asSequence()
                .map { Timeline.FilePatch(it.path, it.patch) }
            else sequenceOf(Timeline.FilePatch(first, text.substringAfter('\n', "")))
        }
    }.toList()
    return parseDiff(combined, changes)
}

internal fun parseDiff(patch: String, fallback: List<Timeline.FilePatch>): DiffDocument {
    if (patch.isNotBlank()) {
        val source = patch.replace("\r\n", "\n")
        val entries = source.split('\n')
        val fileStarts = entries.indices.filter { entries[it].startsWith("diff --git ") }.ifEmpty { unifiedStarts(entries) }
        val files = if (fileStarts.isEmpty()) {
            listOf(DiffFile("文件变更", source, classifyPatch(source)))
        } else fileStarts.mapIndexed { index, start ->
            val lines = entries.subList(start, fileStarts.getOrNull(index + 1) ?: entries.size)
            val body = lines.joinToString("\n")
            DiffFile(patchPath(lines), body, classifyPatch(body))
        }
        return DiffDocument(patch, files)
    }
    val byPath = LinkedHashMap<String, String>()
    fallback.forEach { entry ->
        if (entry.path().isNotBlank()) byPath[entry.path()] = entry.diff().replace("\r\n", "\n")
    }
    val files = byPath.map { (path, body) -> DiffFile(path.replace('\\', '/'), body, classifyPatch(body)) }
    val raw = files.filter { it.patch.isNotBlank() }.joinToString("\n") { file ->
        if (file.patch.startsWith("diff --git ") || file.patch.startsWith("--- ")) file.patch
        else "--- a/${file.path}\n+++ b/${file.path}\n${file.patch}"
    }
    return DiffDocument(raw, files)
}

private val hunkRange = Regex("^@@ -(?:\\d+)(?:,(\\d+))? \\+(?:\\d+)(?:,(\\d+))? @@.*")

private class HunkProgress {
    private var left = 0L
    private var right = 0L
    val active: Boolean get() = left > 0 || right > 0

    fun start(line: String): Boolean {
        if (!line.startsWith("@@")) return false
        val parts = hunkRange.matchEntire(line)
        left = parts?.groupValues?.get(1)?.toLongOrNull() ?: if (parts != null) 1 else Long.MAX_VALUE
        right = parts?.groupValues?.get(2)?.toLongOrNull() ?: if (parts != null) 1 else Long.MAX_VALUE
        return true
    }

    fun consume(line: String): PatchLine = when (line.firstOrNull()) {
        '+' -> { right--; PatchLine.ADD }
        '-' -> { left--; PatchLine.DELETE }
        ' ' -> { left--; right--; PatchLine.DEFAULT }
        else -> PatchLine.DEFAULT
    }
}

private fun unifiedStarts(lines: List<String>): List<Int> = buildList {
    val progress = HunkProgress()
    lines.forEachIndexed { index, line ->
        if (!progress.active && line.startsWith("--- ") && lines.getOrNull(index + 1)?.startsWith("+++ ") == true) add(index)
        if (!progress.start(line) && progress.active) progress.consume(line)
    }
}

private fun classifyPatch(source: String): List<PatchLine> {
    val progress = HunkProgress()
    val hasHunks = source.lineSequence().any { it.startsWith("@@") }
    return source.lineSequence().map { line ->
        when {
            progress.start(line) -> PatchLine.HUNK
            progress.active -> progress.consume(line)
            !hasHunks && !line.startsWith("+++ ") && !line.startsWith("--- ") && line.startsWith('+') -> PatchLine.ADD
            !hasHunks && !line.startsWith("--- ") && line.startsWith('-') -> PatchLine.DELETE
            else -> PatchLine.DEFAULT
        }
    }.toList()
}

private fun patchPath(lines: List<String>): String {
    val headers = lines.takeWhile { !it.startsWith("@@") }
    val after = headers.firstOrNull { it.startsWith("+++ ") }?.substring(4)?.substringBefore('\t')
    val before = headers.firstOrNull { it.startsWith("--- ") }?.substring(4)?.substringBefore('\t')
    val header = headers.firstOrNull { it.startsWith("diff --git ") }.orEmpty()
    val renamed = headers.firstOrNull { it.startsWith("rename to ") }?.substring(10)
    val quoted = gitQuotedPath.findAll(header).lastOrNull()?.value
    val path = when {
        !after.isNullOrBlank() && after != "/dev/null" -> decodeGitPath(after).removePrefix("b/")
        !before.isNullOrBlank() && before != "/dev/null" -> decodeGitPath(before).removePrefix("a/")
        !renamed.isNullOrBlank() -> decodeGitPath(renamed)
        quoted != null -> decodeGitPath(quoted).removePrefix("b/")
        " b/" in header -> header.substringAfterLast(" b/")
        else -> "文件变更"
    }
    return path.replace('\\', '/')
}

private val gitQuotedPath = Regex("\"(?:[^\"\\\\]|\\\\.)*\"")

private fun decodeGitPath(value: String): String {
    if (!value.startsWith('"') || !value.endsWith('"')) return value
    val result = ByteArrayOutputStream()
    val body = value.substring(1, value.lastIndex)
    var index = 0
    var plain = 0
    while (index < body.length) {
        if (body[index] != '\\' || index + 1 >= body.length) { index++; continue }
        result.write(body.substring(plain, index).toByteArray(Charsets.UTF_8))
        val digits = body.substring(index + 1, minOf(body.length, index + 4))
        if (digits.length == 3 && digits.all { it in '0'..'7' }) {
            result.write(digits.toInt(8))
            index += 4
        } else {
            val char = when (body[index + 1]) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; else -> body[index + 1] }
            result.write(char.toString().toByteArray(Charsets.UTF_8))
            index += 2
        }
        plain = index
    }
    result.write(body.substring(plain).toByteArray(Charsets.UTF_8))
    return String(result.toByteArray(), Charsets.UTF_8)
}
