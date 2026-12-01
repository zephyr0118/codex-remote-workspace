package local.codex.remote.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.codex.remote.data.model.PendingQuestion
import local.codex.remote.data.model.PendingRequestKind
import local.codex.remote.data.model.PendingRequestUiState
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

private val highRiskCommandPattern = Regex(
    "(?i)(?:\\brm\\s+-[a-z]*[rf]|\\bdel\\s+/[fqsa]|remove-item\\b.*-recurse|git\\s+reset\\s+--hard|git\\s+push\\b.*--force|\\bdrop\\s+(?:table|database)\\b|\\bshutdown\\b|\\btaskkill\\b|\\bstop-process\\b|\\bformat\\s+[a-z]:|curl\\b.*\\|\\s*(?:sh|bash|iex)|invoke-expression\\b)",
)

internal fun isHighRiskApprovalCommand(command: String): Boolean =
    command.isNotBlank() && highRiskCommandPattern.containsMatchIn(command)

private const val customAnswerIndex = -1
private const val maxCustomAnswerLength = 3_000

@Composable
fun PendingApprovalCard(
    request: PendingRequestUiState,
    enabled: Boolean,
    onOpen: () -> Unit,
    onDecision: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    submitting: Boolean = false,
    additionalCount: Int = 0,
    compact: Boolean = false,
) {
    val colors = CodexTheme.colors
    val question = request.kind == PendingRequestKind.QUESTION
    Surface(
        modifier = modifier.fillMaxWidth()
            .padding(start = CodexSpacing.compact, end = CodexSpacing.compact, bottom = CodexSpacing.small)
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = CodexShapes.field, color = colors.statusPendingBg, contentColor = colors.textPrimary,
        border = BorderStroke(CodexSpacing.hairline, colors.statusPending),
        shadowElevation = 1.dp,
    ) {
        Column(
            Modifier.padding(start = CodexSpacing.compact, end = CodexSpacing.compact, bottom = CodexSpacing.small),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.WarningAmber, null, Modifier.size(19.dp), tint = colors.statusPending)
                Column(Modifier.weight(1f)) {
                    Text(request.kind.title, style = CodexTypography.screenTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (additionalCount > 0) Text("另有 $additionalCount 项请求", style = CodexTypography.captionMeta,
                        color = colors.statusPending)
                }
                TextButton(onClick = onOpen) {
                    Text(if (question) "回答" else "详情")
                    if (!question) Icon(Icons.Rounded.KeyboardArrowUp, null, Modifier.size(17.dp))
                }
            }
            if (!compact && question) {
                request.questions.firstOrNull()?.question?.takeIf { it.isNotBlank() }?.let { prompt ->
                    Text(prompt, style = CodexTypography.bodyDefault, color = colors.textSecondary,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            } else if (!compact) {
                val preview = request.command.ifBlank { request.grantRoot.ifBlank { request.workingDirectory } }
                if (isHighRiskApprovalCommand(request.command)) {
                    Surface(
                        color = colors.statusDangerBg,
                        contentColor = colors.statusDanger,
                        shape = CodexShapes.badge,
                        border = BorderStroke(CodexSpacing.hairline, colors.statusDanger),
                    ) {
                        Text(
                            "高风险命令 · 请仔细核对参数",
                            modifier = Modifier.padding(horizontal = CodexSpacing.small, vertical = 4.dp),
                            style = CodexTypography.captionMeta,
                        )
                    }
                }
                if (preview.isNotBlank()) ApprovalCodeBox(preview.take(1_800), maxLines = 2)
                else if (request.reason.isNotBlank()) Text(request.reason, style = CodexTypography.bodyDefault,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (request.kind == PendingRequestKind.FILE_CHANGES) {
                    ApprovalButtons(request, enabled && !submitting, onDecision)
                }
            }
            if (submitting) Text("正在提交…", style = CodexTypography.captionMeta, color = colors.statusPending)
        }
    }
}

@Composable
fun ApprovalSheet(
    request: PendingRequestUiState,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onDecision: (String, String) -> Unit,
    onAnswer: (String, Map<String, String>) -> Unit,
    submitting: Boolean = false,
    error: String = "",
    computer: String = "",
    project: String = "",
    onDenyAndSteer: (String, String) -> Unit = { id, _ -> onDecision(id, "decline") },
) {
    ChatSheet(request.kind.title, onDismiss) {
        ChatSheetError(error)
        if (request.kind == PendingRequestKind.QUESTION) {
            QuestionForm(request, enabled, submitting, onAnswer)
        } else {
            val colors = CodexTheme.colors
            var showSteer by rememberSaveable(request.id) { mutableStateOf(false) }
            var steerText by rememberSaveable(request.id) { mutableStateOf("") }
            val requestTime = rememberSaveable(request.requestedAtMs) {
                request.requestedAtMs.takeIf { it > 0 }?.let {
                    java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))
                }.orEmpty()
            }
            val riskLabel = when (request.kind) {
                PendingRequestKind.COMMAND -> "高风险 · 执行终端命令"
                PendingRequestKind.PERMISSIONS -> "高风险 · 授予额外权限"
                PendingRequestKind.FILE_CHANGES -> "中风险 · 修改工作区文件"
                PendingRequestKind.QUESTION -> "低风险 · 对话确认"
            }
            val riskBg = if (request.kind == PendingRequestKind.COMMAND || request.kind == PendingRequestKind.PERMISSIONS) {
                colors.statusDangerBg
            } else colors.statusPendingBg
            val riskTint = if (request.kind == PendingRequestKind.COMMAND || request.kind == PendingRequestKind.PERMISSIONS) {
                colors.statusDanger
            } else colors.statusPending
            val parts = listOf(
                "终端命令" to request.command,
                "工作目录" to request.workingDirectory,
                "涉及路径" to request.grantRoot,
                "请求的权限" to request.permissions,
            ).filter { it.second.isNotBlank() }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                contentPadding = PaddingValues(bottom = CodexSpacing.small),
                verticalArrangement = Arrangement.spacedBy(CodexSpacing.compact),
            ) {
                item("request-context") {
                    Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                        Surface(shape = CodexShapes.pill, color = riskBg) {
                            Text(riskLabel, Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = CodexTypography.captionMeta, color = riskTint)
                        }
                        if (computer.isNotBlank()) Text("目标电脑 · $computer", style = CodexTypography.captionMeta, color = colors.textSecondary)
                        if (project.isNotBlank()) Text("项目 · $project", style = CodexTypography.captionMeta, color = colors.textSecondary)
                        if (requestTime.isNotBlank()) Text("请求时间 · $requestTime", style = CodexTypography.captionMeta, color = colors.textSecondary)
                        if (request.kind == PendingRequestKind.COMMAND || request.kind == PendingRequestKind.PERMISSIONS) {
                            Text(
                                if (request.kind == PendingRequestKind.COMMAND) "批准后，桌面可执行下方命令。拒绝会阻止本次请求。"
                                else "批准后，桌面可使用下方权限。拒绝会阻止本次请求。",
                                style = CodexTypography.bodyDefault, color = colors.textPrimary,
                            )
                        }
                    }
                }
                if (request.reason.isNotBlank()) item("reason") {
                    Text(request.reason, style = CodexTypography.bodyDefault, color = colors.textPrimary)
                }
                items(parts, key = { it.first }) { (label, value) ->
                    Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                        Text(label, style = CodexTypography.sectionLabel, color = colors.textSecondary)
                        SelectionContainer { ApprovalCodeBox(value) }
                    }
                }
            }
            if (showSteer) {
                OutlinedTextField(
                    value = steerText,
                    onValueChange = { steerText = it.take(2_000) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = enabled && !submitting,
                    label = { Text("告诉 Codex 应该怎么做") },
                    minLines = 2,
                    maxLines = 4,
                    shape = CodexShapes.field,
                )
                Button(
                    onClick = { onDenyAndSteer(request.id, steerText.trim()) },
                    enabled = enabled && !submitting && steerText.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                ) { Text("拒绝并填入新指示") }
            }
            ApprovalButtons(request, enabled && !submitting, onDecision)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                if ("decline" in request.availableDecisions) {
                    TextButton(
                        onClick = { showSteer = !showSteer },
                        enabled = enabled && !submitting,
                    ) { Text(if (showSteer) "收起指示" else "告诉 Codex 怎么做") }
                }
                if ("cancel" in request.availableDecisions) {
                    val haptics = LocalHapticFeedback.current
                    TextButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                            onDecision(request.id, "cancel")
                        },
                        enabled = enabled && !submitting,
                    ) { Text("取消此请求") }
                }
            }
            if (submitting) Text("正在提交…", style = CodexTypography.captionMeta, color = colors.textSecondary)
        }
    }
}

