package local.codex.remote.data.model

import android.graphics.Bitmap
import local.codex.remote.Json
import local.codex.remote.Timeline
import local.codex.remote.data.remote.ConnectionState
import org.json.JSONObject

enum class SessionTab { CONVERSATION, ACTIVITY, DIFF }

enum class PendingRequestKind { COMMAND, FILE_CHANGES, PERMISSIONS, QUESTION }

data class QuestionOption(val label: String, val description: String)

data class PendingQuestion(
    val id: String,
    val header: String,
    val question: String,
    val options: List<QuestionOption>,
    val allowsCustomAnswer: Boolean,
)

data class PendingRequestUiState(
    val id: String,
    val threadId: String,
    val kind: PendingRequestKind,
    val reason: String,
    val command: String,
    val workingDirectory: String,
    val grantRoot: String,
    val permissions: String,
    val availableDecisions: List<String>,
    val questions: List<PendingQuestion>,
    val requestedAtMs: Long = 0L,
) {
    companion object {
        fun from(record: JSONObject): PendingRequestUiState? {
            val id = Json.string(record, "requestId").ifEmpty { return null }
            val params = record.optJSONObject("params") ?: return null
            val threadId = Json.string(params, "threadId").ifEmpty { return null }
            val kind = when (Json.string(record, "method")) {
                "item/commandExecution/requestApproval" -> PendingRequestKind.COMMAND
                "item/fileChange/requestApproval" -> PendingRequestKind.FILE_CHANGES
                "item/permissions/requestApproval" -> PendingRequestKind.PERMISSIONS
                "item/tool/requestUserInput", "tool/requestUserInput" -> PendingRequestKind.QUESTION
                else -> return null
            }
            val questions = Json.rows(params.optJSONArray("questions")).mapNotNull { question ->
                val questionId = Json.string(question, "id").ifEmpty { return@mapNotNull null }
                val header = Json.string(question, "header")
                val options = Json.rows(question.optJSONArray("options")).mapNotNull { option ->
                    val label = Json.string(option, "label")
                    label.takeIf { it.isNotEmpty() }?.let { QuestionOption(it, Json.string(option, "description")) }
                }
                PendingQuestion(questionId, header, Json.string(question, "question").ifEmpty { header }, options,
                    question.optBoolean("isOther") || options.isEmpty())
            }
            val bridgeDecisions = listOf("accept", "decline", "cancel")
            val advertised = params.optJSONArray("availableDecisions")
            val choices = when {
                kind == PendingRequestKind.QUESTION -> emptyList()
                advertised == null -> bridgeDecisions
                else -> (0 until advertised.length()).mapNotNull { index ->
                    (advertised.opt(index) as? String)?.takeIf { it in bridgeDecisions }
                }
            }
            return PendingRequestUiState(id, threadId, kind, Json.string(params, "reason"),
                Json.string(params, "command"), Json.string(params, "cwd"), Json.string(params, "grantRoot"),
                Json.string(params, "permissions"), choices, questions, params.optLong("remoteRequestedAtMs"))
        }
    }
}

data class HistoryUiState(
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val canLoadEarlier: Boolean = false,
    val hasGap: Boolean = false,
    val error: String = "",
    val cacheNotice: String = "",
)

data class UploadProgress(val sentBytes: Long, val totalBytes: Long, val averageBytesPerSecond: Long? = null) {
    val fraction: Float get() = if (totalBytes <= 0) 0f else
        (sentBytes.coerceIn(0, totalBytes).toDouble() / totalBytes).toFloat()
}

data class AttachmentUiState(
    val id: String,
    val name: String,
    val bytes: Long,
    val image: Boolean,
    val thumbnail: Bitmap? = null,
    val details: String = "",
)

