package local.codex.remote.data.local

import local.codex.remote.Json
import org.json.JSONArray
import java.util.UUID

data class PromptTemplate(val id: String, val title: String, val prompt: String)

internal val builtInPrompts = listOf(
    PromptTemplate("builtin-tests", "跑测试并修复", "运行当前项目相关测试，定位失败原因并修复。重新跑受影响的测试并汇报结果。"),
    PromptTemplate("builtin-summary", "总结本轮改动", "总结刚才修改的核心逻辑、涉及的文件、决策和仍需确认的风险。"),
    PromptTemplate("builtin-boundary", "检查边界与性能", "检查该功能的边界条件、潜在性能瓶颈与并发行为。按影响程度列出改进点。"),
    PromptTemplate("builtin-commit", "起草提交说明", "根据工作区改动起草简洁的 Git 提交标题和说明。"),
    PromptTemplate("builtin-layout", "解释项目结构", "说明当前项目的入口和主要模块，指出这个功能最可能需要修改的位置。"),
    PromptTemplate("builtin-diagnose", "排查错误", "检查相关日志和实现，复现当前错误，定位根因后给出修复和验证结果。"),
)

internal fun decodePromptTemplates(encoded: String): List<PromptTemplate> = runCatching {
    Json.rows(JSONArray(encoded)).asSequence().mapNotNull {
        val id = Json.string(it, "id")
        val title = Json.string(it, "title").trim().take(48)
        val body = Json.string(it, "prompt").trim().take(4_000)
        if (id.length != 36 || title.isBlank() || body.isBlank()) null else PromptTemplate(id, title, body)
    }.distinctBy { it.id }.take(40).toList()
}.getOrDefault(emptyList())

internal fun encodePromptTemplates(values: List<PromptTemplate>): String = JSONArray().apply {
    values.take(40).forEach { put(Json.of("id", it.id, "title", it.title, "prompt", it.prompt)) }
}.toString()

internal fun customPrompt(title: String, prompt: String, existing: String? = null): PromptTemplate? {
    val label = title.trim().take(48)
    val body = prompt.trim().take(4_000)
    if (label.isBlank() || body.isBlank()) return null
    return PromptTemplate(existing ?: UUID.randomUUID().toString(), label, body)
}
