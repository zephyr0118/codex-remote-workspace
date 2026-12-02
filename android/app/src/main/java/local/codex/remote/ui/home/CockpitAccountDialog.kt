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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ListItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import local.codex.remote.AccountSwitchUiState
import local.codex.remote.DesktopAccount
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import java.util.Date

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
    var target by remember(state.profile) { mutableStateOf<DesktopAccount?>(null) }
    var endReview by remember(state.profile) { mutableStateOf(false) }
    val current = state.catalog?.currentId
    LaunchedEffect(current, state.pending) { target = null }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("切换 Codex 账号") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                Text("电脑 · $desktop")
                state.catalog?.current?.let { Text("当前账号 · ${it.label}") }
                if (hasUnsentAttachments) Text("请先处理当前会话的发送或附件任务。")
                if (state.message.isNotEmpty()) Text(state.message)
                if (state.loading || state.checking) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.pending != null) {
                    if (!state.checking && online) TextButton(onClick = onCheck) { Text("核对切换结果") }
                    if (state.canEndReview && online) TextButton(onClick = { endReview = true }) { Text("结束本次核对") }
                } else {
                    if (!online) Text("等待这台电脑上线。")
                    else if (!state.loading && state.catalog != null && state.catalog.accounts.isEmpty()) Text("这台电脑暂无可用账号。")
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(state.catalog?.accounts.orEmpty(), key = { it.id }) { account ->
                            val active = account.id == current
                            val enabled = online && !hasUnsentAttachments && state.readyToSwitch && account.available && !active
                            ListItem(
                                modifier = Modifier.clickable(enabled = enabled) { target = account },
                                headlineContent = { Text(account.label) },
                                supportingContent = {
                                    Column {
                                        if (account.workspace.isNotEmpty()) Text(account.workspace)
                                        if (!account.available && !active) Text("需在电脑上完成登录或导入")
                                        AccountQuota(account)
                                    }
                                },
                                trailingContent = {
                                    if (active) Text("使用中")
                                    else RadioButton(selected = target?.id == account.id, enabled = enabled, onClick = { target = account })
                                },
                            )
                            HorizontalDivider()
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

    val choice = target
    if (choice != null) {
        AlertDialog(
            onDismissRequest = { target = null },
            title = { Text("确认切换账号") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                    Text("电脑 · $desktop")
                    Text("目标账号 · ${choice.label}")
                    if (choice.workspace.isNotEmpty()) Text("工作区 · ${choice.workspace}")
                    Text("切换完成后会检查原会话能否继续使用。")
                }
            },
            confirmButton = {
                TextButton(onClick = { target = null; onSwitch(choice, current) },
                    enabled = online && state.readyToSwitch && !hasUnsentAttachments && state.pending == null) { Text("确认切换") }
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
        val duration = window.windowMinutes?.let { if (it % 60 == 0L) "${it / 60} 小时 · " else "$it 分钟 · " }.orEmpty()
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