@Composable
private fun ApprovalCodeBox(text: String, maxLines: Int = Int.MAX_VALUE) {
    val colors = CodexTheme.colors
    Row(
        Modifier.fillMaxWidth().clip(CodexShapes.card).background(colors.codeBg).horizontalScroll(rememberScrollState())
            .padding(CodexSpacing.compact),
    ) {
        Text(text, color = colors.textPrimary, style = CodexTypography.codeBlock, softWrap = false,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ApprovalButtons(request: PendingRequestUiState, enabled: Boolean, onDecision: (String, String) -> Unit) {
    val approve = "accept" in request.availableDecisions
    val approveSession = "acceptForSession" in request.availableDecisions
    val decline = "decline" in request.availableDecisions
    if (!approve && !decline && !approveSession) return
    val colors = CodexTheme.colors
    val haptics = LocalHapticFeedback.current
    fun decide(decision: String) {
        haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
        onDecision(request.id, decision)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
            if (decline) {
                OutlinedButton(
                    onClick = { decide("decline") }, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                    border = BorderStroke(CodexSpacing.hairline, if (enabled) colors.statusDanger else colors.borderSubtle),
                ) {
                    Text("拒绝", color = if (enabled) colors.diffDelText else colors.textTertiary)
                }
            }
            if (approve) {
                Button(onClick = { decide("accept") }, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 46.dp)) {
                    Text(if (request.kind == PendingRequestKind.COMMAND) "批准执行" else "批准")
                }
            }
        }
        if (approveSession) {
            OutlinedButton(
                onClick = { decide("acceptForSession") }, enabled = enabled,
                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
            ) { Text("本会话始终批准") }
        }
    }
}

@Composable
private fun ColumnScope.QuestionForm(
    request: PendingRequestUiState, enabled: Boolean, submitting: Boolean, onAnswer: (String, Map<String, String>) -> Unit,
) {
    var selected by rememberSaveable(request.id) { mutableStateOf(hashMapOf<String, Int>()) }
    var custom by rememberSaveable(request.id) { mutableStateOf(hashMapOf<String, String>()) }
    val answer = HashMap<String, String>()
    for (question in request.questions) {
        val index = selected[question.id]
        val value = when {
            question.options.isEmpty() || index == customAnswerIndex -> custom[question.id].orEmpty().trim()
            index != null -> question.options.getOrNull(index)?.label.orEmpty()
            else -> ""
        }
        if (value.isNotBlank()) answer[question.id] = value
    }
    val ready = enabled && !submitting
    val colors = CodexTheme.colors
    if (request.questions.isEmpty()) {
        Text("桌面尚未提供可回答的问题。", style = CodexTypography.bodyDefault, color = colors.textSecondary)
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
        contentPadding = PaddingValues(bottom = CodexSpacing.small),
        verticalArrangement = Arrangement.spacedBy(CodexSpacing.large),
    ) {
        items(request.questions, key = { it.id }) { question ->
            QuestionFields(
                question = question,
                selected = selected[question.id],
                text = custom[question.id].orEmpty(),
                enabled = ready,
                onSelect = { index -> selected = HashMap(selected).apply { put(question.id, index) } },
                onTextChange = { value -> custom = HashMap(custom).apply { put(question.id, value.take(maxCustomAnswerLength)) } },
            )
        }
    }
    val haptics = LocalHapticFeedback.current
    Button(
        onClick = {
            haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
            onAnswer(request.id, answer.toMap())
        },
        enabled = ready && answer.size == request.questions.size,
        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
    ) { Text(if (submitting) "正在提交…" else "发送回答") }
}

@Composable
private fun QuestionFields(
    question: PendingQuestion, selected: Int?, text: String, enabled: Boolean, onSelect: (Int) -> Unit, onTextChange: (String) -> Unit,
) {
    val colors = CodexTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
        if (question.header.isNotBlank() && question.header != question.question) {
            Text(question.header, color = colors.textSecondary, style = CodexTypography.sectionLabel)
        }
        Text(question.question, style = CodexTypography.bodyChat, color = colors.textPrimary)
        if (question.options.isNotEmpty()) {
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid)) {
                question.options.forEachIndexed { index, option ->
                    ChatChoiceCard(option.label, option.description, selected == index, enabled) { onSelect(index) }
                }
                if (question.allowsCustomAnswer) {
                    ChatChoiceCard("自己填写", "", selected == customAnswerIndex, enabled) { onSelect(customAnswerIndex) }
                }
            }
        }
        if (question.options.isEmpty() || selected == customAnswerIndex) {
            OutlinedTextField(
                value = text, onValueChange = onTextChange, enabled = enabled, shape = CodexShapes.field,
                modifier = Modifier.fillMaxWidth(), label = { Text("你的回答") },
                textStyle = CodexTypography.bodyDefault, minLines = 2, maxLines = 5,
            )
        }
    }
}

@Composable
internal fun ChatChoiceCard(label: String, description: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = CodexTheme.colors
    Surface(
        modifier = Modifier.fillMaxWidth().clip(CodexShapes.card)
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        shape = CodexShapes.card, color = if (selected) colors.accentSoftBg else colors.surfaceElevated,
        border = BorderStroke(CodexSpacing.hairline, if (selected) colors.accentPrimary else colors.borderSubtle),
    ) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(horizontal = CodexSpacing.compact, vertical = CodexSpacing.small),
            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small), verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null, enabled = enabled)
            Column(Modifier.weight(1f)) {
                Text(label, color = colors.textPrimary, style = CodexTypography.bodyDefault)
                if (description.isNotBlank()) {
                    Spacer(Modifier.height(CodexSpacing.grid))
                    Text(description, color = colors.textSecondary, style = CodexTypography.captionMeta)
                }
            }
        }
    }
}

private val PendingRequestKind.title: String
    get() = when (this) {
        PendingRequestKind.COMMAND -> "请求执行终端命令"
        PendingRequestKind.FILE_CHANGES -> "请求修改文件"
        PendingRequestKind.PERMISSIONS -> "请求额外权限"
        PendingRequestKind.QUESTION -> "Codex 向你提问"
    }
