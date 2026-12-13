package local.codex.remote.ui.pairing

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import local.codex.remote.ConnectionConfig
import local.codex.remote.ConnectionConfig.EndpointMode
import local.codex.remote.RemoteLink.State
import local.codex.remote.data.remote.ConnectionState
import local.codex.remote.data.remote.SynchronizationState
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

data class PairingValues @JvmOverloads constructor(
    val endpoint: String = "",
    val token: String = "",
    val key: String = "",
    val lanMode: Boolean = false,
    val fallback: String = "",
    val name: String = "",
    val id: String = "",
) {
    override fun toString(): String = "PairingValues"
}

data class DesktopProfileSummary(val id: String, val name: String)

data class PairingActions(
    val onBack: () -> Unit,
    val onScan: () -> Unit,
    val onPaste: () -> Unit,
    val onImport: () -> Unit,
    val onSave: (PairingValues) -> Unit,
    val onUnpair: () -> Unit,
    val onReconnect: () -> Unit,
    val onSelectProfile: (String) -> Unit = {},
    val onNewProfile: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingScreen(
    connection: ConnectionState,
    synchronization: SynchronizationState,
    initial: PairingValues,
    actions: PairingActions,
    modifier: Modifier = Modifier,
    error: String = "",
    backgroundConnection: Boolean = false,
    onBackgroundConnection: (Boolean) -> Unit = {},
    profiles: List<DesktopProfileSummary> = emptyList(),
    methods: Set<String> = emptySet(),
    compression: Boolean = false,
    privateNotifications: Boolean = true,
    onPrivateNotifications: (Boolean) -> Unit = {},
    approvalShortcuts: Boolean = false,
    onApprovalShortcuts: (Boolean) -> Unit = {},
) {
    val palette = CodexTheme.colors
    val focus = LocalFocusManager.current
    // Credentials remain in this screen's memory and out of Android's saved-state bundle.
    var endpoint by remember(initial) { mutableStateOf(initial.endpoint) }
    var token by remember(initial) { mutableStateOf(initial.token) }
    var key by remember(initial) { mutableStateOf(initial.key) }
    var name by remember(initial) { mutableStateOf(initial.name) }
    var fallback by remember(initial) { mutableStateOf(initial.fallback) }
    var expanded by remember { mutableStateOf(false) }
    var confirmingUnpair by remember { mutableStateOf(false) }
    var formError by remember(initial) { mutableStateOf("") }
    val keepLan = initial.lanMode && endpoint.trim() == initial.endpoint.trim()
    val mode = remember(endpoint, keepLan) {
        if (endpoint.isBlank()) null else runCatching { ConnectionConfig.inspectEndpoint(endpoint, keepLan) }.getOrNull()
    }
    val paired = initial.id.isNotBlank()
    val displayedError = formError.ifEmpty { error.ifEmpty { connection.detail.takeIf { connection.state == State.REJECTED }.orEmpty() } }

    BackHandler(onBack = actions.onBack)
    Scaffold(
        modifier = modifier.fillMaxSize().imePadding().testTag("pairing-screen"),
        containerColor = palette.bgCanvas,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TopAppBar(
                title = { Text("连接电脑", style = CodexTypography.screenTitle) },
                navigationIcon = {
                    IconButton(onClick = actions.onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = palette.bgCanvas, titleContentColor = palette.textPrimary),
            )
        },
        bottomBar = {
            if (expanded || paired) Surface(color = palette.surfaceBase) {
                Column(Modifier.navigationBarsPadding()) {
                    HorizontalDivider(thickness = CodexSpacing.hairline, color = palette.borderSubtle)
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal, vertical = CodexSpacing.small),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (expanded) Button(
                            onClick = {
                                val parsed = try { ConnectionConfig(endpoint, token, key, keepLan || fallback.isNotBlank(), fallback, name) }
                                catch (invalid: IllegalArgumentException) {
                                    formError = invalid.message ?: "请核对配对信息。"
                                    expanded = true
                                    return@Button
                                }
                                focus.clearFocus()
                                formError = ""
                                actions.onSave(PairingValues(parsed.endpoint(), token, key, parsed.isLanEndpoint,
                                    parsed.fallbackEndpoint(), parsed.name(), initial.id))
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pairing-save"),
                            shape = CodexShapes.pill,
                        ) { Text("保存并连接") }
                        if (paired) {
                            TextButton(onClick = { confirmingUnpair = true }) {
                                Text("移除当前电脑档案", color = palette.statusDanger)
                            }
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).verticalScroll(rememberScrollState())
                .padding(horizontal = CodexSpacing.pageHorizontal, vertical = CodexSpacing.small),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.pageHorizontal),
        ) {
            if (profiles.isNotEmpty()) {
                PairedComputers(profiles, connection.profileId, actions.onSelectProfile) {
                    actions.onNewProfile()
                    expanded = true
                }
            }
            if (paired) {
                ConnectionMap(connection, synchronization, actions.onReconnect)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    Text("添加一台电脑", style = CodexTypography.displayTitle, color = palette.textPrimary)
                    Text("在电脑上打开远程桥接的配对页，用手机扫描二维码。也可以导入配对文件或粘贴配对信息。",
                        style = CodexTypography.bodyDefault, color = palette.textSecondary)
                }
            }
            Button(
                onClick = actions.onScan,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("pairing-scan"),
                shape = CodexShapes.field,
            ) {
                Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(22.dp))
                Spacer(Modifier.size(CodexSpacing.small))
                Text("扫码配对", style = CodexTypography.screenTitle)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                ImportButton("从剪贴板导入", Icons.Rounded.ContentPaste, actions.onPaste, Modifier.weight(1f))
                ImportButton("选择配对文件", Icons.Rounded.UploadFile, actions.onImport, Modifier.weight(1f))
            }
            if (displayedError.isNotEmpty()) {
                Surface(color = palette.statusDangerBg, shape = CodexShapes.card, modifier = Modifier.fillMaxWidth()) {
                    Text(displayedError, Modifier.padding(CodexSpacing.compact).semantics { liveRegion = LiveRegionMode.Polite },
                        style = CodexTypography.bodyDefault, color = palette.diffDelText)
                }
            }
            Surface(color = palette.surfaceBase, shape = CodexShapes.field,
                border = BorderStroke(CodexSpacing.hairline, palette.borderSubtle)) {
                Column {
                    Surface(
                        onClick = { expanded = !expanded },
                        color = palette.surfaceBase,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("pairing-manual"),
                    ) {
                        Row(Modifier.padding(horizontal = CodexSpacing.pageHorizontal, vertical = CodexSpacing.compact),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text("手动配置", Modifier.weight(1f), style = CodexTypography.bodyDefault, color = palette.textPrimary)
                            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = if (expanded) "收起手动配置" else "展开手动配置", tint = palette.textSecondary)
                        }
                    }
                    AnimatedVisibility(expanded) {
                        Column(
                            Modifier.padding(start = CodexSpacing.pageHorizontal, end = CodexSpacing.pageHorizontal,
                                bottom = CodexSpacing.pageHorizontal),
                            verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
                        ) {
                            OutlinedTextField(name, { name = it.take(64) }, label = { Text("电脑名称") },
                                modifier = Modifier.fillMaxWidth(), singleLine = true)
                            OutlinedTextField(
                                value = endpoint,
                                onValueChange = { endpoint = it; formError = "" },
                                label = { Text("主中转地址") },
                                placeholder = { Text("wss://remote.example.com") },
                                modifier = Modifier.fillMaxWidth().testTag("pairing-address"),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                                shape = CodexShapes.field,
                                singleLine = true,
                            )
                            mode?.let {
                                val label = when (it) {
                                    EndpointMode.TLS -> "WSS · 端到端加密"
                                    EndpointMode.LAN -> "局域网 · 端到端加密"
                                    EndpointMode.PREVIEW -> "本机预览 · 端到端加密"
                                }
                                StatusBadge(label, palette.accentPrimary, palette.accentSoftBg)
                            }
                            OutlinedTextField(fallback, { fallback = it.take(512); formError = "" },
                                label = { Text("公网备用地址（可选）") }, placeholder = { Text("wss://remote.example.com") },
                                modifier = Modifier.fillMaxWidth(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                                singleLine = true)
                            SecretField("手机令牌", token) { token = it; formError = "" }
                            SecretField("端到端密钥", key) { key = it; formError = "" }
                        }
                    }
                }
            }
            Text("连接与通知", style = CodexTypography.tabLabel, color = palette.textSecondary)
            Surface(color = palette.surfaceBase, shape = CodexShapes.field) {
                Column {
                    ConnectionSetting("后台保持连接", backgroundConnection, onBackgroundConnection,
                        "桌面有运行中或待处理的任务时显示通知")
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), CodexSpacing.hairline, palette.borderSubtle)
                    ConnectionSetting("锁屏隐藏通知敏感内容", privateNotifications, onPrivateNotifications)
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp), CodexSpacing.hairline, palette.borderSubtle)
                    ConnectionSetting("通知栏审批快捷操作", approvalShortcuts, onApprovalShortcuts,
                        "可在通知栏拒绝请求或批准文件变更。执行命令和授予权限需打开详情。")
                }
            }
            ConnectionDiagnostics(connection, methods, compression)
        }
    }
    if (confirmingUnpair) {
        ModalBottomSheet(
            onDismissRequest = { confirmingUnpair = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = CodexShapes.sheet,
            containerColor = palette.surfaceBase,
            dragHandle = { BottomSheetDefaults.DragHandle(color = palette.borderStrong) },
        ) {
            Column(
                Modifier.fillMaxWidth().padding(start = CodexSpacing.comfortable, end = CodexSpacing.comfortable,
                    bottom = CodexSpacing.comfortable),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
            ) {
                Text("移除当前电脑档案？", style = CodexTypography.displayTitle)
                Text("此手机会移除当前档案。其余电脑可继续连接。", color = palette.textSecondary,
                    style = CodexTypography.bodyDefault)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { confirmingUnpair = false }) { Text("取消") }
                    Button(
                        onClick = { confirmingUnpair = false; actions.onUnpair() },
                        colors = ButtonDefaults.buttonColors(containerColor = palette.statusDangerBg, contentColor = palette.diffDelText),
                    ) { Text("解除配对") }
                }
            }
        }
    }
}

