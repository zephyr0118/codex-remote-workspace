package local.codex.remote.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Create
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import local.codex.remote.R
import local.codex.remote.RemoteLink
import local.codex.remote.data.local.ThemeMode
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.ProjectUiState
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.pairing.DesktopProfileSummary
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

@Composable
fun WorkspaceNavigationDrawer(
    state: HomeUiState,
    themeMode: ThemeMode,
    actions: HomeActions,
    profiles: List<DesktopProfileSummary> = emptyList(),
    onProfile: (String) -> Unit = {},
    content: @Composable () -> Unit,
) {
    val drawer = rememberDrawerState(if (state.drawerOpen) DrawerValue.Open else DrawerValue.Closed)
    val desiredOpen by rememberUpdatedState(state.drawerOpen)
    val onDrawerChange by rememberUpdatedState(actions.onDrawerChange)
    val haptics = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    LaunchedEffect(state.drawerOpen) {
        val target = if (state.drawerOpen) DrawerValue.Open else DrawerValue.Closed
        if (drawer.targetValue != target) {
            if (state.drawerOpen) drawer.open() else drawer.close()
        }
    }
    LaunchedEffect(drawer) {
        snapshotFlow { drawer.currentValue }.drop(1).collect { settled ->
            val open = settled == DrawerValue.Open
            if (!open) focusManager.clearFocus()
            haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
            if (open != desiredOpen) onDrawerChange(open)
        }
    }
    BackHandler(enabled = state.drawerOpen || drawer.targetValue == DrawerValue.Open) {
        actions.onDrawerChange(false)
    }
    val colors = CodexTheme.colors
    ModalNavigationDrawer(
        drawerState = drawer,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier.widthIn(max = 392.dp).fillMaxWidth(.86f),
                drawerShape = RoundedCornerShape(topEnd = 24.dp, bottomEnd = 24.dp),
                drawerContainerColor = colors.surfaceBase,
                drawerContentColor = colors.textPrimary,
                windowInsets = WindowInsets(0, 0, 0, 0),
            ) {
                BoxWithConstraints(
                    Modifier.fillMaxHeight().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()
                        .padding(horizontal = CodexSpacing.pageHorizontal),
                ) {
                    val scrollTools = scrollDrawerTools(maxHeight.value, LocalDensity.current.fontScale)
                    DrawerContent(state, themeMode, actions, profiles, onProfile, scrollTools)
                }
            }
        },
        content = content,
    )
}

