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
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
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
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.NorthWest
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.codex.remote.ConversationQuestions
import local.codex.remote.Timeline
import local.codex.remote.data.local.builtInPrompts
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.ui.components.MarkdownRenderer
import local.codex.remote.ui.components.SelectableMarkdownBlock
import local.codex.remote.ui.components.SelectableMarkdownReply
import local.codex.remote.ui.components.StreamPulse
import local.codex.remote.ui.components.StreamingMarkdownDocument
import local.codex.remote.ui.components.StyledText
import local.codex.remote.ui.components.compactPreview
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
    val onOpenOutput: (Timeline.RenderRow) -> Unit,
    val onOpenImage: (Timeline.RenderRow) -> Unit,
    val onOpenAttachedImage: (Timeline.MessageMedia) -> Unit = {},
    val onRetryHistory: () -> Unit = onLoadEarlier,
    val onEdit: (String) -> Unit = {},
    val onOpenDiffFile: (String) -> Unit = {},
    val onStarterPrompt: (String) -> Unit = {},
)

internal sealed interface ConversationEntry {
    val key: String
    data class Message(val row: Timeline.RenderRow) : ConversationEntry { override val key = "message/${row.id()}" }
    data class Group(override val key: String, val rows: List<Timeline.RenderRow>) : ConversationEntry {
        fun isRunning(activeTurn: String): Boolean = activeTurn.isNotEmpty() && rows.firstOrNull()?.turnId() == activeTurn
    }
}

// Prompt/directive sanitization unified in MessageProjector.kt

internal data class TurnOutlineEntry(val index: Int, val messageKey: String, val preview: String)

internal fun extractTurnOutline(entries: List<ConversationEntry>): List<TurnOutlineEntry> {
    val result = mutableListOf<TurnOutlineEntry>()
    var turnNumber = 0
    entries.forEach { entry ->
        if (entry is ConversationEntry.Message && entry.row.type() == "userMessage") {
            val preview = cleanUserPromptText(entry.row.text()).lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                ?.let { compactPreview(it).take(72) } ?: "图片 / 附件消息"
            turnNumber += 1
            result += TurnOutlineEntry(turnNumber, entry.key, preview)
        }
    }
    return result
}

private fun hiddenInternalReply(row: Timeline.RenderRow): Boolean =
    row.type() == "agentMessage" && !row.questionFallback() && row.questions().isEmpty() && isInternalDirectiveOnly(row.text())

private val processPhases = setOf("commentary", "partial_answer", "partialAnswer")

private fun Timeline.RenderRow.isProcessMessage() =
    type() == "agentMessage" && phase() in processPhases && !questionFallback() && questions().isEmpty()

internal fun conversationEntries(rows: List<Timeline.RenderRow>): List<ConversationEntry> {
    val result = mutableListOf<ConversationEntry>()
    val groupKeys = mutableSetOf<String>()
    var pending = mutableListOf<Timeline.RenderRow>()
    fun flushProcess() {
        val first = pending.firstOrNull() ?: return
        val turn = first.turnId()
        val base = if (turn.isEmpty()) "activity/${first.id()}" else "turn/$turn"
        val key = if (groupKeys.add(base)) base else "$base/${first.id()}"
        result += ConversationEntry.Group(key, pending)
        pending = mutableListOf()
    }
    for (row in rows) {
        if (!row.isChatMessage() || hiddenInternalReply(row)) continue
        if (row.isProcessMessage()) {
            if (pending.isNotEmpty() && (row.turnId().isEmpty() || pending.first().turnId() != row.turnId())) flushProcess()
            pending += row
        } else {
            flushProcess()
            result += ConversationEntry.Message(row)
        }
    }
    flushProcess()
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
        val previousEntry = published.lastOrNull()
        val oldTail = when (previousEntry) {
            is ConversationEntry.Message -> previousEntry.row
            is ConversationEntry.Group -> previousEntry.rows.lastOrNull().takeIf { previousEntry.isRunning(activeTurn) }
            null -> null
        }
        val canReuse = activeTurn == publishedTurn && tail != null && oldTail != null &&
            tail.id() == oldTail.id() && tail.phase() == oldTail.phase() && tail.isStreamingReply(activeTurn) && oldTail.isStreamingReply(activeTurn) &&
            oldTail === publishedRows.lastOrNull() && rows.size == publishedRows.size &&
            Timeline.sameRowPrefix(rows, publishedRows, rows.lastIndex) && !hiddenInternalReply(tail)
        val next = if (canReuse) {
            val entry = if (previousEntry is ConversationEntry.Group) {
                previousEntry.copy(rows = JoinedChatList(previousEntry.rows.withoutTail(), listOf(tail)))
            } else ConversationEntry.Message(tail)
            JoinedChatList(published.withoutTail(), listOf(entry))
        } else conversationEntries(rows)
        publishedRows = rows
        publishedTurn = activeTurn
        published = next
        return next
    }
}

