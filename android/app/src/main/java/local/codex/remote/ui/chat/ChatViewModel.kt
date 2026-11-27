package local.codex.remote.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import local.codex.remote.ConversationQuestions
import local.codex.remote.Json
import local.codex.remote.Timeline
import local.codex.remote.data.model.AttachmentUiState
import local.codex.remote.data.model.ComposerUiState
import local.codex.remote.data.model.HistoryUiState
import local.codex.remote.data.model.PendingRequestKind
import local.codex.remote.data.model.PendingRequestUiState
import local.codex.remote.data.model.SessionHistory
import local.codex.remote.data.model.SessionTab
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.data.model.UploadProgress
import local.codex.remote.data.remote.RemoteEvent
import local.codex.remote.data.remote.RemoteException
import local.codex.remote.data.remote.RemoteRepository
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class SendMode { START, STEER, QUEUE }

class ChatViewModel(
    private val repository: RemoteRepository,
    val threadId: String,
    initialTitle: String,
    projectName: String = "",
    initialDraft: String = "",
    private val persistDraft: (String) -> Unit = {},
) : ViewModel() {
    private val timeline = Timeline()
    private val history = SessionHistory(threadId, timeline, ::supports, repository::call)
    private val mutableState = MutableStateFlow(SessionUiState(threadId, initialTitle, projectName,
        connection = repository.connection.value, composer = ComposerUiState(text = initialDraft)))
    val uiState = mutableState.asStateFlow()

    private var epoch = ""
    private var openedEpoch = ""
    private var seenSequence = 0L
    private var generation = 0
    private var historyJob: Job? = null
    private var renderJob: Job? = null
    private var queueJob: Job? = null
    private var refreshAgain = false

    init {
        viewModelScope.launch { repository.events.collect(::accept) }
        viewModelScope.launch {
            val sync = repository.synchronization.map { it.copy(sequence = 0) }.distinctUntilChanged()
            combine(repository.connection, sync, repository.capabilities) { connection, status, capabilities ->
                Triple(connection, status, capabilities.methods)
            }.collect { (connection, status, methods) ->
                val previous = uiState.value
                val pairingReset = (previous.connection.endpoint != null && connection.endpoint != previous.connection.endpoint) ||
                    (epoch.isNotEmpty() && status.epoch.isEmpty())
                if (pairingReset) resetSession()
                if (epoch != status.epoch) {
                    epoch = status.epoch
                    seenSequence = 0
                }
                mutableState.update { it.copy(connection = connection, ready = status.ready, methods = methods) }
                if (status.ready && (!previous.ready || pairingReset || openedEpoch != status.epoch ||
                        !previous.history.loaded && historyJob?.isActive != true)) {
                    openedEpoch = status.epoch
                    refresh()
                    refreshQueue()
                }
            }
        }
        viewModelScope.launch {
            repository.pending.collect { requests ->
                val pending = requests.mapNotNull { PendingRequestUiState.from(it.toJson()) }.filter { it.threadId == threadId }
                mutableState.update { it.copy(pending = pending) }
            }
        }
    }

    fun selectTab(tab: SessionTab) { mutableState.update { it.copy(tab = tab) } }

    fun editDraft(text: String) {
        editComposer { it.copy(text = text) }
        persistDraft(text)
    }

    fun quote(text: String) { editComposer { it.copy(quote = text.trim().take(600)) } }
    fun selectModel(model: String, effort: String) { editComposer { it.copy(model = model, effort = effort) } }
    fun replaceAttachments(attachments: List<AttachmentUiState>) { editComposer { it.copy(attachments = attachments.toList()) } }
    fun setUploadProgress(progress: UploadProgress?) { editComposer { it.copy(upload = progress) } }
    fun clearActionError() { mutableState.update { it.copy(actionError = "") } }

    fun refresh() { loadHistory(earlier = false) }
    fun loadEarlier() { loadHistory(earlier = true) }

    fun restoreTimeline(snapshot: JSONObject) {
        timeline.restore(snapshot)
        publishTimeline(loaded = true)
    }

    fun cacheSnapshot(): JSONObject = timeline.cacheSnapshot()

    fun sendText(mode: SendMode) {
        val draft = uiState.value.composer
        if (draft.text.isBlank() || draft.attachments.isNotEmpty()) return
        val quoted = if (draft.quote.isBlank()) draft.text.trim() else "> ${draft.quote.replace("\n", "\n> ")}\n\n${draft.text.trim()}"
        dispatchText(quoted, mode, draft)
    }

    fun answerMessage(itemId: String, index: Int, answer: String) {
        if (answer.isBlank()) return
        val question = timeline.renderedItem(itemId)?.questions()?.firstOrNull { it.index() == index } ?: return
        if (timeline.hasQuestionReply(itemId, index, question.title())) return
        val encoded = ConversationQuestions.encode(listOf(ConversationQuestions.Reply(itemId, index, question.title(), answer.trim())))
        if (encoded.length > 40_000) {
            mutableState.update { it.copy(actionError = "回答超过电脑端的消息长度限制，请缩短后重试。") }
            return
        }
        val mode = if (timeline.activeTurn().isNotEmpty() && supports("turn/steer")) SendMode.STEER else SendMode.START
        dispatchText(encoded, mode, original = null)
    }

    fun stopCurrentTurn() {
        val active = timeline.activeTurn().ifEmpty { return }
        launchAction("turn/interrupt", Json.of("threadId", threadId, "turnId", active))
    }

    fun resolveApproval(requestId: String, decision: String) {
        if (uiState.value.pending.none { it.id == requestId && decision in it.availableDecisions }) return
        launchAction("remote/pending/respond", Json.of("requestId", requestId, "decision", decision))
    }

    fun resolveQuestions(requestId: String, answers: Map<String, String>) {
        val request = uiState.value.pending.firstOrNull { it.id == requestId && it.kind == PendingRequestKind.QUESTION } ?: return
        val encoded = JSONObject()
        for (question in request.questions) {
            val answer = answers[question.id]?.trim() ?: return
            if (answer.isEmpty() || answer.length > 3_000 ||
                (!question.allowsCustomAnswer && question.options.none { it.label == answer })) return
            encoded.put(question.id, Json.of("answers", JSONArray().put(answer)))
        }
        if (encoded.length() > 0) launchAction("remote/pending/respond", Json.of("requestId", requestId, "answers", encoded))
    }

    private fun loadHistory(earlier: Boolean) {
        if (!repository.synchronization.value.ready || earlier && !history.canLoadEarlier) return
        if (historyJob?.isActive == true) {
            if (!earlier) refreshAgain = true
            return
        }
        val requestGeneration = generation
        historyJob = viewModelScope.launch {
            mutableState.update { it.copy(history = it.history.copy(loading = true, error = "")) }
            try {
                if (earlier) history.loadEarlier() else history.refresh()
                publishTimeline(loaded = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                publishTimeline(error = failure.message?.take(800) ?: "无法读取原会话。")
            } finally {
                if (requestGeneration == generation) {
                    historyJob = null
                    mutableState.update { it.copy(history = it.history.copy(loading = false)) }
                    if (refreshAgain) {
                        refreshAgain = false
                        refresh()
                    }
                }
            }
        }
    }

    private fun accept(event: RemoteEvent) {
        val sync = repository.synchronization.value
        if (event.epoch.isNotEmpty() && sync.epoch.isNotEmpty() && event.epoch != sync.epoch) return
        if (event.epoch.isNotEmpty() && epoch != event.epoch) {
            epoch = event.epoch
            seenSequence = 0
        }
        if (event.sequence > 0) {
            if (event.sequence <= seenSequence) return
            if (seenSequence > 0 && event.sequence > seenSequence + 1) refresh()
            seenSequence = event.sequence
        }
        val params = event.params()
        if (Json.string(params, "threadId") != threadId) return
        when (event.method) {
            "thread/name/updated" -> {
                val name = Json.string(params, "name").ifEmpty { Json.string(params, "threadName") }
                if (name.isNotEmpty()) mutableState.update { it.copy(title = name) }
            }
            "thread/reverted" -> {
                resetTimeline()
                refresh()
                return
            }
            "remote/reload" -> refresh()
            "thread/queue/changed" -> refreshQueue()
        }
        val updated = timeline.accept(event.method, params)
        if (updated || event.method.startsWith("turn/") || event.method == "thread/tokenUsage/updated") scheduleTimeline()
        if (event.method == "turn/completed") refresh()
    }

    private fun scheduleTimeline() {
        if (renderJob?.isActive == true) return
        renderJob = viewModelScope.launch {
            delay(96)
            publishTimeline()
        }
    }

    private fun publishTimeline(loaded: Boolean? = null, error: String? = null) {
        val view = timeline.view()
        mutableState.update { state ->
            state.copy(rows = view.rows(), activeTurn = view.activeTurn(), latestTurn = view.latestTurn(),
                latestStatus = view.latestStatus(), diff = view.diff(), latestRequestTokens = view.latestRequestTokens(),
                contextWindow = view.contextWindow(), history = state.history.copy(loaded = loaded ?: state.history.loaded,
                    canLoadEarlier = history.canLoadEarlier, hasGap = history.hasGap, error = error ?: state.history.error))
        }
    }

    private fun resetTimeline() {
        generation++
        historyJob?.cancel()
        historyJob = null
        renderJob?.cancel()
        refreshAgain = false
        timeline.clear()
        history.reset()
        mutableState.update { it.copy(history = HistoryUiState(), composer = it.composer.copy(sending = false)) }
        publishTimeline()
    }

    private fun resetSession() {
        resetTimeline()
        queueJob?.cancel()
        openedEpoch = ""
        mutableState.update { it.copy(pending = emptyList(), composer = ComposerUiState(), actionError = "") }
    }

    private fun refreshQueue() {
        if (!supports("thread/queue/list") || !repository.synchronization.value.ready || queueJob?.isActive == true) return
        queueJob = viewModelScope.launch {
            try {
                var cursor = ""
                var count = 0
                repeat(8) {
                    val args = Json.of("threadId", threadId, "limit", 25)
                    if (cursor.isNotEmpty()) args.put("cursor", cursor)
                    val response = repository.call("thread/queue/list", args)
                    count += response.optJSONArray("data")?.length() ?: 0
                    val next = Json.string(response, "nextCursor")
                    if (next.isEmpty() || next == cursor) {
                        editComposer { it.copy(queueCount = count) }
                        return@launch
                    }
                    cursor = next
                }
                editComposer { it.copy(queueCount = count) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: RemoteException) { /* The count is refreshed on the next queue event. */ }
        }
    }

    private fun dispatchText(text: String, mode: SendMode, original: ComposerUiState?) {
        if (uiState.value.composer.sending || !repository.synchronization.value.ready) return
        val active = timeline.activeTurn()
        if ((mode == SendMode.START && active.isNotEmpty() && original != null) ||
            (mode != SendMode.START && active.isEmpty())) return
        val method = when (mode) { SendMode.START -> "turn/start"; SendMode.STEER -> "turn/steer"; SendMode.QUEUE -> "remote/queue" }
        if (!supports(method)) return
        val clientId = UUID.randomUUID().toString()
        val input = JSONArray().put(Json.of("type", "text", "text", text, "text_elements", JSONArray()))
        val args = if (mode == SendMode.QUEUE) Json.of("threadId", threadId, "text", text) else
            Json.of("threadId", threadId, "input", input, "clientUserMessageId", clientId)
        if (mode == SendMode.STEER) args.put("expectedTurnId", active)
        if (mode == SendMode.START && original != null && original.model.isNotEmpty()) {
            args.put("model", original.model)
            if (original.effort.isNotEmpty()) args.put("effort", original.effort)
        }
        editComposer { it.copy(sending = true) }
        val requestGeneration = generation
        viewModelScope.launch {
            clearActionError()
            try {
                val revision = timeline.revision()
                val response = repository.call(method, args)
                if (requestGeneration != generation) return@launch
                if (mode == SendMode.QUEUE) refreshQueue() else {
                    response.optJSONObject("turn")?.let { timeline.syncLatestTurn(it, revision) }
                    timeline.sent(clientId, text)
                    publishTimeline(loaded = true)
                }
                val current = uiState.value.composer
                if (original != null && current.text == original.text && current.quote == original.quote) {
                    editDraft("")
                    quote("")
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (requestGeneration == generation) fail(failure) }
            finally { if (requestGeneration == generation) editComposer { it.copy(sending = false) } }
        }
    }

    private fun launchAction(method: String, params: JSONObject) {
        if (!supports(method) || !repository.synchronization.value.ready) return
        viewModelScope.launch {
            clearActionError()
            try { repository.call(method, params) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { fail(failure) }
        }
    }

    private fun editComposer(change: (ComposerUiState) -> ComposerUiState) { mutableState.update { it.copy(composer = change(it.composer)) } }
    private fun supports(method: String) = method in repository.capabilities.value.methods
    private fun fail(failure: Exception) { mutableState.update { it.copy(actionError = failure.message?.take(800) ?: "操作未完成。") } }

    companion object {
        fun factory(repository: RemoteRepository, threadId: String, title: String, projectName: String = "",
                    initialDraft: String = "", persistDraft: (String) -> Unit = {}) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == ChatViewModel::class.java)
                return ChatViewModel(repository, threadId, title, projectName, initialDraft, persistDraft) as T
            }
        }
    }
}
