package local.codex.remote.ui.components

import java.net.URI
import java.net.URISyntaxException

internal sealed interface MarkdownBlock {
    data class Paragraph(val text: String) : MarkdownBlock
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class Callout(val kind: CalloutKind, val text: String) : MarkdownBlock
    data class ListItems(val entries: List<MarkdownListItem>) : MarkdownBlock
    data class Code(val language: String, val text: String, val closed: Boolean) : MarkdownBlock
    data class Table(val header: List<String>, val alignment: List<TableAlignment>, val rows: List<List<String>>) : MarkdownBlock
    data object Rule : MarkdownBlock
}

internal data class MarkdownListItem(val indentation: Int, val marker: String, val text: String, val checked: Boolean? = null)
internal enum class CalloutKind { NOTE, WARNING, TIP }
internal enum class TableAlignment { START, CENTER, END }

/** Append-only streams reuse the complete blocks and reparse only the uncommitted suffix. */
internal class StreamingMarkdownDocument {
    private var previous = ""
    private var boundary = 0
    private val stable = mutableListOf<MarkdownBlock>()

    fun update(value: String): List<MarkdownBlock> {
        val source = if ('\r' in value) value.replace("\r\n", "\n").replace('\r', '\n') else value
        if (source == previous && source.length == boundary) return stable.toList()
        if (!source.startsWith(previous)) {
            stable.clear()
            boundary = 0
        }
        val suffix = parseBlocks(source.substring(boundary))
        val result = stable + suffix.blocks
        stable.addAll(suffix.blocks.take(suffix.stableCount))
        boundary += suffix.stableLength
        previous = source
        return result
    }
}

private val fence = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
private val heading = Regex("^ {0,3}(#{1,6})(?:[ \\t]+(.*)|$)")
private val list = Regex("^([ \\t]{0,16})([-*+]|[0-9]{1,9}[.)])[ \\t]+(.*)$")
private val task = Regex("^\\[([ xX])]\\s+(.*)$")
private val calloutMarker = Regex("""^\[!(NOTE|WARNING|TIP)](?:[ \t]+(.*))?$""", RegexOption.IGNORE_CASE)
private val quote = Regex("^ {0,3}>[ \\t]?(.*)$")
private val divider = Regex(":?-{3,}:?")
private val rule = Regex("^ {0,3}([*_-])(?:[ \\t]*\\1){2,}[ \\t]*$")

private data class ParsedMarkdown(val blocks: List<MarkdownBlock>, val stableCount: Int, val stableLength: Int)

private fun parseBlocks(source: String): ParsedMarkdown {
    if (source.isEmpty()) return ParsedMarkdown(emptyList(), 0, 0)
    val lines = source.split('\n')
    val starts = IntArray(lines.size + 1)
    for (i in lines.indices) starts[i + 1] = (starts[i] + lines[i].length + 1).coerceAtMost(source.length)
    val blocks = mutableListOf<MarkdownBlock>()
    var i = 0
    var stableCount = 0
    var stableLength = 0

    fun record(block: MarkdownBlock, complete: Boolean = i < lines.lastIndex) {
        blocks += block
        if (complete) {
            stableCount = blocks.size
            stableLength = starts[i]
        }
    }

    while (i < lines.size) {
        val line = lines[i]
        if (line.isBlank()) { i++; continue }
        val opening = fence.matchEntire(line)?.takeIf { it.groupValues[1][0] != '`' || '`' !in it.groupValues[2] }
        val headline = heading.matchEntire(line)
        val header = tableHeader(lines, i)
        when {
            opening != null -> {
                val marker = opening.groupValues[1]
                val label = opening.groupValues[2].trim().takeWhile { !it.isWhitespace() }.take(64)
                val start = ++i
                while (i < lines.size && !closesFence(lines[i], marker)) i++
                val closed = i < lines.size
                val code = lines.subList(start, i).joinToString("\n")
                if (closed) i++
                record(MarkdownBlock.Code(label, code, closed), complete = closed &&
                    (i < lines.size || source.endsWith('\n')))
            }
            headline != null -> {
                i++
                val value = headline.groupValues[2].trimEnd().replace(Regex("[ \\t]+#+$"), "")
                record(MarkdownBlock.Heading(headline.groupValues[1].length, value))
            }
            rule.matches(line) -> {
                i++
                record(MarkdownBlock.Rule)
            }
            header != null -> {
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size) {
                    val cells = tableCells(lines[i])
                    if (cells.size != header.first.size) break
                    rows += cells
                    i++
                }
                record(MarkdownBlock.Table(header.first, header.second, rows))
            }
            quote.matches(line) -> {
                val quoted = mutableListOf<String>()
                while (i < lines.size) {
                    val part = quote.matchEntire(lines[i]) ?: break
                    quoted += part.groupValues[1]
                    i++
                }
                val callout = calloutMarker.matchEntire(quoted.first())
                if (callout == null) record(MarkdownBlock.Quote(quoted.joinToString("\n")))
                else {
                    val body = (listOf(callout.groupValues[2]).filter(String::isNotEmpty) + quoted.drop(1)).joinToString("\n")
                    record(MarkdownBlock.Callout(CalloutKind.valueOf(callout.groupValues[1].uppercase(java.util.Locale.ROOT)), body))
                }
            }
            list.matches(line) -> {
                val items = mutableListOf<MarkdownListItem>()
                while (i < lines.size && !rule.matches(lines[i])) {
                    val match = list.matchEntire(lines[i]) ?: break
                    val indent = match.groupValues[1].replace("\t", "    ").length
                    val mark = match.groupValues[2]
                    val value = match.groupValues[3]
                    val check = task.matchEntire(value).takeUnless { mark[0].isDigit() }
                    items += MarkdownListItem(indent, if (mark[0].isDigit()) mark else "•",
                        check?.groupValues?.get(2) ?: value, check?.groupValues?.get(1)?.equals("x", ignoreCase = true))
                    i++
                }
                record(MarkdownBlock.ListItems(items))
            }
            else -> {
                val first = i++
                while (i < lines.size && !lines[i].isBlank() && !fence.matches(lines[i]) &&
                    !heading.matches(lines[i]) && !quote.matches(lines[i]) && !list.matches(lines[i]) &&
                    !rule.matches(lines[i]) && tableHeader(lines, i) == null) i++
                record(MarkdownBlock.Paragraph(lines.subList(first, i).joinToString("\n")))
            }
        }
    }
    return ParsedMarkdown(blocks, stableCount, stableLength)
}

