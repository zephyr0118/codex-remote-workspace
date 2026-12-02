package local.codex.remote.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import local.codex.remote.ConversationQuestions
import local.codex.remote.Timeline
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.data.local.builtInPrompts
import local.codex.remote.ui.components.MarkdownRenderer
import local.codex.remote.ui.components.SelectableMarkdownBlock
import local.codex.remote.ui.components.SelectableMarkdownReply
import local.codex.remote.ui.components.StreamPulse
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

data class ChatMessageActions(
    val onQuote: (String) -> Unit,
    val onBranch: (String) -> Unit,
    val onRevert: (String) -> Unit,
    val onAnswer: (String, Int, String) -> Unit,
    val onLoadEarlier: () -> Unit,
    val onOpenActivity: () -> Unit,
    val onOpenOutput: (Timeline.RenderRow) -> Unit,
    val onOpenImage: (Timeline.RenderRow) -> Unit,
    val onOpenAttachedImage: (Timeline.MessageMedia) -> Unit = {},
    val onRetryHistory: () -> Unit = onLoadEarlier,
    val onEdit: (String) -> Unit = {},
    val onOpenFailedActivity: (String) -> Unit = { onOpenActivity() },
    val onOpenDiffFile: (String) -> Unit = {},
    val onStarterPrompt: (String) -> Unit = {},
)

internal sealed interface ConversationEntry {
    val key: String
    data class Message(val row: Timeline.RenderRow) : ConversationEntry { override val key = "message/${row.id()}" }
    data class Group(override val key: String, val rows: List<Timeline.RenderRow>) : ConversationEntry
}

// Prompt/directive sanitization unified in MessageProjector.kt

internal data class TurnOutlineEntry(val index: Int, val messageKey: String, val preview: String)

internal fun extractTurnOutline(entries: List<ConversationEntry>): List<TurnOutlineEntry> {
    val result = mutableListOf<TurnOutlineEntry>()
    var turnNumber = 0
    entries.forEach { entry ->
        if (entry is ConversationEntry.Message && entry.row.type() == "userMessage") {
            val preview = cleanUserPromptText(entry.row.text()).lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                ?.take(72) ?: "图片 / 附件消息"
            turnNumber += 1
            result += TurnOutlineEntry(turnNumber, entry.key, preview)
        }
    }
    return result
}

private fun hiddenInternalReply(row: Timeline.RenderRow): Boolean =
    row.type() == "agentMessage" && !row.questionFallback() && row.questions().isEmpty() && isInternalDirectiveOnly(row.text())

private val processPhases = setOf("commentary", "partial_answer", "partialAnswer")

internal fun conversationEntries(rows: List<Timeline.RenderRow>, activeTurn: String = ""): List<ConversationEntry> {
    fun groupKey(row: Timeline.RenderRow) = row.turnId().let { if (it.isEmpty()) "activity/${row.id()}" else "turn/$it" }
    val visibleRows = rows.filter { it.isChatMessage() && !hiddenInternalReply(it) }
    val finalReplyByTurn = hashMapOf<String, String>()
    val explicitFinalTurns = hashSetOf<String>()
    for (row in visibleRows) {
        val turn = row.turnId()
        if (turn.isNotEmpty() && turn != activeTurn && row.type() == "agentMessage" &&
            row.phase() !in processPhases && !row.questionFallback() && row.questions().isEmpty()) {
            if (row.phase() == "final_answer") explicitFinalTurns.add(turn)
            else if (turn in explicitFinalTurns) continue
            finalReplyByTurn[turn] = row.id()
        }
    }
    fun isFoldedProcess(row: Timeline.RenderRow): Boolean {
        if (row.type() != "agentMessage") return false
        if (row.questionFallback() || row.questions().isNotEmpty()) return false
        if (row.phase() in processPhases) return true
        if (row.phase() == "final_answer") return false
        val turn = row.turnId()
        if (turn.isEmpty() || turn == activeTurn) return false
        val finalId = finalReplyByTurn[turn] ?: return false
        return row.id() != finalId
    }
    val activities = visibleRows.asSequence().filter(::isFoldedProcess).groupBy(::groupKey)
    val emitted = mutableSetOf<String>()
    val result = mutableListOf<ConversationEntry>()
    for (row in visibleRows) {
        val key = groupKey(row)
        if (isFoldedProcess(row)) {
            val turn = row.turnId()
            // For settled turns that have a final reply, defer emitting the group until right before the final reply
            // so late reasoning/tool items never appear after the final answer (aligned with official Codex).
            if (turn.isEmpty() || turn == activeTurn || finalReplyByTurn[turn] == null) {
                if (emitted.add(key)) result += ConversationEntry.Group(key, activities.getValue(key))
            }
        } else {
            val turn = row.turnId()
            if (turn.isNotEmpty() && finalReplyByTurn[turn] == row.id() && activities.containsKey(key) && emitted.add(key)) {
                result += ConversationEntry.Group(key, activities.getValue(key))
            }
            result += ConversationEntry.Message(row)
        }
    }
    return result
}

// A delta usually changes only the last reply. The reducer keeps unchanged render rows by identity.
internal class ConversationEntryProjector {
    private var publishedRows: List<Timeline.RenderRow> = emptyList()
    private var publishedTurn = ""
    private var published: List<ConversationEntry> = emptyList()

