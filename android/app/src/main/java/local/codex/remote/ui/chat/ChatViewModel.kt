package local.codex.remote.ui.chat

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import local.codex.remote.AttachmentTransfer
import local.codex.remote.ConversationQuestions
import local.codex.remote.DesktopImageDownload
import local.codex.remote.EncryptedCache
import local.codex.remote.Json
import local.codex.remote.Timeline
import local.codex.remote.data.model.AttachmentUiState
import local.codex.remote.data.model.CachedThreadHistory
import local.codex.remote.data.model.ComposerUiState
import local.codex.remote.data.model.DiffDocument
import local.codex.remote.data.model.diffDocument
import local.codex.remote.data.model.HistoryUiState
import local.codex.remote.data.model.MediaPreviewUiState
import local.codex.remote.data.model.ModelEffortUiState
import local.codex.remote.data.model.ModelListUiState
import local.codex.remote.data.model.ModelOptionUiState
import local.codex.remote.data.model.OutputUiState
import local.codex.remote.data.model.PendingRequestKind
import local.codex.remote.data.model.PendingRequestUiState
import local.codex.remote.data.model.PreparedAttachment
import local.codex.remote.data.model.QueueUiState
import local.codex.remote.data.model.QueuedItemUiState
import local.codex.remote.data.model.ResponseSpeed
import local.codex.remote.data.model.ResponseTiming
import local.codex.remote.data.model.SessionAttachments
import local.codex.remote.data.model.SessionHistory
import local.codex.remote.data.model.SessionTab
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.data.model.UploadProgress
import local.codex.remote.data.model.attachmentLimits
import local.codex.remote.data.model.decodeAttachmentImage
import local.codex.remote.data.model.discardSnapshots
import local.codex.remote.data.model.sessionTextInput
import local.codex.remote.data.model.sessionTurnInput
import local.codex.remote.data.model.composerSnapshot
import local.codex.remote.data.model.composerMessage
import local.codex.remote.data.model.composerQuote
import local.codex.remote.data.model.restoreComposer
import local.codex.remote.data.remote.RemoteEvent
import local.codex.remote.data.remote.ControlEvent
import local.codex.remote.data.remote.DeltaEvent
import local.codex.remote.data.remote.RemoteException
import local.codex.remote.data.remote.OutcomeUnknown
import local.codex.remote.data.remote.PeerScope
import local.codex.remote.data.remote.RemoteRepository
import local.codex.remote.isUsageLimitError
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class SendMode { START, STEER, QUEUE }

