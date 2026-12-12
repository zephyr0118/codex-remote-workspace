package local.codex.remote.ui.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import local.codex.remote.Json
import local.codex.remote.data.model.DiffFile
import local.codex.remote.data.model.parseDiff
import local.codex.remote.data.remote.RemoteRepository
import local.codex.remote.ui.chat.DiffFileCard
import local.codex.remote.ui.components.CodeBlockCard
import local.codex.remote.ui.components.MarkdownRenderer
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import local.codex.remote.ui.theme.FullScreenDialogBars
import java.text.NumberFormat

internal const val projectFilesMethod = "remote/project/files"
internal const val projectReadMethod = "remote/project/file/read"
internal const val projectGitStatusMethod = "remote/project/git/status"
internal const val projectGitDiffMethod = "remote/project/git/diff"
internal enum class InspectorPage { FILES, GIT }

internal data class InspectorRequest(
    val projectId: String,
    val projectName: String,
    val page: InspectorPage = InspectorPage.FILES,
    val file: String = "",
    val line: Int? = null,
)

private data class FolderEntry(val name: String, val path: String, val directory: Boolean, val bytes: Long)
private data class ProjectRoot(val index: Int, val name: String)
private data class SourcePage(val path: String, val start: Int, val end: Int, val total: Int, val text: String, val revision: String)
private data class GitChange(val file: String, val oldFile: String, val index: String, val worktree: String)
private data class GitCommit(val sha: String, val title: String)
private data class ProjectGit(
    val exists: Boolean, val branch: String, val ahead: Int, val behind: Int, val truncated: Boolean,
    val changed: List<GitChange>, val commits: List<GitCommit>,
)

