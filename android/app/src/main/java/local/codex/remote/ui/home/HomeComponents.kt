package local.codex.remote.ui.home

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.MarkChatUnread
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import local.codex.remote.RemoteLink
import local.codex.remote.data.model.HomeFilter
import local.codex.remote.data.model.HomeUiState
import local.codex.remote.ui.theme.CodexTheme
import java.net.URI

// The full project toolbar spends 5 × 48dp on touch targets plus 20dp of spacing.
// Reserve a readable project title and connection line even in a tablet's narrow side pane.
internal fun needsCompactHomeBar(widthDp: Float, fontScale: Float): Boolean =
    widthDp < 260f + 120f * fontScale.coerceAtLeast(1f)

// Measured inside the system insets. Keep a useful viewport for the project list on short screens.
internal fun scrollDrawerTools(heightDp: Float, fontScale: Float): Boolean =
    heightDp < 520f + 120f * (fontScale - 1f).coerceAtLeast(0f)

internal val HomeFilter.icon: ImageVector get() = when (this) {
    HomeFilter.ALL -> Icons.Rounded.ChatBubbleOutline
    HomeFilter.UNREAD -> Icons.Rounded.MarkChatUnread
    HomeFilter.RUNNING -> Icons.Rounded.HourglassTop
    HomeFilter.DESKTOP -> Icons.Rounded.Computer
    HomeFilter.ARCHIVED -> Icons.Rounded.Archive
}

internal val HomeFilter.label: String
    get() = when (this) {
        HomeFilter.ALL -> "全部"
        HomeFilter.UNREAD -> "待查看"
        HomeFilter.RUNNING -> "进行中"
        HomeFilter.DESKTOP -> "桌面目录"
        HomeFilter.ARCHIVED -> "已归档"
    }

internal data class ConnectionBadge(val label: String, val color: Color, val pulsating: Boolean = false)

@Composable
internal fun connectionBadge(state: HomeUiState): ConnectionBadge {
    val colors = CodexTheme.colors
    return when (state.connection.state) {
        RemoteLink.State.ONLINE -> if (state.synchronization.ready) {
            val route = when {
                state.connection.fallbackActive -> "公网备用"
                state.connection.lanMode -> "局域网"
                else -> "公网"
            }
            val rtt = state.connection.rttMs
            val label = if (rtt != null && rtt >= 800) "$route · ${rtt}ms" else "${route}在线"
            ConnectionBadge(label, colors.statusOnline, pulsating = false)
        } else ConnectionBadge("正在同步", colors.statusRunning, pulsating = true)
        RemoteLink.State.CONNECTING -> ConnectionBadge("正在连接", colors.statusPending)
        RemoteLink.State.PEER_OFFLINE -> ConnectionBadge("等待电脑", colors.statusPending)
        RemoteLink.State.RETRYING -> ConnectionBadge("点击重连", colors.statusPending)
        RemoteLink.State.NO_NETWORK -> ConnectionBadge("手机已断网", colors.statusPending)
        RemoteLink.State.REJECTED -> ConnectionBadge("检查配对", colors.statusDanger)
        RemoteLink.State.UNPAIRED -> ConnectionBadge("连接电脑", colors.statusDanger)
    }
}

internal fun HomeUiState.supportsAction(method: String) = synchronization.ready && method in methods

internal fun HomeUiState.canCreateProject() =
    (supportsAction("remote/fs/list") && supportsAction("remote/project/createFromPath")) ||
        supportsAction("remote/project/create")

internal fun String?.relayAddressLabel(): String {
    val uri = this?.let { runCatching { URI.create(it) }.getOrNull() } ?: return "未设置中转"
    val host = uri.host?.takeIf(String::isNotBlank) ?: return "未设置中转"
    return if (uri.port > 0) "$host:" + uri.port else host
}

@Composable
internal fun StatusDot(color: Color, pulsating: Boolean, size: Dp = 7.dp) {
    val alpha = if (pulsating) {
        rememberInfiniteTransition(label = "连接状态").animateFloat(
            initialValue = 0.55f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(850, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "状态指示灯",
        ).value
    } else 1f
    Box(Modifier.size(size).background(color.copy(alpha = alpha), CircleShape))
}