data class AttachmentLimits(
    val maxCount: Int = 1,
    val maxInlineBytes: Int = 389_120,
    val maxInlineDocumentBytes: Int = 0,
    val maxFileBytes: Int = 0,
    val maxTotalBytes: Int = 389_120,
    val chunkBytes: Int = 0,
    val uploadWindow: Int = 1,
    val extensions: Set<String> = emptySet(),
) {
    val supportsDocuments: Boolean get() = extensions.isNotEmpty() && maxFileBytes > 0
}

data class ModelEffortUiState(val id: String, val description: String)
enum class ResponseSpeed(val label: String) { DESKTOP("沿用桌面"), STANDARD("标准"), FAST("Fast") }

data class ModelOptionUiState(
    val id: String,
    val title: String,
    val description: String,
    val defaultEffort: String,
    val efforts: List<ModelEffortUiState>,
    val isDefault: Boolean,
    val fastTier: String? = null,
    val fastDescription: String = "",
    val hasSpeedCatalog: Boolean = false,
)
data class ModelListUiState(val items: List<ModelOptionUiState> = emptyList(), val loading: Boolean = false, val error: String = "")

data class QueuedItemUiState(
    val id: String,
    val preview: String,
    val text: String,
    val editable: Boolean,
    val attachmentCount: Int,
)
data class QueueUiState(
    val items: List<QueuedItemUiState> = emptyList(),
    val complete: Boolean = false,
    val loading: Boolean = false,
    val actionInProgress: String? = null,
    val error: String = "",
    val confirmation: String = "",
)

data class OutputUiState(
    val itemId: String, val title: String, val text: String = "", val loading: Boolean = false, val error: String = "",
    val markdown: Boolean = false,
)
data class MediaPreviewUiState(
    val title: String,
    val bitmap: Bitmap? = null,
    val progress: Int? = null,
    val loading: Boolean = false,
    val error: String = "",
    val detail: String = "",
)

data class ComposerUiState(
    val text: String = "",
    val quote: String = "",
    val model: String = "",
    val effort: String = "",
    val speed: ResponseSpeed = ResponseSpeed.DESKTOP,
    val queueCount: Int = 0,
    val attachments: List<AttachmentUiState> = emptyList(),
    val upload: UploadProgress? = null,
    val sending: Boolean = false,
    val preparing: Boolean = false,
    val canQueue: Boolean = false,
    val validation: String = "",
    val acceptedSubmissions: Long = 0L,
)

data class ResponseTiming(val turnId: String, val elapsedSeconds: Long)

data class SessionUiState(
    val threadId: String,
    val title: String,
    val projectName: String = "",
    val connection: ConnectionState,
    val ready: Boolean = false,
    val methods: Set<String> = emptySet(),
    val tab: SessionTab = SessionTab.CONVERSATION,
    val rows: List<Timeline.RenderRow> = emptyList(),
    val activeTurn: String = "",
    val threadRunning: Boolean = false,
    val sidecar: Boolean = false,
    val latestTurn: String = "",
    val latestStatus: String = "",
    val responseStartedAt: Long? = null,
    val completedResponse: ResponseTiming? = null,
    val completedThinking: ResponseTiming? = null,
    val latestRequestTokens: Long = 0,
    val contextWindow: Long = 0,
    val pending: List<PendingRequestUiState> = emptyList(),
    val diff: String = "",
    val diffDocument: DiffDocument = DiffDocument("", emptyList()),
    val history: HistoryUiState = HistoryUiState(),
    val composer: ComposerUiState = ComposerUiState(),
    val attachmentLimits: AttachmentLimits = AttachmentLimits(),
    val models: ModelListUiState = ModelListUiState(),
    val speedControl: Boolean = false,
    val speedNotice: String = "",
    val queue: QueueUiState = QueueUiState(),
    val resolvingRequestId: String? = null,
    val answeringQuestion: String? = null,
    val output: OutputUiState? = null,
    val mediaPreview: MediaPreviewUiState? = null,
    val actionError: String = "",
    val quotaExhausted: Boolean = false,
    val uncertainOperationId: String? = null,
    val draftNotice: String = "",
    val threadSyncError: String = "",
)