private fun closesFence(line: String, marker: String): Boolean = fence.matchEntire(line)?.let {
    it.groupValues[1].startsWith(marker) && it.groupValues[2].isBlank()
} == true

private fun tableHeader(lines: List<String>, index: Int): Pair<List<String>, List<TableAlignment>>? {
    val delimiter = lines.getOrNull(index + 1) ?: return null
    if ('|' !in delimiter || '-' !in delimiter) return null
    val cells = tableCells(lines[index])
    val alignment = tableCells(delimiter)
    if (cells.size < 2 || alignment.size != cells.size || !alignment.all(divider::matches)) return null
    return cells to alignment.map { marker ->
        when {
            marker.startsWith(':') && marker.endsWith(':') -> TableAlignment.CENTER
            marker.endsWith(':') -> TableAlignment.END
            else -> TableAlignment.START
        }
    }
}

private fun tableCells(value: String): List<String> {
    if ('|' !in value) return emptyList()
    val text = value.trim()
    var start = if (text.startsWith('|')) 1 else 0
    val end = if (text.endsWith('|') && !text.escaped(text.lastIndex)) text.length - 1 else text.length
    if (end <= start) return emptyList()
    val cells = mutableListOf<String>()
    var codeRun = 0
    var i = start
    while (i < end) {
        if (text[i] == '`' && !text.escaped(i)) {
            val mark = text.runLength(i)
            if (codeRun == 0) codeRun = mark else if (codeRun == mark) codeRun = 0
            i += mark
        } else {
            if (text[i] == '|' && codeRun == 0 && !text.escaped(i)) {
                cells += text.substring(start, i).trim()
                start = i + 1
            }
            i++
        }
    }
    cells += text.substring(start, end).trim()
    return cells
}

internal sealed interface MarkdownInline {
    data class Plain(val text: String) : MarkdownInline
    data class Code(val text: String) : MarkdownInline
    data class FilePath(val text: String, val path: String, val line: Int?) : MarkdownInline
    data class Emphasis(val content: List<MarkdownInline>, val bold: Boolean, val italic: Boolean, val strike: Boolean) : MarkdownInline
    data class Link(val label: String, val url: String) : MarkdownInline
}

private val fileLine = Regex("""^(.*?):([1-9]\d{0,8})(?::[1-9]\d{0,8})?$""")
private val fileExtension = Regex("""\.[\p{L}\p{N}]{1,12}$""")
private val fileSegment = Regex("""[\p{L}\p{N}_][\p{L}\p{N}_. -]{0,127}""")
private val filenames = setOf("Makefile", "Dockerfile", "README", "LICENSE", "Gemfile", "Procfile")

internal fun inlineFilePath(value: String): MarkdownInline.FilePath? {
    if (value.length !in 1..320) return null
    val withLine = fileLine.matchEntire(value)
    val target = (withLine?.groupValues?.get(1) ?: value).replace('\\', '/').removePrefix("./")
    val parts = target.split('/')
    val filename = parts.last()
    if (filename !in filenames && !fileExtension.containsMatchIn(filename)) return null
    if (!parts.all(fileSegment::matches)) return null
    return MarkdownInline.FilePath(value, target, withLine?.groupValues?.get(2)?.toIntOrNull())
}

