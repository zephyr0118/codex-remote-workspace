package local.codex.remote.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.data.model.ProjectUiState
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import java.text.Collator

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectSelectionSheet(
    projects: List<ProjectUiState>,
    onChoose: (String) -> Unit,
    onCreate: () -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = CodexTheme.colors
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    var query by rememberSaveable { mutableStateOf("") }
    val term = query.trim()
    val ordered = remember(projects) {
        val collator = Collator.getInstance()
        projects.sortedWith { left, right -> collator.compare(left.title, right.title) }
    }
    val visible = remember(ordered, term) { if (term.isEmpty()) ordered else ordered.filter { it.matches(term) } }
    LaunchedEffect(term) { list.scrollToItem(0) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.surfaceBase,
        shape = CodexShapes.sheet,
        dragHandle = { BottomSheetDefaults.DragHandle(color = palette.borderStrong) },
    ) {
        Column(
            Modifier.fillMaxWidth().testTag("project-selection-sheet").padding(
                start = CodexSpacing.comfortable, end = CodexSpacing.comfortable, bottom = CodexSpacing.pageHorizontal,
            ),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
        ) {
            Text("新建会话", style = CodexTypography.displayTitle, color = palette.textPrimary,
                modifier = Modifier.semantics { heading() })
            Text(if (projects.isEmpty()) "电脑上还没有可用项目。" else "选择新会话所在的项目。",
                style = CodexTypography.bodyDefault, color = palette.textSecondary)
            if (projects.size > 1 || query.isNotEmpty()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("搜索项目名称或目录") },
                    leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(20.dp)) },
                    trailingIcon = if (query.isEmpty()) null else {
                        { IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "清除项目搜索") } }
                    },
                    singleLine = true,
                    shape = CodexShapes.field,
                    textStyle = CodexTypography.bodyDefault,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = palette.accentPrimary,
                        unfocusedBorderColor = palette.borderStrong,
                        focusedContainerColor = palette.surfaceElevated,
                        unfocusedContainerColor = palette.surfaceElevated,
                    ),
                )
            }
            if (projects.isNotEmpty() && visible.isEmpty()) {
                Text("没有匹配的项目", modifier = Modifier.padding(vertical = CodexSpacing.comfortable),
                    style = CodexTypography.bodyDefault, color = palette.textSecondary)
            } else if (visible.isNotEmpty()) {
                LazyColumn(
                    state = list,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                ) {
                    items(visible, key = { it.id }) { project ->
                        Surface(
                            onClick = { onChoose(project.id) },
                            shape = CodexShapes.card,
                            border = BorderStroke(CodexSpacing.hairline, palette.borderSubtle),
                            color = palette.surfaceBase,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
                        ) {
                            Row(
                                Modifier.padding(CodexSpacing.compact),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
                            ) {
                                Box(
                                    Modifier.size(36.dp).background(palette.accentSoftBg, CodexShapes.card),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, tint = palette.accentPrimary,
                                        modifier = Modifier.size(20.dp))
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(project.title, color = palette.textPrimary, style = CodexTypography.bodyDefault,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    val path = project.matchingRoot(term) ?: project.roots.firstOrNull()
                                    if (path != null) {
                                        Text(path, color = palette.textSecondary, style = CodexTypography.captionMeta,
                                            maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                                    }
                                    Text("${project.threadCount} 条会话", color = palette.textSecondary,
                                        style = CodexTypography.captionMeta)
                                }
                                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null,
                                    modifier = Modifier.size(20.dp), tint = palette.textSecondary)
                            }
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = onCreate,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("project-selection-create"),
                shape = CodexShapes.field,
            ) {
                Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(20.dp))
                Text("新增项目", modifier = Modifier.padding(start = CodexSpacing.small))
            }
        }
    }
}