@Composable
internal fun WorkspaceInspectorScreen(
    request: InspectorRequest,
    repository: RemoteRepository,
    canUseReference: Boolean,
    onUseReference: (String) -> Unit,
    onClose: () -> Unit,
) {
    val colors = CodexTheme.colors
    var page by rememberSaveable(request) { mutableStateOf(request.page) }
    var rootIndex by rememberSaveable(request) { mutableIntStateOf(0) }
    var folder by rememberSaveable(request) { mutableStateOf(request.file.substringBeforeLast('/', "")) }
    var file by rememberSaveable(request) { mutableStateOf(request.file) }
    var fileLine by rememberSaveable(request) { mutableIntStateOf(request.line?.coerceAtLeast(1) ?: 1) }
    var gitPath by rememberSaveable(request) { mutableStateOf("") }
    var query by rememberSaveable(request) { mutableStateOf("") }
    var next by remember(request) { mutableStateOf("") }
    var cursor by remember(request) { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var roots by remember { mutableStateOf<List<ProjectRoot>>(emptyList()) }
    var entries by remember { mutableStateOf<List<FolderEntry>>(emptyList()) }
    var fileData by remember { mutableStateOf<SourcePage?>(null) }
    var git by remember { mutableStateOf<ProjectGit?>(null) }
    var patch by remember { mutableStateOf<DiffFile?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var expanded by remember(gitPath) { mutableStateOf(true) }
    val seenCursors = remember(rootIndex, folder, query, retry) { mutableSetOf<String>() }
    val directoryScroll = androidx.compose.foundation.lazy.rememberLazyListState()

    fun goToFolder(path: String) {
        file = ""
        fileData = null
        folder = path
        cursor = ""
        query = ""
    }

    fun chooseRoot(index: Int) {
        rootIndex = index
        gitPath = ""
        goToFolder("")
    }

    LaunchedEffect(request.projectId, rootIndex, page, folder, query, cursor, file, fileLine, gitPath, retry) {
        error = ""
        loading = true
        try {
            val args = Json.of("projectId", request.projectId, "rootIndex", rootIndex)
            when {
                page == InspectorPage.FILES && file.isNotEmpty() -> {
                    args.put("relativePath", file).put("startLine", fileLine).put("lineCount", 200).put("includeRevision", true)
                    fileData?.takeIf { it.path == file && it.revision.isNotBlank() }?.let { args.put("revision", it.revision) }
                    val response = repository.call(projectReadMethod, args)
                    fileData = SourcePage(file, response.optInt("startLine", 1), response.optInt("endLine", 1),
                        response.optInt("totalLines", 1), Json.string(response, "text"), Json.string(response, "revision"))
                }
                page == InspectorPage.FILES -> {
                    if (cursor.isBlank()) entries = emptyList()
                    if (query.isNotBlank()) delay(180)
                    args.put("relativePath", folder).put("query", query)
                    if (cursor.isNotBlank()) args.put("cursor", cursor)
                    val response = repository.call(projectFilesMethod, args)
                    roots = Json.rows(response.optJSONArray("roots")).map { ProjectRoot(it.optInt("index"), Json.string(it, "name")) }
                    val items = Json.rows(response.optJSONArray("entries")).map {
                        FolderEntry(Json.string(it, "name"), Json.string(it, "relativePath"),
                            Json.string(it, "type") == "directory", it.optLong("size"))
                    }
                    entries = ((if (cursor.isBlank()) emptyList() else entries) + items).distinctBy { it.path }
                    if (cursor.isNotBlank()) seenCursors.add(cursor)
                    next = Json.string(response, "nextCursor").takeUnless(seenCursors::contains).orEmpty()
                }
                gitPath.isNotEmpty() -> {
                    patch = null
                    val response = repository.call(projectGitDiffMethod, args.put("relativePath", gitPath))
                    patch = withContext(Dispatchers.Default) {
                        parseDiff(Json.string(response, "patch"), emptyList()).files.firstOrNull()
                    }
                }
                else -> {
                    git = null
                    val response = repository.call(projectGitStatusMethod, args)
                    git = ProjectGit(response.optBoolean("isGitRepo"), Json.string(response, "branch"),
                        response.optInt("ahead"), response.optInt("behind"), response.optBoolean("truncated"),
                        Json.rows(response.optJSONArray("changed")).map {
                            GitChange(Json.string(it, "relativePath"), Json.string(it, "sourcePath"),
                                Json.string(it, "indexStatus"), Json.string(it, "worktreeStatus"))
                        },
                        Json.rows(response.optJSONArray("commits")).map {
                            GitCommit(Json.string(it, "sha"), Json.string(it, "subject"))
                        })
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message?.take(400) ?: "读取项目失败。" }
        finally { loading = false }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        FullScreenDialogBars()
        Surface(Modifier.fillMaxSize(), color = colors.bgCanvas) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.small), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "关闭代码与 Git") }
                    Column(Modifier.weight(1f)) {
                        Text("代码与 Git", style = CodexTypography.screenTitle)
                        if (request.projectName.isNotBlank()) Text(request.projectName, style = CodexTypography.captionMeta,
                            color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { cursor = ""; next = ""; fileData = null; retry++ }, enabled = !loading) { Text("刷新") }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal),
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    FilterChip(page == InspectorPage.FILES, onClick = { page = InspectorPage.FILES }, label = { Text("文件树") })
                    FilterChip(page == InspectorPage.GIT, onClick = { page = InspectorPage.GIT }, label = { Text("Git 状态") })
                }
                if (roots.size > 1) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = CodexSpacing.pageHorizontal),
                        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                        roots.forEach { root ->
                            FilterChip(rootIndex == root.index, onClick = { chooseRoot(root.index) }, label = { Text(root.name) })
                        }
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error.isNotBlank()) {
                    Text(error, Modifier.padding(CodexSpacing.pageHorizontal), color = colors.diffDelText, style = CodexTypography.bodyDefault)
                }
                when {
                    page == InspectorPage.FILES && file.isNotEmpty() -> {
                        InspectorBack(file) { file = "" }
                        fileData?.takeIf { it.path == file }?.let { source ->
                            val markdown = source.path.substringAfterLast('.', "").lowercase() in setOf("md", "markdown", "mdown")
                            var preview by rememberSaveable(rootIndex, source.path) { mutableStateOf(request.line == null) }
                            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(CodexSpacing.pageHorizontal),
                                verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                                item("actions") {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text("${source.start}–${source.end} / ${source.total} 行", Modifier.weight(1f),
                                            style = CodexTypography.captionMeta, color = colors.textSecondary)
                                        TextButton(onClick = { onUseReference("@${source.path}") }, enabled = canUseReference) {
                                            Text("引用此文件提问")
                                        }
                                    }
                                }
                                if (markdown) item("markdown-mode") {
                                    Row(verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                                        FilterChip(preview, { preview = true }, label = { Text("预览") })
                                        FilterChip(!preview, { preview = false }, label = { Text("源码") })
                                        if (source.start > 1 || source.end < source.total) {
                                            Text("仅显示当前页", style = CodexTypography.captionMeta, color = colors.textSecondary)
                                        }
                                    }
                                }
                                item("source") {
                                    if (markdown && preview) MarkdownRenderer(source.text)
                                    else CodeBlockCard(source.text, source.path.substringAfterLast('.', ""), firstLine = source.start)
                                }
                                item("pagination") {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        OutlinedButton(onClick = { fileLine = (source.start - 200).coerceAtLeast(1) },
                                            enabled = source.start > 1) { Text("上一页") }
                                        OutlinedButton(onClick = { fileLine = source.end + 1 },
                                            enabled = source.end < source.total) { Text("下一页") }
                                    }
                                }
                            }
                        }
                    }
                    page == InspectorPage.FILES -> {
                        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = CodexSpacing.pageHorizontal),
                            verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { goToFolder("") }) { Text("项目根目录") }
                            if (folder.isNotEmpty()) {
                                val parts = folder.split('/')
                                parts.forEachIndexed { i, part ->
                                    Text(" / ", color = colors.textSecondary)
                                    TextButton(onClick = { goToFolder(parts.take(i + 1).joinToString("/")) }) { Text(part) }
                                }
                            }
                        }
                        OutlinedTextField(query, {
                            query = it.take(120)
                            cursor = ""
                            next = ""
                        }, label = { Text("筛选文件名") }, singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal))
                        val formatter = remember { NumberFormat.getIntegerInstance() }
                        LazyColumn(Modifier.weight(1f), state = directoryScroll, contentPadding = PaddingValues(CodexSpacing.pageHorizontal)) {
                            items(entries, key = { it.path }) { item ->
                                Surface(onClick = {
                                    if (item.directory) goToFolder(item.path)
                                    else { fileLine = 1; file = item.path }
                                }, shape = CodexShapes.card, color = colors.surfaceBase) {
                                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = CodexSpacing.compact),
                                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                                        Icon(if (item.directory) Icons.Rounded.Folder else Icons.Rounded.Description, null,
                                            Modifier.size(19.dp), tint = colors.accentPrimary)
                                        Text(item.name, Modifier.weight(1f), style = CodexTypography.bodyDefault,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (!item.directory) Text("${formatter.format(item.bytes)} B", style = CodexTypography.captionMeta,
                                            color = colors.textSecondary)
                                    }
                                }
                            }
                            if (!loading && error.isBlank() && entries.isEmpty()) item { Text("没有可显示的文件", color = colors.textSecondary) }
                            if (next.isNotBlank()) item {
                                TextButton(onClick = { cursor = next }, enabled = !loading) { Text("加载更多文件") }
                            }
                        }
                    }
                    gitPath.isNotEmpty() -> {
                        InspectorBack(gitPath) { gitPath = "" }
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(CodexSpacing.pageHorizontal)) {
                            val diff = patch
                            if (diff != null) item { DiffFileCard(diff, expanded) { expanded = !expanded } }
                            else if (!loading && error.isBlank()) item { Text("暂无可显示的补丁") }
                        }
                    }
                    else -> git?.let { data ->
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(CodexSpacing.pageHorizontal),
                            verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                            if (!data.exists) item { Text("此项目根目录没有 Git 仓库", color = colors.textSecondary) }
                            else {
                                item("branch") {
                                    Text("${data.branch.ifBlank { "分离 HEAD" }} · ↑${data.ahead} ↓${data.behind}",
                                        Modifier.background(colors.accentSoftBg, CodexShapes.pill)
                                            .padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.small),
                                        color = colors.accentPrimary, style = CodexTypography.captionMeta)
                                }
                                item("change-label") { Text("文件变更", style = CodexTypography.sectionLabel) }
                                if (data.changed.isEmpty()) item("clean") { Text("工作树干净", color = colors.textSecondary) }
                                items(data.changed, key = { it.file }) { change ->
                                    Surface(onClick = { gitPath = change.file }, color = colors.surfaceBase, shape = CodexShapes.card) {
                                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(CodexSpacing.small),
                                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                                            Text(change.file, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
                                            Text(gitChangeLabel(change), color = colors.textSecondary, style = CodexTypography.captionMeta)
                                        }
                                    }
                                }
                                if (data.truncated) item { Text("仅显示前 250 个变更文件", style = CodexTypography.captionMeta) }
                                item("commit-label") { Text("最近提交", style = CodexTypography.sectionLabel) }
                                items(data.commits, key = { it.sha }) { commit ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                                        Text(commit.sha, color = colors.accentPrimary, style = CodexTypography.codeBlock)
                                        Text(commit.title, style = CodexTypography.bodyDefault, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InspectorBack(path: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.small), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClick) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回列表") }
        Text(path, style = CodexTypography.bodyDefault, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    }
}

private fun gitChangeLabel(change: GitChange): String = if (change.index == "?") "未跟踪" else buildList {
    if (change.index != ".") add("暂存 ${change.index}")
    if (change.worktree != ".") add("未暂存 ${change.worktree}")
}.joinToString(" · ")