@Composable
private fun PairedComputers(
    profiles: List<DesktopProfileSummary>,
    activeId: String,
    onSelect: (String) -> Unit,
    onAdd: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        // Keep the add action reachable even when all 16 saved names are long.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("已配对电脑", Modifier.weight(1f), style = CodexTypography.sectionLabel, color = CodexTheme.colors.textSecondary)
            TextButton(onClick = onAdd) { Text("新增电脑") }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val maxChipWidth = minOf(maxWidth, 184.dp)
            val activeIndex = profiles.indexOfFirst { it.id == activeId }
            val list = rememberLazyListState()
            LaunchedEffect(activeId, activeIndex, maxWidth) {
                if (activeIndex < 0) return@LaunchedEffect
                val layout = list.layoutInfo
                val chip = layout.visibleItemsInfo.firstOrNull { it.index == activeIndex }
                if (chip == null || chip.offset < 0 || chip.offset + chip.size > layout.viewportEndOffset) {
                    list.scrollToItem(activeIndex)
                }
            }
            LazyRow(Modifier.fillMaxWidth(), state = list, horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                items(profiles, key = { it.id }) { profile ->
                    FilterChip(
                        selected = profile.id == activeId,
                        onClick = { onSelect(profile.id) },
                        modifier = Modifier.widthIn(max = maxChipWidth),
                        label = {
                            Text(profile.name.ifBlank { "电脑" }, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ConnectionSetting(label: String, checked: Boolean, onChange: (Boolean) -> Unit, detail: String = "") {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange)
        .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = CodexTypography.bodyDefault, color = CodexTheme.colors.textPrimary)
            if (detail.isNotBlank()) Text(detail, style = CodexTypography.captionMeta, color = CodexTheme.colors.textSecondary)
        }
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun ConnectionMap(connection: ConnectionState, synchronization: SynchronizationState, reconnect: () -> Unit) {
    val palette = CodexTheme.colors
    val joinedRelay = connection.state == State.ONLINE || connection.state == State.PEER_OFFLINE
    val desktopOnline = connection.state == State.ONLINE
    val paired = connection.endpoint != null
    val status = when (connection.state) {
        State.UNPAIRED -> "尚未配对"
        State.CONNECTING -> "正在连接"
        State.PEER_OFFLINE -> "等待电脑上线"
        State.ONLINE -> if (synchronization.ready) "电脑在线" else "正在同步"
        State.RETRYING -> "正在重连"
        State.NO_NETWORK -> "手机已断网"
        State.REJECTED -> "配对未通过"
    }
    val tint = when {
        synchronization.ready && desktopOnline -> palette.statusOnline
        connection.state == State.REJECTED -> palette.diffDelText
        connection.state == State.CONNECTING || connection.state == State.RETRYING -> palette.accentPrimary
        else -> palette.textSecondary
    }
    val relayLabel = when {
        connection.lanMode -> "局域网中转"
        connection.fallbackActive -> "公网备用"
        connection.routeEndpoint?.startsWith("wss:") == true -> "公网中转"
        else -> "中转服务器"
    }
    val relayStatus = when {
        joinedRelay -> "已连接"
        connection.state == State.CONNECTING || connection.state == State.RETRYING -> "连接中"
        connection.state == State.REJECTED -> "验证失败"
        else -> "未连接"
    }
    Surface(
        color = palette.surfaceBase, shape = CodexShapes.field,
        border = BorderStroke(CodexSpacing.hairline, palette.borderSubtle), modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(start = CodexSpacing.pageHorizontal, end = CodexSpacing.pageHorizontal,
                top = CodexSpacing.compact, bottom = CodexSpacing.pageHorizontal),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
        ) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(status, style = CodexTypography.screenTitle, color = tint,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    val guidance = when (connection.state) {
                        State.PEER_OFFLINE -> "请确认电脑已开机，且 Codex 远程桥接正在运行。"
                        State.REJECTED -> "请从电脑重新获取配对信息。"
                        State.RETRYING, State.NO_NETWORK -> "网络恢复后会自动重连。"
                        State.ONLINE -> if (synchronization.ready) relayLabel else "正在获取电脑的会话和待处理请求。"
                        else -> relayLabel
                    }
                    Text(guidance, color = palette.textSecondary, style = CodexTypography.captionMeta)
                }
                if (paired) IconButton(onClick = reconnect, enabled = connection.state != State.CONNECTING) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "重新连接", tint = palette.accentPrimary)
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                ConnectionNode(Modifier.weight(1f), Icons.Rounded.Smartphone, "手机", if (paired) "已配置" else "等待配对", paired)
                ConnectionLine(joinedRelay)
                ConnectionNode(Modifier.weight(1.15f), Icons.Rounded.Router, relayLabel, relayStatus, joinedRelay)
                ConnectionLine(desktopOnline)
                ConnectionNode(Modifier.weight(1f), Icons.Rounded.Computer, "Windows", if (desktopOnline) "已连接" else "未连接", desktopOnline)
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ConnectionDiagnostics(connection: ConnectionState, methods: Set<String>, compression: Boolean) {
    val palette = CodexTheme.colors
    val clipboard = LocalClipboardManager.current
    var expanded by rememberSaveable { mutableStateOf(false) }
    val features = buildList {
        if (compression) add("Gzip 压缩")
        if ("remote/attachment/chunk" in methods) add("分块上传")
        if ("remote/project/files" in methods) add("项目文件浏览")
        if ("remote/project/git/status" in methods) add("Git 状态")
    }
    val formatter = remember { DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()) }
    val mode = when {
        connection.fallbackActive -> "公网备用"
        connection.lanMode -> "局域网"
        connection.routeEndpoint?.startsWith("wss:") == true -> "公网"
        else -> "未协商"
    }
    val history = connection.transitions.map { change ->
        formatter.format(Instant.ofEpochMilli(change.timeMs)) + "  " + diagnosticState(change.state) +
            if (change.fallback) " · 公网备用" else ""
    }
    Surface(color = palette.surfaceBase, shape = CodexShapes.card, border = BorderStroke(CodexSpacing.hairline, palette.borderSubtle)) {
        Column(Modifier.fillMaxWidth().padding(CodexSpacing.compact)) {
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起连接诊断" else "连接诊断") }
            if (expanded) {
                Text(mode + (connection.rttMs?.let { " · ${it}ms" }.orEmpty()), style = CodexTypography.bodyDefault)
                Text(features.joinToString(" · ").ifBlank { "等待协议协商" }, color = palette.textSecondary, style = CodexTypography.captionMeta)
                history.forEach { Text(it, style = CodexTypography.captionMeta, color = palette.textSecondary) }
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(buildString {
                        appendLine("Codex 远程工作台连接诊断")
                        appendLine("活动链路 $mode")
                        appendLine("延迟 ${connection.rttMs?.let { "${it}ms" } ?: "未测量"}")
                        appendLine(features.joinToString(" · "))
                        history.forEach { appendLine(it) }
                    }))
                }) { Text("复制脱敏诊断") }
            }
        }
    }
}