private const val inlineMarkers = "\\`*_[<~"
private const val escapes = "\\`*_{}[]()#+-.!~<>|"
private const val lookAhead = 2048

internal fun inlineMarkdown(source: String, streaming: Boolean = false, depth: Int = 0): List<MarkdownInline> {
    if (depth >= 4 || source.none { it in inlineMarkers }) return listOf(MarkdownInline.Plain(source))
    val result = mutableListOf<MarkdownInline>()
    val plain = StringBuilder()
    fun add(item: MarkdownInline) {
        if (plain.isNotEmpty()) { result += MarkdownInline.Plain(plain.toString()); plain.clear() }
        result += item
    }
    var i = 0
    while (i < source.length) {
        val current = source[i]
        if (current == '\\' && source.getOrNull(i + 1)?.let { it in escapes } == true) {
            plain.append(source[i + 1])
            i += 2
            continue
        }
        if (current == '[' || current == '<') {
            val found = parseLink(source, i)
            if (found != null) {
                add(MarkdownInline.Link(found.label, found.url))
                i = found.end
                continue
            }
        }
        val width = if (current in "`*_~") source.runLength(i) else 1
        val start = i + width
        if (current == '`') {
            val end = closingMark(source, start, current, width)
            if (end >= start) {
                val content = source.substring(start, end)
                val code = if (content.startsWith(' ') && content.endsWith(' ') && content.isNotBlank())
                    content.substring(1, content.lastIndex) else content
                add(inlineFilePath(code) ?: MarkdownInline.Code(code))
                i = end + width
                continue
            }
            if (streaming) {
                if (start < source.length) add(MarkdownInline.Code(source.substring(start)))
                break
            }
        } else if (current in "*_~" && (width in 1..3 && (current != '~' || width == 2)) &&
            (source.getOrNull(start)?.isWhitespace() != true) &&
            (current != '_' || i == 0 || !source[i - 1].isLetterOrDigit())) {
            val end = closingMark(source, start, current, width, emphasis = true)
            if (end > start || streaming && end == -1) {
                val value = source.substring(start, if (end < 0) source.length else end)
                if (value.isNotEmpty()) add(MarkdownInline.Emphasis(inlineMarkdown(value, streaming, depth + 1),
                    current != '~' && width >= 2, current != '~' && width % 2 == 1, current == '~'))
                i = if (end < 0) source.length else end + width
                continue
            }
        }
        plain.append(source, i, start)
        i = start
    }
    if (plain.isNotEmpty()) result += MarkdownInline.Plain(plain.toString())
    return result
}

private fun closingMark(text: String, start: Int, marker: Char, width: Int, emphasis: Boolean = false): Int {
    var i = start
    val limit = minOf(text.length, start + lookAhead)
    while (i < limit) {
        i = text.indexOf(marker, i).takeIf { it in 0 until limit } ?: return -1
        val run = text.runLength(i)
        if (run == width && !text.escaped(i) && (!emphasis || i > start && !text[i - 1].isWhitespace())) return i
        i += run
    }
    return -1
}

private data class InlineLink(val label: String, val url: String, val end: Int)

private fun parseLink(text: String, start: Int): InlineLink? {
    if (text[start] == '<') {
        val end = text.indexOf('>', start + 1).takeIf { it in start + 1..start + lookAhead } ?: return null
        val url = text.substring(start + 1, end)
        return if (webLink(url)) InlineLink(url, url, end + 1) else null
    }
    if (start > 0 && text[start - 1] == '!') return null
    val labelEnd = text.indexOf(']', start + 1).takeIf { it in start + 2..start + 241 } ?: return null
    if (text.escaped(labelEnd) || text.getOrNull(labelEnd + 1) != '(') return null
    val offset = labelEnd + 2
    val wrapped = text.getOrNull(offset) == '<'
    val urlStart = if (wrapped) offset + 1 else offset
    var nested = 0
    for (i in urlStart until minOf(urlStart + lookAhead, text.length)) {
        val char = text[i]
        if (if (wrapped) char == '>' && text.getOrNull(i + 1) == ')' else char == ')' && nested == 0) {
            val url = text.substring(urlStart, i)
            return if (webLink(url)) InlineLink(text.substring(start + 1, labelEnd), url, i + if (wrapped) 2 else 1) else null
        }
        if (!wrapped && char == '(') nested++
        if (!wrapped && char == ')') nested--
    }
    return null
}

private fun webLink(url: String): Boolean = try {
    val uri = URI(url)
    (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) &&
        uri.host != null && uri.rawUserInfo == null
} catch (_: URISyntaxException) { false }

private fun String.runLength(index: Int): Int {
    var i = index + 1
    while (i < length && this[i] == this[index]) i++
    return i - index
}

private fun String.escaped(index: Int): Boolean {
    var i = index - 1
    while (i >= 0 && this[i] == '\\') i--
    return (index - i - 1) % 2 == 1
}
