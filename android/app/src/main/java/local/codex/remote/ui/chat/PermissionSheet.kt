package local.codex.remote.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

internal const val permissionRead = "remote/permissions/get"
internal const val permissionWrite = "remote/permissions/set"

internal enum class PermissionMode(val wire: String, val label: String, val detail: String) {
    ASK("ask", "请求批准", "可修改工作区文件。访问工作区外部或联网时，按需向你申请。"),
    READ("read", "只读", "可以查看文件，不能修改文件或联网。"),
    FULL("full", "完全访问", "可在电脑账号权限内读写文件、执行命令并联网，无需逐次批准。"),
}

internal data class PermissionState(
    val current: String = "", val busy: Boolean = false, val saved: Boolean = false, val error: String = "",
)

@Composable
internal fun PermissionSheet(
    state: PermissionState, ready: Boolean, supported: Boolean, dismiss: () -> Unit,
    reload: () -> Unit, applyMode: (PermissionMode) -> Unit,
) {
    val colors = CodexTheme.colors
    val current = PermissionMode.entries.find { it.wire == state.current }
    var selected by remember(state, ready, supported) { mutableStateOf(current) }
    var confirm by remember(state, ready, supported) { mutableStateOf(false) }
    ChatSheet("会话权限", dismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                !ready -> Text("连接电脑后即可查看和修改会话权限。")
                !supported -> Text("请将电脑桥接程序更新到 3.2.5 或更高版本，完全退出并重新打开 Codex。若仍不可用，请更新电脑上的 Codex。")
                state.busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                else -> {
                    ChatSheetError(state.error)
                    if (state.current.isNotEmpty()) {
                        val title = if (state.saved) "已生效" else "当前"
                        val label = current?.label ?: if (state.current == "unknown") "暂未读到设置" else "电脑自定义"
                        Text("$title · $label", color = colors.accentPrimary,
                            style = CodexTypography.tabLabel)
                        Text("仅限此会话，从下一轮开始。正在执行的任务和待审批请求保持原样。",
                            color = colors.textSecondary, style = CodexTypography.preview)
                        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            PermissionMode.entries.forEach { mode ->
                                val active = selected == mode
                                Row(Modifier.fillMaxWidth().clip(CodexShapes.card)
                                    .background(if (active) colors.accentSoftBg else colors.surfaceElevated)
                                    .selectable(active, role = Role.RadioButton) { selected = mode }
                                    .padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                                        Text(mode.label, style = CodexTypography.listTitle,
                                            color = if (mode == PermissionMode.FULL) colors.diffDelText else colors.textPrimary)
                                        Text(mode.detail, style = CodexTypography.preview, color = colors.textSecondary)
                                    }
                                    RadioButton(active, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = colors.accentPrimary))
                                }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(onClick = reload) { Text("重新读取") }
                        if (state.current.isNotEmpty()) Button(
                            onClick = { selected?.let { if (it == PermissionMode.FULL) confirm = true else applyMode(it) } },
                            enabled = selected != null && selected != current, modifier = Modifier.weight(1f),
                        ) { Text("应用到此会话") }
                    }
                }
            }
        }
    }
    if (confirm && ready && supported) AlertDialog(
        onDismissRequest = { confirm = false }, title = { Text("允许完全访问？") },
        text = { Text("后续任务可以修改或删除工作区外的文件，也能联网发送数据。电脑和手机在本会话发起的任务都会受影响，请仅在信任任务内容时开启。") },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
        confirmButton = { TextButton(onClick = { confirm = false; applyMode(PermissionMode.FULL) }) {
            Text("允许完全访问", color = colors.diffDelText)
        } },
    )
}
