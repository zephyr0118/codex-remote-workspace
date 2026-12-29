package local.codex.remote.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val colors = CodexTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = CodexShapes.sheet,
        containerColor = colors.surfaceBase,
        contentColor = colors.textPrimary,
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().padding(horizontal = CodexSpacing.pageHorizontal),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f).semantics { heading() }, style = CodexTypography.screenTitle)
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, "关闭", Modifier.size(20.dp), tint = colors.textSecondary)
                }
            }
            content()
            Spacer(Modifier.height(CodexSpacing.compact))
        }
    }
}

@Composable
internal fun ChatSheetError(message: String) {
    if (message.isBlank()) return
    val colors = CodexTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = CodexSpacing.grid)
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = CodexShapes.card, color = colors.statusDangerBg, contentColor = colors.diffDelText,
    ) {
        Text(message, Modifier.padding(CodexSpacing.compact), style = CodexTypography.bodyDefault)
    }
}

internal fun chatEffortLabel(id: String): String = when (id) {
    "" -> "默认"
    "none" -> "关闭"
    "minimal" -> "极低"
    "low" -> "低"
    "medium" -> "中"
    "high" -> "高"
    "xhigh" -> "最高"
    "max" -> "最大"
    "ultra" -> "超强"
    "persistent" -> "持续"
    else -> id
}

internal fun chatAttachmentSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024L * 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    bytes % (1024L * 1024) == 0L -> (bytes / (1024L * 1024)).toString() + " MiB"
    else -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
}
