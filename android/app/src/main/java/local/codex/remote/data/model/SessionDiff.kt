package local.codex.remote.data.model

import java.io.ByteArrayOutputStream
import local.codex.remote.Timeline

enum class PatchLine { DEFAULT, ADD, DELETE, HUNK }
enum class DiffStatus(val label: String) { ADDED("A"), MODIFIED("M"), DELETED("D"), RENAMED("R") }

data class PatchRow(
    val text: String,
    val kind: PatchLine,
    val oldLine: Long? = null,
    val newLine: Long? = null,
    val changedWords: IntRange? = null,
)
data class DiffFile(val path: String, val patch: String, val lines: List<PatchLine>) {
    val added = lines.count { it == PatchLine.ADD }
    val removed = lines.count { it == PatchLine.DELETE }
    val status = diffStatus(patch)
    val displayRows = patchRows(patch, lines)
}
data class DiffDocument(val patch: String, val files: List<DiffFile>) {
    val added = files.sumOf { it.added }
    val removed = files.sumOf { it.removed }
}

internal fun diffDocument(combined: String, rows: List<Timeline.RenderRow>): DiffDocument {
    val changes = rows.asSequence().flatMap { row ->
        if (row.fileChanges().isNotEmpty()) row.fileChanges().asSequence()
        else {
            val text = row.text()
            val first = text.substringBefore('\n').trim()
            if (first.isEmpty()) emptySequence()
            else if (first.startsWith("diff --git ") || first.startsWith("--- ")) parseDiff(text, emptyList()).files.asSequence()
                .map { Timeline.FilePatch(it.path, it.patch) }
            else sequenceOf(Timeline.FilePatch(first, text.substringAfter('\n', "")))
        }
    }.toList()
    return parseDiff(combined, changes)
}

internal fun parseDiff(patch: String, fallback: List<Timeline.FilePatch>): DiffDocument {
    if (patch.isNotBlank()) {
        val source = patch.replace("\r\n", "\n")
        val entries = source.split('\n')
        val fileStarts = entries.indices.filter { entries[it].startsWith("diff --git ") }.ifEmpty { unifiedStarts(entries) }
        val files = if (fileStarts.isEmpty()) {
            listOf(DiffFile("文件变更", source, classifyPatch(source)))
        } else fileStarts.mapIndexed { index, start ->
            val lines = entries.subList(start, fileStarts.getOrNull(index + 1) ?: entries.size)
            val body = lines.joinToString("\n")
            DiffFile(patchPath(lines), body, classifyPatch(body))
        }
        return DiffDocument(patch, files)
    }
    val byPath = LinkedHashMap<String, String>()
    fallback.forEach { entry ->
        if (entry.path().isNotBlank()) byPath[entry.path()] = entry.diff().replace("\r\n", "\n")
    }
    val files = byPath.map { (path, body) -> DiffFile(path.replace('\\', '/'), body, classifyPatch(body)) }
    val raw = files.filter { it.patch.isNotBlank() }.joinToString("\n") { file ->
        if (file.patch.startsWith("diff --git ") || file.patch.startsWith("--- ")) file.patch
        else "--- a/${file.path}\n+++ b/${file.path}\n${file.patch}"
    }
    return DiffDocument(raw, files)
}

private val hunkRange = Regex("^@@ -(?:\\d+)(?:,(\\d+))? \\+(?:\\d+)(?:,(\\d+))? @@.*")

private class HunkProgress {
    private var left = 0L
    private var right = 0L
    val active: Boolean get() = left > 0 || right > 0

    fun start(line: String): Boolean {
        if (!line.startsWith("@@")) return false
        val parts = hunkRange.matchEntire(line)
        left = parts?.groupValues?.get(1)?.toLongOrNull() ?: if (parts != null) 1 else Long.MAX_VALUE
        right = parts?.groupValues?.get(2)?.toLongOrNull() ?: if (parts != null) 1 else Long.MAX_VALUE
        return true
    }

    fun consume(line: String): PatchLine = when (line.firstOrNull()) {
        '+' -> { right--; PatchLine.ADD }
        '-' -> { left--; PatchLine.DELETE }
        ' ' -> { left--; right--; PatchLine.DEFAULT }
        else -> PatchLine.DEFAULT
    }
}

private fun unifiedStarts(lines: List<String>): List<Int> = buildList {
    val progress = HunkProgress()
    lines.forEachIndexed { index, line ->
        if (!progress.active && line.startsWith("--- ") && lines.getOrNull(index + 1)?.startsWith("+++ ") == true) add(index)
        if (!progress.start(line) && progress.active) progress.consume(line)
    }
}

private fun classifyPatch(source: String): List<PatchLine> {
    val progress = HunkProgress()
    val hasHunks = source.lineSequence().any { it.startsWith("@@") }
    return source.lineSequence().map { line ->
        when {
            progress.start(line) -> PatchLine.HUNK
            progress.active -> progress.consume(line)
            !hasHunks && !line.startsWith("+++ ") && !line.startsWith("--- ") && line.startsWith('+') -> PatchLine.ADD
            !hasHunks && !line.startsWith("--- ") && line.startsWith('-') -> PatchLine.DELETE
            else -> PatchLine.DEFAULT
        }
    }.toList()
}