internal data class QuestionKey(val item: String, val index: Int, val title: String)

internal class ChatRowIndex(
    val runningReplies: Set<String>,
    val answers: Set<QuestionKey>,
    val hasActiveText: Boolean,
    val latestReply: Timeline.RenderRow?,
    val replyMark: String,
    val resultReply: Timeline.RenderRow?,
)

// A streaming delta can arrive several times per frame. Collect row-dependent UI state in one
// backwards pass and stop checking historical reply text once the newest matches are known.
internal fun indexChatRows(rows: List<Timeline.RenderRow>, activeTurn: String, readableResult: String?): ChatRowIndex {
    val runningReplies = mutableSetOf<String>()
    val answers = mutableSetOf<QuestionKey>()
    var hasActiveText = false
    var latestReply: Timeline.RenderRow? = null
    var lastVisible: Timeline.RenderRow? = null
    var resultReply: Timeline.RenderRow? = null
    for (index in rows.indices.reversed()) {
        val row = rows[index]
        val replies = row.questionReplies()
        if (replies.isNotEmpty()) {
            replies.forEach { answers += QuestionKey(it.itemId(), it.index(), it.question()) }
        }
        if (row.type() != "agentMessage") continue
        if (activeTurn.isNotEmpty() && row.turnId() == activeTurn) {
            if (!row.questionFallback() && !row.settled()) runningReplies += row.id()
            if (!hasActiveText && row.text().isNotBlank()) hasActiveText = true
        }
        if (latestReply == null && !hiddenInternalReply(row)) {
            if (lastVisible == null) lastVisible = row
            if (row.phase() !in processPhases) latestReply = row
        }
        if (readableResult != null && resultReply == null && row.turnId() == readableResult &&
            row.phase() !in processPhases && !row.questionFallback() && stripInternalDirectives(row.text()).isNotBlank()
        ) resultReply = row
    }
    val mark = lastVisible?.let(::replyStamp).orEmpty()
    return ChatRowIndex(runningReplies, answers, hasActiveText, latestReply, mark, resultReply)
}

// Cache only an immutable prefix. Any earlier change (including an answer arriving
// while a reply streams) rebuilds the index and its ordered Markdown candidates.
internal class ChatRowProjector {
    private var previous = emptyList<Timeline.RenderRow>()
    private var turn = ""
    private var unread: String? = null
    private var index: ChatRowIndex? = null
    private var positions = emptyMap<String, Int>()

    fun update(rows: List<Timeline.RenderRow>, active: String, result: String?): ChatRowIndex {
        val cached = index
        val last = rows.lastOrNull()
        val old = previous.lastOrNull()
        val reusable = cached != null && active == turn && unread == result && last != null && old != null &&
            last.id() == old.id() && old.isStreamingReply(active) && last.isStreamingReply(active) &&
            last.phase() == old.phase() && old.questionReplies() == last.questionReplies() &&
            !last.questionFallback() && !old.questionFallback() && !hiddenInternalReply(last) &&
            old.text().isNotBlank() && last.text().isNotBlank() && cached.replyMark == replyStamp(old) &&
            result != active && previous.size == rows.size && Timeline.sameRowPrefix(previous, rows, rows.lastIndex)
        val next = if (reusable) {
            ChatRowIndex(cached.runningReplies, cached.answers, true,
                if (cached.latestReply === old) last else cached.latestReply, replyStamp(last), cached.resultReply)
        } else {
            positions = rows.indices.associateBy { rows[it].id() }
            indexChatRows(rows, active, result)
        }
        previous = rows
        turn = active
        unread = result
        index = next
        return next
    }