    fun update(rows: List<Timeline.RenderRow>, activeTurn: String): List<ConversationEntry> {
        if (publishedRows === rows && publishedTurn == activeTurn) return published
        val tail = rows.lastOrNull()
        val oldTail = (published.lastOrNull() as? ConversationEntry.Message)?.row
        val canReuse = activeTurn == publishedTurn && tail != null && oldTail != null &&
            tail.id() == oldTail.id() && tail.isStreamingReply(activeTurn) && oldTail.isStreamingReply(activeTurn) &&
            oldTail === publishedRows.lastOrNull() && rows.size == publishedRows.size &&
            samePrefixByIdentity(rows, publishedRows, rows.lastIndex) && !hiddenInternalReply(tail)
        val next = if (canReuse) {
            JoinedChatList(published.withoutTail(), listOf(ConversationEntry.Message(tail)))
        } else conversationEntries(rows, activeTurn)
        publishedRows = rows
        publishedTurn = activeTurn
        published = next
        return next
    }
}

private data class QuestionKey(val item: String, val index: Int, val title: String)
private data class QuestionTarget(val item: String, val question: ConversationQuestions.Question, val option: String?) {
    val key: QuestionKey get() = QuestionKey(item, question.index(), question.title())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatMessageList(
    state: SessionUiState,
    actions: ChatMessageActions,
    modifier: Modifier = Modifier,
    focusRowId: String? = null,
    onFocusConsumed: () -> Unit = {},
    headerScroll: Int = 0,
    onHeaderScrollConsumed: () -> Unit = {},
    onImmersiveChange: (Boolean) -> Unit = {},
    unreadTurn: String? = null,
    onResultSeen: (String) -> Unit = {},
    onSentMessageHandled: (String) -> Unit = {},
) {
    val colors = CodexTheme.colors
    val list = rememberLazyListState()
    val profile = state.connection.profileId
    val entryProjector = remember(state.threadId, profile) { ConversationEntryProjector() }
    val listProjector = remember(state.threadId, profile) { ConversationListProjector() }
    val projectionWorker = remember(entryProjector) { Dispatchers.Default.limitedParallelism(1) }
    val markdown = remember(state.threadId, profile) { ReplyMarkdownCache() }
    val thumbnails = remember(state.threadId, profile) { MessageThumbnails() }
    val documents = markdown.documents
    val projectionInput by rememberUpdatedState(Triple(state.rows, state.activeTurn, documents))
    var projection by remember(entryProjector) {
        mutableStateOf<Pair<List<ConversationEntry>, List<ConversationListItem>>?>(null, referentialEqualityPolicy())
    }
    LaunchedEffect(entryProjector, listProjector) {
        // A newer frame can replace a queued frame but must let the current projection finish.
        snapshotFlow { projectionInput }.conflate().collect { (rows, activeTurn, parsedReplies) ->
            projection = withContext(projectionWorker) {
                val entries = entryProjector.update(rows, activeTurn)
                entries to listProjector.update(entries, activeTurn, parsedReplies)
            }
        }
    }
    val entries = projection?.first.orEmpty()
    val listItems = projection?.second.orEmpty()
    val runningReplies by rememberUpdatedState(remember(state.rows, state.activeTurn) {
        state.rows.filter { !it.questionFallback() && it.isStreamingReply(state.activeTurn) }.map { it.id() }.toSet()
    })
    val markdownRequests by rememberUpdatedState(remember(state.rows, runningReplies, documents) {
        state.rows.mapNotNull { row ->
            val loaded = documents[row.id()]
            if (loaded == null && row.id() !in runningReplies) return@mapNotNull null
            val cleanedText = stripInternalDirectives(row.text())
            if (loaded?.source != cleanedText) MarkdownRequest(row.id(), cleanedText) else null
        }
    })
    suspend fun prepareReply(request: MarkdownRequest) {
        markdown.prepare(request) { id ->
            val anchor = replyAnchor(id)
            id in runningReplies || list.layoutInfo.visibleItemsInfo.any { item ->
                val key = item.key as? String
                key == anchor || key?.startsWith("$anchor/") == true
            }
        }
    }
    val answers = remember(state.rows) {
        state.rows.asSequence().flatMap { it.questionReplies().asSequence() }
            .map { QuestionKey(it.itemId(), it.index(), it.question()) }.toSet()
    }
    val threshold = with(LocalDensity.current) { 64.dp.roundToPx() }
    val nearEnd by remember(list, threshold) { derivedStateOf { list.nearEnd(threshold) } }
    var following by rememberSaveable(state.threadId) { mutableStateOf(true) }
    val reading = rememberSaveable(state.threadId, state.connection.profileId, saver = ConversationReadingState.Saver) {
        ConversationReadingState()
    }
    var heldSentMessage by remember(state.threadId, state.connection.profileId) { mutableStateOf<String?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var hasDragged by remember { mutableStateOf(false) }
    var focusedActivity by remember { mutableStateOf<String?>(null) }
    var pendingQuestion by remember { mutableStateOf<QuestionTarget?>(null) }
    val latestReply = state.rows.lastOrNull { it.type() == "agentMessage" }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val markResultSeen by rememberUpdatedState(onResultSeen)
    val readableResult = unreadTurn?.takeIf {
        state.ready && state.history.loaded && !state.history.loading && state.latestTurn == it &&
            state.activeTurn.isEmpty() && (state.latestStatus == "completed" || state.latestStatus == "failed")
    }
    val resultReply = latestReply?.takeIf { it.turnId() == readableResult && !it.questionFallback() }
    val preparedResult = resultReply?.let { documents[it.id()] }
    val replyReady = remember(listItems, resultReply, preparedResult) {
        if (resultReply == null) true else {
            val text = stripInternalDirectives(resultReply.text())
            text.isBlank() || preparedResult?.source == text && listItems.asReversed().any {
                it is ConversationListItem.ReplyFooter && it.row.id() == resultReply.id() &&
                    it.row.revision() == resultReply.revision()
            }
        }
    }
    LaunchedEffect(lifecycle, list, readableResult, replyReady) {
        if (readableResult == null || !replyReady) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                list.layoutInfo.visibleItemsInfo.isNotEmpty() && list.nearEnd(0) && !list.isScrollInProgress
            }.collectLatest { atEnd ->
                if (atEnd) {
                    delay(250)
                    markResultSeen(readableResult)
                }
            }
        }
    }
    val thinking = state.responseStartedAt != null &&
        (state.activeTurn.isEmpty() || state.rows.none { it.turnId() == state.activeTurn &&
            it.type() == "agentMessage" && it.text().isNotBlank() })
    val turnOutcome = if (state.activeTurn.isNotEmpty() || thinking) null else when (state.latestStatus) {
        "interrupted", "cancelled" -> "本轮已停止"
        "failed", "systemError" -> "本轮执行失败"
        else -> null
    }
    val replyMark = latestReply?.let { "${it.id()}:${it.revision()}:${it.text().length}" }.orEmpty()
    val latestReplyMark by rememberUpdatedState(replyMark)
    var seenReply by rememberSaveable(state.threadId, profile) { mutableStateOf(replyMark) }
    var jumpRequested by remember { mutableStateOf(false) }
    var pulledToRefresh by remember(state.threadId) { mutableStateOf(false) }
    val historyOffset = if (state.history.hasEarlierMessagesControl()) 1 else 0
    SideEffect {
        reading.capture = {
            if (following) null else reading.pending ?: list.captureReadingPosition(listItems, historyOffset)
        }
    }
    val userScroll = remember(list, onImmersiveChange) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    hasDragged = true
                    following = false
                    reading.pending = null
                    heldSentMessage = null
                    jumpRequested = false
                    if (available.y < -18f && list.firstVisibleItemIndex > 0) onImmersiveChange(true)
                    else if (available.y > 14f) onImmersiveChange(false)
                }
                return Offset.Zero
            }
        }
    }
    fun loadEarlier() {
        following = false
        reading.pending = null
        heldSentMessage = null
        state.sentMessageToReveal?.let { onSentMessageHandled(it.id) }
        // Stable list keys preserve the current item even if the user scrolls during the fetch.
        actions.onLoadEarlier()
    }

    fun completedUsage(row: Timeline.RenderRow): String {
        if (row.id() != latestReply?.id() || row.turnId() != state.latestTurn || row.turnId() == state.activeTurn) return ""
        return listOfNotNull(
            state.completedResponse?.takeIf { it.turnId == row.turnId() }?.let { "用时 ${it.elapsedSeconds}s" },
            state.latestRequestTokens.takeIf { it > 0 }?.let { "$it Token" },
        ).joinToString(" · ")
    }

    LaunchedEffect(markdown) {
        snapshotFlow { markdownRequests }.conflate().collect { requests ->
            requests.forEach { prepareReply(it) }
        }
    }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> {
                    dragging = true
                    hasDragged = true
                    following = false
                    reading.pending = null
                    heldSentMessage = null
                    jumpRequested = false
                }
                is DragInteraction.Stop, is DragInteraction.Cancel -> dragging = false
                else -> Unit
            }
        }
    }
    LaunchedEffect(list, dragging, hasDragged) {
        if (!dragging && hasDragged) snapshotFlow { list.isScrollInProgress }.collect { moving ->
            if (!moving && hasDragged) {
                hasDragged = false
                if (!list.canScrollForward) {
                    following = true
                    onImmersiveChange(false)
                }
            }
        }
    }
    val sentMessage = state.sentMessageToReveal
    val restore = reading.pending
    LaunchedEffect(restore, listItems, historyOffset, focusRowId, sentMessage, following) {
        if (restore == null) return@LaunchedEffect
        if (focusRowId != null || sentMessage != null || following) {
            reading.pending = null
            return@LaunchedEffect
        }
        val index = restore.findIndex(listItems)
        if (index < 0) {
            // The saved message can fall outside the cached history after a cold restart.
            if (state.history.loaded && !state.history.loading && !state.history.canLoadEarlier) reading.pending = null
            return@LaunchedEffect
        }
        val item = listItems[index]
        val waiting = item as? ConversationListItem.AwaitingReply
        if (waiting != null && (item.key != restore.key || restore.offsetFraction > 0f) &&
            documents[waiting.request.rowId]?.source != waiting.request.source) {
            // Rebuild the saved Markdown section before restoring within it.
            markdown.prepare(waiting.request) { it == waiting.request.rowId }
            return@LaunchedEffect
        }
        list.restoreReadingPosition(index + historyOffset, item.key,
            if (item.key == restore.key) restore.offsetFraction else 0f)
        reading.pending = null
    }
    LaunchedEffect(list, following, focusRowId, dragging, sentMessage) {
        if (following && !dragging && focusRowId == null && sentMessage == null) {
            snapshotFlow { list.followOffset() to latestReplyMark }.conflate().collect { (offset, reply) ->
                // Wait for an actual measured change. Some token updates fit on the same line.
                if (offset != 0) {
                    withFrameNanos { }
                    if (!list.isScrollInProgress && list.followOffset() != 0) list.moveToEnd()
                }
                seenReply = reply
                if (offset != 0) delay(66)
            }
        }
    }
    LaunchedEffect(headerScroll, listItems.isEmpty()) {
        if (headerScroll == 0 || listItems.isEmpty()) return@LaunchedEffect
        jumpRequested = true
        onHeaderScrollConsumed()
    }
    LaunchedEffect(jumpRequested) {
        if (jumpRequested) {
            reading.pending = null
            heldSentMessage = null
            sentMessage?.let { onSentMessageHandled(it.id) }
            list.moveToEnd()
            if (jumpRequested) following = true
            jumpRequested = false
        }
    }
    LaunchedEffect(state.history.loading, pulledToRefresh) {
        if (!state.history.loading) pulledToRefresh = false
    }
    LaunchedEffect(focusRowId, entries, listItems, historyOffset) {
        if (focusRowId != null) {
            val target = entries.firstOrNull { entry ->
                when (entry) {
                    is ConversationEntry.Message -> entry.row.id() == focusRowId
                    is ConversationEntry.Group -> entry.rows.any { it.id() == focusRowId }
                }
            }
            val itemIndex = if (target != null) listItems.indexOfFirst { it.key == target.key } else -1
            if (itemIndex >= 0) {
                following = false
                focusedActivity = if (target is ConversationEntry.Group) focusRowId else null
                list.scrollToItem(itemIndex + historyOffset)
                onFocusConsumed()
            }
        }
    }
    val sentAnchorId = sentMessage?.id ?: heldSentMessage
    LaunchedEffect(sentMessage, sentAnchorId, listItems, historyOffset, focusRowId, dragging) {
        val id = sentAnchorId ?: return@LaunchedEffect
        if (dragging || focusRowId != null) {
            heldSentMessage = null
            if (sentMessage != null) onSentMessageHandled(id)
            return@LaunchedEffect
        }
        val key = replyAnchor(id)
        if (sentMessage == null && list.layoutInfo.visibleItemsInfo.any { it.key == key }) return@LaunchedEffect
        val index = listItems.indexOfFirst { it.key == key }
        if (index >= 0) {
            if (sentMessage != null) {
                // A steer can move when the desktop replaces streaming items with the completed turn.
                heldSentMessage = id.takeIf { sentMessage.keepInView }
                if (sentMessage.keepInView) {
                    following = false
                    hasDragged = false
                }
                // Following views resume at the tail when the receipt is consumed. The reply may
                // have filled the viewport already, so revealing the prompt would jump backward.
                if (!following) list.scrollToItem(index + historyOffset)
                onSentMessageHandled(id)
            } else {
                list.scrollToItem(index + historyOffset)
            }
        }
    }
    LaunchedEffect(answers, pendingQuestion) {
        val target = pendingQuestion
        if (target != null && target.key in answers) pendingQuestion = null
    }

    Box(modifier.fillMaxSize()) {
        PullToRefreshBox(isRefreshing = pulledToRefresh && state.history.loading && state.history.loaded,
            onRefresh = {
                pulledToRefresh = true
                if (state.history.canLoadEarlier) loadEarlier() else actions.onRetryHistory()
            }, modifier = Modifier.fillMaxSize()) {
            val restoring = restore != null && restore.findIndex(listItems) >= 0
            LazyColumn(state = list, modifier = Modifier.fillMaxSize().alpha(if (restoring) 0f else 1f).nestedScroll(userScroll),
                contentPadding = PaddingValues(start = CodexSpacing.pageHorizontal, end = CodexSpacing.pageHorizontal,
                    top = CodexSpacing.small, bottom = 84.dp),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                if (historyOffset != 0) item(key = "chat-history") {
                    EarlierMessages(state.history, actions.copy(onLoadEarlier = ::loadEarlier))
                }
                items(listItems, key = { it.key }, contentType = { it.contentType }) { item ->
                    when (item) {
                        is ConversationListItem.DateMarker -> ConversationDate(item.epochMs)
                        is ConversationListItem.Block -> SelectableMarkdownBlock(item.value, item.partial)
                        is ConversationListItem.ReplyContent -> SelectableMarkdownReply(item.value, item.partial)
                        is ConversationListItem.StreamingTail -> Text(
                            item.text,
                            color = colors.textPrimary,
                            style = CodexTypography.bodyChat,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                        )
                        is ConversationListItem.AwaitingReply -> {
                            if (item.request.rowId !in runningReplies) {
                                LaunchedEffect(markdown, item.request) { prepareReply(item.request) }
                            }
                            Text(
                                item.request.source.take(800).trimEnd().dropLastWhile { it.isHighSurrogate() }
                                    .ifBlank { "正在接收回复…" },
                                color = colors.textSecondary,
                                style = CodexTypography.bodyChat, maxLines = 8, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        is ConversationListItem.ReplyFooter -> {
                            val row = item.row
                            Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                                AssistantReplyFooter(row, state.ready, "thread/fork" in state.methods,
                                    "thread/revert" in state.methods, state.activeTurn.isEmpty(), actions, answers, completedUsage(row)) { question, option ->
                                    pendingQuestion = QuestionTarget(row.id(), question, option)
                                }
                            }
                        }
                        is ConversationListItem.Original -> when (val entry = item.entry) {
                            is ConversationEntry.Group -> TimelineActivityGroup(entry.rows, state.activeTurn, actions, focusedActivity,
                                state.responseStartedAt, state.completedThinking)
                            is ConversationEntry.Message -> {
                                val row = entry.row
                                if (row.type() == "userMessage") UserBubble(row, thumbnails, actions)
                                else Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                                    val streaming = row.isStreamingReply(state.activeTurn)
                                    val displayText = remember(row.text()) { stripInternalDirectives(row.text()) }
                                    if (!row.questionFallback() && (displayText.isNotBlank() || streaming)) MarkdownRenderer(displayText, streaming)
                                    if (!streaming && (row.settled() || row.questions().isNotEmpty())) {
                                        AssistantReplyFooter(row, state.ready, "thread/fork" in state.methods,
                                            "thread/revert" in state.methods, state.activeTurn.isEmpty(), actions, answers, completedUsage(row)) { question, option ->
                                            pendingQuestion = QuestionTarget(row.id(), question, option)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val hasOngoingGroup = state.activeTurn.isNotEmpty() && entries.any {
                    it is ConversationEntry.Group && it.rows.any { r -> r.turnId() == state.activeTurn && !r.settled() }
                }
                if (thinking && !hasOngoingGroup) item("chat-thinking") {
                    ThinkingStatus(checkNotNull(state.responseStartedAt), "")
                }
                if (turnOutcome != null) item("chat-turn-outcome") {
                    Text(turnOutcome, style = CodexTypography.captionMeta, color = colors.textSecondary)
                }
            }
        }
        if (projection?.first?.isEmpty() == true && !thinking &&
            state.history.loaded && !state.history.loading && state.history.error.isEmpty()) {
            Column(
                modifier = Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
            ) {
                Text("开始和 Codex 对话", style = CodexTypography.screenTitle, color = colors.textPrimary)
                Text("点击下方常用指令快速起步，或直接输入 / 语音提问", style = CodexTypography.captionMeta, color = colors.textSecondary)
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = CodexSpacing.grid),
                    verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                ) {
                    builtInPrompts.take(4).forEach { template ->
                        Surface(
                            onClick = { actions.onStarterPrompt(template.prompt) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = CodexShapes.card,
                            color = colors.surfaceBase,
                            border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
                        ) {
                            Column(Modifier.padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.small)) {
                                Text(template.title, style = CodexTypography.bodyDefault, color = colors.textPrimary)
                                Text(template.prompt, style = CodexTypography.captionMeta, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
        var showOutline by remember { mutableStateOf(false) }
        val hasOutline = remember(entries) {
            entries.asSequence().filterIsInstance<ConversationEntry.Message>()
                .filter { it.row.type() == "userMessage" }.take(3).count() == 3
        }
        if (!following && !nearEnd && entries.isNotEmpty()) {
            val hasUnreadReply = seenReply != replyMark
            Row(
                modifier = Modifier.align(Alignment.BottomEnd)
                    .padding(end = CodexSpacing.pageHorizontal, bottom = CodexSpacing.small),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasOutline) {
                    Surface(
                        onClick = { showOutline = true },
                        color = colors.surfaceBase,
                        contentColor = colors.textPrimary,
                        shape = CodexShapes.pill,
                        shadowElevation = 2.dp,
                        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
                    ) {
                        Row(
                            Modifier.heightIn(min = 48.dp).padding(horizontal = CodexSpacing.compact),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.FormatListBulleted, null, Modifier.size(15.dp))
                            Text("对话目录", style = CodexTypography.captionMeta)
                        }
                    }
                }
                Surface(
                    onClick = { jumpRequested = true },
                    color = if (hasUnreadReply) colors.accentSoftBg else colors.surfaceBase,
                    contentColor = colors.accentPrimary,
                    shape = CodexShapes.pill,
                    shadowElevation = 2.dp,
                    border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
                ) {
                    Row(
                        Modifier.heightIn(min = 48.dp).padding(horizontal = CodexSpacing.compact),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
                    ) {
                        Icon(Icons.Rounded.ArrowDownward, null, Modifier.size(15.dp))
                        Text(if (hasUnreadReply) "有新回复" else "回到最新", style = CodexTypography.captionMeta)
                    }
                }
            }
        }
        if (showOutline) {
            val turnOutline = remember(entries) { extractTurnOutline(entries) }
            ModalBottomSheet(
                onDismissRequest = { showOutline = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = colors.surfaceBase,
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal, vertical = CodexSpacing.small),
                    verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                ) {
                    Text("对话目录", style = CodexTypography.screenTitle, color = colors.textPrimary)
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                        verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
                        contentPadding = PaddingValues(bottom = CodexSpacing.large),
                    ) {
                        items(turnOutline.asReversed(), key = { it.messageKey }) { item ->
                            Surface(
                                onClick = {
                                    showOutline = false
                                    val position = listItems.indexOfFirst { it.key == item.messageKey }
                                    if (position >= 0) {
                                        following = false
                                        reading.pending = null
                                        heldSentMessage = null
                                        sentMessage?.let { onSentMessageHandled(it.id) }
                                        list.requestScrollToItem(position + historyOffset)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                                shape = CodexShapes.card,
                                color = colors.surfaceElevated,
                            ) {
                                Row(
                                    Modifier.padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.small),
                                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text("#${item.index}", style = CodexTypography.captionMeta, color = colors.accentPrimary)
                                    Text(item.preview, Modifier.weight(1f), style = CodexTypography.bodyDefault, color = colors.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    pendingQuestion?.let { target ->
        InlineQuestionSheet(target, state.ready, state.composer.sending, state.actionError, onDismiss = { pendingQuestion = null },
            onReply = { actions.onAnswer(target.item, target.question.index(), it) })
    }
}

private fun LazyListState.nearEnd(threshold: Int): Boolean {
    val visible = layoutInfo.visibleItemsInfo.lastOrNull() ?: return true
    return visible.index == layoutInfo.totalItemsCount - 1 && visible.offset + visible.size <= layoutInfo.viewportEndOffset + threshold
}

/** Zero means the measured content already fits. A negative value identifies an offscreen tail. */
private fun LazyListState.followOffset(): Int {
    if (!canScrollForward) return 0
    val viewport = layoutInfo
    val tail = viewport.visibleItemsInfo.lastOrNull() ?: return 0
    val finalIndex = viewport.totalItemsCount - 1
    if (tail.index < finalIndex) return -viewport.totalItemsCount
    return (tail.offset + tail.size + viewport.afterContentPadding - viewport.viewportEndOffset).coerceAtLeast(0)
}

private suspend fun LazyListState.moveToEnd() {
    val index = layoutInfo.totalItemsCount - 1
    if (index < 0) return
    if (layoutInfo.visibleItemsInfo.lastOrNull()?.index != index) scrollToItem(index)
    val viewport = layoutInfo
    val tail = viewport.visibleItemsInfo.lastOrNull()?.takeIf { it.index == index } ?: return
    val remaining = tail.offset + tail.size + viewport.afterContentPadding - viewport.viewportEndOffset
    if (remaining > 0) scrollBy(remaining.toFloat())
}

@Composable
private fun InlineChangesCard(
    files: List<local.codex.remote.data.model.DiffFile>,
    onOpenDiffFile: (String) -> Unit,
) {
    val colors = CodexTheme.colors
    val added = remember(files) { files.sumOf { it.added } }
    val deleted = remember(files) { files.sumOf { it.removed } }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = CodexShapes.card,
        color = colors.surfaceBase,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
    ) {
        Column(
            Modifier.padding(CodexSpacing.compact),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
        ) {
            Row(
                Modifier.fillMaxWidth().clickable { onOpenDiffFile(files.first().path) },
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("文件变更 · ${files.size} 个文件", Modifier.weight(1f), style = CodexTypography.sectionLabel, color = colors.textPrimary)
                if (added > 0) Text("+$added", style = CodexTypography.captionMeta, color = colors.diffAddText)
                if (deleted > 0) Text("-$deleted", style = CodexTypography.captionMeta, color = colors.diffDelText)
            }
            files.take(3).forEach { file ->
                Row(
                    Modifier.fillMaxWidth().clip(CodexShapes.badge).background(colors.surfaceElevated)
                        .clickable { onOpenDiffFile(file.path) }
                        .padding(horizontal = CodexSpacing.small, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(file.path, Modifier.weight(1f), style = CodexTypography.codeBlock, color = colors.textPrimary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (file.added > 0) Text("+${file.added}", style = CodexTypography.captionMeta, color = colors.diffAddText)
                    if (file.removed > 0) Text("-${file.removed}", style = CodexTypography.captionMeta, color = colors.diffDelText)
                }
            }
            if (files.size > 3) {
                TextButton(onClick = { onOpenDiffFile(files.first().path) }) {
                    Text("查看全部 ${files.size} 个变更文件")
                }
            }
        }
    }
}

@Composable
private fun ThinkingStatus(started: Long, reasoning: String) {
    val colors = CodexTheme.colors
    val elapsed by produceState(0L, started) {
        while (true) {
            value = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0) / 1_000
            delay(1_000)
        }
    }
    Column(Modifier.fillMaxWidth().padding(vertical = CodexSpacing.small),
        verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
            StreamPulse()
            Text("正在思考 · ${elapsed}s", style = CodexTypography.captionMeta, color = colors.textSecondary)
        }
        if (reasoning.isNotBlank()) Text(reasoning.takeLast(500).lineSequence().toList().takeLast(3).joinToString("\n"),
            style = CodexTypography.bodyDefault, color = colors.textSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ConversationDate(epochMs: Long) {
    val colors = CodexTheme.colors
    val label = remember(epochMs) {
        val time = java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneId.systemDefault())
        val today = java.time.LocalDate.now(time.zone)
        val clock = time.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        when (time.toLocalDate()) {
            today -> "今天 $clock"
            today.minusDays(1) -> "昨天 $clock"
            else -> time.format(java.time.format.DateTimeFormatter.ofPattern(if (time.year == today.year) "M月d日 HH:mm" else "yyyy年M月d日 HH:mm"))
        }
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(label, Modifier.background(colors.surfaceElevated, CodexShapes.pill)
            .padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.grid),
            style = CodexTypography.captionMeta, color = colors.textSecondary)
    }
}

@Suppress("DEPRECATION")
@Composable
private fun UserBubble(row: Timeline.RenderRow, thumbnails: MessageThumbnails, actions: ChatMessageActions) {
    val colors = CodexTheme.colors
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val rawBody = row.bodyText()
    val text = remember(rawBody) { cleanUserPromptText(rawBody) }
    val injectedAttachments = remember(rawBody) { extractInjectedAttachments(rawBody) }
    var menu by remember(row.id()) { mutableStateOf(false) }
    val openMenu = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        menu = true
    }
    val options = if (text.isBlank()) Modifier else Modifier.pointerInput(row.id()) {
        detectTapGestures(onLongPress = { openMenu() })
    }.semantics { onLongClick(label = "消息快捷操作") { openMenu(); true } }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val maximum = maxWidth * .82f
        Surface(Modifier.align(Alignment.CenterEnd).widthIn(max = maximum).then(options),
            shape = CodexShapes.userBubble, color = colors.accentSoftBg,
            border = BorderStroke(CodexSpacing.hairline, colors.accentPrimary.copy(alpha = 0.16f)),
            contentColor = colors.textPrimary) {
            Column(Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                if (text.isNotEmpty()) {
                    if (text.startsWith("> ")) MarkdownRenderer(text)
                    else Text(text, style = CodexTypography.bodyChat)
                }
                if (row.media().isEmpty() && injectedAttachments.isNotEmpty()) {
                    injectedAttachments.forEach { label ->
                        Row(Modifier.clip(CodexShapes.badge).background(colors.surfaceBase).padding(horizontal = CodexSpacing.small, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Image, null, Modifier.size(15.dp), tint = colors.textSecondary)
                            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.textSecondary,
                                style = CodexTypography.captionMeta)
                        }
                    }
                }
                val images = row.media().filter { it.kind() == "image" && it.imageData().isNotEmpty() }
                if (images.isNotEmpty()) {
                    images.chunked(3).forEachIndexed { index, cluster ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                            cluster.forEachIndexed { position, image ->
                                MessageThumbnail(image, thumbnails, row.id(), row.revision(), index * 3 + position, Modifier.weight(1f)) {
                                    actions.onOpenAttachedImage(image)
                                }
                            }
                            repeat(3 - cluster.size) { Box(Modifier.weight(1f)) }
                        }
                    }
                }
                row.media().filter { it.kind() != "image" || it.imageData().isEmpty() }.forEach { part ->
                    val icon = when (part.kind()) { "image" -> Icons.Rounded.Image; "audio" -> Icons.Rounded.AudioFile; else -> Icons.Rounded.InsertDriveFile }
                    Row(Modifier.clip(CodexShapes.badge).background(colors.surfaceBase).padding(CodexSpacing.small),
                        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid), verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, Modifier.size(16.dp), tint = colors.textSecondary)
                        Text(part.name(), maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.textSecondary,
                            style = CodexTypography.captionMeta)
                    }
                }
                if (row.clipped()) TextButton(onClick = { actions.onOpenOutput(row) }) { Text("查看完整消息") }
            }
        }
        Box(Modifier.align(Alignment.TopEnd)) {
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("复制消息") }, onClick = { menu = false; clipboard.setText(AnnotatedString(text)) })
                DropdownMenuItem(text = { Text("编辑并重发") }, onClick = { menu = false; actions.onEdit(text) })
                DropdownMenuItem(text = { Text("引用消息") }, onClick = { menu = false; actions.onQuote(text) })
            }
        }
    }
}

@Composable
private fun MessageThumbnail(media: Timeline.MessageMedia, cache: MessageThumbnails, row: String, revision: Long,
    index: Int, modifier: Modifier, onClick: () -> Unit) {
    val colors = CodexTheme.colors
    val thumbnail by produceState<ImageBitmap?>(null, cache, media.imageData()) {
        value = cache.decode(row, revision, index, media.imageData())
    }
    Surface(onClick = onClick, modifier = modifier.aspectRatio(1f), shape = CodexShapes.card,
        color = colors.surfaceElevated, enabled = thumbnail != null) {
        val decoded = thumbnail
        if (decoded != null) Image(decoded, "预览${media.name()}", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Image, media.name(), Modifier.size(20.dp)) }

    }
}

private class MessageThumbnails {
    private data class Key(val item: String, val revision: Long, val index: Int, val source: String)
    private val decoded = object : android.util.LruCache<Key, ImageBitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: Key, value: ImageBitmap): Int = value.width * value.height * 4 + key.source.length * 2
    }
    private val worker = Dispatchers.Default.limitedParallelism(1)

    suspend fun decode(item: String, revision: Long, index: Int, source: String): ImageBitmap? =
        withContext(worker) {
            val key = Key(item, revision, index, source)
            decoded.get(key) ?: decodeThumbnail(source)?.asImageBitmap()?.also { decoded.put(key, it) }
        }
}

private fun decodeThumbnail(data: String): Bitmap? = try {
    val payload = Base64.decode(data.substringAfter(','), Base64.NO_WRAP)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(payload, 0, payload.size, bounds)
    if (bounds.outWidth !in 1..32_768 || bounds.outHeight !in 1..32_768 || bounds.outMimeType == null ||
        !data.startsWith("data:${bounds.outMimeType};base64,")) null
    else {
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 320) sample *= 2
        BitmapFactory.decodeByteArray(payload, 0, payload.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
} catch (_: IllegalArgumentException) { null }

@Suppress("DEPRECATION")
@Composable
private fun AssistantReplyFooter(
    row: Timeline.RenderRow,
    ready: Boolean,
    canFork: Boolean,
    canRevert: Boolean,
    idle: Boolean,
    actions: ChatMessageActions,
    answers: Set<QuestionKey>,
    usage: String,
    openQuestion: (ConversationQuestions.Question, String?) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val colors = CodexTheme.colors
    var copied by remember(row.id()) { mutableStateOf(0) }
    LaunchedEffect(copied) { if (copied > 0) { delay(1_400); copied = 0 } }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
        row.questions().forEach { question ->
            val answered = QuestionKey(row.id(), question.index(), question.title()) in answers
            Surface(Modifier.fillMaxWidth(), color = colors.surfaceBase, shape = CodexShapes.card,
                border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle)) {
                Column(Modifier.padding(CodexSpacing.compact), verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    MarkdownRenderer(question.title())
                    if (answered) Text("已回答", color = colors.textSecondary, style = CodexTypography.captionMeta)
                    else {
                        question.options().forEach { option ->
                            OutlinedButton(onClick = { openQuestion(question, option) }, enabled = ready, modifier = Modifier.fillMaxWidth(),
                                shape = CodexShapes.card) { Text(option, modifier = Modifier.fillMaxWidth()) }
                        }
                        TextButton(onClick = { openQuestion(question, null) }, enabled = ready) {
                            Text(if (question.options().isEmpty()) "填写回答" else "自己填写")
                        }
                    }
                }
            }
        }
        if (row.outputDeferred() || row.clipped() || row.settled() && row.text().length > 6_000) {
            TextButton(onClick = { actions.onOpenOutput(row) }) { Text("查看完整回复") }
        }
        val cleanReply = remember(row.text()) { stripInternalDirectives(row.text()) }
        AnimatedVisibility(row.settled() && cleanReply.isNotBlank(), enter = fadeIn() + slideInVertically { it / 4 }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = {
                    clipboard.setText(AnnotatedString(cleanReply))
                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    copied++
                }) { Icon(if (copied > 0) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                    if (copied > 0) "已复制" else "复制全文", Modifier.size(18.dp),
                    tint = if (copied > 0) colors.statusOnline else colors.textSecondary) }
                TextButton(onClick = { actions.onQuote(cleanReply) }) {
                    Icon(Icons.AutoMirrored.Rounded.Reply, null, Modifier.size(18.dp), tint = colors.textSecondary)
                    Text("引用回复", color = colors.textSecondary, modifier = Modifier.padding(start = CodexSpacing.grid))
                }
                if (row.turnId().isNotEmpty() && canFork) {
                    IconButton(onClick = { actions.onBranch(row.turnId()) }, enabled = ready) {
                        Icon(Icons.Rounded.Share, "从此轮分支", Modifier.size(18.dp),
                            tint = colors.textSecondary.copy(alpha = if (ready) 1f else .60f))
                    }
                }
                if (row.turnId().isNotEmpty() && canRevert) {
                    val enabled = ready && idle
                    IconButton(onClick = { actions.onRevert(row.turnId()) }, enabled = enabled) {
                        Icon(Icons.Rounded.Restore, "回退至此轮前", Modifier.size(18.dp),
                            tint = colors.textSecondary.copy(alpha = if (enabled) 1f else .60f))
                    }
                }
            }
        }
        if (usage.isNotBlank() && row.settled()) {
            Text(usage, style = CodexTypography.captionMeta, color = colors.textSecondary)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InlineQuestionSheet(
    target: QuestionTarget,
    ready: Boolean,
    submitting: Boolean,
    error: String,
    onDismiss: () -> Unit,
    onReply: (String) -> Unit,
) {
    val colors = CodexTheme.colors
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    var selected by remember(target) { mutableStateOf(target.option) }
    var custom by remember(target) { mutableStateOf("") }
    var attempted by remember(target) { mutableStateOf(false) }
    val current = (selected ?: custom).trim()
    LaunchedEffect(selected) {
        if (selected == null) {
            withFrameNanos { }
            focus.requestFocus()
            keyboard?.show()
        }
    }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true,
        confirmValueChange = { !submitting || it != SheetValue.Hidden })
    ModalBottomSheet(onDismissRequest = { if (!submitting) onDismiss() }, sheetState = sheet,
        shape = CodexShapes.sheet, containerColor = colors.surfaceBase, tonalElevation = 0.dp) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(CodexSpacing.pageHorizontal),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
            Text("回答 Codex", style = CodexTypography.displayTitle)
            MarkdownRenderer(target.question.title())
            target.question.options().forEach { option ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(CodexShapes.card)
                    .background(if (selected == option) colors.accentSoftBg else colors.surfaceElevated)
                    .selectable(selected = selected == option, enabled = !submitting, role = Role.RadioButton, onClick = {
                        selected = option
                        keyboard?.hide()
                    }).padding(horizontal = CodexSpacing.compact), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    RadioButton(selected == option, onClick = null, enabled = !submitting)
                    Text(option, style = CodexTypography.bodyDefault)
                }
            }
            if (target.question.options().isNotEmpty()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(CodexShapes.card)
                    .background(if (selected == null) colors.accentSoftBg else colors.surfaceElevated)
                    .selectable(selected = selected == null, enabled = !submitting, role = Role.RadioButton, onClick = { selected = null })
                    .padding(horizontal = CodexSpacing.compact), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                    RadioButton(selected == null, onClick = null, enabled = !submitting)
                    Text("自己填写", style = CodexTypography.bodyDefault)
                }
            }
            if (selected == null) OutlinedTextField(custom, { custom = it }, label = { Text("输入你的回答") },
                enabled = !submitting, maxLines = 5, modifier = Modifier.fillMaxWidth().focusRequester(focus), shape = CodexShapes.field)
            if (attempted && error.isNotEmpty()) Text(error, style = CodexTypography.bodyDefault, color = colors.diffDelText)
            Button(onClick = {
                keyboard?.hide()
                attempted = true
                onReply(current)
            }, enabled = ready && !submitting && current.isNotEmpty(), shape = CodexShapes.field, modifier = Modifier.fillMaxWidth()) {
                if (submitting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                else Text("发送回答")
            }
        }
    }
}
