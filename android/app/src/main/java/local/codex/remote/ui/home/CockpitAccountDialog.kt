package local.codex.remote.ui.home

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.util.Date
import kotlinx.coroutines.delay
import local.codex.remote.AccountSwitchUiState
import local.codex.remote.DesktopAccount
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

internal fun switchExplanation(code: String): String = when (code) {
    "WORKER_OFFLINE" -> "电脑端切换服务离线。请稍候，若仍未恢复，请检查电脑端组件。"
    "WORKER_STARTING" -> "电脑端切换服务正在启动。"
    "COCKPIT_UNAVAILABLE" -> "无法连接 Cockpit，请检查电脑上的 Cockpit Tools 和自动化设置。"
    "CLI_MISSING" -> "电脑无法启动 Cockpit 命令行，请检查安装。"
    "WORKER_VERSION", "COCKPIT_VERSION" -> "切换组件版本不兼容，请更新电脑端。"
    "QUEUE_ERROR" -> "电脑无法读取切换状态，请在电脑上核对。"
    "QUEUE_UNCERTAIN" -> "上次切换结果未确认，请先在电脑核对当前账号。"
    "QUEUE_BUSY" -> "电脑上有切换请求等待核对。"
    "IDENTITY_UNVERIFIED" -> "电脑尚未确认当前 Codex 身份，已暂停切换。"
    "AMBIGUOUS" -> "匹配到多个工作区，请在电脑上核对"
    "UNSUPPORTED_ID" -> "账号标识不支持远程切换"
    "MISSING_EMAIL" -> "缺少可核对的邮箱信息"
    "NO_SESSION" -> "电脑未提供可切换的登录会话"
    else -> "电脑未提供具体原因，请刷新或更新桌面桥接"
}