    fun requests(documents: Map<String, PreparedReply>): List<MarkdownRequest> {
        val ids = documents.keys + index?.runningReplies.orEmpty()
        return ids.mapNotNull(positions::get).sorted().mapNotNull { position ->
            val row = previous[position]
            if (row.isProcessMessage()) return@mapNotNull null
            val cleaned = stripInternalDirectives(row.text())
            if (documents[row.id()]?.source == cleaned) null else MarkdownRequest(row.id(), cleaned)
        }
    }
}

// An expanded group is ONE lazy item. Its children must not compete for the
// bounded list-level reply cache: evicting a still-composed card restarts its
// loader, which evicts another card and repeatedly replaces the final reply.
private val processParserDispatcher = Dispatchers.Default.limitedParallelism(2)

@Composable
private fun ProcessReply(row: Timeline.RenderRow, streaming: Boolean) {
    val text = remember(row.text()) { stripInternalDirectives(row.text()) }
    if (text.isBlank()) return
    val latest by rememberUpdatedState(text)
    // ProcessMessages keys each card by row ID. Closing it cancels the work and
    // releases its document. Keep a single incremental parser through deltas.
    val parsed by produceState<PreparedReply?>(null, row.id()) {
        val parser = StreamingMarkdownDocument()
        snapshotFlow { latest }.conflate().collect { source ->
            val blocks = withContext(processParserDispatcher) { parser.update(source) }
            value = PreparedReply(source, blocks)
        }
    }
    val ready = parsed?.takeIf { it.source == text && it.blocks.isNotEmpty() }
    if (ready == null) StyledText(text, streaming)
    else SelectableMarkdownReply(ready.blocks, streaming)
}

