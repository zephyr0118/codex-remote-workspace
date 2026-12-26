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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderCopy
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import local.codex.remote.DesktopSidebar
import local.codex.remote.RemoteLink
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.ui.components.DeviceLinkIllustration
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
    val onPending: (String, String) -> Unit,
    val onLoadOlderArchive: () -> Unit,
    val onDrawerQuery: (String) -> Unit,
    val onManageProject: (String) -> Unit,
    val onInspector: (String) -> Unit = {},
    val onProjectFilter: (String) -> Unit = onProject,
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
    val source = if (archived) state.archivedThreads else state.threads
    val threads = remember(source, state.filter, state.query, state.selectedProject, state.unreadResultIds, state.waiting) {
        val visible = state.visibleThreads
        if (state.filter in setOf(HomeFilter.RUNNING, HomeFilter.ALL) && state.waiting.isNotEmpty()) {
            val (waiting, running) = visible.partition { state.waitingFor(it).isNotEmpty() }
            waiting + running.sortedByDescending { it.pinned }
        } else if (visible.none { it.pinned }) visible else {
            val (pins, rest) = visible.partition { it.pinned }
            pins + rest
        }
    }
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
    val threadsById = remember(directory, state.threads) {
        if (directory) state.threads.associateBy { it.id } else emptyMap()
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

    val unpaired = state.connection.state == RemoteLink.State.UNPAIRED && state.threads.isEmpty() && state.archivedThreads.isEmpty()
    val showProjects = state.filter in setOf(HomeFilter.ALL, HomeFilter.RUNNING, HomeFilter.UNREAD) && state.projects.isNotEmpty()
    Column(modifier.fillMaxSize().background(colors.surfaceBase).windowInsetsPadding(WindowInsets.safeDrawing)) {
        HomeTopBar(state, actions, computer, accountLabel, onSwitchAccount)
        AppUpdateBanner(state.connection.endpoint)
        if (profiles.size > 1) {
            HostSwitcherStrip(profiles, activeProfileId, onSelectProfile, actions.onPairing)
        }
        if (accountSwitchPending && onSwitchAccount != null) {
            TextButton(onClick = onSwitchAccount, modifier = Modifier.padding(horizontal = CodexSpacing.pageHorizontal)) {
                Text("核对账号切换", color = colors.statusPending)
            }
        }
        AnimatedVisibility(state.waiting.isNotEmpty()) {
            if (state.waiting.isNotEmpty()) {
                Box(Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal)) {
                    PendingBanner(state, actions, clock)
                }
            }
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
                // A new search starts at its first match, not the previous query's scroll offset.
                val listState = key(state.query.trim()) { rememberLazyListState() }
                LazyColumn(
                    Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(
                        start = CodexSpacing.pageHorizontal, end = CodexSpacing.pageHorizontal,
                        top = 4.dp, bottom = CodexSpacing.large,
                    ),
                    verticalArrangement = Arrangement.spacedBy(if (directory) CodexSpacing.grid else 0.dp),
                ) {
                    if (showProjects) item("project-filters", contentType = "projects") {
                        RecentProjects(state, actions)
                    }
                    if (threads.isNotEmpty() && !directory && state.query.isBlank()) {
                        item("scope-summary", contentType = "summary") {
                            SessionSummary(state, threads, actions)
                        }
                    }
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
                        else -> item("empty", contentType = "empty") {
                            if (unpaired) Spacer(Modifier.fillParentMaxHeight(.14f))
                            HomeEmpty(state, actions)
                        }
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
        if (!unpaired) {
            HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
            HomeFilters(state, actions)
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
    val activeIndex = profiles.indexOfFirst { it.id == activeProfileId }
    val hostList = rememberLazyListState()
    LaunchedEffect(activeProfileId, activeIndex) {
        if (activeIndex < 0) return@LaunchedEffect
        val layout = hostList.layoutInfo
        val visible = layout.visibleItemsInfo.firstOrNull { it.index == activeIndex }
        if (visible == null || visible.offset < 0 ||
            visible.offset + visible.size > layout.viewportEndOffset - layout.afterContentPadding) {
            hostList.scrollToItem(activeIndex)
        }
    }
    LazyRow(
        Modifier.fillMaxWidth().padding(bottom = CodexSpacing.grid),
        state = hostList,
        contentPadding = PaddingValues(horizontal = CodexSpacing.pageHorizontal),
        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
    ) {
        items(profiles, key = { it.id }) { profile ->
            val selected = profile.id == activeProfileId
            FilterChip(
                selected = selected,
                onClick = { onSelectProfile(profile.id) },
                modifier = Modifier.widthIn(max = 184.dp),
                leadingIcon = { Icon(Icons.Rounded.Computer, null, Modifier.size(16.dp)) },
                label = { Text(profile.name.ifBlank { "电脑" }, style = CodexTypography.captionMeta, maxLines = 1, overflow = TextOverflow.MiddleEllipsis) },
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
        val recent = HashMap<String, Long>()
        for (row in state.threads) {
            if (row.updatedAt > (recent[row.projectId] ?: 0L)) recent[row.projectId] = row.updatedAt
        }
        state.projects.sortedWith(compareByDescending<local.codex.remote.data.model.ProjectUiState> { it.id == state.selectedProject }
            .thenByDescending { recent[it.id] ?: 0L }).take(8)
    }
    LazyRow(Modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
        item("all-projects") {
            ProjectChip("全部项目", all = true, selected = state.selectedProject.isEmpty()) { actions.onProjectFilter("") }
        }
        items(projects, key = { it.id }) { project ->
            ProjectChip(project.title, all = false, selected = state.selectedProject == project.id) { actions.onProjectFilter(project.id) }
        }
    }
}

@Composable
private fun HomeTopBar(
    state: HomeUiState, actions: HomeActions, computer: String, accountLabel: String, onSwitchAccount: (() -> Unit)?,
) {
    val colors = CodexTheme.colors
    val project = state.projects.firstOrNull { it.id == state.selectedProject }
    val unpaired = state.connection.state == RemoteLink.State.UNPAIRED
    val title = project?.title ?: when {
        unpaired -> "远程工作台"
        state.filter == HomeFilter.ALL -> "最近会话"
        else -> state.filter.label
    }
    val badge = connectionBadge(state)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fontScale = LocalDensity.current.fontScale
        val showAccountName = maxWidth >= 390.dp && fontScale <= 1.1f
        val inspector = project?.takeIf { state.supportsAction("remote/project/files") }
        val compact = needsCompactHomeBar(maxWidth.value, fontScale)
        Row(
            Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = CodexSpacing.small, vertical = CodexSpacing.grid),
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
                    color = colors.textPrimary,
                    style = if (compact && fontScale > 1.2f) CodexTypography.screenTitle else CodexTypography.displayTitle,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (!unpaired) Row(
                    Modifier.padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid), verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusDot(badge.color, badge.pulsating, size = 6.dp)
                    Text(listOf(badge.label, computer).filter(String::isNotBlank).joinToString(" · "),
                        color = colors.textSecondary, style = CodexTypography.captionMeta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (compact && onSwitchAccount != null && inspector != null) {
                Box {
                    var expanded by remember(inspector.id) { mutableStateOf(false) }
                    IconButton(onClick = { expanded = true }) {
                        Icon(Icons.Rounded.MoreVert, "更多项目操作", Modifier.size(22.dp), tint = colors.textPrimary)
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        DropdownMenuItem(
                            text = { Text("代码与 Git") },
                            leadingIcon = { Icon(Icons.Rounded.Code, null) },
                            onClick = { expanded = false; actions.onInspector(inspector.id) },
                        )
                        DropdownMenuItem(
                            text = { Text("切换 Codex 账号") },
                            leadingIcon = { Icon(Icons.Rounded.AccountCircle, null) },
                            onClick = { expanded = false; onSwitchAccount() },
                        )
                    }
                }
            } else {
                if (onSwitchAccount != null) {
                    Row(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp, max = 104.dp).clip(CodexShapes.card)
                        .clickable(onClick = onSwitchAccount, role = Role.Button).padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Icon(Icons.Rounded.AccountCircle, "切换 Codex 账号", Modifier.size(22.dp), tint = colors.textSecondary)
                        if (accountLabel.isNotBlank() && project == null && showAccountName) {
                            Text(accountLabel, Modifier.padding(start = 4.dp), color = colors.textSecondary, style = CodexTypography.captionMeta,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (inspector != null) {
                    IconButton(onClick = { actions.onInspector(inspector.id) }) {
                        Icon(Icons.Rounded.Code, "代码与 Git", Modifier.size(22.dp), tint = colors.textPrimary)
                    }
                }
            }
            if (!unpaired) IconButton(onClick = actions.onSearch) {
                Icon(Icons.Rounded.Search, "搜索会话", Modifier.size(22.dp), tint = colors.textPrimary)
            }
            if (!unpaired) FilledIconButton(onClick = actions.onNewThread, enabled = state.supportsAction("thread/start"), shape = RoundedCornerShape(13.dp)) {
                Icon(Icons.Rounded.Add, "新建会话", Modifier.size(22.dp))
            }
        }
    }
}

@Composable
private fun ProjectChip(label: String, all: Boolean, selected: Boolean, onClick: () -> Unit) {
    val colors = CodexTheme.colors
    val tint = if (selected) colors.surfaceBase else colors.textSecondary
    Box(Modifier.widthIn(max = 184.dp).heightIn(min = 48.dp).clip(CodexShapes.card)
        .selectable(selected, role = Role.RadioButton, onClick = onClick), contentAlignment = Alignment.Center) {
        Row(
            Modifier.background(if (selected) colors.textPrimary else colors.surfaceElevated, CodexShapes.pill)
                .padding(horizontal = 13.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            if (all) Icon(Icons.Rounded.FolderCopy, null, Modifier.size(15.dp), tint = tint)
            Text(label, style = CodexTypography.captionMeta, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun HomeFilters(state: HomeUiState, actions: HomeActions) {
    val resultCount = remember(state.threads, state.unreadResultIds, state.waiting) { state.threads.count(state::hasUnreadResult) }
    val runningCount = remember(state.threads, state.waiting) { state.threads.count(state::inProgress) }
    val colors = CodexTheme.colors
    Row(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 4.dp, vertical = 4.dp)) {
        for (filter in HomeFilter.entries) {
            val selected = filter == state.filter
            val tint = if (selected) colors.accentPrimary else colors.textSecondary
            val count = when (filter) {
                HomeFilter.UNREAD -> resultCount
                HomeFilter.RUNNING -> runningCount
                else -> 0
            }
            val label = if (count > 0) "${filter.label} $count" else filter.label
            Column(
                Modifier.weight(1f).clip(CodexShapes.card)
                    .selectable(selected, role = Role.Tab) { actions.onFilter(filter) }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Box(Modifier.size(52.dp, 30.dp), contentAlignment = Alignment.Center) {
                    Icon(filter.icon, null, Modifier.size(22.dp), tint = tint)
                    if (count > 0) Box(Modifier.align(Alignment.TopEnd).padding(end = 6.dp, top = 2.dp)
                        .size(7.dp).background(if (filter == HomeFilter.RUNNING && state.waiting.isNotEmpty())
                            colors.statusPending else colors.accentPrimary, CodexShapes.pill))
                }
                Text(label, color = tint, style = CodexTypography.captionMeta, maxLines = 2,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun PendingBanner(state: HomeUiState, actions: HomeActions, now: Long) {
    val colors = CodexTheme.colors
    val first = state.waiting.minByOrNull { it.request?.requestedAtMs?.takeIf { ms -> ms > 0 } ?: Long.MAX_VALUE } ?: return
    val since = first.request?.requestedAtMs?.takeIf { it > 0 && it <= now }?.let {
        val minutes = (now - it) / 60000
        if (minutes < 1) "刚刚" else if (minutes < 60) "已等 $minutes 分钟" else "已等 ${minutes / 60} 小时 ${minutes % 60} 分"
    }
    var expanded by remember(state.connection.profileId, state.synchronization.epoch) { mutableStateOf(false) }
    if (expanded) PendingInbox(state, actions, now) { expanded = false }
    val thread = (state.threads.asSequence() + state.archivedThreads.asSequence()).firstOrNull { it.id == first.threadId }
    val project = thread?.projectName.orEmpty()
    val name = thread?.title ?: "Codex 会话"
    val label = if (project.isNotEmpty()) "$project · $name" else name
    val multiple = state.waiting.size > 1
    val summary = if (multiple) state.waiting.waitingLabel() else first.label
    Surface(
        onClick = {
            if (multiple) expanded = true
            else if (first.request != null) actions.onPending(first.threadId, first.request.id)
            else actions.onThread(first.threadId)
        }, modifier = Modifier.fillMaxWidth(),
        shape = CodexShapes.field, color = colors.statusPendingBg,
    ) {
        Row(
            Modifier.padding(CodexSpacing.compact).heightIn(min = 36.dp),
            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.compact), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.HourglassTop, null, Modifier.size(22.dp), tint = colors.statusPending)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(listOfNotNull(summary, since).joinToString(" · "), color = colors.statusPending, style = CodexTypography.tabLabel)
                Text(if (multiple) "共 ${state.waiting.size} 项需要你处理" else label,
                    color = colors.textPrimary, style = CodexTypography.preview, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
            Icons.Rounded.Computer, "在手机上继续工作", "打开电脑上的 Codex 会话，跟进任务、\n查看代码变更，随时处理审批。", "连接电脑", actions.onPairing,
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
        Modifier.fillMaxWidth().padding(top = 32.dp, bottom = CodexSpacing.large),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact, Alignment.CenterVertically),
    ) {
        if (state.connection.state == RemoteLink.State.UNPAIRED) {
            DeviceLinkIllustration()
        } else Box(Modifier.size(56.dp).background(colors.accentSoftBg, CodexShapes.field), contentAlignment = Alignment.Center) {
            Icon(copy.icon, null, Modifier.size(27.dp), tint = colors.accentPrimary)
        }
        Text(copy.title, color = colors.textPrimary, style = CodexTypography.displayTitle, textAlign = TextAlign.Center)
        if (copy.detail.isNotEmpty()) Text(
            copy.detail, Modifier.widthIn(max = 268.dp), color = colors.textSecondary, style = CodexTypography.bodyDefault, textAlign = TextAlign.Center,
        )
        if (copy.action != null) Button(onClick = copy.action, modifier = Modifier.padding(top = 8.dp).widthIn(min = 184.dp).heightIn(min = 48.dp), shape = CodexShapes.field) { Text(copy.actionLabel) }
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
