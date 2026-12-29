package local.codex.remote.ui.chat

import android.content.pm.PackageManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import local.codex.remote.data.model.SessionUiState
import local.codex.remote.data.model.ResponseSpeed
import local.codex.remote.data.model.inlinePhotoLimit
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography

@Composable
fun ChatAttachmentSheet(
    state: SessionUiState,
    onDismiss: () -> Unit,
    onCamera: () -> Unit,
    onGallery: () -> Unit,
    onDocuments: () -> Unit,
) {
    val limits = state.attachmentLimits
    val colors = CodexTheme.colors
    val packageManager = LocalContext.current.packageManager
    val camera = remember(packageManager) { packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    val remaining = (limits.maxCount - state.composer.attachments.size).coerceAtLeast(0)
    val composer = state.composer
    val canAdd = remaining > 0 && !composer.preparing && !composer.sending && composer.upload == null
    val photoBytes = minOf(inlinePhotoLimit, limits.maxInlineBytes).toLong()
    val fileBytes = if (limits.chunkBytes > 0) limits.maxFileBytes else limits.maxInlineDocumentBytes
    val totalBytes = if (limits.chunkBytes > 0) limits.maxTotalBytes else limits.maxInlineBytes
    fun choose(action: () -> Unit) {
        onDismiss()
        action()
    }

    ChatSheet("添加附件", onDismiss) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
            AttachmentSource(Icons.Rounded.PhotoCamera, "拍照", canAdd && camera && photoBytes > 0L, Modifier.weight(1f)) {
                choose(onCamera)
            }
            AttachmentSource(Icons.Rounded.PhotoLibrary, "相册", canAdd && photoBytes > 0L, Modifier.weight(1f)) {
                choose(onGallery)
            }
            AttachmentSource(Icons.Rounded.Description, "文档", canAdd && limits.supportsDocuments, Modifier.weight(1f)) {
                choose(onDocuments)
            }
        }
        Spacer(Modifier.height(CodexSpacing.compact))
        Text(
            if (remaining > 0) "这条消息还可以添加 $remaining 个附件。" else "这条消息的附件已达到数量上限。",
            style = CodexTypography.bodyDefault, color = colors.textPrimary,
        )
        if (photoBytes > 0) {
            Text(
                "照片压缩后单张最多 " + chatAttachmentSize(photoBytes) + "。",
                style = CodexTypography.captionMeta, color = colors.textSecondary, modifier = Modifier.padding(top = CodexSpacing.grid),
            )
        }
        if (limits.supportsDocuments && fileBytes > 0) {
            Text(
                "单个文档最多 " + chatAttachmentSize(fileBytes.toLong()) +
                    "，每条消息的附件合计最多 " + chatAttachmentSize(totalBytes.toLong()) + "。",
                style = CodexTypography.captionMeta, color = colors.textSecondary, modifier = Modifier.padding(top = CodexSpacing.grid),
            )
        }
    }
}

@Composable
private fun AttachmentSource(icon: ImageVector, label: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = CodexTheme.colors
    Surface(
        onClick = onClick, enabled = enabled, modifier = modifier,
        shape = CodexShapes.field, color = colors.surfaceElevated,
        border = BorderStroke(CodexSpacing.hairline, colors.borderSubtle),
    ) {
        Column(
            Modifier.heightIn(min = 88.dp).padding(CodexSpacing.small),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.small, Alignment.CenterVertically),
        ) {
            Icon(icon, null, Modifier.size(23.dp), tint = if (enabled) colors.accentPrimary else colors.textTertiary)
            Text(label, style = CodexTypography.bodyDefault, textAlign = TextAlign.Center,
                color = if (enabled) colors.textPrimary else colors.textTertiary)
        }
    }
}

