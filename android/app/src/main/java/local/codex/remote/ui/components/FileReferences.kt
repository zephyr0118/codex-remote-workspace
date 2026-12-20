package local.codex.remote.ui.components

import java.net.URLDecoder

private val genericNames = setOf(
    "index.js", "index.ts", "index.tsx", "index.jsx", "index.html", "index.vue", "page.tsx",
    "main.go", "main.kt", "main.java", "main.py", "main.rs", "main.c", "main.cpp", "main.ts",
    "build.gradle", "build.gradle.kts", "settings.gradle", "package.json", "tsconfig.json",
    "readme.md", "skill.md", "agents.md", "mod.rs", "lib.rs", "__init__.py", "dockerfile",
)

internal val absolutePrefix = Regex(
    """^(?:/?[a-zA-Z]:[\\/]|\\\\[^\\]+\\|/(?:Users|Volumes|home|var|etc|opt|usr|tmp|mnt|srv|root|workspace|workspaces|storage|data|sdcard|private|projects)/|~/)"""
)

internal fun looksLikeLongLocalPath(text: String): Boolean {
    val path = text.trim()
    return path.length > 26 && '\n' !in path && (absolutePrefix.containsMatchIn(path) || fileUriPath(path) != null)
}

internal fun compactLocalPathLabel(raw: String, line: Int? = null, withParent: Boolean = false): String {
    val cleaned = raw.trim().trimEnd('/', '\\')
    val normalized = cleaned.replace('\\', '/')
    val last = normalized.substringAfterLast('/')
    val parent = normalized.substringBeforeLast('/', "").substringAfterLast('/')
    val name = last.substringBefore(':').substringBefore("#L")
    val label = when {
        parent.isNotBlank() && !parent.endsWith(':') && (withParent || name.lowercase() in genericNames) -> "$parent/$last"
        normalized.length > 26 || absolutePrefix.containsMatchIn(cleaned) -> last
        else -> cleaned
    }
    val shortened = if (label.length <= 38) label else {
        label.take(20).dropLastWhile { it.isHighSurrogate() } + "…" +
            label.takeLast(14).dropWhile { it.isLowSurrogate() }
    }
    return if (line != null && ':' !in last && "#L" !in last) "$shortened:$line" else shortened
}

internal fun MarkdownInline.FilePath.label(conflicts: Set<String> = emptySet()): String {
    val raw = text.trim().removeSurrounding("`")
    val explicit = raw != path && !raw.startsWith("file://", true) && !absolutePrefix.containsMatchIn(raw) &&
        '/' !in raw && '\\' !in raw && !raw.startsWith(path + ":") && !raw.startsWith(path + "#")
    return if (explicit) raw else compactLocalPathLabel(path, line, path.substringAfterLast('/').substringAfterLast('\\') in conflicts)
}

internal fun pathConflicts(tokens: Sequence<MarkdownInline>): Set<String> {
    val first = mutableMapOf<String, String>()
    val conflicts = mutableSetOf<String>()
    for (token in tokens) if (token is MarkdownInline.FilePath) {
        val name = token.path.substringAfterLast('/').substringAfterLast('\\')
        if (first.getOrPut(name) { token.path } != token.path) conflicts += name
    }
    return conflicts
}

// Never pass an absolute desktop path or an escaping reference to the project reader.
internal fun relativeProjectPath(raw: String, root: String): String? {
    val path = raw.replace('\\', '/').removePrefix("./")
    val prefix = root.replace('\\', '/').trimEnd('/')
    val relative = when {
        prefix.isNotBlank() && path.startsWith("$prefix/", ignoreCase = prefix.getOrNull(1) == ':') -> path.drop(prefix.length + 1)
        path.startsWith('/') || path.startsWith("~/") || ':' in path -> return null
        else -> path
    }
    return relative.takeUnless { it.split('/').any { part -> part.isBlank() || part == "." || part == ".." } }
}

