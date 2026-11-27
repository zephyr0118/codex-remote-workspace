package local.codex.remote.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import local.codex.remote.Json
import local.codex.remote.data.remote.RemoteRepository
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import org.json.JSONObject

private const val listWorkspace = "remote/fs/list"
private const val createWorkspaceProject = "remote/project/createFromPath"
private const val projectNameLimit = 300

internal data class WorkspaceFolder(val rootId: String, val path: String, val name: String) {
    val key: String get() = "$rootId/$path"
}

private enum class PickerPanel { BROWSE, CURRENT_FOLDER, NEW_CHILD, DESKTOP }

private data class FolderPage(
    val entries: List<WorkspaceFolder> = emptyList(),
    val nextCursor: String = "",
    val loading: Boolean = true,
    val error: String = "",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceFolderSheet(
    repository: RemoteRepository,
    onCreated: (JSONObject) -> Unit,
    onDismiss: () -> Unit,
    onDesktopFallback: ((String) -> Unit)? = null,
    desktopOnly: Boolean = false,
) {
    val capabilities by repository.capabilities.collectAsStateWithLifecycle()
    val connectionFlow = remember(repository) {
        repository.synchronization.map { it.epoch to it.ready }.distinctUntilChanged()
    }
    val connection by connectionFlow.collectAsStateWithLifecycle(repository.synchronization.value.let { it.epoch to it.ready })
    val (epoch, ready) = connection
    val colors = CodexTheme.colors
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismiss)
    val created by rememberUpdatedState(onCreated)
    val desktopFallback by rememberUpdatedState(onDesktopFallback)
    val canBrowse = !desktopOnly && listWorkspace in capabilities.methods && createWorkspaceProject in capabilities.methods
    val canDesktop = desktopFallback != null
    val list = rememberLazyListState()
    var route by remember { mutableStateOf(emptyList<WorkspaceFolder>()) }
    val current = route.lastOrNull()
    var chosenPanel by remember { mutableStateOf<PickerPanel?>(null) }
    val panel = chosenPanel ?: if (!canBrowse && canDesktop) PickerPanel.DESKTOP else PickerPanel.BROWSE
    var page by remember { mutableStateOf(FolderPage()) }
    var pageCursor by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    var knownEpoch by remember { mutableStateOf("") }
    var projectName by remember { mutableStateOf("") }
    var childName by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf("") }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { item -> !submitting || item != SheetValue.Hidden })

    fun openFolder(next: List<WorkspaceFolder>) {
        route = next
        pageCursor = ""
        page = FolderPage()
    }

    fun openForm(target: PickerPanel) {
        chosenPanel = target
        projectName = if (target == PickerPanel.NEW_CHILD) "" else current?.name.orEmpty().take(projectNameLimit)
        childName = ""
        formError = ""
    }

    fun leave() {
        if (!submitting) {
            keyboard?.hide()
            dismiss()
        }
    }

    LaunchedEffect(repository, current, epoch, ready, canBrowse, pageCursor, reload) {
        if (knownEpoch.isNotEmpty() && epoch.isNotEmpty() && knownEpoch != epoch) {
            knownEpoch = epoch
            if (current != null) {
                if (panel != PickerPanel.DESKTOP) chosenPanel = null
                openFolder(emptyList())
                return@LaunchedEffect
            }
        } else if (epoch.isNotEmpty()) knownEpoch = epoch
        if (!canBrowse || !ready) return@LaunchedEffect

        val requested = pageCursor
        if (requested.isEmpty()) page = FolderPage() else page = page.copy(loading = true, error = "")
        val args = if (current == null) JSONObject() else Json.of("rootId", current.rootId, "relativePath", current.path)
        if (requested.isNotEmpty()) args.put("cursor", requested)
        try {
            val reply = repository.call(listWorkspace, args)
            val folders = decodeWorkspaceFolders(reply, current)
            val entries = if (requested.isEmpty()) folders else (page.entries + folders).distinctBy { it.key }
            val next = Json.string(reply, "nextCursor").takeUnless { it == requested }.orEmpty()
            page = FolderPage(entries, next, loading = false)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            page = page.copy(loading = false, error = failure.message ?: "无法读取电脑上的此目录。")
        }
    }
    LaunchedEffect(current) { if (canBrowse) list.scrollToItem(0) }

    fun submit() {
        if (submitting || !ready) return
        val name = projectName.trim().ifEmpty { if (panel == PickerPanel.NEW_CHILD) childName.trim() else "" }
        val child = if (panel == PickerPanel.NEW_CHILD) childName.trim() else null
        formError = when {
            panel != PickerPanel.DESKTOP && !canBrowse -> "当前电脑已无法从手机选择项目目录。"
            child != null && child.isEmpty() -> "请输入子文件夹名称。"
            name.isEmpty() -> "请输入项目名称。"
            name.length > projectNameLimit -> "项目名称最多可填写 $projectNameLimit 个字符。"
            else -> ""
        }
        if (formError.isNotEmpty()) return
        if (panel == PickerPanel.DESKTOP) {
            val pick = desktopFallback ?: return
            leave()
            pick(name)
            return
        }
        val folder = current ?: return
        focus.clearFocus()
        keyboard?.hide()
        submitting = true
        scope.launch {
            try {
                val args = Json.of("rootId", folder.rootId, "relativePath", folder.path, "name", name)
                if (child != null) args.put("folderName", child)
                val reply = repository.call(createWorkspaceProject, args)
                if (repository.synchronization.value.epoch != epoch) return@launch
                val project = reply.optJSONObject("project") ?: error("电脑未返回新项目。")
                if (Json.string(project, "id").isEmpty()) error("电脑未返回新项目。")
                dismiss()
                created(project)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { formError = failure.message ?: "添加项目未完成。" }
            finally { submitting = false }
        }
    }

    ModalBottomSheet(onDismissRequest = ::leave, sheetState = sheet, shape = CodexShapes.sheet,
        containerColor = colors.surfaceBase, tonalElevation = 0.dp) {
        Column(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal).padding(bottom = CodexSpacing.compact)) {
            val title = when (panel) {
                PickerPanel.BROWSE -> "选择项目目录"
                PickerPanel.CURRENT_FOLDER -> "使用此文件夹"
                PickerPanel.NEW_CHILD -> "新建子文件夹"
                PickerPanel.DESKTOP -> "在电脑上选择目录"
            }
            val canGoBack = panel == PickerPanel.BROWSE && current != null || panel != PickerPanel.BROWSE && canBrowse
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (canGoBack) {
                    IconButton(enabled = !submitting, onClick = {
                        if (panel != PickerPanel.BROWSE) {
                            chosenPanel = null
                            if (formError.isNotEmpty()) {
                                pageCursor = ""
                                reload++
                            }
                            formError = ""
                        } else openFolder(route.dropLast(1))
                    }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回上一级") }
                }
                Text(title, style = CodexTypography.displayTitle, modifier = Modifier.weight(1f).semantics { heading() })
                IconButton(enabled = !submitting, onClick = ::leave) { Icon(Icons.Rounded.Close, "关闭") }
            }
            if (panel == PickerPanel.BROWSE) {
                if (current != null) {
                    Text(route.joinToString(" / ") { it.name }, color = colors.textSecondary, style = CodexTypography.captionMeta,
                        modifier = Modifier.padding(top = CodexSpacing.grid, bottom = CodexSpacing.small), maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                }
                when {
                    !ready -> PickerStatus("电脑尚未连接。")
                    !canBrowse -> PickerStatus("电脑未提供手机可浏览的项目目录。")
                    page.loading && page.entries.isEmpty() -> {
                        Box(Modifier.fillMaxWidth().heightIn(min = 100.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                    page.entries.isEmpty() && page.error.isEmpty() -> PickerStatus(
                        if (current == null) "电脑还没有配置可浏览的目录。" else "此处没有子文件夹。")
                }
                if (ready && canBrowse) {
                    LazyColumn(state = list, modifier = Modifier.weight(1f, fill = false).heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                        items(page.entries, key = { it.key }) { folder ->
                            Surface(onClick = { openFolder(route + folder) }, modifier = Modifier.fillMaxWidth(),
                                shape = CodexShapes.card, color = colors.surfaceElevated) {
                                Row(Modifier.heightIn(min = 48.dp).padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.grid),
                                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Rounded.Folder, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(20.dp))
                                    Text(folder.name, modifier = Modifier.weight(1f), style = CodexTypography.bodyDefault,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null,
                                        tint = colors.textSecondary, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                        when {
                            page.error.isNotEmpty() -> item(key = "folder-error") {
                                PickerStatus(page.error, error = true)
                                TextButton(onClick = { reload++ }) { Text("重试") }
                            }
                            page.loading && page.entries.isNotEmpty() -> item(key = "folder-loading") {
                                Box(Modifier.fillMaxWidth().padding(CodexSpacing.small), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                                }
                            }
                            page.nextCursor.isNotEmpty() -> item(key = "folder-more") {
                                TextButton(onClick = { pageCursor = page.nextCursor }, modifier = Modifier.fillMaxWidth()) { Text("加载更多文件夹") }
                            }
                        }
                    }
                    if (current != null) {
                        Row(Modifier.fillMaxWidth().padding(top = CodexSpacing.small), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                            OutlinedButton(onClick = { openForm(PickerPanel.NEW_CHILD) }, enabled = !page.loading && page.error.isEmpty(),
                                modifier = Modifier.weight(1f), shape = CodexShapes.field) { Text("新建子文件夹") }
                            Button(onClick = { openForm(PickerPanel.CURRENT_FOLDER) }, enabled = !page.loading && page.error.isEmpty(),
                                modifier = Modifier.weight(1f), shape = CodexShapes.field) { Text("使用此文件夹") }
                        }
                    }
                }
                if (canDesktop) {
                    TextButton(onClick = { openForm(PickerPanel.DESKTOP) }, enabled = ready, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.DesktopWindows, null, Modifier.size(20.dp))
                        Text("在电脑上选择", Modifier.padding(start = CodexSpacing.small))
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = CodexSpacing.small),
                    verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    if (panel == PickerPanel.DESKTOP) PickerStatus("提交后，在电脑上打开的目录窗口中完成选择。")
                    else Text(route.joinToString(" / ") { it.name }, color = colors.textSecondary,
                        style = CodexTypography.captionMeta, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (panel == PickerPanel.NEW_CHILD) {
                        OutlinedTextField(value = childName, onValueChange = { childName = it.take(255); formError = "" },
                            label = { Text("子文件夹名称") }, singleLine = true, enabled = !submitting,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next), shape = CodexShapes.field, modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedTextField(value = projectName, onValueChange = { projectName = it.take(projectNameLimit); formError = "" },
                        label = { Text(if (panel == PickerPanel.NEW_CHILD) "项目名称（可选）" else "项目名称") }, singleLine = true,
                        enabled = !submitting, shape = CodexShapes.field, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { submit() }))
                    if (formError.isNotEmpty()) PickerStatus(formError, error = true)
                    else if (!ready) PickerStatus("电脑尚未连接。")
                    Button(onClick = ::submit, enabled = ready && !submitting, shape = CodexShapes.field, modifier = Modifier.fillMaxWidth()) {
                        if (submitting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                        else Text(if (panel == PickerPanel.DESKTOP) "打开电脑上的目录选择器" else "添加项目")
                    }
                }
            }
        }
    }
}

@Composable
private fun PickerStatus(message: String, error: Boolean = false) {
    val colors = CodexTheme.colors
    Text(message, color = if (error) colors.diffDelText else colors.textSecondary, style = CodexTypography.bodyDefault,
        modifier = Modifier.fillMaxWidth().padding(vertical = CodexSpacing.small).semantics { liveRegion = LiveRegionMode.Polite })
}

internal fun decodeWorkspaceFolders(response: JSONObject, parent: WorkspaceFolder?): List<WorkspaceFolder> {
    val field = if (parent == null) "roots" else "entries"
    val data = response.optJSONArray(field) ?: error("电脑返回的目录格式无效。")
    return Json.rows(data).mapNotNull { row ->
        val rootId = parent?.rootId ?: Json.string(row, "id")
        val path = if (parent == null) "" else Json.string(row, "relativePath")
        val name = Json.string(row, "name")
        if (rootId.isBlank() || name.isBlank() || parent != null && path.isBlank()) null
        else WorkspaceFolder(rootId, path, name)
    }.distinctBy { it.key }
}