class ChatViewModel(
    private val repository: RemoteRepository,
    val threadId: String,
    initialTitle: String,
    projectName: String = "",
    initialDraft: String = "",
    private val persistDraft: (String) -> Unit = {},
    attachmentContext: Context? = null,
    private val cache: EncryptedCache? = null,
) : ViewModel() {
    private val ownerPeer = repository.peerScope()
    private val timeline = Timeline()
    private var historyScope = ownerPeer
    private val history = SessionHistory(threadId, timeline, ::supports) { method, args ->
        repository.readForPeer(historyScope, method, args)
    }
    private val attachmentReader = attachmentContext?.applicationContext?.let(::SessionAttachments)
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val prepared = mutableListOf<PreparedAttachment>()
    private val mutableState = MutableStateFlow(SessionUiState(threadId, initialTitle, projectName,
        connection = repository.connection.value, composer = ComposerUiState(text = initialDraft)))
    val uiState = mutableState.asStateFlow()

    internal val projectContext = MutableStateFlow("" to "")

    internal fun updateProjectName(label: String) {
        mutableState.update { if (it.projectName == label) it else it.copy(projectName = label) }
    }

    private var epoch = ""
    private var openedEpoch = ""
    private var seenSequence = 0L
    private var generation = 0
    private var historyJob: Job? = null
    private var verificationJob: Job? = null
    private var lastLiveUpdate = 0L
    private var lastFallbackRefresh = 0L
    private var renderJob: Job? = null
    private var firstTextTurn = ""
    private val firstTextItems = mutableSetOf<String>()
    private var diffJob: Job? = null
    private var diffSource: DiffSource? = null
    private var queueJob: Job? = null
    private var queueActionJob: Job? = null
    private var modelJob: Job? = null
    private var preparation: Job? = null
    private var attachmentTransfer: AttachmentTransfer? = null
    private var desktopImage: DesktopImageDownload? = null
    private var previewJob: Job? = null
    private var previewGeneration = 0
    private var outputJob: Job? = null
    private var refreshAgain = false
    private var queueRefreshAgain = false
    private var threadStatus = ""
    private var quotaTurnId = ""
    private var submittedDraft: Pair<String, String>? = null
    private var draftEdited = false
    private var cacheReady = cache == null
    private val cacheWrites = HistoryCheckpointSchedule()
    private var cacheJob: Job? = null
    private var cacheJobDeadline: Long? = null
    private var closed = false
    private val composerRecord = "composer-$threadId"
    private val attachmentCacheDirectory = attachmentContext?.cacheDir
    private var composerDraftLoaded = cache == null
    private var composerEditedBeforeLoad = false
    private var composerDraftRevision = 0L
    private var composerSavedRevision = 0L
    private var composerWritingRevision: Long? = null
    private val saveComposer = Runnable { writeComposerDraft(force = false) }
    private var observedReady = false
    private var verifiedConversationScope: PeerScope? = null
    private val duringCache = ArrayDeque<RemoteEvent>()
    private var cacheEventGap = false

    init {
        viewModelScope.launch {
            try {
                repository.unfinishedTurn(threadId)?.takeIf { ownsPeer(repository.peerScope()) }?.let { id ->
                    mutableState.update { it.copy(uncertainOperationId = it.uncertainOperationId ?: id) }
                }
            } catch (failure: RemoteException) {
                mutableState.update { it.copy(actionError = failure.message.orEmpty()) }
            }
        }
        viewModelScope.launch { repository.events.collect(::accept) }
        viewModelScope.launch {
            repository.eventGaps.drop(1).collect {
                if (!ownsPeer(repository.peerScope())) return@collect
                if (!cacheReady) cacheEventGap = true
                else refresh()
            }
        }
        viewModelScope.launch {
            val sync = repository.synchronization.map { it.copy(sequence = 0) }.distinctUntilChanged()
            combine(repository.connection, sync, repository.capabilities) { connection, status, capabilities ->
                Triple(connection, status, capabilities)
            }.collect { (connection, status, capabilities) ->
                val current = repository.peerScope()
                if (!ownsPeer(current)) return@collect
                val resuming = status.ready && (!observedReady || openedEpoch != status.epoch)
                observedReady = status.ready
                if (resuming || !status.ready) {
                    verificationJob?.cancel()
                    verificationJob = null
                    verifiedConversationScope = null
                }
                // The bridge epoch can be empty while cached history is being shown during connection.
                if (status.epoch.isNotEmpty() && epoch != status.epoch) {
                    epoch = status.epoch
                    seenSequence = 0
                }
                val methods = capabilities.methods
                val features = capabilities.features?.toJson()
                mutableState.update { state -> state.copy(connection = connection,
                    ready = status.ready && verifiedConversationScope == current, methods = methods,
                    sidecar = capabilities.sidecar,
                    threadSyncError = if (resuming || !status.ready) "" else state.threadSyncError,
                    attachmentLimits = attachmentLimits(features, methods),
                    speedControl = features?.optBoolean("serviceTiers") == true,
                    composer = state.composer.copy(canQueue = canQueue(state.composer.attachments, methods))) }
                if (resuming) {
                    historyScope = current
                    openedEpoch = status.epoch
                    refresh()
                    refreshQueue()
                } else if (status.ready && verifiedConversationScope != current) verifyConversation()
            }
        }
        viewModelScope.launch {
            while (!closed) {
                delay(2_500)
                val scope = repository.peerScope()
                if (scope != verifiedConversationScope || !repository.synchronization.value.ready) continue
                val turn = timeline.activeTurn()
                if (SystemClock.elapsedRealtime() - lastLiveUpdate < 2_000 &&
                    (turn.isEmpty() || !history.needsTurnScan(turn))) continue
                if (turn.isEmpty()) {
                    // An independent server receives no events from the desktop writer.
                    val now = SystemClock.elapsedRealtime()
                    val poll = (uiState.value.latestStatus == "unverified" || uiState.value.sidecar && threadStatus == "notLoaded") &&
                        now - lastFallbackRefresh >= 10_000
                    if ((Timeline.isRunningStatus(threadStatus) || poll) && historyJob?.isActive != true) {
                        if (poll) lastFallbackRefresh = now
                        refresh()
                    }
                    continue
                }
                historyScope = scope
                try {
                    history.refreshLiveTail(turn) {
                        if (!closed && scope == repository.peerScope()) {
                            flushTimeline()
                            cacheChanged(HistoryChange.STREAM)
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: RemoteException) { /* Keep receiving events and retry while this turn is active. */ }
            }
        }
        viewModelScope.launch {
            repository.pending.collect { requests ->
                if (!ownsPeer(repository.peerScope())) return@collect
                val pending = requests.mapNotNull { PendingRequestUiState.from(it.toJson()) }.filter { it.threadId == threadId }
                mutableState.update { it.copy(pending = pending) }
            }
        }
        repository.getCachedModels(ownerPeer)?.let { cached ->
            mutableState.update { it.copy(models = ModelListUiState(cached)) }
        }
        val memSnapshot = repository.getMemoryThreadCache(ownerPeer, threadId)
        if (memSnapshot != null) {
            restoreCache(memSnapshot)
        } else {
            cache?.read(cacheRecord, CachedThreadHistory::fromDisk, ::restoreCache)
        }
        val previous = repository.legacyDraftCache
        cache?.readConfirmed(composerRecord) { snapshot, readable ->
            if (closed || !ownsPeer(repository.peerScope())) return@readConfirmed
            // Only import an original draft if there is no shared record. An
            // explicitly cleared shared composer must win over older copies.
            if (readable && snapshot == null && previous != null && !composerEditedBeforeLoad) {
                previous.readConfirmed(composerRecord) { old, _ ->
                    if (!closed && ownsPeer(repository.peerScope())) {
                        val migrate = old != null && !composerEditedBeforeLoad && uiState.value.composer.text.isEmpty()
                        restoreComposerDraft(if (migrate) old else null, true)
                        if (migrate && draftEdited) {
                            composerDraftRevision++
                            flushComposerDraft()
                        }
                    }
                }
            } else restoreComposerDraft(snapshot, readable)
        }
    }

    fun selectTab(tab: SessionTab) {
        mutableState.update { if (it.tab == tab) it else it.copy(tab = tab) }
    }

    internal suspend fun exportSource(loadHistory: Boolean): ExportSource {
        val current = uiState.value
        if (!loadHistory || !current.ready || !current.history.canLoadEarlier && !current.history.hasGap) {
            return ExportSource(current.title, current.rows, current.diff,
                !current.ready || !current.history.loaded || current.history.hasGap || current.history.canLoadEarlier,
                current.latestTurn, repository.peerName())
        }
        val sourcePeer = repository.peerScope()
        val peerName = repository.peerName()
        val transcript = Timeline()
        val reader = SessionHistory(threadId, transcript, ::supports) { method, args ->
            if (repository.peerScope() != sourcePeer) throw RemoteException("电脑连接已变化，请重新导出。")
            repository.call(method, args)
        }
        reader.refresh()
        var pages = 0
        while (reader.canLoadEarlier && pages++ < 80) reader.loadEarlier()
        val loaded = transcript.view().rows()
        return ExportSource(current.title, loaded.ifEmpty { current.rows }, current.diff,
            reader.canLoadEarlier || reader.hasGap || loaded.isEmpty() && current.rows.isNotEmpty(), current.latestTurn, peerName)
    }

    fun editDraft(text: String) {
        if (text.length > maxDraftCharacters) {
            mutableState.update { state -> state.copy(composer = state.composer.copy(validation = draftLimitMessage)) }
            return
        }
        draftEdited = true
        editComposer { it.copy(text = text, validation = "") }
        persistDraft(text)
    }

    fun appendDraft(text: String) {
        val existing = uiState.value.composer.text
        if (text.isNotBlank()) editDraft((existing + if (existing.isBlank() || existing.last().isWhitespace()) "" else "\n")
            .plus(text))
    }

    fun restoreDraft(text: String) {
        if (!draftEdited && uiState.value.composer.text.isEmpty() && text.isNotEmpty()) {
            mutableState.update { it.copy(composer = it.composer.copy(text = text)) }
        }
    }

    fun quote(text: String) { editComposer { it.copy(quote = composerQuote(text)) } }
    private val permissionState = MutableStateFlow(PermissionState())
    internal val permissions = permissionState.asStateFlow()
    private var permissionJob: Job? = null

    internal fun loadPermissions() = requestPermissions(null)
    internal fun setPermissions(mode: PermissionMode) = requestPermissions(mode)

    private fun requestPermissions(mode: PermissionMode?) {
        if (permissionJob?.isActive == true || !uiState.value.ready || !ownsPeer(repository.peerScope())) return
        val method = if (mode == null) permissionRead else permissionWrite
        if (!supports(method)) return
        val peer = repository.peerScope()
        permissionState.value = PermissionState(busy = true)
        permissionJob = viewModelScope.launch {
            try {
                val args = Json.of("threadId", threadId)
                if (mode != null) args.put("mode", mode.wire)
                if (mode == PermissionMode.FULL) args.put("confirmFullAccess", true)
                val result = repository.call(method, args)
                if (peer != repository.peerScope()) return@launch
                val current = Json.string(result, "mode")
                permissionState.value = PermissionState(current = current,
                    saved = mode != null && current == mode.wire,
                    error = if (mode != null && current != mode.wire) "电脑未采用所选权限，已显示实际设置。" else "")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                permissionState.value = PermissionState(error = failure.message?.take(220) ?: "无法核对权限，请重新读取。")
            }
        }
    }

    fun selectModel(model: String, effort: String, speed: ResponseSpeed = ResponseSpeed.DESKTOP) {
        editComposer { it.copy(model = model, effort = effort, speed = speed) }
    }
    fun replaceAttachments(attachments: List<AttachmentUiState>) { editComposer { it.copy(attachments = attachments.toList()) } }
    fun setUploadProgress(progress: UploadProgress?) { editComposer { it.copy(upload = progress) } }
    fun clearSpeedNotice() { mutableState.update { it.copy(speedNotice = "") } }
    fun clearActionError() { mutableState.update { it.copy(actionError = "") } }

    fun hasUnfinishedComposerWork(): Boolean = with(uiState.value) {
        composer.preparing || composer.sending || composer.attachments.isNotEmpty() || uncertainOperationId != null
    }

    fun hasPendingAttachments(): Boolean = with(uiState.value) {
        composer.preparing || composer.sending || composer.attachments.isNotEmpty()
    }

    fun currentComputerName(): String = repository.peerName()

    private fun restoreComposerDraft(snapshot: JSONObject?, readable: Boolean) {
        if (closed) return
        if (readable && snapshot != null && !composerEditedBeforeLoad) {
            val restored = restoreComposer(snapshot, attachmentCacheDirectory)
            if (restored != null) {
                draftEdited = true
                prepared.addAll(restored.attachments)
                mutableState.update { state ->
                    val attachments = restored.attachments.map { it.state }
                    state.copy(composer = restored.state.copy(attachments = attachments, canQueue = canQueue(attachments, state.methods)),
                        draftNotice = if (restored.missing > 0) "有 ${restored.missing} 个草稿附件需要重新选择。" else "")
                }
            } else mutableState.update { it.copy(draftNotice = "草稿格式无法读取，已保留原记录。") }
        } else if (!readable) mutableState.update { it.copy(draftNotice = "手机暂时无法读取加密草稿。") }
        composerDraftLoaded = readable
        if (composerEditedBeforeLoad && readable) flushComposerDraft()
    }

    fun flushComposerDraft() = writeComposerDraft(force = true)

    private fun writeComposerDraft(force: Boolean) {
        main.removeCallbacks(saveComposer)
        val storage = cache ?: return
        val revision = composerDraftRevision
        val writing = composerWritingRevision
        if (!composerDraftLoaded || composerSavedRevision == revision || writing == revision || (!force && writing != null)) return
        val state = uiState.value.composer
        val attachments = prepared.toList()
        composerWritingRevision = revision
        storage.writeConfirmed(composerRecord, { composerSnapshot(state, attachments) }) { written ->
            if (composerWritingRevision != revision) return@writeConfirmed
            composerWritingRevision = null
            if (written) {
                composerSavedRevision = revision
                if (!closed && composerSavedRevision != composerDraftRevision) writeComposerDraft(force = false)
            } else if (!closed) mutableState.update { it.copy(draftNotice = "草稿未能保存到手机。请保持应用打开后重试。") }
        }
    }

    fun showUncertainOperation(failure: OutcomeUnknown) {
        mutableState.update { it.copy(uncertainOperationId = failure.operationId) }
    }

    suspend fun acknowledgeUncertainOperation() {
        val id = uiState.value.uncertainOperationId ?: return
        if (!repository.acknowledgeOperation(id)) throw RemoteException("这项操作仍在处理中，或手机无法保存确认结果。")
        mutableState.update { it.copy(uncertainOperationId = null) }
        refresh()
        refreshQueue()
    }

    fun refresh() {
        verifyConversation()
        loadHistory(earlier = false)
    }
    suspend fun watchVisibleHistory() {
        var force = true
        while (!closed) {
            val scope = repository.peerScope()
            if (!cacheReady || scope != verifiedConversationScope || !repository.synchronization.value.ready) {
                delay(500)
                continue
            }
            val owner = generation
            try {
                history.recheckVisibleTurn(force) {
                    if (!closed && owner == generation && scope == repository.peerScope()) {
                        publishTimeline(loaded = true)
                        cacheChanged()
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: RemoteException) {
                delay(4_000)
                continue
            }
            force = false
            do { delay(if (uiState.value.latestStatus == "unverified") 10_000 else 30_000) } while (!closed && timeline.activeTurn().isNotEmpty())
        }
    }

    fun loadEarlier() { loadHistory(earlier = true) }
    fun loadEarlierForSearch() = loadEarlier()

    fun refreshAfterRevert() {
        resetTimeline()
        refresh()
    }

    fun restoreTimeline(snapshot: JSONObject) {
        timeline.restore(snapshot)
        publishTimeline(loaded = true)
    }

    fun cacheSnapshot(): JSONObject = timeline.cacheSnapshot()

    private val cacheRecord: String get() = "chat-$threadId"

    private fun ownsPeer(scope: PeerScope): Boolean =
        ownerPeer.profileId == scope.profileId && ownerPeer.generation == scope.generation

    private fun restoreCache(cached: CachedThreadHistory?) {
        if (closed || cacheReady || !ownsPeer(repository.peerScope())) return
        cacheReady = true
        val record = cached?.header()
        if (cached != null && record != null && record.optInt("version") == 1 && Json.string(record, "threadId") == threadId) {
            timeline.restore(cached.snapshot.conversationOnly())
            if (record.optInt("schemaVersion") < SessionHistory.CACHE_SCHEMA_VERSION) {
                record.put("needOlderCursor", true)
            }
            history.restoreCheckpoint(record)
            val savedEpoch = Json.string(record, "seenEpoch")
            val bridgeEpoch = repository.synchronization.value.epoch
            if (savedEpoch.isNotEmpty() && (bridgeEpoch.isEmpty() || bridgeEpoch == savedEpoch)) {
                epoch = savedEpoch
                seenSequence = record.optLong("seenSequence").coerceAtLeast(0)
            }
            val name = Json.string(record, "title")
            if (name.isNotEmpty()) mutableState.update { state ->
                if (state.title.isBlank() || state.title == "未命名会话") state.copy(title = name) else state
            }
            publishTimeline(loaded = true)
        }
        if (cacheEventGap) duringCache.clear()
        while (duringCache.isNotEmpty()) accept(duringCache.removeFirst())
        cacheEventGap = false
        if (repository.synchronization.value.ready) refresh()
    }

    private fun snapshotToMemoryCache(scope: PeerScope) {
        if (!ownsPeer(scope) || scope != repository.peerScope() || !timeline.hasNativeItems()) return
        repository.putMemoryThreadCache(scope, threadId, captureHistoryCache())
    }

    private fun captureHistoryCache(): CachedThreadHistory {
        val snapshot = timeline.conversationSnapshot()
        val header = history.checkpoint(snapshot)
            .put("version", 1)
            .put("threadId", threadId)
            .put("title", uiState.value.title)
            .put("seenEpoch", epoch)
            .put("seenSequence", seenSequence)
        return CachedThreadHistory(header, snapshot)
    }

    fun flushCache() = writeHistoryCache(force = true)

    private fun writeHistoryCache(force: Boolean) {
        cacheJob?.cancel()
        cacheJob = null
        cacheJobDeadline = null
        val storage = cache ?: return
        if (!cacheReady || !timeline.hasNativeItems()) return
        val capturedRevision = cacheWrites.beginWrite(SystemClock.elapsedRealtime(), force)
        if (capturedRevision == null) {
            if (!force) scheduleCache()
            return
        }
        val writer = generation
        val record = captureHistoryCache()
        storage.writeConfirmed(cacheRecord, record::diskRecord) { saved ->
            if (writer != generation || !cacheWrites.complete(capturedRevision, saved, SystemClock.elapsedRealtime())) {
                return@writeConfirmed
            }
            if (closed) return@writeConfirmed
            val notice = if (saved) "" else "手机暂时无法保存离线历史。"
            mutableState.update { state ->
                if (state.history.cacheNotice == notice) state else state.copy(history = state.history.copy(cacheNotice = notice))
            }
            scheduleCache()
        }
    }

    private fun cacheChanged(change: HistoryChange = HistoryChange.CONTENT) {
        if (cache == null || !cacheReady || closed) return
        cacheWrites.changed(change, SystemClock.elapsedRealtime())
        scheduleCache()
    }

    private fun scheduleCache() {
        val deadline = cacheWrites.nextDeadline ?: return
        if (cacheJobDeadline == deadline && cacheJob?.isActive == true) return
        cacheJob?.cancel()
        cacheJobDeadline = deadline
        cacheJob = viewModelScope.launch {
            delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            cacheJob = null
            writeHistoryCache(force = false)
        }
    }

    fun sendText(mode: SendMode) = send(mode)

    fun send(mode: SendMode) {
        val draft = uiState.value.composer
        val selected = prepared.toList()
        if (draft.validation.isNotEmpty() || draft.text.length > maxDraftCharacters || draft.text.isBlank() && selected.isEmpty()) return
        dispatch(composerMessage(draft), mode, draft, selected)
    }

    @JvmOverloads
    fun attach(uris: List<Uri>, imagesOnly: Boolean, cleanup: Runnable = Runnable {}) {
        val reader = attachmentReader
        val composer = uiState.value.composer
        if (reader == null || uris.isEmpty() || closed || composer.sending || composer.preparing) {
            cleanup.run()
            return
        }
        val requestGeneration = generation
        val limits = uiState.value.attachmentLimits
        val selected = prepared.toList()
        val requested = uris.toList()
        clearActionError()
        editComposer { it.copy(preparing = true) }
        preparation = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var additions = emptyList<PreparedAttachment>()
            try {
                runInterruptible(Dispatchers.IO) { additions = reader.prepare(requested, imagesOnly, limits, selected) }
                if (!closed && requestGeneration == generation) {
                    prepared += additions
                    additions = emptyList()
                    publishAttachments()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: IllegalArgumentException) { if (requestGeneration == generation) fail(failure) }
            catch (_: Exception) { if (requestGeneration == generation) errorMessage("有附件无法读取，或压缩后仍超过大小限制。") }
            finally {
                if (requestGeneration == generation && !closed) editComposer { it.copy(preparing = false) }
                withContext(NonCancellable + Dispatchers.IO) {
                    discardSnapshots(additions)
                    cleanup.run()
                }
            }
        }
    }

    fun removeAttachment(id: String) {
        val composer = uiState.value.composer
        if (composer.sending || composer.preparing) return
        val item = prepared.firstOrNull { it.state.id == id } ?: return
        prepared.remove(item)
        publishAttachments()
        deleteAttachments(listOf(item))
    }

    fun cancelAttachmentWork() {
        preparation?.cancel()
        attachmentTransfer?.cancel()
    }

    private fun publishAttachments() { editComposer { it.copy(attachments = prepared.map { entry -> entry.state }) } }

    private fun deleteAttachments(values: Collection<PreparedAttachment>) {
        if (values.any { it.snapshot != null }) viewModelScope.launch(Dispatchers.IO) { discardSnapshots(values) }
    }

    fun answerMessage(itemId: String, index: Int, answer: String) {
        if (answer.isBlank() || uiState.value.answeringQuestion != null) return
        val question = timeline.renderedItem(itemId)?.questions()?.firstOrNull { it.index() == index } ?: return
        if (timeline.hasQuestionReply(itemId, index, question.title())) return
        val encoded = ConversationQuestions.encode(listOf(ConversationQuestions.Reply(itemId, index, question.title(), answer.trim())))
        if (encoded.length > 40_000) {
            mutableState.update { it.copy(actionError = "回答超过电脑端的消息长度限制，请缩短后重试。") }
            return
        }
        val mode = if (timeline.activeTurn().isNotEmpty() && supports("turn/steer")) SendMode.STEER else SendMode.START
        dispatch(encoded, mode, original = null, selected = emptyList(), question = "$itemId:$index")
    }

    fun stopCurrentTurn() {
        val active = timeline.activeTurn().ifEmpty { return }
        launchAction("turn/interrupt", Json.of("threadId", threadId, "turnId", active))
    }

    fun resolveApproval(requestId: String, decision: String) {
        if (uiState.value.pending.none { it.id == requestId && decision in it.availableDecisions }) return
        resolvePending(requestId, Json.of("requestId", requestId, "decision", decision))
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
        if (encoded.length() > 0) resolvePending(requestId, Json.of("requestId", requestId, "answers", encoded))
    }

    private fun resolvePending(requestId: String, args: JSONObject) {
        if (uiState.value.resolvingRequestId != null || !supports("remote/pending/respond") || !repository.synchronization.value.ready) return
        val requestGeneration = generation
        mutableState.update { it.copy(resolvingRequestId = requestId, actionError = "") }
        viewModelScope.launch {
            try { repository.call("remote/pending/respond", args) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (requestGeneration == generation) fail(failure) }
            finally {
                if (requestGeneration == generation) mutableState.update { it.copy(resolvingRequestId = null) }
            }
        }
    }

    private fun loadHistory(earlier: Boolean) {
        val requestScope = repository.peerScope()
        if (closed || !ownsPeer(requestScope) || !cacheReady ||
            !repository.synchronization.value.ready || earlier && !history.canLoadEarlier) return
        if (historyJob?.isActive == true) {
            if (!earlier) refreshAgain = true
            return
        }
        val requestGeneration = generation
        historyScope = requestScope
        historyJob = viewModelScope.launch {
            mutableState.update { it.copy(history = it.history.copy(loading = true, error = "")) }
            try {
                if (!earlier) {
                    fun publishBatch() {
                        if (requestGeneration == generation && repository.peerScope() == requestScope) {
                            publishTimeline(loaded = true)
                            cacheChanged()
                        }
                    }
                    history.refresh(threadRunning = Timeline.isRunningStatus(threadStatus), onNewest = ::publishBatch)
                    if (repository.peerScope() != requestScope || !repository.synchronization.value.ready) return@launch
                    if (!supports("thread/read")) setConversationReady(requestScope)
                    publishTimeline(loaded = true)
                    cacheChanged()
                    try {
                        history.recoverLatestTurn(::publishBatch)
                    } catch (failure: RemoteException) {
                        // Older desktops may not support turn-scoped cursors. Continue
                        // the ordinary scan, but keep actual transport errors visible.
                        if (supports(SessionHistory.CONVERSATION)) {
                            publishTimeline(error = failure.message?.take(800).orEmpty().ifBlank { "最新消息未同步完整" })
                        }
                    }
                }
                history.loadAllEarlier {
                    if (repository.peerScope() == requestScope && repository.synchronization.value.ready) {
                        publishTimeline(loaded = true)
                    }
                }
                if (repository.peerScope() != requestScope || !repository.synchronization.value.ready) return@launch
                snapshotToMemoryCache(requestScope)
                cacheChanged()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (requestGeneration != generation || repository.peerScope() != requestScope) return@launch
                cacheChanged()
                val hasCached = timeline.hasNativeItems() || uiState.value.rows.isNotEmpty()
                publishTimeline(loaded = if (hasCached) true else null, error = failure.message?.take(800) ?: "无法读取原会话。")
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

    private var titleRevision = 0L

    internal fun renamed(name: String) {
        if (name.isBlank()) return
        titleRevision++
        mutableState.update { it.copy(title = name.trim()) }
        cacheChanged()
    }

    internal fun checkDesktopTitle() {
        val scope = repository.peerScope()
        if (scope != verifiedConversationScope || !supports("thread/read") || !uiState.value.ready) return
        val revision = titleRevision
        viewModelScope.launch {
            try {
                val thread = repository.readForPeer(scope, "thread/read", Json.of("threadId", threadId)).optJSONObject("thread")
                if (closed || scope != repository.peerScope() || revision != titleRevision || Json.string(thread, "id") != threadId) return@launch
                val name = Json.string(thread, "name")
                if (!isUntitled(name) && name != uiState.value.title) renamed(name)
            } catch (_: RemoteException) { /* Keep the existing title until the next sync. */ }
        }
    }

    private fun verifyConversation() {
        val scope = repository.peerScope()
        if (closed || !cacheReady || !ownsPeer(scope) || scope == verifiedConversationScope || verificationJob?.isActive == true ||
            !repository.synchronization.value.ready || !supports("thread/read")) return
        val revision = timeline.revision()
        val requestedTitle = titleRevision
        verificationJob = viewModelScope.launch {
            mutableState.update { it.copy(threadSyncError = "") }
            try {
                val result = repository.readForPeer(scope, "thread/read", Json.of("threadId", threadId))
                val thread = result.optJSONObject("thread")
                val status = Json.string(thread?.optJSONObject("status"), "type")
                if (Json.string(thread, "id") != threadId ||
                    (!Timeline.isRunningStatus(status) && status !in setOf("idle", "notLoaded", "systemError"))) {
                    throw RemoteException("电脑未返回当前会话状态。")
                }
                if (scope != repository.peerScope() || closed) return@launch
                projectContext.value = Json.string(thread, "projectId") to Json.string(thread, "cwd")
                if (requestedTitle == titleRevision) {
                    val name = Json.string(thread, "name")
                    val preview = Json.string(thread, "preview")
                    mutableState.update { it.copy(title = conversationTitle(it.title, name, preview)) }
                }
                if (timeline.confirmThreadStatus(status, revision)) threadStatus = status
                setConversationReady(scope)
                publishTimeline()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (scope == repository.peerScope() && !closed) mutableState.update {
                    it.copy(threadSyncError = failure.message.orEmpty().ifBlank { "暂时无法核对当前会话。" })
                }
            }
        }
    }

    private fun setConversationReady(scope: PeerScope) {
        verifiedConversationScope = scope
        mutableState.update { it.copy(ready = true, threadSyncError = "") }
    }

    private fun accept(event: RemoteEvent) {
        val current = repository.peerScope()
        if (closed || !ownsPeer(current) || event.origin != null && event.origin != current) return
        if (!cacheReady) {
            if (!cacheEventGap && duringCache.size < 600) duringCache.addLast(event)
            else cacheEventGap = true
            return
        }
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
        if (event is DeltaEvent) {
            if (event.threadId == threadId && timeline.acceptDelta(event.method, event.turnId, event.itemId, event.delta, event.summaryIndex)) {
                if (event.method == "item/agentMessage/delta") lastLiveUpdate = SystemClock.elapsedRealtime()
                if (event.method == "item/agentMessage/delta" && event.delta.isNotBlank() &&
                    firstText(event.turnId, event.itemId)) {
                    mutableState.update { state ->
                        val started = state.responseStartedAt
                        if (started == null || state.completedThinking?.turnId == event.turnId) state
                        else state.copy(completedThinking = ResponseTiming(event.turnId,
                            (SystemClock.elapsedRealtime() - started).coerceAtLeast(0) / 1_000))
                    }
                    flushTimeline()
                } else scheduleTimeline()
                cacheChanged(HistoryChange.STREAM)
            }
            return
        }
        val params = (event as ControlEvent).params()
        if (Json.string(params, "threadId") != threadId) return
        when (event.method) {
            "thread/status/changed" -> {
                val previous = threadStatus
                val observed = Json.string(params.optJSONObject("status"), "type")
                threadStatus = observed
                val running = Timeline.isRunningStatus(observed)
                mutableState.update { it.copy(threadRunning = running) }
                if (observed != previous && running != timeline.activeTurn().isNotEmpty() && supports("thread/turns/list")) {
                    val requestGeneration = generation
                    viewModelScope.launch {
                        // The turn notification usually follows the thread status. Read history only if it is still missing.
                        delay(250)
                        if (!closed && requestGeneration == generation && threadStatus == observed &&
                            running != timeline.activeTurn().isNotEmpty()) refresh()
                    }
                }
            }
            "turn/started" -> {
                val startedId = Json.string(params.optJSONObject("turn"), "id")
                if (startedId.isEmpty() || (timeline.latestTurn() == startedId && Timeline.terminal(timeline.view().latestStatus()))) return
                lastLiveUpdate = SystemClock.elapsedRealtime()
                threadStatus = "active"
                mutableState.update { state -> state.copy(responseStartedAt = state.responseStartedAt ?: SystemClock.elapsedRealtime(),
                    quotaExhausted = false) }
            }
            "turn/completed" -> {
                val turn = params.optJSONObject("turn")
                val finishedAt = SystemClock.elapsedRealtime()
                val turnId = Json.string(turn, "id")
                if (timeline.activeTurn().isNotEmpty() && timeline.activeTurn() != turnId) return
                val outcome = Json.string(turn, "status")
                if (turnId.isEmpty() || !Timeline.terminal(outcome) ||
                    (timeline.latestTurn().isNotEmpty() && turnId != timeline.latestTurn())) return
                threadStatus = outcome
                val error = turn?.optJSONObject("error")
                val quotaFailure = isUsageLimitError(Json.string(error, "codexErrorInfo"), Json.string(error, "message"))
                val retry = submittedDraft?.takeIf { it.first == turnId }?.second
                if (retry != null) submittedDraft = null
                if (quotaFailure) {
                    quotaTurnId = turnId
                    if (!retry.isNullOrBlank() && uiState.value.composer.text.isBlank()) editDraft(retry)
                }
                mutableState.update { state ->
                    val elapsed = state.responseStartedAt?.let { (finishedAt - it).coerceAtLeast(0) / 1_000 }
                    state.copy(responseStartedAt = null, completedResponse = elapsed?.let { ResponseTiming(turnId, it) },
                        quotaExhausted = quotaFailure)
                }
            }
            "thread/name/updated" -> {
                val name = Json.string(params, "name").ifEmpty { Json.string(params, "threadName") }
                if (name.isNotEmpty()) renamed(name)
            }
            "thread/reverted" -> {
                refreshAfterRevert()
                return
            }
            "remote/reload" -> refresh()
            "thread/queue/changed" -> refreshQueue()
        }
        val updated = timeline.accept(event.method, params)
        if (updated || event.method.startsWith("turn/") || event.method == "thread/tokenUsage/updated") {
            val completed = event.method == "turn/completed"
            if (completed || event.method == "turn/started") flushTimeline() else scheduleTimeline()
            cacheChanged(if (completed) HistoryChange.TURN_END else HistoryChange.CONTENT)
        }
        if (event.method == "turn/completed") {
            refresh()
            checkDesktopTitle()
        }
    }

    private fun firstText(turnId: String, itemId: String): Boolean {
        if (firstTextTurn != turnId) {
            firstTextTurn = turnId
            firstTextItems.clear()
        }
        return firstTextItems.add(itemId)
    }

    private fun flushTimeline() {
        renderJob?.cancel()
        renderJob = null
        publishTimeline()
    }

    private fun scheduleTimeline() {
        if (renderJob?.isActive == true) return
        renderJob = viewModelScope.launch {
            delay(48)
            publishTimeline()
        }
    }

    private fun publishTimeline(loaded: Boolean? = null, error: String? = null) {
        val view = timeline.view()
        if (loaded == true && historyScope == repository.peerScope() && repository.synchronization.value.ready) {
            repository.observeHistory(historyScope, threadId, view.latestTurn(), view.latestStatus())
        }
        updateDiff(view)
        mutableState.update { state ->
            val title = if (isUntitled(state.title)) {
                val prompt = view.rows().firstOrNull { it.type() == "userMessage" && it.questionReplies().isEmpty() }
                conversationTitle(state.title, "", prompt?.bodyText().orEmpty())
            } else state.title
            state.copy(title = title, rows = view.rows(), activeTurn = view.activeTurn(), latestTurn = view.latestTurn(),
                threadRunning = Timeline.isRunningStatus(threadStatus),
                responseStartedAt = state.responseStartedAt.takeUnless {
                    state.activeTurn.isNotEmpty() && view.activeTurn().isEmpty() && !state.composer.sending
                },
                output = state.output?.let { output ->
                    timeline.renderedItem(output.itemId)?.let { output.copy(text = it.outputText()) } ?: output
                },
                latestStatus = view.latestStatus(), diff = view.diff(), latestRequestTokens = view.latestRequestTokens(),
                contextWindow = view.contextWindow(), history = state.history.copy(loaded = loaded ?: state.history.loaded,
                    canLoadEarlier = history.canLoadEarlier, hasGap = history.hasGap, error = error ?: state.history.error))
        }
    }

    private data class DiffSource(val turn: String, val patch: String, val files: List<Timeline.RenderRow>)

    private fun updateDiff(view: Timeline.View) {
        val fallback = if (view.diff().isNotBlank()) emptyList() else view.rows().filter {
            it.type() == "fileChange" && (view.latestTurn().isEmpty() || it.turnId() == view.latestTurn())
        }
        val source = DiffSource(view.latestTurn(), view.diff(), fallback)
        val previous = diffSource
        if (source == previous) return
        diffSource = source
        diffJob?.cancel()
        if (source.turn != previous?.turn || (source.patch.isBlank() && source.files.isEmpty())) {
            mutableState.update { it.copy(diffDocument = DiffDocument("", emptyList())) }
        }
        if (source.patch.isBlank() && source.files.isEmpty()) return
        diffJob = viewModelScope.launch {
            val result = withContext(Dispatchers.Default) { diffDocument(source.patch, source.files) }
            if (diffSource == source) mutableState.update { it.copy(diffDocument = result) }
        }
    }

    private fun resetTimeline() {
        generation++
        if (!cacheReady) {
            cacheReady = true
            duringCache.clear()
            cacheEventGap = false
        }
        historyJob?.cancel()
        verificationJob?.cancel()
        verificationJob = null
        historyJob = null
        renderJob?.cancel()
        firstTextItems.clear()
        firstTextTurn = ""
        refreshAgain = false
        timeline.clear()
        history.reset()
        threadStatus = ""
        quotaTurnId = ""
        submittedDraft = null
        cacheJob?.cancel()
        cacheJob = null
        cacheJobDeadline = null
        cacheWrites.reset()
        cache?.remove(cacheRecord)
        mutableState.update { it.copy(history = HistoryUiState(), resolvingRequestId = null, answeringQuestion = null, quotaExhausted = false,
            responseStartedAt = null, completedResponse = null, completedThinking = null,
            composer = it.composer.copy(sending = false, upload = null, preparing = false),
            models = ModelListUiState(), queue = it.queue.copy(loading = false, actionInProgress = null), output = null) }
        queueJob?.cancel()
        queueJob = null
        queueRefreshAgain = false
        queueActionJob?.cancel()
        modelJob?.cancel()
        cancelAttachmentWork()
        preparation = null
        attachmentTransfer = null
        outputJob?.cancel()
        closeMediaPreview()
        publishTimeline()
    }

    fun refreshQueue() {
        if (!supports("thread/queue/list") || !repository.synchronization.value.ready) return
        if (queueJob?.isActive == true) { queueRefreshAgain = true; return }
        val requestGeneration = generation
        queueJob = viewModelScope.launch {
            mutableState.update { it.copy(queue = it.queue.copy(loading = true, error = "")) }
            try {
                var cursor = ""
                val entries = linkedMapOf<String, QueuedItemUiState>()
                val cursors = mutableSetOf<String>()
                var complete = false
                var omitted = false
                while (entries.size < 100 && cursors.size < 100 && cursors.add(cursor)) {
                    val response = queuePage(cursor)
                    for (row in Json.rows(response.optJSONArray("data"))) {
                        val id = Json.string(row, "id")
                        if (id.isEmpty() || (entries.size == 100 && id !in entries)) { omitted = true; continue }
                        val input = row.optJSONArray("input")
                        val parts = Json.rows(input)
                        val body = Timeline.inputs(input)
                        entries[id] = QueuedItemUiState(id, body.take(180).ifBlank { "待发送消息" }, body,
                            parts.isNotEmpty() && parts.all { Json.string(it, "type") == "text" },
                            parts.count { Json.string(it, "type") != "text" })
                    }
                    val next = Json.string(response, "nextCursor")
                    if (next.isEmpty()) { complete = !omitted; break }
                    cursor = next
                }
                if (requestGeneration != generation) return@launch
                mutableState.update { it.copy(queue = it.queue.copy(items = entries.values.toList(), complete = complete),
                    composer = it.composer.copy(queueCount = entries.size)) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (requestGeneration == generation) mutableState.update { it.copy(queue = it.queue.copy(error = failure.message.orEmpty())) }
            } finally {
                if (requestGeneration == generation) {
                    queueJob = null
                    mutableState.update { it.copy(queue = it.queue.copy(loading = false)) }
                    if (queueRefreshAgain) { queueRefreshAgain = false; refreshQueue() }
                }
            }
        }
    }

    private suspend fun queuePage(cursor: String): JSONObject {
        var limit = 25
        while (true) {
            val args = Json.of("threadId", threadId, "limit", limit)
            if (cursor.isNotEmpty()) args.put("cursor", cursor)
            try { return repository.call("thread/queue/list", args) }
            catch (failure: RemoteException) {
                val message = failure.message.orEmpty()
                if (limit <= 1 || ("超过" !in message && "过大" !in message && !message.contains("too large", true))) throw failure
                limit = (limit / 4).coerceAtLeast(1)
            }
        }
    }

    fun updateQueue(id: String, text: String) {
        if (text.isBlank() || text.length > 40_000 || uiState.value.queue.items.none { it.id == id && it.editable }) return
        mutateQueue("thread/queue/update", id, Json.of("input", JSONArray().put(sessionTextInput(text))))
    }

    fun deleteQueue(id: String) = mutateQueue("thread/queue/delete", id)

    fun startQueue(id: String) {
        if (!turnIsActive()) mutateQueue("thread/queue/start", id)
    }

    fun moveQueue(id: String, offset: Int) {
        val queue = uiState.value.queue
        if (!queue.complete || queue.loading || offset !in -1..1) return
        val ids = queue.items.map { it.id }.toMutableList()
        val current = ids.indexOf(id)
        if (current < 0) return
        val target = if (offset == 0) 0 else (current + offset).coerceIn(ids.indices)
        if (target == current) return
        ids.add(target, ids.removeAt(current))
        mutateQueue("thread/queue/reorder", id, Json.of("queuedSubmissionIds", JSONArray(ids)))
    }

    private fun mutateQueue(method: String, id: String, args: JSONObject = JSONObject()) {
        if (!supports(method) || !repository.synchronization.value.ready || queueActionJob?.isActive == true ||
            uiState.value.queue.items.none { it.id == id }) return
        args.put("threadId", threadId)
        if (method != "thread/queue/reorder") args.put("queuedSubmissionId", id)
        val requestGeneration = generation
        mutableState.update { it.copy(queue = it.queue.copy(actionInProgress = id, error = "", confirmation = "")) }
        queueActionJob = viewModelScope.launch {
            try {
                val receipt = repository.recordedCall(method, args)
                if (requestGeneration != generation) return@launch
                val confirmation = when (method) {
                    "thread/queue/delete" -> if (receipt.result.optBoolean("deleted", true)) "已从队列移除" else "这条消息已不在队列中"
                    "thread/queue/reorder" -> "已更新发送顺序"
                    "thread/queue/start" -> "电脑已接收发送请求"
                    else -> "已保存队列编辑"
                }
                mutableState.update { state ->
                    state.copy(queue = state.queue.copy(confirmation = confirmation),
                        uncertainOperationId = state.uncertainOperationId?.takeUnless { it == receipt.operationId })
                }
                refreshQueue()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: OutcomeUnknown) {
                if (requestGeneration == generation) {
                    showUncertainOperation(failure)
                    mutableState.update { it.copy(queue = it.queue.copy(error = failure.message.orEmpty())) }
                }
            }
            catch (failure: Exception) {
                if (requestGeneration == generation) mutableState.update { it.copy(queue = it.queue.copy(error = failure.message.orEmpty())) }
            } finally {
                if (requestGeneration == generation) mutableState.update { it.copy(queue = it.queue.copy(actionInProgress = null)) }
            }
        }
    }

    fun loadModels() = requestModels(false)
    fun refreshModels() = requestModels(true)

    private fun requestModels(force: Boolean) {
        val currentScope = repository.peerScope()
        if (!force) repository.getCachedModels(currentScope)?.let { cached ->
            mutableState.update { it.copy(models = ModelListUiState(cached)) }
            return
        }
        if (!supports("model/list") || !repository.synchronization.value.ready || modelJob?.isActive == true) return
        val requestGeneration = generation
        mutableState.update { it.copy(models = it.models.copy(loading = true, error = "")) }
        modelJob = viewModelScope.launch {
            try {
                val models = linkedMapOf<String, ModelOptionUiState>()
                val cursors = mutableSetOf<String>()
                var cursor = ""
                while (models.size < 500 && cursors.size < 16 && cursors.add(cursor)) {
                    val args = Json.of("limit", 60)
                    if (cursor.isNotEmpty()) args.put("cursor", cursor)
                    val result = repository.readForPeer(currentScope, "model/list", args)
                    for (row in Json.rows(result.optJSONArray("data"))) {
                        val id = Json.first(Json.string(row, "model"), Json.string(row, "id"))
                        if (id.isEmpty() || row.optBoolean("hidden")) continue
                        val efforts = Json.rows(row.optJSONArray("supportedReasoningEfforts")).mapNotNull { option ->
                            val effort = Json.string(option, "reasoningEffort")
                            if (effort.isEmpty()) null else ModelEffortUiState(effort, Json.string(option, "description"))
                        }.distinctBy { it.id }
                        val fast = Json.rows(row.optJSONArray("serviceTiers")).firstOrNull {
                            Json.string(it, "id") in setOf("priority", "fast")
                        }
                        models.putIfAbsent(id, ModelOptionUiState(id, Json.first(Json.string(row, "displayName"), id),
                            Json.string(row, "description"), Json.string(row, "defaultReasoningEffort"), efforts, row.optBoolean("isDefault"),
                            fast?.let { Json.string(it, "id") }, Json.string(fast, "description"), row.has("serviceTiers")))
                    }
                    cursor = Json.string(result, "nextCursor")
                    if (cursor.isEmpty()) break
                }
                val list = models.values.toList()
                if (requestGeneration != generation || currentScope != repository.peerScope()) return@launch
                repository.putCachedModels(currentScope, list)
                if (requestGeneration == generation) mutableState.update { it.copy(models = ModelListUiState(list)) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (requestGeneration == generation) mutableState.update { it.copy(models = it.models.copy(loading = false, error = failure.message.orEmpty())) }
            }
        }
    }

    private fun turnIsActive(): Boolean = timeline.activeTurn().isNotEmpty() || Timeline.isRunningStatus(threadStatus) ||
        Timeline.isRunningStatus(uiState.value.latestStatus)

    private fun canQueue(items: List<AttachmentUiState>, methods: Set<String>): Boolean =
        if (items.isEmpty()) "remote/queue" in methods || "thread/queue/add" in methods
        else items.all { it.image } && "thread/queue/add" in methods

    private fun dispatch(text: String, mode: SendMode, original: ComposerUiState?, selected: List<PreparedAttachment>, question: String? = null) {
        val composer = uiState.value.composer
        if (composer.sending || composer.preparing || !uiState.value.ready) return
        val active = timeline.activeTurn()
        if ((mode == SendMode.START && turnIsActive()) || (mode == SendMode.STEER && active.isEmpty()) ||
            (mode == SendMode.QUEUE && !turnIsActive())) {
            errorMessage("原会话已切换运行状态。请重新选择发送方式。")
            return
        }
        val method = when (mode) {
            SendMode.START -> "turn/start"
            SendMode.STEER -> "turn/steer"
            SendMode.QUEUE -> if (selected.isEmpty() && supports("remote/queue")) "remote/queue" else "thread/queue/add"
        }
        if (!supports(method) || (mode == SendMode.QUEUE && selected.any { !it.state.image })) {
            errorMessage("当前会话不支持这种发送方式。")
            return
        }
        val modelSettings = original ?: composer
        val modelScope = repository.peerScope()
        val limits = uiState.value.attachmentLimits
        val staged = selected.mapNotNull { item -> item.snapshot?.let { AttachmentTransfer.Part(item.state.name, it, item.bytes) } }
        if (selected.size > limits.maxCount || selected.filter { it.snapshot == null }.sumOf { it.bytes } > limits.maxInlineBytes ||
            selected.sumOf { it.bytes } > limits.maxTotalBytes || staged.any { it.bytes() > limits.maxFileBytes } ||
            (staged.isNotEmpty() && limits.chunkBytes <= 0) || selected.any { !it.state.image && it.snapshot == null && it.bytes > limits.maxInlineDocumentBytes }) {
            errorMessage("当前连接的附件上限已变化，请减少附件后再发送。")
            return
        }
        val clientId = UUID.randomUUID().toString()
        val requestEpoch = repository.synchronization.value.epoch
        val requestProfile = repository.connection.value.profileId
        val wire = epochCallbacks(requestEpoch, requestProfile)
        val resumable = supports("remote/attachment/status")
        val window = if (resumable) limits.uploadWindow else 1
        val attachmentChunk = if (window > 1 || repository.connection.value.lanMode) limits.chunkBytes
            else minOf(limits.chunkBytes, 64 * 1024)
        editComposer { it.copy(sending = true) }
        mutableState.update { it.copy(answeringQuestion = question, actionError = "") }
        val requestGeneration = generation
        viewModelScope.launch {
            var ids = emptyList<String>()
            var consumed = false
            var waitingForReceipt = false
            try {
                // An unopened picker must not block a restored Fast draft.
                if (mode == SendMode.START && modelSettings.speed == ResponseSpeed.FAST && uiState.value.speedControl &&
                    repository.getCachedModels(modelScope)?.firstOrNull { it.id == modelSettings.model }?.fastTier == null) {
                    requestModels(true)
                    withTimeoutOrNull(4000) { modelJob?.join() }
                }
                if (closed || requestGeneration != generation || modelScope != repository.peerScope() ||
                    !sameUploadPeer(requestEpoch, requestProfile)) throw RemoteException("连接已变化，请核对原会话。")
                if (staged.isNotEmpty()) ids = upload(staged, attachmentChunk, resumable, window, wire)
                if (closed || requestGeneration != generation || !sameUploadPeer(requestEpoch, requestProfile) ||
                    (mode == SendMode.START && turnIsActive()) || (mode == SendMode.STEER && active != timeline.activeTurn()) ||
                    (mode == SendMode.QUEUE && !turnIsActive())) {
                    throw RemoteException("上传期间会话状态发生变化，请重新选择发送方式。")
                }
                val input = sessionTurnInput(text, selected, ids)
                val args = when (method) {
                    "remote/queue" -> Json.of("threadId", threadId, "text", text)
                    "thread/queue/add" -> Json.of("threadId", threadId, "input", input)
                    else -> Json.of("threadId", threadId, "input", input, "clientUserMessageId", clientId)
                }
                if (mode == SendMode.STEER) args.put("expectedTurnId", active)
                if (modelScope != repository.peerScope()) throw RemoteException("账号已变化，请核对原会话。")
                val speedNotice = if (mode == SendMode.START) {
                    val model = repository.getCachedModels(modelScope)?.firstOrNull { it.id == modelSettings.model }
                    applyTurnSettings(args, modelSettings.model, modelSettings.effort, modelSettings.speed,
                        uiState.value.speedControl, model?.fastTier)
                } else ""
                setUploadProgress(null)
                val revision = timeline.revision()
                val precedingItem = if (mode == SendMode.STEER) timeline.lastChatItemInTurn(active) else ""
                if (mode == SendMode.START) mutableState.update { it.copy(responseStartedAt = SystemClock.elapsedRealtime()) }
                val receipt = repository.recordedCall(method, args, clientId)
                val response = receipt.result
                consumed = true
                if (requestGeneration != generation) return@launch
                mutableState.update { it.copy(uncertainOperationId = null, speedNotice = speedNotice) }
                if (mode == SendMode.QUEUE) refreshQueue() else {
                    val receivedTurn = response.optJSONObject("turn")
                    receivedTurn?.let { timeline.syncLatestTurn(it, revision) }
                    val turnId = if (mode == SendMode.STEER) active else Json.string(receivedTurn, "id")
                        .ifEmpty { Json.string(response, "turnId") }.ifEmpty { timeline.activeTurn() }
                    val media = selected.map { Timeline.MessageMedia(if (it.state.image) "image" else "file", it.state.name, it.imageData) }
                    timeline.sent(receipt.operationId, turnId, text, media, mode == SendMode.START, precedingItem)
                    if (mode == SendMode.START) mutableState.update {
                        it.copy(title = conversationTitle(it.title, "", text.ifBlank { media.firstOrNull()?.name().orEmpty() }))
                    }
                    publishTimeline(loaded = true)
                    cacheChanged()
                }
                if (selected.isNotEmpty()) {
                    prepared.removeAll(selected.toSet())
                    publishAttachments()
                    deleteAttachments(selected)
                }
                val current = uiState.value.composer
                val turn = response.optJSONObject("turn")
                val submittedTurnId = Json.string(turn, "id")
                val quotaFailure = submittedTurnId.isNotEmpty() && submittedTurnId == quotaTurnId
                if (mode == SendMode.START && original != null && submittedTurnId.isNotEmpty() &&
                    !quotaFailure && Timeline.isRunningStatus(Json.string(turn, "status"))) {
                    submittedDraft = submittedTurnId to original.text
                }
                if (!quotaFailure && original != null && current.text == original.text && current.quote == original.quote) {
                    editDraft("")
                    quote("")
                    editComposer { it.copy(acceptedSubmissions = it.acceptedSubmissions + 1) }
                }
            } catch (cancelled: CancellationException) {
                waitingForReceipt = true
                throw cancelled
            } catch (unknown: OutcomeUnknown) {
                waitingForReceipt = true
                if (requestGeneration == generation) showUncertainOperation(unknown)
            }
            catch (failure: Exception) { if (requestGeneration == generation) fail(failure) }
            finally {
                if (!consumed && !waitingForReceipt && ids.isNotEmpty()) AttachmentTransfer.release(main, wire, ids)
                if (requestGeneration == generation) {
                    editComposer { it.copy(sending = false, upload = null) }
                    mutableState.update {
                        it.copy(answeringQuestion = null, responseStartedAt =
                            if (!consumed && mode == SendMode.START && timeline.activeTurn().isEmpty()) null else it.responseStartedAt)
                    }
                }
            }
        }
    }

    private fun sameUploadPeer(epoch: String, profile: String): Boolean =
        epoch == repository.synchronization.value.epoch && profile == repository.connection.value.profileId

    private fun epochCallbacks(expectedEpoch: String, expectedProfile: String = repository.connection.value.profileId) =
        AttachmentTransfer.Call { method, args, callback ->
        when {
            !sameUploadPeer(expectedEpoch, expectedProfile) -> callback.done(null, "桌面连接已更新，请重试。", "OPERATION_SCOPE_CHANGED")
            !repository.synchronization.value.ready -> callback.done(null, "连接尚未就绪，正在等待电脑重连。", "NOT_READY")
            else -> repository.link.request(method, args, null, false, callback)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun upload(parts: List<AttachmentTransfer.Part>, chunk: Int, resumable: Boolean, window: Int, wire: AttachmentTransfer.Call): List<String> =
        suspendCancellableCoroutine { continuation ->
            val owner = generation
            val total = parts.sumOf { it.bytes().toLong() }
            val started = SystemClock.elapsedRealtime()
            setUploadProgress(UploadProgress(0, total))
            val transfer = AttachmentTransfer(main, wire, threadId, parts, chunk, resumable, window, object : AttachmentTransfer.Listener {
                override fun progress(sent: Int, totalBytes: Int) {
                    if (!closed && owner == generation) {
                        val elapsed = SystemClock.elapsedRealtime() - started
                        val average = if (elapsed >= 1_000 && sent > 0) sent * 1_000L / elapsed else null
                        setUploadProgress(UploadProgress(sent.toLong(), totalBytes.toLong(), average))
                    }
                }
                override fun done(ids: List<String>, failure: String?, canceled: Boolean) {
                    if (owner == generation) attachmentTransfer = null
                    if (!continuation.isActive) {
                        if (ids.isNotEmpty()) AttachmentTransfer.release(main, wire, ids)
                    } else if (canceled) continuation.cancel()
                    else if (failure != null) continuation.resumeWithException(RemoteException(failure))
                    else continuation.resume(ids) { _, lost, _ -> main.post { AttachmentTransfer.release(main, wire, lost) } }
                }
            })
            attachmentTransfer = transfer
            continuation.invokeOnCancellation { transfer.cancel() }
            transfer.start()
        }

    fun loadOutput(itemId: String) {
        val item = timeline.renderedItem(itemId) ?: return
        outputJob?.cancel()
        val canFetch = supports("thread/items/read") && item.turnId().isNotEmpty() && repository.synchronization.value.ready
        val fetch = canFetch && (item.outputDeferred() || (item.clipped() && item.fromHistory()))
        mutableState.update { it.copy(output = OutputUiState(itemId, item.title(), item.outputText(), loading = fetch, markdown = item.type() == "agentMessage")) }
        if (!fetch) return
        val requestGeneration = generation
        outputJob = viewModelScope.launch {
            try {
                val revision = timeline.revision()
                val args = Json.of("threadId", threadId, "turnId", item.turnId(), "itemIds", JSONArray().put(itemId))
                val result = repository.call("thread/items/read", args)
                if (requestGeneration != generation) return@launch
                val rows = Json.rows(result.optJSONArray("data"))
                if (rows.isEmpty()) throw RemoteException("电脑没有返回这项输出。")
                if (timeline.mergeUpdates(rows, revision)) {
                    publishTimeline()
                    cacheChanged()
                }
                val loaded = timeline.renderedItem(itemId) ?: return@launch
                mutableState.update { it.copy(output = OutputUiState(itemId, loaded.title(), loaded.outputText(), markdown = loaded.type() == "agentMessage")) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (requestGeneration == generation) mutableState.update { it.copy(output = it.output?.copy(loading = false, error = failure.message.orEmpty())) }
            }
        }
    }

    private fun Timeline.RenderRow.outputText(): String =
        if (clipped()) text() + "\n\n… 单项内容达到手机显示上限" else text()

    fun dismissOutput() {
        outputJob?.cancel()
        mutableState.update { it.copy(output = null) }
    }

    fun previewAttachment(id: String) {
        val file = prepared.firstOrNull { it.state.id == id } ?: return
        previewLocalMedia(file.state.name, file.imageData, file.state.details)
    }

    fun previewAttachedImage(media: Timeline.MessageMedia) = previewLocalMedia(media.name(), media.imageData())

    @JvmOverloads
    fun previewLocalMedia(name: String, imageData: String, detail: String = "") {
        closeMediaPreview()
        val title = name.ifBlank { "附件" }
        if (imageData.isEmpty()) {
            mutableState.update { it.copy(mediaPreview = MediaPreviewUiState(title, detail = detail.ifBlank { "电脑端附件" })) }
            return
        }
        mutableState.update { it.copy(mediaPreview = MediaPreviewUiState(title, loading = true, detail = detail)) }
        decodePreview(title, { decodeAttachmentImage(imageData) }, previewGeneration)
    }

    internal val downloads = PhoneDownloads(viewModelScope)

    internal fun download(context: Context, file: PhoneFile, destination: Uri?) {
        val peer = repository.peerScope()
        val args = Json.of("threadId", threadId, "path", file.source)
        val label = file.source.replace('\\', '/').substringAfterLast('/')
        if (file.media == null && file.bitmap == null && !file.source.startsWith("https://", true)) {
            timeline.view().rows().lastOrNull {
                it.type() == "agentMessage" && it.text().contains(label) &&
                    it.text().replace('\\', '/').contains(file.source.replace('\\', '/'))
            }?.let { args.put("turnId", it.turnId()).put("itemId", it.id()) }
        }
        file.media?.let {
            args.put("turnId", file.turn).put("itemId", it.sourceItem()).put("attachmentIndex", it.sourceIndex())
        }
        var opened: JSONObject? = null
        fun checkConnection() {
            if (!ownsPeer(peer) || !repository.synchronization.value.ready) throw RemoteException("请先连接原电脑。")
            if (!supports("remote/file/open") || !supports("remote/file/chunk")) {
                throw RemoteException("请将电脑桥接更新至 3.2.6 并重启 Codex。")
            }
        }
        downloads.start(context, file, destination, prepare = {
            checkConnection()
            val info = repository.readForPeer(peer, "remote/file/open", args)
            opened = info
            info.getString("name")
        }) { out, progress ->
            checkConnection()
            receiveFile(args, out, progress) { method, params ->
                if (method == "remote/file/open") opened ?: repository.readForPeer(peer, method, params)
                else repository.readForPeer(peer, method, params).also {
                    if (it.optBoolean("binaryDownload")) downloads.accelerated = true
                    downloads.compactTransfer = it.opt("rawBlock") is ByteArray
                }
            }
        }
    }

    fun previewDesktopImage(itemId: String) {
        val item = timeline.renderedItem(itemId) ?: return
        if (item.turnId().isEmpty() || !repository.synchronization.value.ready) return
        closeMediaPreview()
        val owner = previewGeneration
        val title = "截图"
        mutableState.update { it.copy(mediaPreview = MediaPreviewUiState(title, loading = true)) }
        if (supports(DesktopImageDownload.INFO) && supports(DesktopImageDownload.CHUNK)) {
            val wire = epochCallbacks(repository.synchronization.value.epoch)
            desktopImage = DesktopImageDownload(main, wire, threadId, item.turnId(), itemId,
                object : DesktopImageDownload.Listener {
                    override fun progress(percent: Int) {
                        if (owner == previewGeneration && !closed) mutableState.update { it.copy(mediaPreview = it.mediaPreview?.copy(progress = percent)) }
                    }
                    override fun done(preview: DesktopImageDownload.Preview?, error: String?) {
                        if (owner != previewGeneration || closed) return
                        desktopImage = null
                        if (preview == null || error != null) previewError(error ?: "电脑没有返回截图数据。")
                        else decodePreview(preview.name(), { decodeAttachmentImage(preview.bytes()) }, owner)
                    }
                }).also { it.start() }
        } else if (supports("remote/image/read")) {
            previewJob = viewModelScope.launch {
                try {
                    val response = repository.call("remote/image/read", Json.of("threadId", threadId, "turnId", item.turnId(), "itemId", itemId))
                    if (owner != previewGeneration || closed) return@launch
                    decodePreview(Json.first(Json.string(response, "name"), title), { decodeAttachmentImage(Json.string(response, "image")) }, owner)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { if (owner == previewGeneration) previewError(failure.message.orEmpty()) }
            }
        } else previewError("当前桌面连接不提供截图预览。")
    }

    private fun decodePreview(title: String, decode: () -> android.graphics.Bitmap?, owner: Int) {
        previewJob = viewModelScope.launch {
            try {
                val image = withContext(Dispatchers.IO) { decode() }
                if (owner != previewGeneration || closed) return@launch
                if (image == null) previewError("图片无法预览。")
                else mutableState.update {
                    it.copy(mediaPreview = MediaPreviewUiState(title, bitmap = image, detail = it.mediaPreview?.detail.orEmpty()))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (owner == previewGeneration) previewError("图片无法预览。") }
        }
    }

    private fun previewError(error: String) {
        mutableState.update { it.copy(mediaPreview = it.mediaPreview?.copy(loading = false, progress = null, error = error.ifBlank { "图片无法预览。" })) }
    }

    fun closeMediaPreview() {
        previewGeneration++
        previewJob?.cancel()
        desktopImage?.cancel()
        desktopImage = null
        mutableState.update { it.copy(mediaPreview = null) }
    }

    fun dismissMediaPreview() = closeMediaPreview()

    private fun launchAction(method: String, params: JSONObject) {
        if (!supports(method) || !repository.synchronization.value.ready) return
        viewModelScope.launch {
            clearActionError()
            try { repository.call(method, params) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { fail(failure) }
        }
    }

    private fun editComposer(change: (ComposerUiState) -> ComposerUiState) {
        val previous = uiState.value.composer
        val next = change(previous)
        mutableState.update { it.copy(composer = next.copy(canQueue = canQueue(next.attachments, it.methods))) }
        if (previous.text == next.text && previous.quote == next.quote && previous.model == next.model &&
            previous.effort == next.effort && previous.speed == next.speed && previous.attachments == next.attachments) return
        composerEditedBeforeLoad = composerEditedBeforeLoad || !composerDraftLoaded
        composerDraftRevision++
        main.removeCallbacks(saveComposer)
        main.postDelayed(saveComposer, 320)
    }
    private fun supports(method: String) = method in repository.capabilities.value.methods
    private fun fail(failure: Exception) {
        if (failure is RemoteException && isUsageLimitError(failure.code, failure.message.orEmpty())) {
            mutableState.update { it.copy(quotaExhausted = true) }
        }
        errorMessage(failure.message.orEmpty())
    }
    private fun errorMessage(message: String) { mutableState.update { it.copy(actionError = message.take(800).ifBlank { "操作未完成。" }) } }

    override fun onCleared() {
        flushComposerDraft()
        snapshotToMemoryCache(repository.peerScope())
        closed = true
        flushCache()
        cancelAttachmentWork()
        closeMediaPreview()
        if (cache == null) discardSnapshots(prepared)
        super.onCleared()
    }

    companion object {
        fun factory(repository: RemoteRepository, threadId: String, title: String, projectName: String = "",
                    initialDraft: String = "", persistDraft: (String) -> Unit = {}, attachmentContext: Context? = null,
                    cache: EncryptedCache? = null) = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass == ChatViewModel::class.java)
                return ChatViewModel(repository, threadId, title, projectName, initialDraft, persistDraft, attachmentContext, cache) as T
            }
        }
    }
}
