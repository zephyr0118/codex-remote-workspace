package local.codex.remote.ui.home

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import local.codex.remote.DesktopSidebar
import local.codex.remote.RemoteLink
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.PendingRequestKind
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.ui.pairing.DesktopProfileSummary
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

@Immutable
data class HomeActions(
    val onDrawerChange: (Boolean) -> Unit,
    val onAppearance: () -> Unit,
    val onPairing: () -> Unit,
    val onReconnect: () -> Unit,
    val onSearch: () -> Unit,
    val onNewThread: () -> Unit,
    val onNewProject: () -> Unit,
    val onFilter: (HomeFilter) -> Unit,
    val onProject: (String) -> Unit,
    val onRefresh: () -> Unit,
    val onThread: (String) -> Unit,
    val onPin: (String, Boolean) -> Unit,
    val onArchive: (String, Boolean) -> Unit,
    val onMarkRead: (profile: String, thread: String) -> Unit,
    val onPending: (String) -> Unit,
    val onLoadOlderArchive: () -> Unit,
    val onDrawerQuery: (String) -> Unit,
    val onManageProject: (String) -> Unit,
    val onInspector: (String) -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: HomeUiState,
    actions: HomeActions,
    modifier: Modifier = Modifier,
    activeThread: String? = null,
    computer: String = "",
    profiles: List<DesktopProfileSummary> = emptyList(),
    activeProfileId: String = "",
    onSelectProfile: (String) -> Unit = {},
    accountLabel: String = "",
    accountSwitchPending: Boolean = false,
    onSwitchAccount: (() -> Unit)? = null,
) {
    val colors = CodexTheme.colors
    val archived = state.filter == HomeFilter.ARCHIVED
    val visible = state.visibleThreads
    val threads = remember(visible) { visible.sortedByDescending { it.pinned } }
    val threadsById = remember(state.threads) { state.threads.associateBy { it.id } }
    val savedLists = rememberSaveableStateHolder()
    val recentLists = rememberSaveable { arrayListOf<String>() }
    val listKey = if (state.query.isNotBlank()) "query" else "${state.filter.name}/${state.selectedProject}"
    LaunchedEffect(listKey) {
        recentLists.remove(listKey)
        recentLists.add(listKey)
        if (recentLists.size > 12) savedLists.removeState(recentLists.removeAt(0))
    }
    var folderExpansion by rememberSaveable { mutableStateOf(hashMapOf<String, Boolean>()) }
    val directory = state.filter == HomeFilter.DESKTOP && state.query.isBlank()
    val directoryRows = remember(directory, state.desktopFolders, folderExpansion) {
        if (directory) visibleDirectory(state.desktopFolders, folderExpansion) else emptyList()
    }
    val loading = if (archived) state.loadingArchive else state.loading ||
        (state.connection.state == RemoteLink.State.ONLINE && !state.synchronization.ready)
    val skeleton = loading && threads.isEmpty() && directoryRows.isEmpty()
    val clock by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis()
        }
    }

    Column(modifier.fillMaxSize().background(colors.bgCanvas).windowInsetsPadding(WindowInsets.safeDrawing)) {
        HomeTopBar(state, actions, computer)
        AppUpdateBanner(state.connection.endpoint)
        if (profiles.size > 1) {
            HostSwitcherStrip(profiles, activeProfileId, onSelectProfile, actions.onPairing)
        }
        if (onSwitchAccount != null) {
            TextButton(onClick = onSwitchAccount, modifier = Modifier.padding(horizontal = CodexSpacing.pageHorizontal)) {
                Text(when {
                    accountSwitchPending -> "核对账号切换"
                    accountLabel.isNotEmpty() -> "Codex 账号 · $accountLabel"
                    else -> "切换 Codex 账号"
                }, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        AnimatedVisibility(state.pending.isNotEmpty()) {
            if (state.pending.isNotEmpty()) {
                Box(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal)) {
                    PendingBanner(state, actions)
                }
            }
        }
        HomeFilters(state, actions)
        if (state.filter in setOf(HomeFilter.ALL, HomeFilter.RUNNING) && state.projects.isNotEmpty()) {
            RecentProjects(state, actions)
        }
        PullToRefreshBox(
            isRefreshing = state.refreshing || (loading && (threads.isNotEmpty() || directoryRows.isNotEmpty())),
            onRefresh = {
                if (state.synchronization.ready) actions.onRefresh()
                else if (state.connection.endpoint != null) actions.onReconnect()
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            savedLists.SaveableStateProvider(listKey) {
                val listState = rememberLazyListState()
                LazyColumn(
                    Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(
                        start = CodexSpacing.pageHorizontal, end = CodexSpacing.pageHorizontal,
                        top = CodexSpacing.small, bottom = CodexSpacing.large,
                    ),
                    verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                ) {
                    if (state.query.isNotBlank()) {
                        item("query", contentType = "banner") {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "搜索「" + state.query.trim() + "」", Modifier.weight(1f),
                                    style = CodexTypography.captionMeta, color = colors.textSecondary,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                TextButton(onClick = { actions.onDrawerQuery("") }) { Text("清除") }
                            }
                        }
                    }
                    val failure = state.actionError.ifBlank { state.catalogError }
                    if (failure.isNotBlank()) item("failure", contentType = "banner") { HomeNotice(failure, error = true) }
                    else if (state.filter == HomeFilter.DESKTOP && state.warning.isNotBlank()) item("warning", contentType = "banner") {
                        HomeNotice(state.warning, error = false)
                    }
                    if (!state.synchronization.ready && state.lastVerifiedAt > 0) item("cache-age", contentType = "banner") {
                        val time = remember(state.lastVerifiedAt) { java.text.DateFormat.getDateTimeInstance()
                            .format(java.util.Date(state.lastVerifiedAt)) }
                        HomeNotice("正在显示本机缓存 · 上次验证 $time", error = false)
                    }
                    if (state.catalogLimited && !archived) item("catalog-limit", contentType = "banner") {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("仅加载部分会话", Modifier.weight(1f), style = CodexTypography.captionMeta)
                            TextButton(onClick = actions.onSearch) { Text("搜索全部") }
                        }
                    }
                    when {
                        skeleton -> item("loading", contentType = "loading") { LoadingSessions() }
                        directoryRows.isNotEmpty() -> items(directoryRows, key = { it.key }, contentType = { "directory" }) { row ->
                            DirectoryEntry(row, threadsById, clock, state, actions) {
                                folderExpansion = HashMap(folderExpansion).apply { put(row.key, !row.expanded) }
                            }
                        }
                        threads.isNotEmpty() -> items(threads, key = { "thread:" + it.id }, contentType = { "session" }) { thread ->
                            HomeSessionRow(thread, clock, state, actions, selected = thread.id == activeThread)
                        }
                        else -> item("empty", contentType = "empty") { HomeEmpty(state, actions) }
                    }
                    if (archived && (state.hasOlderArchive || state.loadingArchive && threads.isNotEmpty())) {
                        item("earlier", contentType = "pagination") {
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                TextButton(onClick = actions.onLoadOlderArchive, enabled = !state.loadingArchive) {
                                    Text(if (state.loadingArchive) "正在读取…" else "载入更多已归档会话")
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
private fun HostSwitcherStrip(
    profiles: List<DesktopProfileSummary>,
    activeProfileId: String,
    onSelectProfile: (String) -> Unit,
    onAddComputer: () -> Unit,
) {
    val colors = CodexTheme.colors
    LazyRow(
        Modifier.fillMaxWidth().padding(bottom = CodexSpacing.grid),
        contentPadding = PaddingValues(horizontal = CodexSpacing.pageHorizontal),
        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
    ) {
        items(profiles, key = { it.id }) { profile ->
            val selected = profile.id == activeProfileId
            FilterChip(
                selected = selected,
                onClick = { onSelectProfile(profile.id) },
                leadingIcon = { Icon(Icons.Rounded.Computer, null, Modifier.size(16.dp)) },
                label = { Text(profile.name.ifBlank { "电脑" }, style = CodexTypography.captionMeta, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                shape = CodexShapes.pill,
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = colors.surfaceElevated,
                    labelColor = colors.textSecondary,
                    selectedContainerColor = colors.accentSoftBg,
                    selectedLabelColor = colors.accentPrimary,
                ),
            )
        }
        item("add-host") {
            FilterChip(
                selected = false,
                onClick = onAddComputer,
                leadingIcon = { Icon(Icons.Rounded.Add, null, Modifier.size(16.dp)) },
                label = { Text("添加电脑", style = CodexTypography.captionMeta, maxLines = 1) },
                shape = CodexShapes.pill,
            )
        }
    }
}

@Composable
private fun RecentProjects(state: HomeUiState, actions: HomeActions) {
    val projects = remember(state.projects, state.threads, state.selectedProject) {
        val recent = state.threads.groupBy { it.projectId }.mapValues { (_, threads) -> threads.maxOf { it.updatedAt } }
        state.projects.sortedWith(compareByDescending<local.codex.remote.data.model.ProjectUiState> { it.id == state.selectedProject }
            .thenByDescending { recent[it.id] ?: 0L }).take(8)
    }
    LazyRow(Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp),
        contentPadding = PaddingValues(horizontal = CodexSpacing.pageHorizontal),
        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
        item("all-projects") {
            CompactPillChip("全部项目", selected = state.selectedProject.isEmpty()) { actions.onProject("") }
        }
        items(projects, key = { it.id }) { project ->
            CompactPillChip(project.title, selected = state.selectedProject == project.id) { actions.onProject(project.id) }
        }
    }
}

@Composable
private fun HomeTopBar(state: HomeUiState, actions: HomeActions, computer: String) {
    val colors = CodexTheme.colors
    val project = state.projects.firstOrNull { it.id == state.selectedProject }
    val title = project?.title ?: if (state.filter == HomeFilter.ALL) "最近会话" else state.filter.label
    val badge = connectionBadge(state)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = CodexSpacing.small, vertical = CodexSpacing.grid),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = { actions.onDrawerChange(true) }) {
            Icon(Icons.Rounded.Menu, "打开导航", Modifier.size(22.dp), tint = colors.textPrimary)
        }
        Spacer(Modifier.size(CodexSpacing.grid))
        val reconnect = state.connection.state == RemoteLink.State.RETRYING || state.connection.state == RemoteLink.State.PEER_OFFLINE
        Column(
            Modifier.weight(1f).heightIn(min = 48.dp).clickable(
                onClickLabel = if (reconnect) "重新连接" else "连接设置",
                onClick = if (reconnect) actions.onReconnect else actions.onPairing,
            ),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                title, Modifier.semantics { heading() },
                color = colors.textPrimary, style = CodexTypography.screenTitle,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Row(
                Modifier.background(colors.surfaceElevated, CodexShapes.pill).padding(horizontal = 8.dp, vertical = 1.dp),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid), verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusDot(badge.color, badge.pulsating, size = 6.dp)
                Text(listOf(badge.label, computer).filter(String::isNotBlank).joinToString(" · "),
                    color = colors.textSecondary, style = CodexTypography.captionMeta, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (project != null && state.supportsAction("remote/project/files")) {
            IconButton(onClick = { actions.onInspector(project.id) }) {
                Icon(Icons.Rounded.Code, "代码与 Git", Modifier.size(22.dp), tint = colors.textPrimary)
            }
        }
        IconButton(onClick = actions.onSearch) {
            Icon(Icons.Rounded.Search, "搜索会话", Modifier.size(22.dp), tint = colors.textPrimary)
        }
        FilledIconButton(onClick = actions.onNewThread, enabled = state.supportsAction("thread/start"), shape = CodexShapes.pill) {
            Icon(Icons.Rounded.Add, "新建会话", Modifier.size(22.dp))
        }
    }
}

@Composable
private fun CompactPillChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = CodexTheme.colors
    Surface(
        onClick = onClick,
        shape = CodexShapes.pill,
        color = if (selected) colors.accentSoftBg else colors.surfaceElevated,
        contentColor = if (selected) colors.accentPrimary else colors.textSecondary,
        border = if (selected) BorderStroke(1.dp, colors.accentPrimary.copy(alpha = 0.25f)) else null,
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
            style = CodexTypography.captionMeta.copy(
                fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Medium,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HomeFilters(state: HomeUiState, actions: HomeActions) {
    val resultCount = remember(state.threads, state.unreadResultIds) {
        state.threads.count { it.id in state.unreadResultIds }
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(horizontal = CodexSpacing.pageHorizontal, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
    ) {
        for (filter in HomeFilter.entries) {
            CompactPillChip(
                label = if (filter == HomeFilter.UNREAD && resultCount > 0) "${filter.label} $resultCount" else filter.label,
                selected = filter == state.filter && state.selectedProject.isEmpty(),
                onClick = { actions.onFilter(filter) },
            )
        }
    }
}

@Composable
private fun PendingBanner(state: HomeUiState, actions: HomeActions) {
    val colors = CodexTheme.colors
    val first = state.pending.first()
    val thread = (state.threads.asSequence() + state.archivedThreads.asSequence()).firstOrNull { it.id == first.threadId }
    val project = thread?.projectName.orEmpty()
    val name = thread?.title ?: "Codex 会话"
    val label = if (project.isNotEmpty()) "$project · $name" else name
    val waiting = if (first.kind == PendingRequestKind.QUESTION) "正在等待你的回答" else "正在等待你的审批"
    val otherCount = state.pending.size - 1
    Surface(
        onClick = { actions.onPending(first.threadId) }, modifier = Modifier.fillMaxWidth(),
        shape = CodexShapes.field, color = colors.statusPendingBg,
    ) {
        Row(
            Modifier.padding(CodexSpacing.compact).heightIn(min = 36.dp),
            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.compact), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.HourglassTop, null, Modifier.size(22.dp), tint = colors.statusPending)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("「$label」", color = colors.textPrimary, style = CodexTypography.bodyDefault, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (otherCount == 0) waiting else "$waiting · 另有 $otherCount 项请求",
                    color = colors.statusPending, style = CodexTypography.captionMeta,
                )
            }
            Icon(Icons.Rounded.ChevronRight, null, Modifier.size(20.dp), tint = colors.statusPending)
        }
    }
}

@Composable
private fun HomeNotice(message: String, error: Boolean) {
    val colors = CodexTheme.colors
    Surface(shape = CodexShapes.card, color = if (error) colors.statusDangerBg else colors.surfaceElevated) {
        Row(
            Modifier.fillMaxWidth().padding(CodexSpacing.compact),
            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically,
        ) {
            val tint = if (error) colors.diffDelText else colors.textSecondary
            Icon(Icons.Rounded.WarningAmber, null, Modifier.size(18.dp), tint = tint)
            Text(message, color = tint, style = CodexTypography.captionMeta)
        }
    }
}

@Composable
private fun LoadingSessions() {
    val colors = CodexTheme.colors
    val opacity by rememberInfiniteTransition(label = "会话加载").animateFloat(
        initialValue = 0.35f, targetValue = 0.78f,
        animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse), label = "骨架亮度",
    )
    Column(
        Modifier.fillMaxWidth().semantics { stateDescription = "正在加载会话" },
        verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
    ) {
        repeat(5) { index ->
            Surface(
                modifier = Modifier.fillMaxWidth().height(68.dp), shape = RoundedCornerShape(14.dp), color = colors.surfaceBase,
                border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
            ) {
                Column(
                    Modifier.padding(CodexSpacing.compact),
                    verticalArrangement = Arrangement.spacedBy(CodexSpacing.small, Alignment.CenterVertically),
                ) {
                    val placeholder = colors.surfaceHover.copy(alpha = opacity)
                    Box(Modifier.fillMaxWidth(0.66f - index * 0.035f).height(10.dp).background(placeholder, CodexShapes.badge))
                    Box(Modifier.fillMaxWidth(0.30f).height(8.dp).background(placeholder, CodexShapes.badge))
                }
            }
        }
    }
}

@Composable
private fun HomeEmpty(state: HomeUiState, actions: HomeActions) {
    val copy = when {
        state.connection.state == RemoteLink.State.UNPAIRED -> HomeEmptyContent(
            Icons.Rounded.Computer, "连接电脑开始", "配对后即可查看电脑上的 Codex 项目与会话。", "连接电脑", actions.onPairing,
        )
        state.connection.state == RemoteLink.State.NO_NETWORK -> HomeEmptyContent(
            Icons.Rounded.Computer, "手机网络已断开", "恢复网络后会自动连接并同步会话。",
        )
        state.connection.state != RemoteLink.State.ONLINE -> HomeEmptyContent(
            Icons.Rounded.Computer, "等待电脑上线", "中转连通后，电脑上的会话会自动同步。",
            if (state.connection.state == RemoteLink.State.REJECTED) "检查配对" else "重新连接",
            if (state.connection.state == RemoteLink.State.REJECTED) actions.onPairing else actions.onReconnect,
        )
        state.query.isNotBlank() -> HomeEmptyContent(Icons.Rounded.Search, "没有匹配的会话", "试试项目名或会话标题。")
        state.filter == HomeFilter.RUNNING -> HomeEmptyContent(Icons.Rounded.HourglassTop, "没有正在执行的会话")
        state.filter == HomeFilter.UNREAD -> HomeEmptyContent(Icons.Rounded.ChatBubbleOutline, "暂无待查看的结果")
        state.filter == HomeFilter.ARCHIVED -> HomeEmptyContent(Icons.Rounded.FolderOpen, "暂无归档会话")
        else -> HomeEmptyContent(
            Icons.Rounded.ChatBubbleOutline, "还没有会话", actionLabel = "新建会话",
            action = actions.onNewThread.takeIf { state.supportsAction("thread/start") },
        )
    }
    val colors = CodexTheme.colors
    Column(
        Modifier.fillMaxWidth().padding(top = 52.dp, bottom = CodexSpacing.large),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
    ) {
        Box(Modifier.size(56.dp).background(colors.accentSoftBg, CodexShapes.field), contentAlignment = Alignment.Center) {
            Icon(copy.icon, null, Modifier.size(27.dp), tint = colors.accentPrimary)
        }
        Text(copy.title, color = colors.textPrimary, style = CodexTypography.displayTitle, textAlign = TextAlign.Center)
        if (copy.detail.isNotEmpty()) Text(
            copy.detail, color = colors.textSecondary, style = CodexTypography.bodyDefault, textAlign = TextAlign.Center,
        )
        if (copy.action != null) Button(onClick = copy.action, shape = CodexShapes.pill) { Text(copy.actionLabel) }
    }
}

private data class HomeEmptyContent(
    val icon: ImageVector,
    val title: String,
    val detail: String = "",
    val actionLabel: String = "",
    val action: (() -> Unit)? = null,
)

private data class DirectoryRow(val key: String, val node: DesktopSidebar.Node, val depth: Int, val expanded: Boolean)

private fun visibleDirectory(nodes: List<DesktopSidebar.Node>, expansion: Map<String, Boolean>): List<DirectoryRow> = buildList {
    fun visit(children: List<DesktopSidebar.Node>, parent: String, depth: Int) {
        val occurrences = mutableMapOf<String, Int>()
        for (node in children) {
            val part = node.locationPart()
            val occurrence = (occurrences[part] ?: 0) + 1
            occurrences[part] = occurrence
            val key = "$parent/" + part.length + ":$part#$occurrence"
            val folder = node as? DesktopSidebar.Folder
            val expanded = folder != null && (expansion[key] ?: folder.expanded())
            add(DirectoryRow(key, node, depth, expanded))
            if (expanded) visit(folder.children(), key, depth + 1)
        }
    }
    visit(nodes, "directory", 0)
}

@Composable
private fun DirectoryEntry(
    row: DirectoryRow,
    threads: Map<String, ThreadUiState>,
    clock: Long,
    state: HomeUiState,
    actions: HomeActions,
    onToggle: () -> Unit,
) {
    val colors = CodexTheme.colors
    val indent = (row.depth.coerceAtMost(5) * 8).dp
    val directory = row.node as? DesktopSidebar.Folder
    if (directory != null) {
        Surface(
            onClick = onToggle, modifier = Modifier.fillMaxWidth().padding(start = indent),
            shape = CodexShapes.card, color = colors.surfaceElevated,
        ) {
            Row(
                Modifier.heightIn(min = 48.dp).padding(horizontal = CodexSpacing.compact),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(if (row.expanded) Icons.Rounded.FolderOpen else Icons.Rounded.Folder, null, Modifier.size(20.dp), tint = colors.textSecondary)
                Text(directory.label(), Modifier.weight(1f), color = colors.textPrimary, style = CodexTypography.bodyDefault,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(if (row.expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    if (row.expanded) "收起" else "展开", Modifier.size(20.dp), tint = colors.textSecondary)
            }
        }
    } else if (row.node is DesktopSidebar.Thread) {
        val native = row.node
        val thread = threads[native.threadId()] ?: ThreadUiState(
            native.threadId(), native.label(), projectId = native.projectId(), status = native.status(), updatedAt = native.updatedAt(),
        )
        HomeSessionRow(thread, clock, state, actions, modifier = Modifier.padding(start = indent))
    }
}
