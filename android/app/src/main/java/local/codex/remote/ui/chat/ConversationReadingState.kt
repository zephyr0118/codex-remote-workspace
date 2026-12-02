package local.codex.remote.ui.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt

internal data class ReadingPosition(val key: String, val messageKey: String, val offsetFraction: Float) {
    fun findIndex(items: List<ConversationListItem>): Int {
        val exact = items.indexOfFirst { it.key == key }
        return if (exact >= 0 || key == messageKey) exact else items.indexOfFirst { it.key == messageKey }
    }
}

internal class ConversationReadingState(restored: ReadingPosition? = null) {
    var pending by mutableStateOf(restored)
    var capture: () -> ReadingPosition? = { pending }

    companion object {
        val Saver = listSaver<ConversationReadingState, Any>(
            save = { state ->
                state.capture()?.let { listOf(it.key, it.messageKey, it.offsetFraction) } ?: emptyList()
            },
            restore = { saved ->
                ConversationReadingState(ReadingPosition(saved[0] as String, saved[1] as String, saved[2] as Float))
            },
        )
    }
}

internal fun LazyListState.captureReadingPosition(
    items: List<ConversationListItem>,
    leadingItems: Int,
): ReadingPosition? {
    val first = layoutInfo.visibleItemsInfo.firstOrNull { it.index == firstVisibleItemIndex } ?: return null
    val item = items.getOrNull(first.index - leadingItems)?.takeIf { it.key == first.key } ?: return null
    val messageKey = when (item) {
        is ConversationListItem.Block -> replyAnchor(item.rowId)
        is ConversationListItem.StreamingTail -> replyAnchor(item.rowId)
        is ConversationListItem.ReplyFooter -> replyAnchor(item.row.id())
        is ConversationListItem.DateMarker -> item.before
        else -> item.key
    }
    val fraction = (firstVisibleItemScrollOffset.toFloat() / first.size.coerceAtLeast(1)).coerceIn(0f, 1f)
    return ReadingPosition(item.key, messageKey, fraction)
}

internal suspend fun LazyListState.restoreReadingPosition(index: Int, key: String, offsetFraction: Float) {
    scrollToItem(index)
    if (offsetFraction <= 0f) return
    val item = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
    val offset = (item.size * offsetFraction).roundToInt().coerceAtMost((item.size - 1).coerceAtLeast(0))
    if (offset > 0) scrollToItem(index, offset)
}