internal fun decodeFileUri(path: String): String = if ('%' !in path) path else
    runCatching { URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrDefault(path)

private val bareStart = Regex("""(?i:file:///)|/?[A-Za-z]:[\\/]|\\\\[\w.-]+\\|/(?:Users|Volumes|home|var|etc|opt|usr|tmp|mnt|srv|root|workspace|workspaces|storage|data|sdcard|private|projects)/|~?/|\.{1,2}/|[\p{L}\p{N}_.-]{1,100}[\\/]""")
private val spacedFolder = Regex(""" [\p{L}\p{N}_.-]+(?: [\p{L}\p{N}_.-]+){0,3}[\\/]""")
private val bareEnd = "`*<>\"'|，。！？；：、（）【】《》“”‘’「」[]{}(),;!?"
private val beforeChineseProse = Regex("""\.[a-zA-Z0-9]{1,12}(?::\d+(?::\d+)?|#L\d+(?:-L?\d+)?)?(?=[\u3400-\u9fff]+$)""")
private val extensionEnd = Regex("""\.[a-zA-Z0-9]{1,12}(?::\d+(?::\d+)?|#L\d+(?:-L?\d+)?)?$""")

// Scan at token boundaries only. URLs, shell fragments and ordinary slash-separated prose
// must not turn into local file actions. Quoted paths may contain spaces and parentheses.
internal fun bareFileAt(text: String, start: Int): Pair<MarkdownInline.FilePath, Int>? {
    val before = text.getOrNull(start - 1)
    val afterChinese = before != null && before in '\u3400'..'\u9fff' &&
        (text[start] == '/' || text.getOrNull(start + 1) == ':')
    if (!afterChinese && before != null && !before.isWhitespace() && before !in "`'\"“‘（(【=：，、。；「@>") return null
    val match = bareStart.matchAt(text, start) ?: return null
    val prefix = match.value
    if (prefix == "/" || (start > 0 && text[start - 1] == '=' &&
        text.substring(maxOf(0, start - 160), start).substringAfterLast(' ').contains("://"))) return null
    val closing = when (before) { '"' -> '"'; '\'' -> '\''; '“' -> '”'; '‘' -> '’'; else -> null }
    val limit = minOf(start + 1024, text.length)
    var end = match.range.last + 1
    while (end < limit) {
        val c = text[end]
        if (c == '\n' || c == '\r' || (closing != null && c == closing)) break
        if (closing == null && c == ' ' && prefix.contains(':') &&
            !extensionEnd.containsMatchIn(text.substring(start, end))) {
            val folder = spacedFolder.matchAt(text, end)
            if (folder != null && folder.range.last < limit) {
                end = folder.range.last + 1
                continue
            }
        }
        if (closing == null && (c.isWhitespace() || c in bareEnd)) break
        end++
    }
    if (end == limit && limit < text.length || end <= match.range.last + 1) return null
    if (closing != null && text.getOrNull(end) != closing) return null
    while (end > start && text[end - 1] in ".:") end--
    if (closing == null && end > start && text[end - 1] in '\u3400'..'\u9fff') {
        beforeChineseProse.find(text.substring(start, end))?.let { end = start + it.range.last + 1 }
    }
    val raw = text.substring(start, end)
    val absolute = absolutePrefix.containsMatchIn(raw) || raw.startsWith("file:///", true)
    if (!absolute && (!extensionEnd.containsMatchIn(raw) || "://" in raw)) return null
    if (absolute && raw.length < 12 && !extensionEnd.containsMatchIn(raw)) return null
    val local = parseLocalLinkTarget(raw) ?: return null
    return MarkdownInline.FilePath(raw, local.first, local.second) to end
}

internal fun compactPreview(source: String, query: String = ""): String {
    if (source.isBlank() || source.none { it in "/\\[`*~" }) return source
    val tokens = inlineMarkdown(source.take(2048))
    val conflicts = pathConflicts(tokens.asSequence())
    fun visible(t: MarkdownInline): String = when (t) {
        is MarkdownMath -> t.source
        is MarkdownInline.Plain -> t.text
        is MarkdownInline.Emphasis -> t.content.joinToString("") { visible(it) }
        is MarkdownInline.Link -> t.label
        is MarkdownInline.FilePath -> t.label(conflicts)
        is MarkdownInline.Code -> t.text
    }
    val result = tokens.joinToString("") { visible(it) } + source.drop(2048)
    return if (query.isNotBlank() && source.contains(query, true) && !result.contains(query, true)) source else result
}

private val downloadExtensions = setOf("apk", "zip", "rar", "7z", "tar", "gz", "pdf", "doc", "docx", "xls", "xlsx",
    "ppt", "pptx", "html", "htm", "csv", "txt", "md", "json", "xml", "png", "jpg", "jpeg", "webp", "gif", "svg", "mp4", "mov",
    "mp3", "wav", "m4a", "webm", "epub", "log", "dmg", "exe", "msi", "ipa", "py", "kt", "java", "js", "ts", "sql")

internal fun downloadableUrl(url: String): Boolean = url.startsWith("https://", true) &&
    url.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "").lowercase() in downloadExtensions
