package local.codex.remote.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CallSplit
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Flag
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PendingActions
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

enum class ChatActionKind {
    REFRESH, SEARCH, QUEUE, REVIEW, LOAD_EARLIER, MODEL, PERMISSIONS, STOP, COPY_DIFF,
    RENAME, PIN, MOVE_PROJECT, MOVE_SECTION, GOAL, FORK,
    COMPACT, ARCHIVE, RESTORE, REVERT, WORKSPACE, EXPORT, ACCOUNT, MARK_READ,
}

data class ChatAction(
    val kind: ChatActionKind,
    val label: String,
    val perform: () -> Unit,
    val enabled: Boolean = true,
)

private enum class ActionGroup(val label: String) { COMMON("常用"), ORGANIZE("组织"), MAINTENANCE("维护") }

@Composable
fun ChatActionsSheet(actions: List<ChatAction>, onDismiss: () -> Unit) {
    val colors = CodexTheme.colors
    val grouped = actions.groupBy { it.kind.group }
    ChatSheet("会话操作", onDismiss) {
        LazyColumn(Modifier.fillMaxWidth()) {
            for (group in ActionGroup.entries) {
                val entries = grouped[group].orEmpty()
                if (entries.isEmpty()) continue
                item("group-" + group.name) {
                    if (group == ActionGroup.MAINTENANCE) {
                        HorizontalDivider(
                            modifier = Modifier.padding(top = CodexSpacing.small),
                            thickness = CodexSpacing.hairline, color = colors.borderStrong,
                        )
                    }
                    Text(
                        group.label, modifier = Modifier.padding(CodexSpacing.small).semantics { heading() },
                        style = CodexTypography.sectionLabel, color = colors.textSecondary,
                    )
                }
                items(entries, key = { it.kind.name }) { action ->
                    val tint = when {
                        !action.enabled -> colors.textTertiary
                        action.kind.destructive -> colors.diffDelText
                        else -> colors.textPrimary
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(CodexShapes.card)
                            .clickable(enabled = action.enabled, role = Role.Button) {
                                onDismiss()
                                action.perform()
                            }
                            .padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.small),
                        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(action.kind.icon, null, Modifier.size(21.dp), tint = tint)
                        Text(action.label, style = CodexTypography.bodyDefault, color = tint)
                    }
                }
            }
        }
    }
}

private val ChatActionKind.group: ActionGroup
    get() = when (this) {
        ChatActionKind.RENAME, ChatActionKind.PIN, ChatActionKind.MOVE_PROJECT, ChatActionKind.MOVE_SECTION,
        ChatActionKind.GOAL, ChatActionKind.FORK -> ActionGroup.ORGANIZE
        ChatActionKind.COMPACT, ChatActionKind.ARCHIVE, ChatActionKind.RESTORE, ChatActionKind.REVERT -> ActionGroup.MAINTENANCE
        else -> ActionGroup.COMMON
    }

private val ChatActionKind.destructive: Boolean
    get() = this == ChatActionKind.ARCHIVE || this == ChatActionKind.REVERT || this == ChatActionKind.STOP

private val ChatActionKind.icon: ImageVector
    get() = when (this) {
        ChatActionKind.ACCOUNT -> Icons.Rounded.Person
        ChatActionKind.MARK_READ -> Icons.Rounded.Check
        ChatActionKind.WORKSPACE -> Icons.Rounded.FolderOpen
        ChatActionKind.EXPORT -> Icons.Rounded.ContentCopy
        ChatActionKind.REFRESH -> Icons.Rounded.Refresh
        ChatActionKind.SEARCH -> Icons.Rounded.Search
        ChatActionKind.QUEUE -> Icons.Rounded.PendingActions
        ChatActionKind.REVIEW -> Icons.Rounded.Code
        ChatActionKind.LOAD_EARLIER -> Icons.Rounded.History
        ChatActionKind.PERMISSIONS -> Icons.Rounded.Lock
        ChatActionKind.MODEL -> Icons.Rounded.AutoAwesome
        ChatActionKind.STOP -> Icons.Rounded.Stop
        ChatActionKind.COPY_DIFF -> Icons.Rounded.ContentCopy
        ChatActionKind.RENAME -> Icons.Rounded.Edit
        ChatActionKind.PIN -> Icons.Rounded.PushPin
        ChatActionKind.MOVE_PROJECT -> Icons.Rounded.DriveFileMove
        ChatActionKind.MOVE_SECTION -> Icons.Rounded.FolderOpen
        ChatActionKind.GOAL -> Icons.Rounded.Flag
        ChatActionKind.FORK -> Icons.Rounded.CallSplit
        ChatActionKind.COMPACT -> Icons.Rounded.Compress
        ChatActionKind.ARCHIVE -> Icons.Rounded.Archive
        ChatActionKind.RESTORE -> Icons.Rounded.Unarchive
        ChatActionKind.REVERT -> Icons.AutoMirrored.Rounded.Undo
    }