@Composable
fun ChatModelSheet(
    state: SessionUiState,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onChoose: (String, String, ResponseSpeed) -> Unit,
) {
    val colors = CodexTheme.colors
    val models = state.models
    var model by rememberSaveable(state.threadId) { mutableStateOf(state.composer.model) }
    var effort by rememberSaveable(state.threadId) { mutableStateOf(state.composer.effort) }
    var speed by rememberSaveable(state.threadId) { mutableStateOf(state.composer.speed) }
    val current = models.items.firstOrNull { it.id == model }
    val speedAvailable = state.speedControl && models.items.any { it.hasSpeedCatalog }
    val fastTier = current?.fastTier
    val efforts = current?.efforts.orEmpty()
    val selectedEffort = efforts.firstOrNull { it.id == effort }
    val staleEffort = current != null && effort.isNotEmpty() && selectedEffort == null
    LaunchedEffect(state.threadId) {
        if (models.items.isEmpty() && !models.loading && models.error.isBlank()) onRefresh()
    }
    fun chooseModel(id: String) {
        if (model == id) return
        model = id
        effort = ""
        if (speed == ResponseSpeed.FAST && models.items.none { it.id == id && it.fastTier != null }) {
            speed = ResponseSpeed.DESKTOP
        }
    }

    ChatSheet("模型、推理与速度", onDismiss) {
        Text("新一轮会使用这里的设置。", style = CodexTypography.captionMeta, color = colors.textSecondary)
        ChatSheetError(models.error)
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f, fill = false).selectableGroup(),
            contentPadding = PaddingValues(vertical = CodexSpacing.small),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.grid),
        ) {
            item("desktop-model") {
                ChatChoiceCard("沿用桌面设置", "", model.isBlank(), enabled = !models.loading) { chooseModel("") }
            }
            items(models.items, key = { it.id }) { choice ->
                val label = if (choice.isDefault) choice.title + " · 默认" else choice.title
                ChatChoiceCard(label, choice.description, model == choice.id, enabled = !models.loading) { chooseModel(choice.id) }
            }
            if (models.loading) item("loading-models") {
                Row(
                    Modifier.fillMaxWidth().padding(CodexSpacing.compact),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("正在读取模型…", style = CodexTypography.captionMeta, color = colors.textSecondary)
                }
            }
        }
        if (staleEffort && !models.loading) {
            ChatSheetError("当前模型已不提供「${chatEffortLabel(effort)}」，请选择其他档位或默认设置。")
        }
        if (efforts.isNotEmpty() || staleEffort) {
            Text("推理强度", style = CodexTypography.sectionLabel, color = colors.textSecondary)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
            ) {
                val fallback = current?.defaultEffort.orEmpty()
                val defaultLabel = if (fallback.isBlank()) "默认" else "默认 · " + chatEffortLabel(fallback)
                EffortChoice(defaultLabel, selected = effort.isEmpty()) { effort = "" }
                for (option in efforts.distinctBy { it.id }) {
                    EffortChoice(chatEffortLabel(option.id), selected = selectedEffort?.id == option.id) { effort = option.id }
                }
            }
            val explanation = when (selectedEffort?.id) {
                "persistent" -> "适合需要持续推进的长任务。"
                "ultra" -> "使用最大推理强度，并可自动分派子任务。"
                else -> selectedEffort?.description
            }
            explanation?.takeIf { it.isNotBlank() }?.let { description ->
                Text(description, style = CodexTypography.captionMeta, color = colors.textSecondary)
            }
        }
        if (speedAvailable) {
            Text("响应速度", style = CodexTypography.sectionLabel, color = colors.textSecondary)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                ResponseSpeed.entries.forEach { option ->
                    EffortChoice(option.label, speed == option, enabled = option != ResponseSpeed.FAST || fastTier != null) {
                        speed = option
                    }
                }
            }
            val speedHelp = when {
                model.isBlank() -> "选择支持 Fast 的模型后可使用 Fast。速度设置在开始新一轮时生效。"
                speed == ResponseSpeed.FAST -> current?.fastDescription.orEmpty().ifBlank {
                    "无法核实 Fast 时使用标准速度，保留所选模型和推理强度。"
                }
                else -> "速度设置在开始新一轮时生效。"
            }
            if (speedHelp.isNotBlank()) Text(speedHelp, style = CodexTypography.captionMeta, color = colors.textSecondary)
        } else if (!models.loading && models.items.isNotEmpty()) {
            Text("这台电脑暂未提供速度选项，新一轮会沿用桌面速度设置。",
                style = CodexTypography.captionMeta, color = colors.textSecondary)
        }
        Row(
            Modifier.fillMaxWidth().padding(top = CodexSpacing.small),
            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small, Alignment.End),
        ) {
            TextButton(onClick = onRefresh, enabled = state.ready && !models.loading) {
                Text(if (models.error.isNotBlank()) "重试" else "刷新模型")
            }
            Button(
                onClick = {
                    onDismiss()
                    onChoose(model, selectedEffort?.id.orEmpty(), if (speedAvailable) speed else ResponseSpeed.DESKTOP)
                },
                enabled = state.ready && !models.loading && !staleEffort && (model.isBlank() || current != null) &&
                    (!speedAvailable || speed != ResponseSpeed.FAST || fastTier != null),
            ) { Text("应用") }
        }
    }
}

@Composable
private fun EffortChoice(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val colors = CodexTheme.colors
    FilterChip(
        selected = selected, onClick = onClick, enabled = enabled, label = { Text(label, style = CodexTypography.captionMeta) },
        shape = CodexShapes.pill, border = null,
        colors = FilterChipDefaults.filterChipColors(
            containerColor = colors.surfaceElevated, labelColor = colors.textSecondary,
            selectedContainerColor = colors.accentSoftBg, selectedLabelColor = colors.accentPrimary,
        ),
    )
}