@Composable
private fun DrawerContent(
    state: HomeUiState, themeMode: ThemeMode, actions: HomeActions,
    profiles: List<DesktopProfileSummary>, onProfile: (String) -> Unit, scrollTools: Boolean,
) {
    val focus = LocalFocusManager.current
    val colors = CodexTheme.colors
    val search = state.query.trim()
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val projects = remember(state.projects, search) {
        state.projects.filter { it.matches(search) }
    }
    var showAllMatches by remember(search) { mutableStateOf(false) }
    val matchingThreads = remember(state.threads, search) {
        if (search.isEmpty()) emptyList() else state.threads.filter {
            it.title.contains(search, ignoreCase = true) || it.projectName.contains(search, ignoreCase = true) ||
                it.workingDirectory.contains(search, ignoreCase = true)
        }
    }
    fun navigate(action: () -> Unit) {
        focus.clearFocus()
        actions.onDrawerChange(false)
        action()
    }

    val needsComputer = state.connection.state == RemoteLink.State.UNPAIRED && profiles.isEmpty()
    // A keyboard transition or an off-screen lazy item must not cancel a manual update check.
    val drawerContext = LocalContext.current
    val drawerScope = rememberCoroutineScope()
    var checkingUpdate by remember { mutableStateOf(false) }
    var updateMessage by remember { mutableStateOf("") }
    var manualUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
    manualUpdate?.let { info ->
        AppUpdateSheet(info = info, onDismiss = { manualUpdate = null })
    }
    val tools: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
            if (profiles.isNotEmpty()) {
                var chooser by remember { mutableStateOf(false) }
                val current = profiles.firstOrNull { it.id == state.connection.profileId }
                Box(Modifier.fillMaxWidth()) {
                    TextButton(onClick = { chooser = true }) {
                        Text(current?.name ?: "切换电脑", Modifier.weight(1f, fill = false),
                            maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        Icon(Icons.Rounded.Computer, "切换电脑", Modifier.padding(start = CodexSpacing.small).size(17.dp))
                    }
                    DropdownMenu(chooser, { chooser = false }) {
                        profiles.forEach { profile ->
                            DropdownMenuItem(text = { Text(profile.name) }, onClick = {
                                chooser = false
                                navigate { onProfile(profile.id) }
                            })
                        }
                        DropdownMenuItem(text = { Text("管理电脑档案") }, onClick = { chooser = false; navigate(actions.onPairing) })
                    }
                }
            }
            DrawerNavRow(
                label = if (checkingUpdate) "正在检查更新…" else if (updateMessage.isNotEmpty()) updateMessage else "检查更新（v${local.codex.remote.BuildConfig.VERSION_NAME}）",
                icon = Icons.Rounded.SystemUpdate,
                selected = false,
                maxLines = if (updateMessage.isEmpty()) 1 else 3,
            ) {
                if (checkingUpdate) return@DrawerNavRow
                checkingUpdate = true
                updateMessage = ""
                drawerScope.launch {
                    try {
                        when (val outcome = checkLatestRelease(drawerContext, state.connection.endpoint, force = true)) {
                            is UpdateCheckOutcome.Available -> {
                                manualUpdate = outcome.info
                                updateMessage = "发现新版本 ${outcome.info.version}"
                            }
                            is UpdateCheckOutcome.UpToDate -> updateMessage = "已是最新版本 v${outcome.currentVersion}"
                            is UpdateCheckOutcome.Failed -> updateMessage = outcome.message
                        }
                    } finally {
                        checkingUpdate = false
                    }
                }
            }
            DrawerNavRow("导出脱敏诊断", Icons.Rounded.BugReport, selected = false) {
                actions.onDrawerChange(false)
                shareDiagnosticsReport(drawerContext, state)
            }
            Spacer(Modifier.height(CodexSpacing.grid))
            if (!needsComputer) {
                DrawerConnectionCard(state, actions) { navigate(actions.onPairing) }
            }
            Spacer(Modifier.height(CodexSpacing.small))
        }
    }
    Column(Modifier.fillMaxHeight()) {
        DrawerHeading(themeMode, actions)
        if (needsComputer) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = CodexSpacing.pageHorizontal),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                Text("连接后即可查看电脑上的项目和会话。", style = CodexTypography.bodyDefault,
                    color = colors.textSecondary)
                Button(onClick = { navigate(actions.onPairing) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = CodexShapes.field) {
                    Icon(Icons.Rounded.Computer, null, Modifier.size(19.dp))
                    Spacer(Modifier.width(CodexSpacing.small))
                    Text("连接电脑")
                }
                if (!typing && scrollTools) tools()
            }
        } else {
            OutlinedTextField(
                value = state.query,
                onValueChange = actions.onDrawerQuery,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("查找项目或会话", color = colors.textSecondary, style = CodexTypography.bodyDefault) },
                leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(20.dp), tint = colors.textSecondary) },
                trailingIcon = if (state.query.isEmpty()) null else {
                    { IconButton(onClick = { actions.onDrawerQuery("") }) { Icon(Icons.Rounded.Close, "清除搜索", Modifier.size(20.dp)) } }
                },
                singleLine = true,
                shape = CodexShapes.field,
                textStyle = CodexTypography.bodyDefault,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    focus.clearFocus()
                    showAllMatches = true
                }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.accentPrimary, unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = colors.surfaceElevated, unfocusedContainerColor = colors.surfaceElevated,
                ),
            )
            Spacer(Modifier.height(CodexSpacing.small))
            if (!typing && state.supportsAction("thread/start")) Button(
                onClick = { navigate(actions.onNewThread) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = CodexShapes.field,
            ) {
                Icon(Icons.Rounded.Create, null, Modifier.size(19.dp))
                Spacer(Modifier.width(CodexSpacing.small))
                Text("新建会话")
            }
            val results = key(search) { rememberLazyListState() }
            LazyColumn(
                modifier = Modifier.weight(1f),
                state = results,
                contentPadding = PaddingValues(vertical = CodexSpacing.small),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
            ) {
                if (search.isNotEmpty()) {
                    val matches = if (showAllMatches) matchingThreads else matchingThreads.take(8)
                    items(matches, key = { "matching:" + it.id }) { thread ->
                        DrawerNavRow(compactPreview(thread.title, search), Icons.Rounded.ChatBubbleOutline, selected = false) {
                            navigate { actions.onThread(thread.id) }
                        }
                    }
                    if (matches.size < matchingThreads.size) item("more-matches") {
                        TextButton(onClick = { showAllMatches = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("查看全部 ${matchingThreads.size} 条匹配会话")
                        }
                    }
                }
                if (!typing && scrollTools) item("drawer-tools") { tools() }
                item("projects") {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("电脑项目", Modifier.weight(1f).semantics { heading() }, style = CodexTypography.sectionLabel, color = colors.textSecondary)
                        TextButton(onClick = { navigate(actions.onNewProject) }, enabled = state.canCreateProject()) {
                            Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(CodexSpacing.grid))
                            Text("新增项目", style = CodexTypography.captionMeta)
                        }
                    }
                }
                items(projects, key = { "project:" + it.id }) { project ->
                    DrawerProjectRow(
                        project = project,
                        path = if (search.isEmpty()) null else project.matchingRoot(search),
                        selected = project.id == state.selectedProject,
                        onOpen = { navigate { actions.onProject(project.id) } },
                        onManage = { navigate { actions.onManageProject(project.id) } },
                    )
                }
                if (search.isEmpty()) {
                    item("nav-divider") {
                        HorizontalDivider(Modifier.padding(vertical = 6.dp), CodexSpacing.hairline, colors.borderSubtle)
                    }
                    items(HomeFilter.entries, key = { it.name }) { filter ->
                        DrawerNavRow(
                            label = if (filter == HomeFilter.ALL) "最近会话" else filter.label,
                            icon = filter.icon,
                            selected = filter == state.filter && state.selectedProject.isEmpty(),
                            onClick = { navigate { actions.onFilter(filter) } },
                        )
                    }
                }
                if (search.isNotEmpty() && projects.isEmpty() && matchingThreads.isEmpty()) {
                    item("no-matches") {
                        Text("没有匹配的项目或会话", Modifier.padding(CodexSpacing.small),
                            color = colors.textSecondary, style = CodexTypography.bodyDefault)
                    }
                }
            }
        }
        if (!typing && !scrollTools) tools()
    }
}

