package local.codex.remote.ui.components

/** Preserve the input for clipboard, search, accessibility and unsupported TeX. */
internal data class MarkdownMath(val source: String, val tex: String) : MarkdownInline, MarkdownBlock

private const val mathLimit = 4096
internal const val maxDelimitedMath = mathLimit + 4
private val legacyCommand = Regex("""\\(?:[dt]?frac|sqrt|mathrm|times|div|sum|int|begin|text|cdot)\b""")

internal fun displayOpening(line: String): Boolean {
    val i = line.indexOfFirst { !it.isWhitespace() }
    return i >= 0 && (line.startsWith("\\[", i) || line.startsWith("$$", i) ||
        line[i] == '[' && line.getOrNull(i + 1)?.isWhitespace() == true && legacyCommand.containsMatchIn(line))
}

/** Run before Markdown escape processing, but after code and link detection. */
internal fun mathAt(text: String, start: Int): MarkdownMath? {
    val close = when {
        text.startsWith("\\[", start) -> "\\]"
        text.startsWith("\\(", start) -> "\\)"
        text.startsWith("$$", start) -> "$$"
        text[start] == '$' && text.getOrNull(start - 1) != '$' &&
            text.getOrNull(start + 1)?.isWhitespace() == false -> "$"
        text[start] == '[' && text.getOrNull(start + 1)?.isWhitespace() == true -> "]"
        else -> return null
    }
    val body = start + close.length
    var i = body
    while (i < text.length && i - body <= mathLimit) {
        if (text[i] == '\n' && (close.length == 1 || close == "\\)" || text.getOrNull(i + 1) == '\n')) return null
        if (text[i] == '`') return null
        if (text.startsWith(close, i)) {
            val after = text.getOrNull(i + close.length)
            if (close == "$" && (text[i - 1].isWhitespace() || after?.isDigit() == true || after == '$')) return null
            val tex = text.substring(body, i).trim()
            if (tex.isEmpty()) return null
            if (close == "]" && (after == '(' || !legacyCommand.containsMatchIn(tex))) return null
            return MarkdownMath(text.substring(start, i + close.length), tex)
        }
        i += if (text[i] == '\\') 2 else 1
    }
    return null
}

/** Limit recursive work even for malformed nesting and repeated unbraced commands. */
internal fun MarkdownMath.layoutInput(): String? {
    if (tex.length > mathLimit) return null
    var depth = 0
    var controls = 0
    var escaped = false
    return buildString {
        for (ch in tex) {
            if (escaped) {
                // TeX control space is not in the engine's command catalog.
                append(if (ch == ' ') ';' else ch)
                escaped = false
                continue
            }
            when (ch) {
                '{' -> if (++depth > 24) return null
                '}' -> if (--depth < 0) return null
                '\\' -> { escaped = true; controls++ }
                '^', '_' -> controls++
            }
            if (controls > 128) return null
            append(ch)
        }
        if (depth != 0 || escaped) return null
    }
}
