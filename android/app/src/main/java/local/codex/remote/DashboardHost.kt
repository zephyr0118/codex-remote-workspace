package local.codex.remote

import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.CreationExtras
import kotlinx.coroutines.flow.MutableStateFlow
import local.codex.remote.data.local.PreferencesStore
import local.codex.remote.data.local.ThemeMode
import local.codex.remote.data.model.HomeDestination
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.data.remote.RemoteRepository
import local.codex.remote.ui.home.HomeActions
import local.codex.remote.ui.home.HomeScreen
import local.codex.remote.ui.home.HomeViewModel
import local.codex.remote.ui.home.ProjectSelectionSheet
import local.codex.remote.ui.home.WorkspaceFolderSheet
import local.codex.remote.ui.home.WorkspaceNavigationDrawer
import local.codex.remote.ui.pairing.PairingActions
import local.codex.remote.ui.pairing.PairingScreen
import local.codex.remote.ui.pairing.PairingValues
import local.codex.remote.ui.search.GlobalSearchActions
import local.codex.remote.ui.search.GlobalSearchScreen
import local.codex.remote.ui.search.GlobalSearchViewModel
import local.codex.remote.ui.search.SearchFilter
import local.codex.remote.ui.theme.CodexRemoteTheme
import local.codex.remote.ui.theme.LocalCodexColors

