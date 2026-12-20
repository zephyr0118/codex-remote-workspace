package local.codex.remote.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.AnchoredDraggableDefaults
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Unarchive
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.WaitingItem
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.ui.components.compactPreview
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

private val sessionShape = RoundedCornerShape(16.dp)
private val swipeActionWidth = 64.dp
private val shortDate = DateTimeFormatter.ofPattern("M月d日", Locale.SIMPLIFIED_CHINESE)
private val fullDate = DateTimeFormatter.ofPattern("yyyy年M月d日", Locale.SIMPLIFIED_CHINESE)

private enum class SessionPosition { COVERED, EXPOSED }

private data class SessionAction(
    val label: String,
    val icon: ImageVector,
    val foreground: Color,
    val background: Color,
    val perform: () -> Unit,
)

@Composable
internal fun HomeSessionRow(
    thread: ThreadUiState,
    now: Long,
    state: HomeUiState,
    actions: HomeActions,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
) {
    val colors = CodexTheme.colors
    val waiting = state.waitingFor(thread)
    val unread = state.hasUnreadResult(thread)
    val open = {
        val single = waiting.singleOrNull()?.request
        if (single != null) actions.onPending(thread.id, single.id) else actions.onThread(thread.id)
    }
    val available = buildList {
        if (unread) {
            add(SessionAction("标为已读", Icons.Rounded.Check, colors.accentPrimary, colors.accentSoftBg) {
                actions.onMarkRead(state.connection.profileId, thread.id)
            })
        }
        if (!thread.archived && state.supportsAction("remote/thread/pin")) {
            add(SessionAction(if (thread.pinned) "取消置顶" else "置顶", Icons.Rounded.PushPin, colors.accentPrimary, colors.accentSoftBg) {
                actions.onPin(thread.id, !thread.pinned)
            })
        }
        val archiveMethod = if (thread.archived) "thread/unarchive" else "thread/archive"
        if (state.supportsAction(archiveMethod)) {
            val archive = if (thread.archived) {
                SessionAction("恢复", Icons.Rounded.Unarchive, colors.diffAddText, colors.diffAddBg) {
                    actions.onArchive(thread.id, false)
                }
            } else {
                SessionAction("归档", Icons.Rounded.Archive, colors.diffDelText, colors.statusDangerBg) {
                    actions.onArchive(thread.id, true)
                }
            }
            add(archive)
        }
    }
    val hideProject = state.selectedProject.isNotEmpty() && state.selectedProject == thread.projectId
    if (available.isEmpty()) {
        SessionCard(thread, now, waiting, open, modifier, selected, unread, hideProject)
    } else {
        SwipeSessionCard(thread, now, waiting, available, open, modifier, selected, unread, hideProject)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SwipeSessionCard(
    thread: ThreadUiState,
    now: Long,
    waiting: List<WaitingItem>,
    actions: List<SessionAction>,
    onOpen: () -> Unit,
    modifier: Modifier,
    selected: Boolean,
    unread: Boolean,
    hideProject: Boolean,
) {
    val density = LocalDensity.current
    val width = with(density) { (swipeActionWidth * actions.size).toPx() }
    val drag = remember(thread.id) { AnchoredDraggableState(SessionPosition.COVERED) }
    val anchors = remember(width) {
        DraggableAnchors {
            SessionPosition.COVERED at 0f
            SessionPosition.EXPOSED at -width
        }
    }
    SideEffect { drag.updateAnchors(anchors) }
    val exposed = drag.settledValue == SessionPosition.EXPOSED
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(exposed) {
        if (exposed) haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
    }
    val scope = rememberCoroutineScope()
    val close = { scope.launch { drag.animateTo(SessionPosition.COVERED) } }
    val perform = { action: SessionAction ->
        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
        action.perform()
        close()
    }
    val semantics = Modifier.semantics {
        customActions = actions.map { action -> CustomAccessibilityAction(action.label) { perform(action); true } }
    }
    Box(
        modifier.fillMaxWidth().clip(sessionShape).anchoredDraggable(
            state = drag, orientation = Orientation.Horizontal, flingBehavior = AnchoredDraggableDefaults.flingBehavior(drag),
        ),
    ) {
        Row(Modifier.matchParentSize(), horizontalArrangement = Arrangement.End) {
            for (action in actions) {
                val semanticsWhenCovered = if (exposed) Modifier else Modifier.clearAndSetSemantics { hideFromAccessibility() }
                Surface(
                    onClick = { perform(action) }, enabled = exposed,
                    modifier = Modifier.width(swipeActionWidth).fillMaxHeight().then(semanticsWhenCovered),
                    color = action.background, contentColor = action.foreground,
                ) {
                    Column(
                        Modifier.padding(horizontal = CodexSpacing.grid),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                    ) {
                        Icon(action.icon, null, Modifier.size(20.dp))
                        Text(action.label, style = CodexTypography.captionMeta, maxLines = 2, textAlign = TextAlign.Center)
                    }
                }
            }
        }
        SessionCard(
            thread, now, waiting,
            onOpen = { if (exposed) close() else onOpen() },
            modifier = Modifier.offset { IntOffset(drag.offset.takeIf(Float::isFinite)?.roundToInt() ?: 0, 0) }.then(semantics),
            selected = selected,
            unread = unread, hideProject = hideProject,
        )
    }
}

@Composable
private fun SessionCard(
    thread: ThreadUiState,
    now: Long,
    waiting: List<WaitingItem>,
    onOpen: () -> Unit,
    modifier: Modifier,
    selected: Boolean,
    unread: Boolean,
    hideProject: Boolean,
) {
    val colors = CodexTheme.colors
    val time = remember(thread.updatedAt, now) { relativeTime(thread.updatedAt, now) }
    val pending = waiting.isNotEmpty()
    val preview = waiting.firstOrNull()?.hint?.let { compactPreview(it.take(220)) } ?: thread.preview
    val project = thread.projectName.ifEmpty {
        thread.workingDirectory.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
    }
    val status = when {
        pending -> ""
        thread.running -> "执行中"
        unread -> "新结果"
        else -> ""
    }
    val tint = when {
        pending -> colors.statusPending
        thread.running -> colors.statusRunning
        unread -> colors.accentPrimary
        else -> colors.textSecondary
    }
    Surface(
        onClick = onOpen, modifier = modifier.fillMaxWidth().heightIn(min = 68.dp),
        color = if (selected) colors.accentSoftBg else colors.surfaceBase,
        shape = if (selected) sessionShape else RectangleShape,
    ) {
        Column {
            Row(Modifier.padding(vertical = 12.dp, horizontal = if (selected) 8.dp else 0.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (thread.pinned) {
                            Icon(Icons.Rounded.PushPin, "已置顶", Modifier.size(15.dp), tint = colors.accentPrimary)
                        }
                        if (unread && !pending) StatusDot(colors.accentPrimary, false, 7.dp)
                        Text(remember(thread.title) { compactPreview(thread.title) }, Modifier.weight(1f), color = colors.textPrimary,
                            style = CodexTypography.listTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (pending) {
                            Text(waiting.waitingLabel(),
                                Modifier.background(colors.statusPendingBg, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 7.dp, vertical = 3.dp),
                                style = CodexTypography.tabLabel, color = colors.statusPending, maxLines = 1)
                        } else if (time.isNotEmpty()) Text(time, color = colors.textTertiary, style = CodexTypography.captionMeta, maxLines = 1)
                    }
                    if (preview.isNotBlank() && preview != thread.title) {
                        Text(preview, color = colors.textSecondary, style = CodexTypography.preview,
                            maxLines = if (pending || thread.running || unread) 2 else 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (project.isNotBlank() && !hideProject || status.isNotEmpty()) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (project.isNotBlank() && !hideProject) {
                                Icon(Icons.Rounded.Folder, null, Modifier.size(14.dp), tint = colors.textTertiary)
                                Text(project, Modifier.weight(1f), color = colors.textTertiary, style = CodexTypography.captionMeta,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (status.isNotEmpty()) {
                                StatusDot(tint, pulsating = thread.running && !pending, size = 6.dp)
                                Text(status, style = CodexTypography.captionMeta, color = tint, maxLines = 1)
                            }
                        }
                    }
                }
            }
            HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
        }
    }
}

internal fun List<WaitingItem>.waitingLabel(): String {
    val questions = count { it.question }
    val approvals = size - questions
    fun label(name: String, count: Int) = when {
        count == 0 -> null
        size == 1 -> name
        else -> "$name $count"
    }
    return listOfNotNull(
        label("待审批", approvals), label("待回答", questions),
    ).joinToString(" · ")
}

internal fun relativeTime(updatedAt: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    if (updatedAt <= 0) return ""
    val time = if (updatedAt < 100_000_000_000L) updatedAt * 1000 else updatedAt
    val minutes = ((now - time) / 60_000L).coerceAtLeast(0)
    if (minutes == 0L) return "刚刚"
    if (minutes < 60L) return "$minutes 分钟前"
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val date = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
    if (date == today) return (minutes / 60L).toString() + " 小时前"
    if (date == today.minusDays(1)) return "昨天"
    return (if (date.year == today.year) shortDate else fullDate).format(date)
}
