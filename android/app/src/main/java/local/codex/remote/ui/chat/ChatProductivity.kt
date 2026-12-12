package local.codex.remote.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.data.local.PromptTemplate
import local.codex.remote.data.local.builtInPrompts
import local.codex.remote.data.local.customPrompt
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

internal enum class SlashCommand(val key: String, val label: String) {
    REVIEW("review", "代码审查"),
    COMPACT("compact", "整理上下文"),
    DIFF("diff", "本轮文件变更"),
    FILES("files", "项目文件树"),
    GIT("git", "项目 Git 状态"),
    QUEUE("queue", "待发送队列"),
    MODEL("model", "模型与响应速度"),
}

internal fun slashQuery(draft: String): String? {
    val text = draft.trimStart()
    if (!text.startsWith('/') || text.length > 49 || text.any { it == '\n' || it == '\r' }) return null
    return text.drop(1).trimStart().takeUnless { '/' in it || '\\' in it }
}

@Composable
internal fun SlashPromptPanel(
    query: String,
    commands: Set<SlashCommand>,
    templates: List<PromptTemplate>,
    onCommand: (SlashCommand) -> Unit,
    onTemplate: (PromptTemplate) -> Unit,
) {
    val colors = CodexTheme.colors
    val actions = SlashCommand.entries.filter { it in commands &&
        (it.key.startsWith(query, ignoreCase = true) || it.label.contains(query, ignoreCase = true)) }
    val shortcuts = templates.filter { it.title.contains(query, ignoreCase = true) }.take(8)
    if (actions.isEmpty() && shortcuts.isEmpty()) return
    Column(Modifier.fillMaxWidth().heightIn(max = 208.dp).verticalScroll(rememberScrollState())) {
        actions.forEach { action ->
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable { onCommand(action) }
                .padding(horizontal = CodexSpacing.compact), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                Text("/" + action.key, color = colors.accentPrimary, style = CodexTypography.codeBlock)
                Text(action.label, style = CodexTypography.captionMeta, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        shortcuts.forEach { template ->
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable { onTemplate(template) }
                .padding(horizontal = CodexSpacing.compact), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                Text("模板", color = colors.accentPrimary, style = CodexTypography.captionMeta)
                Text(template.title, style = CodexTypography.captionMeta, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun PromptTemplatesSheet(
    custom: List<PromptTemplate>,
    onChange: (List<PromptTemplate>) -> Unit,
    onUse: (PromptTemplate) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = CodexTheme.colors
    var preview by remember { mutableStateOf<PromptTemplate?>(null) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    fun move(index: Int, offset: Int) {
        val target = index + offset
        if (target !in custom.indices) return
        onChange(custom.toMutableList().apply { add(target, removeAt(index)) })
    }
    ChatSheet("常用模板", onDismiss) {
        TextButton(onClick = { editing = "" }, enabled = custom.size < 40) { Text("新增模板") }
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
            item { Text("自定义", style = CodexTypography.sectionLabel, color = colors.textSecondary) }
            if (custom.isEmpty()) item { Text("还没有自定义模板", style = CodexTypography.captionMeta, color = colors.textSecondary) }
            itemsIndexed(custom, key = { _, item -> item.id }) { index, template ->
                Surface(color = colors.surfaceElevated, shape = CodexShapes.card) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.small)) {
                        TemplateChoice(template) { preview = it }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            IconButton(enabled = index > 0, onClick = { move(index, -1) }) { Icon(Icons.Rounded.ArrowUpward, "上移模板") }
                            IconButton(enabled = index < custom.lastIndex, onClick = { move(index, 1) }) { Icon(Icons.Rounded.ArrowDownward, "下移模板") }
                            IconButton(onClick = { editing = template.id }) { Icon(Icons.Rounded.Edit, "编辑模板") }
                            IconButton(onClick = { onChange(custom.filterNot { it.id == template.id }) }) {
                                Icon(Icons.Rounded.DeleteOutline, "删除模板", tint = colors.diffDelText)
                            }
                        }
                    }
                }
            }
            item { Text("内置", style = CodexTypography.sectionLabel, color = colors.textSecondary) }
            itemsIndexed(builtInPrompts, key = { _, item -> item.id }) { _, template -> TemplateChoice(template) { preview = it } }
        }
    }
    preview?.let { template ->
        AlertDialog(
            onDismissRequest = { preview = null },
            title = { Text(template.title) },
            text = { Text(template.prompt, Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(onClick = { preview = null; onUse(template) }) { Text("加入草稿") }
            },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("返回模板") } },
        )
    }
    editing?.let { id ->
        val selected = custom.firstOrNull { it.id == id }
        var title by rememberSaveable(id) { mutableStateOf(selected?.title.orEmpty()) }
        var prompt by rememberSaveable(id) { mutableStateOf(selected?.prompt.orEmpty()) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(if (id.isBlank()) "新增模板" else "编辑模板") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    OutlinedTextField(title, { title = it.take(48) }, label = { Text("名称") }, singleLine = true)
                    OutlinedTextField(prompt, { prompt = it.take(4_000) }, label = { Text("提示词") }, minLines = 3, maxLines = 6)
                }
            },
            confirmButton = {
                TextButton(enabled = title.isNotBlank() && prompt.isNotBlank(), onClick = {
                    customPrompt(title, prompt, selected?.id)?.let { item ->
                        onChange(if (selected == null) custom + item else custom.map { if (it.id == item.id) item else it })
                    }
                    editing = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun TemplateChoice(template: PromptTemplate, onUse: (PromptTemplate) -> Unit) {
    Column(Modifier.fillMaxWidth().clickable { onUse(template) }.padding(CodexSpacing.compact),
        verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
        Text(template.title, style = CodexTypography.bodyDefault)
        Text(compactPreview(template.prompt), style = CodexTypography.captionMeta, color = CodexTheme.colors.textSecondary,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
