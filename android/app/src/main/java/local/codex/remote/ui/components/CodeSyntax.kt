package local.codex.remote.ui.components

internal enum class CodeToken { COMMENT, STRING, NUMBER, KEYWORD, TYPE, ANNOTATION, KEY, TAG, ADD, DELETE, HUNK }
internal data class CodeSpan(val token: CodeToken, val start: Int, val end: Int)
internal data class CodeLine(val text: String, val spans: List<CodeSpan>) {
    val widthTenthsOfEm: Int = text.fold(0) { total, character ->
        total + when (character) {
            '\t' -> 32
            in ' '..'~' -> 7
            else -> 12
        }
    }
}

/** Completed lines retain their tokens while the tail of a fence is still streaming. */
internal class CodeSyntax {
    private var language = ""
    private var lines = emptyList<CodeLine>()
    private var highlighted = true
    private var previous = ""
    private var lastLineStart = 0

    @Synchronized
    fun update(code: String, name: String): List<CodeLine> {
        val nextLanguage = name.lowercase(java.util.Locale.ROOT)
        if (language == nextLanguage && code == previous && lines.isNotEmpty()) return lines
        // A trailing CR can become the first half of a CRLF across two updates.
        val finishesCrLf = previous.endsWith('\r') && code.getOrNull(previous.length) == '\n'
        val appended = language == nextLanguage && lines.isNotEmpty() && !finishesCrLf && code.startsWith(previous)
        var prefix = if (appended) lines.lastIndex else 0
        var tail = code.substring(if (appended) lastLineStart else 0).lineSequence().toList()
        val highlight = prefix + tail.size <= 5_000 && code.length <= 180_000
        if (prefix > 0 && highlighted != highlight) {
            prefix = 0
            tail = code.lineSequence().toList()
        }
        val old = if (language == nextLanguage && highlighted == highlight) lines else emptyList()
        var stable = 0
        while (stable < tail.size && prefix + stable < old.size && old[prefix + stable].text == tail[stable]) stable++
        lines = buildList(prefix + tail.size) {
            addAll(old.subList(0, prefix + stable))
            for (index in stable until tail.size) {
                val line = tail[index]
                add(if (highlight && line.length <= 4_096) classifyCode(line, nextLanguage) else CodeLine(line, emptyList()))
            }
        }
        language = nextLanguage
        highlighted = highlight
        previous = code
        lastLineStart = code.lastIndexOfAny(charArrayOf('\r', '\n')) + 1
        return lines
    }
}

private const val keywords = "abstract|async|await|break|case|catch|class|companion|const|continue|data|def|do|else|enum|export|extends|false|finally|for|from|fun|function|if|impl|import|in|interface|internal|let|match|new|null|object|package|private|protected|public|raise|return|sealed|static|struct|suspend|switch|throw|trait|true|try|type|use|val|var|void|when|while|yield|True|False|None|select|insert|update|delete|where|join"
private val quoted = """(?:"(?:\\.|[^"\\])*+"|'(?:\\.|[^'\\])*+')"""
private val commonSyntax = """(?<annotation>@[\w.]+)|(?<number>\b(?:0x[0-9a-fA-F]+|\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)\b)|(?<keyword>\b(?:$keywords)\b)|(?<type>\b[A-Z][a-zA-Z0-9_]+\b)"""
private val standard = Regex("""(?<comment>//.*|/\*.*?(?:\*/|$))|(?<string>$quoted)|$commonSyntax""")
private val hash = Regex("""(?<comment>#.*)|(?<string>$quoted)|$commonSyntax""")
private val dash = Regex("""(?<comment>--.*)|(?<string>$quoted)|$commonSyntax""")
private val json = Regex("""(?<key>$quoted)(?=\s*:)|(?<string>$quoted)|$commonSyntax""")
private val markup = Regex("""(?<comment><!--.*?(?:-->|$))|(?<tag></?[\w:-]+|/?>)|(?<string>$quoted)|(?<key>[\w:-]+(?=\s*=))""")
private val tokenGroups = CodeToken.entries.takeWhile { it != CodeToken.ADD }.associateBy { it.name.lowercase(java.util.Locale.ROOT) }
private val hashLanguages = setOf("python", "py", "sh", "bash", "zsh", "shell", "powershell", "ps1", "yaml", "yml", "toml", "ruby", "rb")
private val dashLanguages = setOf("sql", "lua", "haskell", "hs")

private fun classifyCode(text: String, language: String): CodeLine {
    if (language in setOf("diff", "patch")) {
        val kind = when {
            text.startsWith("@@") -> CodeToken.HUNK
            text.startsWith("+") -> CodeToken.ADD
            text.startsWith("-") -> CodeToken.DELETE
            else -> null
        }
        return CodeLine(text, kind?.let { listOf(CodeSpan(it, 0, text.length)) }.orEmpty())
    }
    val syntax = when (language) {
        "html", "xml", "svg", "htm" -> markup
        "json", "jsonc" -> json
        in hashLanguages -> hash
        in dashLanguages -> dash
        else -> standard
    }
    val groups = when (syntax) {
        markup -> listOf("tag", "comment", "string", "key")
        json -> listOf("key", "string", "annotation", "keyword", "number", "type")
        else -> listOf("comment", "string", "annotation", "keyword", "number", "type")
    }
    val spans = syntax.findAll(text.take(16_384)).map { match ->
        val group = groups.first { match.groups[it] != null }
        CodeSpan(tokenGroups.getValue(group), match.range.first, match.range.last + 1)
    }.toList()
    return CodeLine(text, spans)
}