internal class DashboardHost(
    private val activity: MainActivity,
    private val repository: RemoteRepository,
    private val chatView: FrameLayout,
    restored: Bundle?,
) {
    private val home = ViewModelProvider(activity, HomeViewModel.factory(repository))[HomeViewModel::class.java]
    private val search = ViewModelProvider(activity, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T =
            GlobalSearchViewModel(repository) as T
    })[GlobalSearchViewModel::class.java]
    private val preferences = PreferencesStore.get(activity)
    private val chatVisible = MutableStateFlow(false)
    private val sheet = MutableStateFlow<Sheet?>(null)
    private val pairing = MutableStateFlow(PairingValues())
    private val pairingError = MutableStateFlow("")

    val view = ComposeView(activity).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { DashboardContent() }
    }

    init {
        val project = restored?.getString("selected-project").orEmpty()
        val filter = HomeFilter.entries.firstOrNull { it.name == restored?.getString("home-filter") }
            ?: when (restored?.getInt("home-view")) {
                2 -> HomeFilter.DESKTOP
                3 -> HomeFilter.ARCHIVED
                else -> HomeFilter.ALL
            }
        if (restored != null) {
            if (project.isNotEmpty()) home.selectProject(project) else home.selectFilter(filter)
        }
    }

    private sealed interface Sheet {
        data object ChooseProject : Sheet
        data class ChooseFolder(val canPickOnPhone: Boolean, val canPickOnDesktop: Boolean) : Sheet
        data class ManageProject(val id: String) : Sheet
    }

    fun save(state: Bundle) {
        state.putString("home-filter", home.uiState.value.filter.name)
        state.putString("selected-project", home.uiState.value.selectedProject)
    }

    fun showHome() {
        chatVisible.value = false
        home.navigate(HomeDestination.HOME)
        home.editQuery("")
    }

    fun resetPairingContext() {
        chatVisible.value = false
        sheet.value = null
        home.editQuery("")
        home.selectFilter(HomeFilter.ALL)
        search.changeQuery("")
        search.changeFilter(SearchFilter.ALL)
    }

    fun showChat() {
        chatVisible.value = true
        home.navigate(HomeDestination.HOME)
        home.editQuery("")
    }

    fun selectProject(id: String) = home.selectProject(id)
    fun activeProject(): String = home.uiState.value.selectedProject
    fun openDrawer() = setDrawer(true)

    private fun setDrawer(open: Boolean) {
        if (open) activity.dismissKeyboard()
        if (!open) home.editQuery("")
        home.showDrawer(open)
    }

    fun showPairing() {
        activity.dashboardDestinationChanged()
        pairing.value = activity.savedPairing().toValues()
        pairingError.value = ""
        home.editQuery("")
        home.navigate(HomeDestination.PAIRING)
    }

    fun updatePairing(config: ConnectionConfig?) {
        if (home.uiState.value.destination == HomeDestination.PAIRING) pairing.value = config.toValues()
        pairingError.value = ""
    }

    private fun leavePairing() {
        pairing.value = PairingValues()
        pairingError.value = ""
        home.navigate(HomeDestination.HOME)
    }

    fun showProjectSelection() { sheet.value = Sheet.ChooseProject }

    fun showFolderSelection(canPickOnPhone: Boolean, canPickOnDesktop: Boolean) {
        sheet.value = Sheet.ChooseFolder(canPickOnPhone, canPickOnDesktop)
    }

    private fun openSearch() {
        activity.dashboardDestinationChanged()
        home.editQuery("")
        home.navigate(HomeDestination.SEARCH)
        search.searchNow()
    }

    private fun showThread(id: String, pending: Boolean = false) {
        val state = home.uiState.value
        val thread = (state.threads + state.archivedThreads).firstOrNull { it.id == id }
        val seed = thread?.threadRecord() ?: Json.of("id", id)
        activity.openDashboardThread(seed, thread?.archived == true, pending)
    }

    private fun cycleTheme() = preferences.setThemeMode(
        when (preferences.themeMode.value) {
            ThemeMode.SYSTEM -> ThemeMode.DARK
            ThemeMode.DARK -> ThemeMode.LIGHT
            ThemeMode.LIGHT -> ThemeMode.SYSTEM
        },
    )

    private val homeActions = HomeActions(
        onDrawerChange = ::setDrawer,
        onCycleTheme = ::cycleTheme,
        onPairing = ::showPairing,
        onReconnect = activity::refreshConnection,
        onSearch = ::openSearch,
        onNewThread = {
            setDrawer(false)
            activity.createThread()
        },
        onNewProject = {
            setDrawer(false)
            activity.createProject()
        },
        onFilter = {
            home.editQuery("")
            home.selectFilter(it)
            activity.backToHome(false)
        },
        onProject = { activity.showProject(it) },
        onRefresh = {
            if (home.uiState.value.filter == HomeFilter.ARCHIVED) home.loadArchive()
            else activity.refreshDashboard()
        },
        onThread = { showThread(it) },
        onPin = { id, pinned -> home.setThreadPinned(id, pinned) },
        onArchive = { id, archived -> home.setThreadArchived(id, archived) },
        onPending = { showThread(it, pending = true) },
        onLoadOlderArchive = { home.loadArchive(earlier = true) },
        onDrawerQuery = home::editQuery,
        onManageProject = {
            setDrawer(false)
            sheet.value = Sheet.ManageProject(it)
        },
    )

    private val pairingActions = PairingActions(
        onBack = ::leavePairing,
        onScan = activity::scanPairing,
        onPaste = {
            activity.pastePairing()?.let {
                updatePairing(it)
                activity.toast("已读取配对信息，点按保存并连接。")
            }
        },
        onImport = activity::pickPairing,
        onSave = { pairingError.value = activity.savePairing(it.endpoint, it.token, it.key, it.lanMode) },
        onUnpair = activity::clearPairing,
        onReconnect = activity::refreshConnection,
    )

    private val searchActions = GlobalSearchActions(
        onQueryChange = search::changeQuery,
        onFilterChange = search::changeFilter,
        onSearch = search::searchNow,
        onLoadMore = search::loadMore,
        onRetry = search::retry,
        onBack = { home.navigate(HomeDestination.HOME) },
        onOpen = { result ->
            activity.openDashboardThread(result.threadRecord(), result.archived, false)
        },
    )

    @Composable
    private fun DashboardContent() {
        val mode by preferences.themeMode.collectAsStateWithLifecycle()
        val state by home.uiState.collectAsStateWithLifecycle()
        val showChat by chatVisible.collectAsStateWithLifecycle()
        val modal by sheet.collectAsStateWithLifecycle()
        val dark = when (mode) {
            ThemeMode.SYSTEM -> isSystemInDarkTheme()
            ThemeMode.DARK -> true
            ThemeMode.LIGHT -> false
        }
        val homeState = rememberSaveableStateHolder()
        LaunchedEffect(state.filter, state.synchronization.ready, state.methods) {
            if (state.filter == HomeFilter.ARCHIVED && state.synchronization.ready &&
                "thread/list" in state.methods && state.archivedThreads.isEmpty()) home.loadArchive()
        }
        val backToHome = !showChat && (state.filter != HomeFilter.ALL || state.selectedProject.isNotEmpty())
        BackHandler(modal != null || state.drawerOpen || state.destination != HomeDestination.HOME || showChat || backToHome) {
            when {
                modal != null -> sheet.value = null
                state.drawerOpen -> setDrawer(false)
                state.destination == HomeDestination.PAIRING -> leavePairing()
                state.destination == HomeDestination.SEARCH -> home.navigate(HomeDestination.HOME)
                showChat -> activity.backFromChat()
                else -> home.selectFilter(HomeFilter.ALL)
            }
        }
        CodexRemoteTheme(darkTheme = dark) {
            Box(Modifier.fillMaxSize().background(LocalCodexColors.current.bgCanvas)) {
                when (state.destination) {
                    HomeDestination.PAIRING -> {
                        val fields by pairing.collectAsStateWithLifecycle()
                        val error by pairingError.collectAsStateWithLifecycle()
                        PairingScreen(state.connection, state.synchronization, fields, pairingActions, error = error)
                    }
                    HomeDestination.SEARCH -> {
                        val results by search.uiState.collectAsStateWithLifecycle()
                        val names = remember(state.projects) { state.projects.associate { it.id to it.title } }
                        val titles = remember(state.threads, state.archivedThreads) {
                            (state.threads + state.archivedThreads).associate { it.id to it.title }
                        }
                        val visibleResults = remember(results, titles) {
                            results.copy(matches = results.matches.map { match ->
                                titles[match.id]?.let { match.copy(title = it) } ?: match
                            })
                        }
                        GlobalSearchScreen(visibleResults, names, searchActions)
                    }
                    HomeDestination.HOME -> WorkspaceNavigationDrawer(state, mode, homeActions) {
                        if (showChat) {
                            AndroidView(
                                factory = { context ->
                                    (chatView.parent as? ViewGroup)?.removeView(chatView)
                                    FrameLayout(context).apply { addView(chatView, FrameLayout.LayoutParams(-1, -1)) }
                                },
                                modifier = Modifier.fillMaxSize(),
                                onRelease = { it.removeView(chatView) },
                                update = {},
                            )
                        } else homeState.SaveableStateProvider("home") { HomeScreen(state, homeActions) }
                    }
                }
                when (val current = modal) {
                    Sheet.ChooseProject -> ProjectSelectionSheet(
                        projects = state.projects,
                        onChoose = { id -> sheet.value = null; activity.startThread(id) },
                        onCreate = { activity.createProject() },
                        onDismiss = { sheet.value = null },
                    )
                    is Sheet.ChooseFolder -> WorkspaceFolderSheet(
                        repository = repository,
                        onCreated = activity::acceptDashboardProject,
                        onDismiss = { sheet.value = null },
                        onDesktopFallback = if (current.canPickOnDesktop) activity::createProjectOnDesktop else null,
                        desktopOnly = !current.canPickOnPhone,
                    )
                    is Sheet.ManageProject -> ManageProject(current.id)
                    null -> Unit
                }
            }
        }
    }

    @Composable
    private fun ManageProject(id: String) {
        val details = remember(id) { activity.dashboardProject(id) }
        val title = Json.string(details, "name")
        val path = Json.string(details, "path")
        val canRename = activity.ready() && activity.supports("project/update")
        var name by remember(id) { mutableStateOf(title) }
        AlertDialog(
            onDismissRequest = { sheet.value = null },
            title = { Text(if (canRename) "重命名项目" else title) },
            text = {
                if (canRename) {
                    OutlinedTextField(name, { name = it.take(120) }, label = { Text("项目名称") },
                        supportingText = if (path.isEmpty()) null else ({ Text(path) }), singleLine = true)
                } else if (path.isNotEmpty()) Text(path)
            },
            confirmButton = {
                if (canRename) TextButton(
                    enabled = name.isNotBlank() && name.trim() != title,
                    onClick = { sheet.value = null; activity.renameProject(id, name.trim()) },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { sheet.value = null }) { Text("关闭") } },
        )
    }
}

private fun ConnectionConfig?.toValues() = if (this == null) PairingValues()
else PairingValues(endpoint, token, encodedKey(), isLanEndpoint)

private fun ThreadUiState.threadRecord() =
    Json.of("id", id, "name", title, "projectId", projectId, "cwd", workingDirectory, "updatedAt", updatedAt)
