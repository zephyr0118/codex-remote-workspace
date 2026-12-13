package local.codex.remote.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import local.codex.remote.data.local.AccentMode
import local.codex.remote.data.local.AppearancePreferences
import local.codex.remote.data.local.CodeScale
import local.codex.remote.data.local.ReadingScale
import local.codex.remote.data.local.ThemeMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppearanceSheet(
    value: AppearancePreferences,
    dark: Boolean,
    onChange: (AppearancePreferences) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = CodexTheme.colors
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surfaceBase) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = CodexSpacing.pageHorizontal, end = CodexSpacing.pageHorizontal, bottom = CodexSpacing.comfortable),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
        ) {
            Text("外观与交互", style = CodexTypography.screenTitle)
            AppearanceChoices("主题", ThemeMode.entries, value.theme, { it.label }) { onChange(value.copy(theme = it)) }
            Text("强调色", style = CodexTypography.sectionLabel, color = colors.textSecondary)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                AccentMode.entries.forEach { accent ->
                    val sample = (if (dark) ObsidianDark else WarmAlabaster).withAccent(accent, dark).accentPrimary
                    FilterChip(selected = value.accent == accent, onClick = { onChange(value.copy(accent = accent)) },
                        label = { Text(accent.label) }, leadingIcon = { Box(Modifier.size(12.dp).background(sample, CircleShape)) })
                }
            }
            AppearanceChoices("阅读字号", ReadingScale.entries, value.reading, { it.label }) { onChange(value.copy(reading = it)) }
            AppearanceChoices("代码字号", CodeScale.entries, value.code, { "${it.points} sp" }) { onChange(value.copy(code = it)) }
            AppearanceSwitch("发送后收起键盘", value.dismissKeyboardAfterSend) {
                onChange(value.copy(dismissKeyboardAfterSend = it))
            }
            AppearanceSwitch("任务运行时保持屏幕常亮", value.keepScreenWhileRunning) {
                onChange(value.copy(keepScreenWhileRunning = it))
            }
        }
    }
}

@Composable
private fun <T> AppearanceChoices(title: String, choices: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Text(title, style = CodexTypography.sectionLabel, color = CodexTheme.colors.textSecondary)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
        choices.forEach { item ->
            FilterChip(selected = item == selected, onClick = { onSelect(item) }, label = { Text(label(item)) })
        }
    }
}

@Composable
private fun AppearanceSwitch(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(checked, role = Role.Switch, onValueChange = onToggle)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
    ) {
        Text(label, Modifier.weight(1f), style = CodexTypography.bodyDefault)
        Switch(checked = checked, onCheckedChange = null)
    }
}
