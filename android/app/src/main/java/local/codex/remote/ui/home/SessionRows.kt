package local.codex.remote.ui.home

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.data.model.PendingRequestKind
import local.codex.remote.data.model.ThreadUiState
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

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
    val pendingKind = remember(state.pending, thread.id) { state.pending.firstOrNull { it.threadId == thread.id }?.kind }
    val unread = thread.id in state.unreadResultIds
    val open = { actions.onThread(thread.id) }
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
    if (available.isEmpty()) {
        SessionCard(thread, now, pendingKind, open, modifier, selected, unread)
    } else {
        SwipeSessionCard(thread, now, pendingKind, available, open, modifier, selected, unread)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SwipeSessionCard(
    thread: ThreadUiState,
    now: Long,
    pendingKind: PendingRequestKind?,
    actions: List<SessionAction>,
    onOpen: () -> Unit,
    modifier: Modifier,
    selected: Boolean,
    unread: Boolean,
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
            thread, now, pendingKind,
            onOpen = { if (exposed) close() else onOpen() },
            modifier = Modifier.offset { IntOffset(drag.offset.takeIf(Float::isFinite)?.roundToInt() ?: 0, 0) }.then(semantics),
            selected = selected,
            unread = unread,
        )
    }
}

@Composable
private fun SessionCard(
    thread: ThreadUiState,
    now: Long,
    pendingKind: PendingRequestKind?,
    onOpen: () -> Unit,
    modifier: Modifier,
    selected: Boolean,
    unread: Boolean,
) {
    val colors = CodexTheme.colors
    val time = remember(thread.updatedAt, now) { relativeTime(thread.updatedAt, now) }
    Surface(
        onClick = onOpen, modifier = modifier.fillMaxWidth().heightIn(min = 68.dp),
        color = if (selected) colors.accentSoftBg else colors.surfaceBase, shape = sessionShape,
        border = BorderStroke(CodexSpacing.hairline, if (selected) colors.accentPrimary.copy(alpha = .45f) else colors.borderSubtle),
    ) {
        Box {
            if (thread.running) RunningStripe(Modifier.matchParentSize())
            Column(
                Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            ) {
                Row(
                    Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                ) {
                    if (thread.pinned) Icon(Icons.Rounded.PushPin, "已置顶", Modifier.size(15.dp), tint = colors.accentPrimary)
                    Text(
                        thread.title, Modifier.weight(1f), color = colors.textPrimary,
                        style = CodexTypography.bodyDefault.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (time.isNotEmpty()) Text(time, color = colors.textSecondary, style = CodexTypography.captionMeta, maxLines = 1)
                }
                if (thread.preview.isNotBlank() && thread.preview != thread.title) {
                    Text(thread.preview, color = colors.textSecondary, style = CodexTypography.captionMeta,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val project = thread.projectName.ifEmpty {
                        thread.workingDirectory.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
                    }
                    Box(Modifier.weight(1f)) {
                        if (project.isNotBlank()) {
                            Row(
                                Modifier.background(colors.surfaceElevated, CodexShapes.pill).padding(horizontal = 7.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid), verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.Folder, null, Modifier.size(13.dp), tint = colors.textSecondary)
                                Text(project, color = colors.textSecondary, style = CodexTypography.captionMeta,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    if (pendingKind != null || thread.pendingCount > 0) {
                        Spacer(Modifier.width(CodexSpacing.small))
                        Text(
                            if (pendingKind == PendingRequestKind.QUESTION) "待回答" else "待审批",
                            Modifier.background(colors.statusPendingBg, CodexShapes.pill).padding(horizontal = 8.dp, vertical = 2.dp),
                            color = colors.statusPending, style = CodexTypography.captionMeta,
                        )
                    } else if (thread.running) {
                        Spacer(Modifier.width(CodexSpacing.small))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid), verticalAlignment = Alignment.CenterVertically,
                        ) {
                            StatusDot(colors.statusRunning, pulsating = true, size = 6.dp)
                            Text("执行中", color = colors.statusRunning, style = CodexTypography.captionMeta)
                        }
                    } else if (unread) {
                        Spacer(Modifier.width(CodexSpacing.small))
                        Text(
                            "新结果",
                            Modifier.background(colors.accentSoftBg, CodexShapes.pill).padding(horizontal = 8.dp, vertical = 2.dp),
                            color = colors.accentPrimary, style = CodexTypography.captionMeta,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RunningStripe(modifier: Modifier) {
    val color = CodexTheme.colors.statusRunning
    val alpha by rememberInfiniteTransition(label = "运行中").animateFloat(.46f, 1f,
        infiniteRepeatable(tween(850), RepeatMode.Reverse), label = "会话状态")
    Box(modifier) {
        Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().width(3.dp)
            .graphicsLayer { this.alpha = alpha }.background(color))
    }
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