private fun diffStatus(patch: String): DiffStatus {
    val headers = patch.lineSequence().takeWhile { !it.startsWith("@@") }.toList()
    return when {
        headers.any { it.startsWith("rename from ") || it.startsWith("rename to ") } -> DiffStatus.RENAMED
        headers.any { it.startsWith("new file mode ") || it == "--- /dev/null" } -> DiffStatus.ADDED
        headers.any { it.startsWith("deleted file mode ") || it == "+++ /dev/null" } -> DiffStatus.DELETED
        else -> DiffStatus.MODIFIED
    }
}

private val hunkLineNumbers = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@.*""")

internal fun patchRows(source: String, kinds: List<PatchLine>): List<PatchRow> {
    var oldLine: Long? = null
    var newLine: Long? = null
    val output = source.lineSequence().mapIndexed { index, text ->
        val kind = kinds.getOrElse(index) { PatchLine.DEFAULT }
        if (kind == PatchLine.HUNK) {
            val numbers = hunkLineNumbers.matchEntire(text)
            oldLine = numbers?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it <= Int.MAX_VALUE }
            newLine = numbers?.groupValues?.get(2)?.toLongOrNull()?.takeIf { it <= Int.MAX_VALUE }
        }
        val context = kind == PatchLine.DEFAULT && text.startsWith(' ')
        val before = oldLine.takeIf { context || kind == PatchLine.DELETE }
        val after = newLine.takeIf { context || kind == PatchLine.ADD }
        if (before != null) oldLine = before + 1
        if (after != null) newLine = after + 1
        PatchRow(text, kind, before, after)
    }.toMutableList()
    var i = 0
    while (i < output.size) {
        if (output[i].kind != PatchLine.DELETE) { i++; continue }
        val deletion = i
        while (i < output.size && output[i].kind == PatchLine.DELETE) i++
        val addition = i
        while (i < output.size && output[i].kind == PatchLine.ADD) i++
        repeat(minOf(addition - deletion, i - addition)) { offset ->
            val removed = output[deletion + offset]
            val inserted = output[addition + offset]
            val (before, after) = changedWords(removed.text.drop(1), inserted.text.drop(1))
            output[deletion + offset] = removed.copy(changedWords = before?.let { (it.first + 1)..(it.last + 1) })
            output[addition + offset] = inserted.copy(changedWords = after?.let { (it.first + 1)..(it.last + 1) })
        }
    }
    return output
}

internal fun changedWords(before: String, after: String): Pair<IntRange?, IntRange?> {
    if (before == after) return null to null
    val prefix = before.commonPrefixWith(after).length
    val suffix = before.substring(prefix).commonSuffixWith(after.substring(prefix)).length
    fun words(text: String): IntRange? {
        var start = prefix
        var end = text.length - suffix
        if (start == end) return null
        fun word(index: Int) = text.getOrNull(index)?.let { it.isLetterOrDigit() || it == '_' } == true
        while (word(start) && word(start - 1)) start--
        while (word(end) && word(end - 1)) end++
        return start until end
    }
    return words(before) to words(after)
}

private fun patchPath(lines: List<String>): String {
    val headers = lines.takeWhile { !it.startsWith("@@") }
    val after = headers.firstOrNull { it.startsWith("+++ ") }?.substring(4)?.substringBefore('\t')
    val before = headers.firstOrNull { it.startsWith("--- ") }?.substring(4)?.substringBefore('\t')
    val header = headers.firstOrNull { it.startsWith("diff --git ") }.orEmpty()
    val renamed = headers.firstOrNull { it.startsWith("rename to ") }?.substring(10)
    val quoted = gitQuotedPath.findAll(header).lastOrNull()?.value
    val path = when {
        !after.isNullOrBlank() && after != "/dev/null" -> decodeGitPath(after).removePrefix("b/")
        !before.isNullOrBlank() && before != "/dev/null" -> decodeGitPath(before).removePrefix("a/")
        !renamed.isNullOrBlank() -> decodeGitPath(renamed)
        quoted != null -> decodeGitPath(quoted).removePrefix("b/")
        " b/" in header -> header.substringAfterLast(" b/")
        else -> "文件变更"
    }
    return path.replace('\\', '/')
}

private val gitQuotedPath = Regex("\"(?:[^\"\\\\]|\\\\.)*\"")

private fun decodeGitPath(value: String): String {
    if (!value.startsWith('"') || !value.endsWith('"')) return value
    val result = ByteArrayOutputStream()
    val body = value.substring(1, value.lastIndex)
    var index = 0
    var plain = 0
    while (index < body.length) {
        if (body[index] != '\\' || index + 1 >= body.length) { index++; continue }
        result.write(body.substring(plain, index).toByteArray(Charsets.UTF_8))
        val digits = body.substring(index + 1, minOf(body.length, index + 4))
        if (digits.length == 3 && digits.all { it in '0'..'7' }) {
            result.write(digits.toInt(8))
            index += 4
        } else {
            val char = when (body[index + 1]) { 'n' -> '\n'; 't' -> '\t'; 'r' -> '\r'; else -> body[index + 1] }
            result.write(char.toString().toByteArray(Charsets.UTF_8))
            index += 2
        }
        plain = index
    }
    result.write(body.substring(plain).toByteArray(Charsets.UTF_8))
    return String(result.toByteArray(), Charsets.UTF_8)
}