@Composable
private fun DrawerHeading(themeMode: ThemeMode, actions: HomeActions) {
    val colors = CodexTheme.colors
    val haptics = LocalHapticFeedback.current
    val (icon, label) = when (themeMode) {
        ThemeMode.SYSTEM -> Icons.Rounded.BrightnessAuto to "跟随系统"
        ThemeMode.DARK, ThemeMode.OLED -> Icons.Rounded.DarkMode to themeMode.label
        ThemeMode.LIGHT -> Icons.Rounded.LightMode to "浅色"
    }
    Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).background(colors.accentSoftBg, CodexShapes.card), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.workspace_icon_foreground), null, Modifier.size(42.dp), tint = Color.Unspecified)
        }
        Spacer(Modifier.width(CodexSpacing.small))
        Text("远程工作台", Modifier.weight(1f).semantics { heading() },
            color = colors.textPrimary, style = CodexTypography.screenTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            actions.onAppearance()
        }) {
            Icon(icon, "外观设置，当前主题 $label", Modifier.size(21.dp), tint = colors.accentPrimary)
        }
        IconButton(onClick = { actions.onDrawerChange(false) }) {
            Icon(Icons.Rounded.Close, "关闭导航", Modifier.size(20.dp), tint = colors.textSecondary)
        }
    }
}

