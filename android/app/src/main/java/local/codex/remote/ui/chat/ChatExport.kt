package local.codex.remote.ui.chat

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.codex.remote.Timeline
import local.codex.remote.ui.theme.CodexSpacing
import java.io.File
import java.time.Instant

internal class SessionExportProvider : FileProvider()

internal data class ExportSource(val title: String, val rows: List<Timeline.RenderRow>, val diff: String, val partial: Boolean,
    val latestTurn: String = "", val desktop: String = "", val exportedAt: Instant = Instant.now())

internal fun markdownExport(source: ExportSource, withCommands: Boolean, withDiff: Boolean): String =
    buildString {
        append("# ").append(source.title.lineSequence().firstOrNull().orEmpty().ifBlank { "Codex 会话" }).append("\n\n")
        append("> 导出时间 ").append(source.exportedAt).append('\n')
        if (source.desktop.isNotBlank()) append("> 电脑 ").append(source.desktop.lineSequence().first()).append('\n')
        append(if (source.partial) "> 范围：部分会话记录。早期或断线期间的内容可能缺失。\n\n"
            else "> 范围：已同步的会话记录。单项内容限制见各条目。\n\n")
        source.rows.forEach { row ->
            val annotated = when (row.type()) {
                "userMessage", "agentMessage" -> !row.questionFallback()
                "commandExecution" -> withCommands
                "fileChange" -> withDiff
                else -> false
            }
            when (row.type()) {
                "userMessage", "agentMessage" -> if (annotated && (row.text().isNotBlank() || row.media().isNotEmpty())) {
                    append(if (row.type() == "userMessage") "## 你\n\n" else "## Codex\n\n")
                    append(row.text()).append("\n\n")
                    row.media().forEach { media ->
                        append("- 附件（").append(if (media.kind() == "image") "图片" else "文件").append("） ")
                            .append(media.name().lineSequence().first().ifBlank { "未命名" }).append('\n')
                    }
                    if (row.media().isNotEmpty()) append('\n')
                }
                "commandExecution" -> if (withCommands && (row.detail().isNotBlank() || row.text().isNotBlank())) {
                    append("### 命令执行\n\n")
                    codeFence("text", listOf(row.detail(), row.text()).filter(String::isNotBlank).joinToString("\n"))
                }
                "fileChange" -> if (withDiff && (source.diff.isBlank() || row.turnId() != source.latestTurn) && row.text().isNotBlank()) {
                    append("### 文件变更\n\n")
                    codeFence("diff", row.text())
                }
            }
            if (annotated && row.clipped()) append("> 本条内容达到手机显示上限，导出内容已截断。\n\n")
            if (annotated && row.outputDeferred()) append("> 本条包含尚未加载的内容，未包含于本次导出。\n\n")
        }
        if (withDiff && source.diff.isNotBlank()) {
            append("## 最新一轮的文件变更\n\n")
            codeFence("diff", source.diff)
        }
    }

private val backtickRun = Regex("\u0060+")
private fun StringBuilder.codeFence(language: String, body: String) {
    val length = maxOf(3, 1 + (backtickRun.findAll(body).maxOfOrNull { it.value.length } ?: 0))
    val fence = "\u0060".repeat(length)
    append(fence).append(language).append('\n').append(body.trimEnd()).append('\n').append(fence).append("\n\n")
}

private suspend fun exportIntent(context: Context, text: String, title: String): Intent = withContext(Dispatchers.IO) {
    val folder = File(context.cacheDir, "session_exports")
    check(folder.isDirectory || folder.mkdirs()) { "无法创建会话导出目录。" }
    val expired = System.currentTimeMillis() - 48 * 60 * 60_000L
    folder.listFiles()?.filter { it.isFile && it.extension == "md" && it.lastModified() < expired }?.forEach(File::delete)
    val file = File.createTempFile("Codex-", ".md", folder)
    file.writeText(text, Charsets.UTF_8)
    val uri = FileProvider.getUriForFile(context, context.packageName + ".session-export", file)
    Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
        type = "text/markdown"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, title)
        clipData = ClipData.newUri(context.contentResolver, title, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }, "分享 Markdown")
}

@Composable
internal fun ChatExportDialog(context: Context, load: suspend (Boolean) -> ExportSource, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var commands by rememberSaveable { mutableStateOf(false) }
    var diff by rememberSaveable { mutableStateOf(false) }
    var loadHistory by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导出为 Markdown") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(loadHistory, { loadHistory = it }, enabled = !busy)
                    Text("在线尝试加载更多历史")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(commands, { commands = it }, enabled = !busy)
                    Text("包含命令执行")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(diff, { diff = it }, enabled = !busy)
                    Text("包含文件变更")
                }
                if (busy) LinearProgressIndicator()
                ChatSheetError(error)
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                val includeCommands = commands
                val includeDiff = diff
                scope.launch {
                    busy = true
                    error = ""
                    try {
                        val source = load(loadHistory)
                        val text = withContext(Dispatchers.Default) { markdownExport(source, includeCommands, includeDiff) }
                        context.startActivity(exportIntent(context, text, source.title))
                        onDismiss()
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { error = failure.message?.take(320) ?: "会话无法导出。" }
                    finally { busy = false }
                }
            }) { Text("生成并分享") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