private fun replyStamp(row: Timeline.RenderRow) = "${row.id()}:${row.revision()}:${row.text().length}"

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
    unreadTurn: String? = null,
    onResultSeen: (String) -> Unit = {},
    jumpToLatest: Boolean = false,
    onJumpHandled: () -> Unit = {},
) {
    val colors = CodexTheme.colors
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
    if (projection == null || listItems.isEmpty() && !state.history.loaded && state.history.error.isEmpty()) {
        Box(modifier.fillMaxSize()) { EarlierMessages(state.history, actions) }
        return
    }
    val historyOffset = if (state.history.hasEarlierMessagesControl()) 1 else 0
    // Seed the first layout once. Subsequent items and text changes retain Compose's keyed scroll position.
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (listItems.lastIndex + historyOffset).coerceAtLeast(0))
    val scrollScope = rememberCoroutineScope()
    val readableResult = unreadTurn?.takeIf { it != state.activeTurn }
    val rowProjector = remember(entryProjector) { ChatRowProjector() }
    val rowIndex = remember(rowProjector, state.rows, state.activeTurn, readableResult) {
        rowProjector.update(state.rows, state.activeTurn, readableResult)
    }
    val runningReplies by rememberUpdatedState(rowIndex.runningReplies)
    val markdownRequests by rememberUpdatedState(remember(rowIndex, documents) {
        rowProjector.requests(documents)
    })
    suspend fun prepareReply(request: MarkdownRequest) {
        markdown.prepare(request) { id ->
            if (id in runningReplies) true else {
                val anchor = replyAnchor(id)
                list.layoutInfo.visibleItemsInfo.any { item ->
                    val key = item.key as? String ?: return@any false
                    key == anchor || key.startsWith("$anchor/")
                }
            }
        }
    }
    val answers = rowIndex.answers
    val threshold = with(LocalDensity.current) { 64.dp.roundToPx() }
    val nearEnd by remember(list, threshold) { derivedStateOf { list.nearEnd(threshold) } }
    val reading = rememberSaveable(state.threadId, state.connection.profileId, saver = ConversationReadingState.Saver) {
        ConversationReadingState()
    }
    var focusedActivity by remember { mutableStateOf<String?>(null) }
    var pendingQuestion by remember { mutableStateOf<QuestionTarget?>(null) }
    val latestReply = rowIndex.latestReply
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val markResultSeen by rememberUpdatedState(onResultSeen)
    val resultReply = rowIndex.resultReply
    val resultKeys = remember(listItems, resultReply) { resultReply?.let { resultContentKeys(listItems, it) }.orEmpty() }
    val atTextlessResult = readableResult != null && resultReply == null && readableResult == state.latestTurn &&
        state.history.loaded && !state.history.loading && state.latestStatus in setOf("completed", "failed", "systemError")
    val minimumVisible = with(LocalDensity.current) { 24.dp.roundToPx() }
    LaunchedEffect(lifecycle, list, readableResult, resultKeys, atTextlessResult, minimumVisible) {
        if (readableResult == null || (resultKeys.isEmpty() && !atTextlessResult)) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow {
                val viewport = list.layoutInfo
                reading.pending == null && !list.isScrollInProgress && viewport.visibleItemsInfo.any { item ->
                    val key = item.key as? String ?: return@any false
                    val replyVisible = key in resultKeys && resultContentVisible(item.offset, item.size,
                        viewport.viewportStartOffset, viewport.viewportEndOffset, minimumVisible)
                    val outcomeVisible = atTextlessResult && (key == "chat-turn-outcome" ||
                        item.index == viewport.totalItemsCount - 1 && list.nearEnd(0))
                    replyVisible || outcomeVisible
                }
            }.collectLatest { visible ->
                if (visible) {
                    delay(250)
                    markResultSeen(readableResult)
                }
            }
        }
    }
    val thinking = state.responseStartedAt != null && !rowIndex.hasActiveText
    val turnOutcome = if (state.activeTurn.isNotEmpty() || thinking) null else when (state.latestStatus) {
        "interrupted" -> interruptedOutcome(state.sidecar)
        "cancelled", "unverified" -> if (!state.ready) "连接恢复后核对本轮结果"
            else if (state.sidecar) "正在核对桌面进度 · 可下拉刷新"
            else "本轮结果待核实 · 可下拉刷新"
        "failed", "systemError" -> "本轮执行失败"
        else -> null
    }
    val replyMark = rowIndex.replyMark
    val latestReplyMark by rememberUpdatedState(replyMark)
    var seenReply by rememberSaveable(state.threadId, profile) { mutableStateOf(replyMark) }
    var pulledToRefresh by remember(state.threadId) { mutableStateOf(false) }
    SideEffect {
        reading.capture = { reading.pending ?: list.captureReadingPosition(listItems, historyOffset) }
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
    val restore = reading.pending
    val restoreIndex = restore?.findIndex(listItems) ?: -1
    LaunchedEffect(jumpToLatest, list) {
        if (jumpToLatest) {
            reading.pending = null
            list.moveToEnd()
            onJumpHandled()
        }
    }
    LaunchedEffect(restore, restoreIndex, listItems, historyOffset, focusRowId, jumpToLatest) {
        if (restore == null) return@LaunchedEffect
        if (jumpToLatest || focusRowId != null || restoreIndex < 0) {
            // Never chase a saved bookmark after the first scrollable layout is visible.
            reading.pending = null
            return@LaunchedEffect
        }
        val item = listItems[restoreIndex]
        val waiting = item as? ConversationListItem.AwaitingReply
        if (waiting != null && (item.key != restore.key || restore.offsetFraction > 0f) &&
            documents[waiting.request.rowId]?.source != waiting.request.source) {
            // Rebuild the saved Markdown section before restoring within it.
            markdown.prepare(waiting.request) { it == waiting.request.rowId }
            return@LaunchedEffect
        }
        list.restoreReadingPosition(restoreIndex + historyOffset, item.key,
            if (item.key == restore.key) restore.offsetFraction else 0f)
        reading.pending = null
    }
    LaunchedEffect(list) {
        snapshotFlow { (!list.canScrollForward && list.layoutInfo.visibleItemsInfo.isNotEmpty()) to latestReplyMark }
            .collect { (atEnd, reply) -> if (atEnd) seenReply = reply }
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
                focusedActivity = if (target is ConversationEntry.Group) focusRowId else null
                list.scrollToItem(itemIndex + historyOffset)
                onFocusConsumed()
            }
        }
    }
    LaunchedEffect(answers, pendingQuestion) {
        val target = pendingQuestion
        if (target != null && target.key in answers) pendingQuestion = null
    }

    BoxWithConstraints(modifier.fillMaxSize().padding(bottom = 6.dp)) {
        // Reserve space outside the scrolling content. Derive the threshold from
        // the parent so adding the controls cannot oscillate the viewport size.
        val showReadingBar = !nearEnd && maxHeight > 240.dp && entries.isNotEmpty()
        PullToRefreshBox(isRefreshing = pulledToRefresh && state.history.loading && state.history.loaded,
            onRefresh = {
                pulledToRefresh = true
                if (state.history.canLoadEarlier) actions.onLoadEarlier() else actions.onRetryHistory()
            }, modifier = Modifier.fillMaxSize().padding(bottom = if (showReadingBar) 48.dp else 0.dp)) {
            val restoring = !jumpToLatest && restoreIndex >= 0 && focusRowId == null
            LazyColumn(state = list, userScrollEnabled = !restoring,
                modifier = Modifier.fillMaxSize().alpha(if (restoring) 0f else 1f),
                contentPadding = PaddingValues(start = CodexSpacing.pageHorizontal, end = CodexSpacing.pageHorizontal,
                    top = CodexSpacing.pageHorizontal, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
                if (historyOffset != 0) item(key = "chat-history") {
                    EarlierMessages(state.history, actions)
                }
                items(listItems, key = { it.key }, contentType = { it.contentType }) { item ->
                    when (item) {
                        is ConversationListItem.DateMarker -> ConversationDate(item.epochMs)
                        is ConversationListItem.Block -> SelectableMarkdownBlock(item.value, item.partial)
                        is ConversationListItem.ReplyContent -> SelectableMarkdownReply(item.value, item.partial)
                        is ConversationListItem.StreamingTail -> Text(
                            remember(item.text) { compactPreview(item.text) },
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
                                remember(item.request) { compactPreview(item.request.source.take(800)).trimEnd().dropLastWhile { it.isHighSurrogate() } }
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
                            is ConversationEntry.Group -> ProcessMessages(entry, state.activeTurn, focusedActivity,
                                onFocusHandled = { focusedActivity = null }) { row ->
                                ProcessReply(row, row.isStreamingReply(state.activeTurn))
                            }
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
                val hasOngoingGroup = entries.any { it is ConversationEntry.Group && it.isRunning(state.activeTurn) }
                if (thinking && !hasOngoingGroup) item("chat-thinking") {
                    ThinkingStatus(checkNotNull(state.responseStartedAt), "")
                }
                if (turnOutcome != null) item("chat-turn-outcome") {
                    Text(turnOutcome, style = CodexTypography.captionMeta, color = colors.textSecondary)
                }
            }
        }
        if (projection?.first?.isEmpty() == true && !thinking &&
            state.history.loaded && !state.history.loading && state.history.error.isEmpty() && state.composer.text.isBlank()) {
            Column(
                modifier = Modifier.align(Alignment.Center).fillMaxWidth().verticalScroll(rememberScrollState()).padding(CodexSpacing.pageHorizontal),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
            ) {
                Text("开始和 Codex 对话", Modifier.fillMaxWidth(), style = CodexTypography.displayTitle, color = colors.textPrimary)
                Text("选择一条指令填入草稿，或直接输入消息", Modifier.fillMaxWidth(), style = CodexTypography.captionMeta, color = colors.textSecondary)
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = CodexSpacing.grid),
                ) {
                    builtInPrompts.take(4).forEach { template ->
                        androidx.compose.material3.HorizontalDivider(thickness = CodexSpacing.hairline, color = colors.borderSubtle)
                        Surface(
                            onClick = { actions.onStarterPrompt(template.prompt) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = CodexShapes.card,
                            color = colors.surfaceBase,
                        ) {
                            Row(Modifier.padding(vertical = 14.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(template.title, style = CodexTypography.bodyDefault, color = colors.textPrimary)
                                    Text(template.prompt, style = CodexTypography.captionMeta, color = colors.textSecondary,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Icon(Icons.Rounded.NorthWest, null, Modifier.size(18.dp), tint = colors.accentPrimary)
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
        if (showReadingBar) {
            val hasUnreadReply = seenReply != replyMark
            Row(
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = CodexSpacing.small),
                horizontalArrangement = if (hasOutline) Arrangement.SpaceBetween else Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasOutline) {
                    Surface(
                        onClick = { showOutline = true },
                        color = colors.surfaceBase,
                        contentColor = colors.textPrimary,
                        shape = CodexShapes.pill,
                        shadowElevation = 0.dp,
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
                    onClick = {
                        reading.pending = null
                        scrollScope.launch { list.moveToEnd() }
                    },
                    color = colors.surfaceBase,
                    contentColor = colors.accentPrimary,
                    shape = CodexShapes.pill,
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
                                        reading.pending = null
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

internal fun resultContentKeys(items: List<ConversationListItem>, reply: Timeline.RenderRow): Set<String> {
    val text = stripInternalDirectives(reply.text())
    return items.mapNotNullTo(mutableSetOf()) { item ->
        val sameReply = when (item) {
            is ConversationListItem.ReplyContent -> item.rowId == reply.id()
            is ConversationListItem.Block -> item.rowId == reply.id()
            is ConversationListItem.AwaitingReply -> item.request.rowId == reply.id() && item.request.source == text
            else -> false
        }
        item.key.takeIf { sameReply }
    }
}

internal fun resultContentVisible(offset: Int, size: Int, start: Int, end: Int, minimumVisible: Int): Boolean =
    size > 0 && minOf(offset + size, end) - maxOf(offset, start) >= minOf(size, minimumVisible)

private fun LazyListState.nearEnd(threshold: Int): Boolean {
    val visible = layoutInfo.visibleItemsInfo.lastOrNull() ?: return true
    return visible.index == layoutInfo.totalItemsCount - 1 && visible.offset + visible.size <= layoutInfo.viewportEndOffset + threshold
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
                        maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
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
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.compact)) {
        HorizontalDivider(Modifier.weight(1f), thickness = CodexSpacing.hairline, color = colors.borderSubtle)
        Text(label, style = CodexTypography.captionMeta, color = colors.textTertiary)
        HorizontalDivider(Modifier.weight(1f), thickness = CodexSpacing.hairline, color = colors.borderSubtle)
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
        val maximum = maxWidth * .88f
        Surface(Modifier.align(Alignment.CenterEnd).widthIn(max = maximum).then(options),
            shape = CodexShapes.userBubble, color = colors.accentSoftBg,
            contentColor = colors.textPrimary) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                if (text.isNotEmpty()) {
                    if (text.startsWith("> ")) MarkdownRenderer(text)
                    else StyledText(text, streaming = false, literal = true)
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
                val fileLinks = local.codex.remote.ui.components.LocalMarkdownFileLink.current
                row.media().filter { it.kind() != "image" || it.imageData().isEmpty() }.forEach { part ->
                    val icon = when (part.kind()) { "image" -> Icons.Rounded.Image; "audio" -> Icons.Rounded.AudioFile; else -> Icons.Rounded.InsertDriveFile }
                    val canSave = fileLinks != null && (part.filePath().isNotEmpty() ||
                        (part.sourceIndex() >= 0 && row.turnId().isNotBlank() && part.sourceItem().isNotBlank()))
                    Row(Modifier.clip(CodexShapes.badge).background(colors.surfaceBase)
                        .clickable(enabled = canSave) {
                            if (part.filePath().isNotEmpty()) fileLinks?.download?.invoke(part.filePath(), part.name())
                            else fileLinks?.attachment?.invoke(row.turnId(), part)
                        }
                        .padding(CodexSpacing.small),
                        horizontalArrangement = Arrangement.spacedBy(CodexSpacing.grid), verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, Modifier.size(16.dp), tint = colors.textSecondary)
                        if (canSave) Text("下载", color = colors.accentPrimary, style = CodexTypography.captionMeta)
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

internal fun interruptedOutcome(sidecar: Boolean) =
    if (sidecar) "备用连接无法确认本轮是否结束" else "本轮已停止"
