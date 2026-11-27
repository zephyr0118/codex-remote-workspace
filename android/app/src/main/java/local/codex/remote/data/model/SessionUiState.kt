package local.codex.remote.data.model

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
                Json.string(params, "permissions"), choices, questions)
        }
    }
}

data class HistoryUiState(
    val loaded: Boolean = false,
    val loading: Boolean = false,
    val canLoadEarlier: Boolean = false,
    val hasGap: Boolean = false,
    val error: String = "",
)

data class UploadProgress(val sentBytes: Long, val totalBytes: Long) {
    val fraction: Float get() = if (totalBytes <= 0) 0f else
        (sentBytes.coerceIn(0, totalBytes).toDouble() / totalBytes).toFloat()
}

data class AttachmentUiState(val id: String, val name: String, val bytes: Long, val image: Boolean)

data class ComposerUiState(
    val text: String = "",
    val quote: String = "",
    val model: String = "",
    val effort: String = "",
    val queueCount: Int = 0,
    val attachments: List<AttachmentUiState> = emptyList(),
    val upload: UploadProgress? = null,
    val sending: Boolean = false,
)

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
    val latestTurn: String = "",
    val latestStatus: String = "",
    val latestRequestTokens: Long = 0,
    val contextWindow: Long = 0,
    val pending: List<PendingRequestUiState> = emptyList(),
    val diff: String = "",
    val history: HistoryUiState = HistoryUiState(),
    val composer: ComposerUiState = ComposerUiState(),
    val actionError: String = "",
)
