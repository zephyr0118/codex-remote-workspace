package local.codex.remote.ui.home

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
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
    onResumePanel: (() -> Unit)? = null,
    onDue: () -> Unit = {},
    onPoll: () -> Unit = {},
    onRefreshAccount: (String) -> Unit = {},
) {
    var target by remember(state.profile, state.catalog?.currentId, state.pending, online) { mutableStateOf<DesktopAccount?>(null) }
    var endReview by remember(state.profile) { mutableStateOf(false) }
    val colors = CodexTheme.colors
    val catalog = state.catalog
    val current = catalog?.currentId
    val service = catalog?.service.orEmpty()
    val refreshed by rememberUpdatedState(onResumePanel ?: onRefresh)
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
    var now by remember(state.profile) { mutableStateOf(catalog?.now() ?: System.currentTimeMillis()) }
    val latest by rememberUpdatedState(catalog)
    val canRead = target == null && state.pending == null && online
    var attempted by remember(state.profile) { mutableStateOf(0) }
    var lastBoundary by remember(state.profile) { mutableStateOf(0L) }
    var nextTry by remember(state.profile) { mutableStateOf(0L) }
    LaunchedEffect(state.profile, lifecycle, canRead, catalog?.bridgeNowMs) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val snapshot = latest
                now = snapshot?.now() ?: System.currentTimeMillis()
                val times = snapshot?.accounts.orEmpty().flatMap { it.windows }.mapNotNull { it.resetsAt?.times(1000) }
                val boundary = times.filter { it <= now }.maxOrNull() ?: 0L
                if (lastBoundary != boundary) { attempted = 0; lastBoundary = boundary; nextTry = now }
                if (canRead && boundary > 0 && attempted < 4 && now >= nextTry) {
                    onDue()
                    nextTry = now + listOf(30000L, 30000L, 60000L, 120000L)[attempted++]
                }
                val next = times.filter { it > now }.minOrNull() ?: (now + 60_000)
                delay(minOf(next - now, 60_000L, if (nextTry > now) nextTry - now else 60_000L).coerceAtLeast(250))
            }
        }
    }
    LaunchedEffect(state.profile, lifecycle, online) {
        if (online) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { onResumePanel?.invoke() }
    }
    val syncing = catalog?.accounts?.any { it.syncing } == true
    LaunchedEffect(state.profile, syncing, canRead, lifecycle) {
        if (syncing && canRead) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            for (wait in listOf(900L, 2000L, 4000L, 8000L, 10000L, 12000L, 15000L)) {
                delay(wait)
                onPoll()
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
                val history = when {
                    !online || state.pending != null || state.refreshError.isNotEmpty() -> ""
                    catalog?.localThreadControl == true -> " · 全部会话可操作"
                    catalog?.localThreadHistory == true -> " · 共享历史"
                    catalog?.localThreadHistory == false -> " · 当前账号会话"
                    else -> ""
                }
                Text("电脑 · $desktop$history", style = CodexTypography.preview, color = colors.textSecondary)
                if (state.pending == null && online) {
                    val notice = when {
                        state.refreshError.isNotEmpty() -> state.refreshError
                        catalog != null && catalog.approvals > 0 -> "电脑有待审批或待输入的请求，请处理后刷新。"
                        catalog != null && catalog.bridgeNowMs == null -> "旧桥接未提供采样时间，刷新可能仍是缓存。请更新电脑端并完全退出后重开 Codex。"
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
                if (state.loading || state.checking || syncing && online) LinearProgressIndicator(Modifier.fillMaxWidth())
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
                            Column(Modifier.fillMaxWidth().clickable(enabled = enabled) { target = account }
                                .padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(account.label, Modifier.weight(1f), style = CodexTypography.listTitle)
                                    if (catalog?.targetedQuota == true && online && (account.windows.isNotEmpty() || account.available || active)) {
                                        IconButton(onClick = { onRefreshAccount(account.id) }, enabled = !account.syncing && !state.loading) {
                                            Icon(Icons.Rounded.Refresh, "单独核实 ${account.label} 额度", tint = colors.accentPrimary)
                                        }
                                    }
                                    when {
                                        active -> Text("使用中", color = colors.statusOnline, style = CodexTypography.tabLabel)
                                        enabled -> Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "选择账号", tint = colors.accentPrimary)
                                        else -> Icon(Icons.Rounded.Lock, "暂不可切换", tint = colors.textTertiary)
                                    }
                                }
                                if (account.workspace.isNotEmpty()) Text(account.workspace, style = CodexTypography.preview, color = colors.textSecondary)
                                if (!account.available && !active && online && state.refreshError.isEmpty()) {
                                    val reason = if (service.isNotEmpty() && account.reason == service)
                                        "暂不可切换" else switchExplanation(account.reason)
                                    Text(reason, color = colors.statusPending, style = CodexTypography.preview)
                                }
                                AccountQuota(account, maxOf(now, catalog?.now() ?: now), online)
                            }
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
                    Text(when (catalog?.localThreadHistory) {
                        true -> if (catalog.localThreadControl) "切换后可继续插入消息、管理队列、停止任务和处理审批。草稿保留，已运行的任务不会自动转移额度。"
                            else "当前仅共享历史。要操作原任务，请在电脑上更新桥接并开启完整操作。"
                        false -> "切换后只显示新账号可见的会话。切回原账号可查看原会话。"
                        null -> "切换完成后会检查原会话能否继续使用。"
                    })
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
private fun AccountQuota(account: DesktopAccount, now: Long, online: Boolean) {
    val context = LocalContext.current
    val colors = CodexTheme.colors
    fun time(ms: Long): String {
        val date = Date(ms)
        return DateFormat.format("MM-dd", date).toString() + " " + DateFormat.getTimeFormat(context).format(date)
    }
    if (account.usageAllowed == false) Text("上次核实 · 普通用量不可用", color = colors.statusPending)
    val sources = account.windows.distinctBy { Triple(it.source, it.readAtMs, it.sampledAtMs) }
    @Composable fun source(window: local.codex.remote.QuotaWindow) {
        val stamp = window.sampledAtMs ?: window.readAtMs ?: return
        val label = when {
            window.source == "codex" -> "Codex 读取"
            window.sampledAtMs != null -> "Cockpit 采样"
            else -> "缓存读取"
        }
        Text("$label · ${time(stamp)}", style = CodexTypography.preview, color = colors.textSecondary)
    }
    for (window in account.windows) {
        val expired = window.expired(now)
        val stale = !online || window.historical || account.quotaStatus == "stale" ||
            window.readAtMs == null && window.sampledAtMs == null ||
            window.sampledAtMs?.let { now - it > 600_000L } == true
        val bucket = window.key.substringBefore('/').takeUnless { it == "codex" || it.isEmpty() }
        val period = window.windowMinutes?.let {
            when {
                it % 1440 == 0L -> "${it / 1440} 天"
                it % 60 == 0L -> "${it / 60} 小时"
                else -> "$it 分钟"
            }
        } ?: "周期未知"
        val value = when {
            expired -> "已到重置时间，待核实"
            window.usedPercent == null -> "剩余未知"
            else -> (if (stale) "历史 · " else "") + "剩余 ${100 - window.usedPercent}%"
        }
        Text(listOfNotNull(bucket, period, value).joinToString(" · "),
            style = CodexTypography.preview, color = if (expired) colors.statusPending else colors.textPrimary)
        window.resetsAt?.let {
            val minutes = ((it * 1000 - now + 59999) / 60000).coerceAtLeast(0)
            val interval = when {
                expired -> "原重置时间"
                minutes >= 1440 -> "${minutes / 1440} 天 ${minutes % 1440 / 60} 小时后"
                minutes >= 60 -> "${minutes / 60} 小时 ${minutes % 60} 分后"
                else -> "$minutes 分钟后"
            }
            Text("$interval · ${time(it * 1000)}", style = CodexTypography.preview, color = colors.textSecondary)
        }
        if (sources.size > 1) source(window)
    }
    sources.singleOrNull()?.let { source(it) }
    val detail = when {
        account.syncing && online -> "正在同步额度…"
        account.issue == "unchanged" -> "上游仍返回旧采样，暂未核实"
        account.issue == "aged" -> "上次采样已超过 10 分钟，可单独核实"
        account.issue == "limited" -> "查询受限，请稍后刷新"
        account.issue == "timeout" -> "核实超时，请稍后刷新"
        account.issue == "unsupported" -> "此账号不支持查询额度"
        account.issue.isNotEmpty() || account.quotaStatus == "failed" -> "额度查询失败，可刷新重试"
        account.windows.isEmpty() -> "暂无额度数据"
        else -> ""
    }
    if (detail.isNotEmpty()) Text(detail, style = CodexTypography.preview, color = colors.textSecondary)
}