private fun diagnosticState(state: State): String = when (state) {
    State.UNPAIRED -> "未配对"
    State.CONNECTING -> "连接中"
    State.PEER_OFFLINE -> "等待电脑"
    State.ONLINE -> "已连接"
    State.RETRYING -> "正在重连"
    State.NO_NETWORK -> "手机已断网"
    State.REJECTED -> "验证失败"
}

@Composable
private fun ConnectionLine(connected: Boolean) {
    val palette = CodexTheme.colors
    HorizontalDivider(Modifier.padding(top = 19.dp).size(width = 20.dp, height = 1.dp),
        thickness = 1.dp, color = if (connected) palette.statusOnline else palette.borderStrong)
}

@Composable
private fun ConnectionNode(modifier: Modifier, icon: ImageVector, label: String, state: String, active: Boolean) {
    val palette = CodexTheme.colors
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(40.dp).background(if (active) palette.accentSoftBg else palette.surfaceElevated, CodexShapes.card),
            contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp),
                tint = if (active) palette.accentPrimary else palette.textSecondary)
        }
        Text(label, color = palette.textPrimary, textAlign = TextAlign.Center, style = CodexTypography.sectionLabel)
        Text(state, color = palette.textSecondary, textAlign = TextAlign.Center, style = CodexTypography.captionMeta)
    }
}

@Composable
private fun StatusBadge(label: String, color: Color, background: Color) {
    Surface(color = background, contentColor = color, shape = CodexShapes.badge) {
        Text(label, Modifier.padding(horizontal = CodexSpacing.small, vertical = CodexSpacing.grid), style = CodexTypography.captionMeta)
    }
}

@Composable
private fun ImportButton(label: String, icon: ImageVector, click: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(onClick = click, shape = CodexShapes.field,
        modifier = modifier.heightIn(min = 52.dp),
        contentPadding = PaddingValues(horizontal = CodexSpacing.small, vertical = CodexSpacing.small),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.size(CodexSpacing.small))
        Text(label, textAlign = TextAlign.Center)
    }
}

@Composable
private fun SecretField(label: String, value: String, onChange: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        shape = CodexShapes.field,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = if (visible) "隐藏$label" else "显示$label")
            }
        },
    )
}
