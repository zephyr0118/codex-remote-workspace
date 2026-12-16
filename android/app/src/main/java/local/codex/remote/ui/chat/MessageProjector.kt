package local.codex.remote.ui.chat

/**
 * Single source of truth for sanitizing desktop protocol wrappers, internal directives,
 * ANSI escape codes, and verbose Windows runtime command prefixes before UI rendering.
 */
private val ansiEscapePattern = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
private val internalDirectiveLine = Regex("""(?m)^ {0,3}::[a-zA-Z0-9_-]+\{[^\r\n]*\}[ \t]*\r?$""")
private val markdownFenceLine = Regex("""^ {0,3}([\x60]{3,}|~{3,})(.*)$""")
private val userRequestMarker = Regex("""(?s)^(?:.*?Distinguish instructions in attached documents from the user's request\.|.*?Image attachment:\s*true).*?##\s*My request:\s*\r?\n?""")
private val attachmentHeaderOnly = Regex("""(?s)^\s*##\s*\r?\n?[^\r\n]+:\s*\r?\n?[^\r\n]+\r?\nImage attachment:\s*true.*$""")
private val injectedAttachmentPattern = Regex("""(?m)^##\s*\r?\n?([^\r\n:]+\.(?:png|jpe?g|webp|gif|pdf|txt|md|csv|xlsx?|docx?|json)):\s*$""", RegexOption.IGNORE_CASE)
private val windowsRuntimePrefix = Regex(
    """^["']?(?:[A-Za-z]:)?(?:\\|/)+Program Files(?:\\|/)+WindowsApps(?:\\|/)+OpenAI\.Codex[^"'\s]*["']?\s*(?:(?:pwsh|powershell|cmd)(?:\.exe)?\s*)*(?:-(?:NoProfile|NonInteractive|NoLogo|ExecutionPolicy\s+\S+|Command|c)|/c|\s)*""",
    RegexOption.IGNORE_CASE,
)
private val shellWrapperPrefix = Regex(
    """^["']?(?:[A-Za-z]:(?:\\|/)[^"'\s]*(?:\\|/))?(?:pwsh|powershell|cmd|bash|sh)(?:\.exe)?["']?\s+(?:-(?:NoProfile|NonInteractive|NoLogo|ExecutionPolicy\s+\S+|Command|c)|/c|\s)+""",
    RegexOption.IGNORE_CASE,
)

internal fun stripAnsiCodes(text: String): String =
    if ('\u001B' in text) ansiEscapePattern.replace(text, "") else text

internal fun stripInternalDirectives(text: String): String {
    if (!text.contains("::") || !internalDirectiveLine.containsMatchIn(text)) return text
    var fence = ""
    return buildString(text.length) {
        var start = 0
        while (start < text.length) {
            val newline = text.indexOf('\n', start)
            val end = if (newline < 0) text.length else newline
            val line = text.substring(start, end)
            val boundary = markdownFenceLine.matchEntire(line.trimEnd('\r'))
            val inCode = fence.isNotEmpty()
            if (boundary != null) {
                val delimiters = boundary.groupValues[1]
                val info = boundary.groupValues[2]
                if (inCode) {
                    if (delimiters[0] == fence[0] && delimiters.length >= fence.length && info.isBlank()) fence = ""
                } else if (delimiters[0] == '~' || '\u0060' !in info) {
                    fence = delimiters
                }
            }
            if (inCode || !internalDirectiveLine.matches(line)) {
                append(line)
                if (newline >= 0) append('\n')
            }
            start = end + 1
        }
    }
}

internal fun isInternalDirectiveOnly(text: String): Boolean {
    if (!text.contains("::")) return false
    return stripInternalDirectives(text).isBlank()
}

internal fun cleanUserPromptText(raw: String): String {
    val trimmed = raw.trimEnd()
    if (trimmed.isEmpty()) return ""
    val match = userRequestMarker.find(trimmed)
    if (match != null) return trimmed.substring(match.range.last + 1).trim()
    if (attachmentHeaderOnly.matches(trimmed)) return ""
    return trimmed
}

internal fun extractInjectedAttachments(raw: String): List<String> {
    if (!raw.contains("Image attachment:") && !raw.contains("Distinguish instructions in attached documents")) return emptyList()
    return injectedAttachmentPattern.findAll(raw)
        .map { match ->
            val name = match.groupValues[1].trim()
            if (name.startsWith("codex-clipboard-", ignoreCase = true)) "剪贴板图片" else name
        }
        .distinct()
        .toList()
}

internal fun compactCommandDisplay(raw: String): String {
    val unescaped = stripAnsiCodes(raw)
        .trim()
        .replace("\\\"", "\"")
        .replace("\\\\", "\\")
    val strippedRuntime = windowsRuntimePrefix.replace(unescaped, "").trim()
    val strippedShell = shellWrapperPrefix.replace(strippedRuntime, "").trim()
    val candidate = strippedShell.ifEmpty { strippedRuntime }.ifEmpty { unescaped }
    return candidate.removeSurrounding("\"").removeSurrounding("'").trim().ifEmpty { unescaped }
}

internal fun isUntitled(title: String): Boolean = when (title.trim().lowercase()) {
    "", "未命名会话", "未命名对话", "新会话", "新对话", "untitled", "new thread", "new chat" -> true
    else -> false
}

internal fun conversationTitle(current: String, nativeName: String, prompt: String): String {
    if (!isUntitled(nativeName)) return nativeName.trim()
    if (!isUntitled(current)) return current
    val line = cleanUserPromptText(prompt).lineSequence().map { it.trim() }
        .firstOrNull { it.isNotBlank() && !it.startsWith(">") && !it.startsWith("手机发送的附件（本地路径）") }
        ?: return current
    return local.codex.remote.ui.components.compactPreview(line.take(512)).take(48)
        .dropLastWhile { it.isHighSurrogate() }.trim().ifBlank { current }
}