@Composable
private fun DrawerNavRow(label: String, icon: ImageVector, selected: Boolean, maxLines: Int = 1, onClick: () -> Unit) {
    val colors = CodexTheme.colors
    Surface(
        onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = CodexShapes.card,
        color = if (selected) colors.accentSoftBg else colors.surfaceBase,
        contentColor = if (selected) colors.accentPrimary else colors.textPrimary,
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(horizontal = CodexSpacing.compact),
            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, Modifier.size(20.dp))
            Text(label, style = CodexTypography.bodyDefault, maxLines = maxLines, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun DrawerProjectRow(project: ProjectUiState, path: String?, selected: Boolean, onOpen: () -> Unit, onManage: () -> Unit) {
    val colors = CodexTheme.colors
    Surface(
        onClick = onOpen, modifier = Modifier.fillMaxWidth(), shape = CodexShapes.card,
        color = if (selected) colors.accentSoftBg else colors.surfaceBase,
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(start = CodexSpacing.compact),
            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Folder, null, Modifier.size(20.dp), tint = if (selected) colors.accentPrimary else colors.textSecondary)
            Column(Modifier.weight(1f).padding(vertical = CodexSpacing.grid)) {
                Text(project.title, color = colors.textPrimary, style = CodexTypography.bodyDefault,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (path != null) {
                    Text(path, color = colors.textSecondary, style = CodexTypography.captionMeta,
                        maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                }
            }
            val count = project.threadCount
            Text(
                count.toString(),
                Modifier.background(colors.surfaceElevated, CodexShapes.pill).padding(horizontal = 7.dp, vertical = 1.dp)
                    .clearAndSetSemantics { contentDescription = "$count 条会话" },
                color = colors.textSecondary, style = CodexTypography.captionMeta, maxLines = 1,
            )
            IconButton(onClick = onManage, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Rounded.MoreHoriz, "管理项目 " + project.title, Modifier.size(20.dp), tint = colors.textSecondary)
            }
        }
    }
}

@Composable
private fun DrawerConnectionCard(state: HomeUiState, actions: HomeActions, onSettings: () -> Unit) {
    val colors = CodexTheme.colors
    val badge = connectionBadge(state)
    val ready = state.synchronization.ready
    Surface(
        onClick = onSettings, modifier = Modifier.fillMaxWidth(), shape = CodexShapes.field, color = colors.surfaceElevated,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
    ) {
        Row(Modifier.padding(start = CodexSpacing.compact), verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier.weight(1f).padding(vertical = CodexSpacing.small),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid), verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(badge.color, badge.pulsating)
                    Text(badge.label, color = colors.textPrimary, style = CodexTypography.bodyDefault,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(state.connection.endpoint.relayAddressLabel(), color = colors.textSecondary,
                    style = CodexTypography.captionMeta, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (state.connection.endpoint != null) {
                IconButton(onClick = if (ready) actions.onRefresh else actions.onReconnect) {
                    Icon(Icons.Rounded.Refresh, if (ready) "刷新桌面目录" else "重新连接", Modifier.size(20.dp), tint = colors.textSecondary)
                }
            }
            IconButton(onClick = onSettings) {
                Icon(Icons.Rounded.Settings, "连接设置", Modifier.size(20.dp), tint = colors.textSecondary)
            }
        }
    }
}