@Composable
internal fun CockpitAccountDialog(
    desktop: String,
    state: AccountSwitchUiState,
    online: Boolean,
    hasUnsentAttachments: Boolean,
    onSwitch: (DesktopAccount, String?) -> Unit,
    onRefresh: () -> Unit,
    onCheck: () -> Unit,
    onEndReview: () -> Unit,
    onDismiss: () -> Unit,
) {
    var target by remember(state.profile, state.catalog?.currentId, state.pending, online) { mutableStateOf<DesktopAccount?>(null) }
    var endReview by remember(state.profile) { mutableStateOf(false) }
    val colors = CodexTheme.colors
    val catalog = state.catalog
    val current = catalog?.currentId
    val service = catalog?.service.orEmpty()
    val refreshed by rememberUpdatedState(onRefresh)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val retry = online && state.pending == null && target == null && catalog?.retryable == true && state.refreshError.isEmpty()
    LaunchedEffect(state.profile, retry, lifecycle) {
        if (retry) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            for (wait in listOf(3500L, 6000L, 10000L, 15000L)) {
                delay(wait)
                refreshed()
            }
        }
    }
    val allowed = online && catalog?.approvals == 0 && state.readyToSwitch && !hasUnsentAttachments && state.pending == null &&
        !state.loading && state.refreshError.isEmpty()
    LaunchedEffect(current, state.pending, online, state.refreshError, catalog) {
        if (target != null && (!allowed || catalog?.accounts?.none { it == target && it.available } != false)) target = null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceBase,
        title = { Text("切换 Codex 账号", style = CodexTypography.displayTitle) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                Text("电脑 · $desktop", style = CodexTypography.preview, color = colors.textSecondary)
                if (state.pending == null && online) {
                    val notice = when {
                        state.refreshError.isNotEmpty() -> state.refreshError
                        catalog != null && catalog.approvals > 0 -> "电脑有待审批或待输入的请求，请处理后刷新。"
                        service.isNotEmpty() -> switchExplanation(service)
                        else -> ""
                    }
                    if (notice.isNotEmpty()) Surface(color = colors.statusPendingBg, shape = CodexShapes.card) {
                        Text(notice, Modifier.fillMaxWidth().padding(12.dp), color = colors.textPrimary,
                            style = CodexTypography.preview)
                    }
                }
                if (hasUnsentAttachments) Text("请先处理当前会话的发送或附件任务。")
                if (state.message.isNotEmpty()) Text(state.message)
                if (state.loading || state.checking) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.pending != null) {
                    if (!state.checking && online) TextButton(onClick = onCheck) { Text("核对切换结果") }
                    if (state.canEndReview && online) TextButton(onClick = { endReview = true }) { Text("结束本次核对") }
                } else {
                    if (!online) Text("等待这台电脑上线。")
                    else if (!state.loading && catalog != null && catalog.accounts.isEmpty() && service.isEmpty()) {
                        Text("这台电脑暂无可用账号。")
                    }
                    LazyColumn(Modifier.heightIn(max = 384.dp)) {
                        val rows = catalog?.accounts.orEmpty().sortedByDescending { it.id == current }
                        items(rows, key = { it.id }) { account ->
                            val active = account.id == current
                            val enabled = allowed && account.available && !active
                            ListItem(
                                colors = ListItemDefaults.colors(containerColor = colors.surfaceBase),
                                modifier = Modifier.clickable(enabled = enabled) { target = account },
                                headlineContent = { Text(account.label, style = CodexTypography.listTitle) },
                                supportingContent = {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        if (account.workspace.isNotEmpty()) Text(account.workspace)
                                        if (!account.available && !active && online && state.refreshError.isEmpty()) {
                                            val reason = if (service.isNotEmpty() && account.reason == service)
                                                "暂不可切换" else switchExplanation(account.reason)
                                            Text(reason, color = colors.statusPending)
                                        }
                                        AccountQuota(account)
                                    }
                                },
                                trailingContent = {
                                    when {
                                        active -> Text("使用中", color = colors.statusOnline, style = CodexTypography.tabLabel)
                                        enabled -> Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "选择账号", tint = colors.accentPrimary)
                                        else -> Icon(Icons.Rounded.Lock, "暂不可切换", tint = colors.textTertiary)
                                    }
                                },
                            )
                            HorizontalDivider(color = colors.borderSubtle)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        dismissButton = {
            if (online && state.pending == null) TextButton(onClick = onRefresh, enabled = !state.loading) { Text("刷新") }
        },
    )

    val choice = target?.takeIf { selected -> selected.id != current && catalog?.accounts?.any { it == selected && it.available } == true }
    if (choice != null) {
        AlertDialog(
            onDismissRequest = { target = null },
            containerColor = colors.surfaceBase,
            title = { Text("确认切换账号", style = CodexTypography.displayTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                    Text("电脑 · $desktop")
                    Text("目标账号 · ${choice.label}")
                    if (choice.workspace.isNotEmpty()) Text("工作区 · ${choice.workspace}")
                    if (catalog?.runningSwitch == true) {
                        if (catalog.running > 0) Text("已检测到 ${catalog.running} 个会话正在运行。")
                        Text(if (choice.viaCockpit) "Cockpit 切换可能重启桌面端，正在运行的任务可能中断。"
                            else "切换可能影响正在运行的任务，任务不会自动转到新账号。",
                            color = colors.statusPending)
                    } else Text("旧版桥接可能要求先结束运行中的任务。切换可能重启桌面端。")
                    Text("切换完成后会检查原会话能否继续使用。")
                }
            },
            confirmButton = {
                TextButton(onClick = { target = null; onSwitch(choice, current) },
                    enabled = allowed) { Text("确认切换") }
            },
            dismissButton = { TextButton(onClick = { target = null }) { Text("取消") } },
        )
    }
    if (endReview) {
        AlertDialog(
            onDismissRequest = { endReview = false },
            title = { Text("结束本次核对") },
            text = { Text("先再次向电脑确认账号。若仍在使用原账号，本次请求会关闭。") },
            confirmButton = { TextButton(onClick = { endReview = false; onEndReview() }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { endReview = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun AccountQuota(account: DesktopAccount) {
    val context = LocalContext.current
    if (account.usageAllowed == false) Text("当前额度已用尽", color = CodexTheme.colors.statusPending)
    for (window in account.windows) {
        val percent = window.usedPercent ?: continue
        val duration = window.windowMinutes?.let { if (it % 1440 == 0L) "${it / 1440} 天 · " else if (it % 60 == 0L) "${it / 60} 小时 · " else "$it 分钟 · " }.orEmpty()
        val reset = window.resetsAt?.let {
            val time = Date(it * 1_000)
            " · ${DateFormat.getDateFormat(context).format(time)} ${DateFormat.getTimeFormat(context).format(time)} 重置"
        }.orEmpty()
        Text("${duration}剩余 ${100 - percent}%$reset")
    }
    val detail = when {
        account.quotaStatus == "stale" && account.windows.any { it.usedPercent != null } -> "上次同步额度"
        account.windows.any { it.usedPercent != null } || account.usageAllowed == false -> ""
        account.quotaStatus == "failed" -> "额度查询失败，可刷新重试"
        account.quotaStatus == "unavailable" -> "此账号暂无可用额度数据"
        else -> "额度待同步"
    }
    if (detail.isNotEmpty()) Text(detail, Modifier.padding(top = 2.dp))
}
