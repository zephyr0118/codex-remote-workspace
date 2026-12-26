package local.codex.remote.data.model

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import local.codex.remote.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID

internal val uploadMethods = setOf("remote/attachment/start", "remote/attachment/chunk", "remote/attachment/cancel")
internal const val inlinePhotoLimit = 320_000

internal fun visualAttachment(mime: String, photos: Boolean): Boolean {
    val type = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
    return photos || (type.startsWith("image/") && type != "image/svg+xml")
}

internal fun attachmentLimits(features: JSONObject?, methods: Set<String>): AttachmentLimits {
    val documents = features?.optJSONObject("documentAttachments") ?: return AttachmentLimits()
    val inlineDocument = documents.optInt("maxBytes").coerceIn(0, 389_120)
    val hasMultiple = documents.optBoolean("multiple")
    val inline = if (hasMultiple) documents.optInt("maxCombinedBytes", 389_120).coerceIn(1, 409_600) else 389_120
    val total = documents.optInt("uploadMaxTotalBytes").coerceIn(0, 64 * 1024 * 1024)
    val file = documents.optInt("uploadMaxBytes").coerceIn(0, minOf(total, 32 * 1024 * 1024))
    val chunk = if (methods.containsAll(uploadMethods)) documents.optInt("uploadChunkBytes").coerceIn(0, minOf(file, 256 * 1024)) else 0
    val extensions = buildSet {
        val values = documents.optJSONArray("extensions")
        for (index in 0 until (values?.length() ?: 0)) {
            val value = values?.optString(index).orEmpty().lowercase(Locale.ROOT)
            if (value == "env.example" || value.matches(Regex("[a-z0-9]{1,8}"))) add(value)
        }
    }
    return AttachmentLimits(
        maxCount = if (hasMultiple) documents.optInt("maxCount", 1).coerceIn(1, 6) else 1,
        maxInlineBytes = inline,
        maxInlineDocumentBytes = inlineDocument,
        maxFileBytes = if (chunk > 0) file else inlineDocument,
        maxTotalBytes = if (chunk > 0) total else inline,
        chunkBytes = chunk,
        uploadWindow = documents.optInt("uploadWindow", 1).coerceIn(1, 8),
        extensions = extensions,
    )
}

internal data class PreparedAttachment(
    val state: AttachmentUiState,
    val input: JSONObject,
    val snapshot: File? = null,
) {
    val bytes: Int get() = state.bytes.toInt()
    val imageData: String get() = Json.string(input, "url")
    override fun toString(): String = "PreparedAttachment"
}

internal fun sessionTextInput(text: String): JSONObject = Json.of("type", "text", "text", text, "text_elements", JSONArray())

internal fun sessionTurnInput(text: String, selected: List<PreparedAttachment>, uploadIds: List<String>): JSONArray {
    require(uploadIds.size == selected.count { it.snapshot != null }) { "上传附件和发送消息不一致，请重试。" }
    val input = JSONArray()
    if (text.isNotEmpty()) input.put(sessionTextInput(text))
    val uploads = uploadIds.iterator()
    for (attachment in selected) input.put(if (attachment.snapshot == null) attachment.input
        else Json.of("type", "file", "name", attachment.state.name, "uploadId", uploads.next()))
    return input
}

internal class SessionAttachments(private val context: Context) {
    fun prepare(
        uris: List<Uri>, photos: Boolean, limits: AttachmentLimits, selected: List<PreparedAttachment>,
    ): List<PreparedAttachment> {
        val available = limits.maxCount - selected.size
        require(uris.size <= available) { if (available > 0) "还可以添加 $available 个附件，请少选一些。" else "附件已达到数量上限。" }
        var inlineRemaining = limits.maxInlineBytes - selected.filter { it.snapshot == null }.sumOf { it.bytes }
        var totalRemaining = limits.maxTotalBytes - selected.sumOf { it.bytes }
        require(totalRemaining > 0 && (!photos || inlineRemaining > 0)) { "附件已达到大小上限。请先移除一个附件。" }
        if (limits.chunkBytes > 0) pruneExpired(selected.mapNotNull { it.snapshot }.toSet())
        val result = arrayOfNulls<PreparedAttachment>(uris.size)
        var images = 0
        var complete = false
        try {
            for ((index, uri) in uris.withIndex()) {
                interrupted()
                val mime = if (photos) "image/*" else context.contentResolver.getType(uri).orEmpty()
                if (visualAttachment(mime, photos)) {
                    images++
                } else {
                    val staged = limits.chunkBytes > 0
                    val budget = if (staged) minOf(limits.maxFileBytes, totalRemaining)
                        else minOf(limits.maxInlineDocumentBytes, inlineRemaining, totalRemaining)
                    require(budget > 0) { "当前连接的文件额度不足。" }
                    val document = document(uri, budget, limits.extensions, staged)
                    result[index] = document
                    totalRemaining -= document.bytes
                    if (!staged) inlineRemaining -= document.bytes
                }
            }
            for ((index, uri) in uris.withIndex()) {
                interrupted()
                if (result[index] != null) continue
                val compress = local.codex.remote.data.local.PreferencesStore.get(context).compressImages.value
                val perPhotoCap = if (compress) inlinePhotoLimit else inlinePhotoLimit * 3
                val budget = minOf(perPhotoCap, minOf(inlineRemaining, totalRemaining) / images--)
                require(budget >= 1024) { "剩余附件空间不足以加入这些照片。" }
                val photo = picture(uri, budget, maxEdge = if (compress) 1400 else 2400)
                result[index] = photo
                inlineRemaining -= photo.bytes
                totalRemaining -= photo.bytes
            }
            complete = true
            return result.filterNotNull()
        } finally {
            if (!complete) discardSnapshots(result.filterNotNull())
        }
    }

    private fun document(uri: Uri, budget: Int, extensions: Set<String>, staged: Boolean): PreparedAttachment {
        val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { row ->
                if (!row.moveToFirst()) return@use null
                val sizeIndex = row.getColumnIndex(OpenableColumns.SIZE)
                require(sizeIndex < 0 || row.isNull(sizeIndex) || row.getLong(sizeIndex) <= budget) {
                    "这次可添加的单个文件上限为 ${attachmentSize(budget)}。"
                }
                val nameIndex = row.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex < 0) null else row.getString(nameIndex)
            }
        require(!name.isNullOrEmpty() && name.length <= 150 && name.none { it == '/' || it == '\\' || Character.isISOControl(it) }) {
            "此文档的文件名无效。"
        }
        val lower = name.lowercase(Locale.ROOT)
        val extension = if (lower == "env.example" || lower.endsWith(".env.example")) "env.example"
            else lower.substringAfterLast('.', "").takeIf { lower.lastIndexOf('.') > 0 }.orEmpty()
        require(extension in extensions) { "支持的文档格式为 ${extensions.joinToString("、")}。" }
        val file = if (staged) File.createTempFile("codex-upload-", ".part", context.cacheDir) else null
        val data = if (file == null) ByteArrayOutputStream(minOf(32_768, budget)) else null
        try {
            val size = source(uri).use { input ->
                if (file != null) file.outputStream().use { copy(input, it, budget) } else copy(input, requireNotNull(data), budget)
            }
            val body = Json.of("type", "file", "name", name)
            if (data != null) body.put("base64", Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP))
            return PreparedAttachment(AttachmentUiState(UUID.randomUUID().toString(), name, size.toLong(), image = false,
                details = "${extension.uppercase(Locale.ROOT)} · ${attachmentSize(size)}"), body, file)
        } catch (failure: Exception) {
            file?.delete()
            throw failure
        }
    }

    private fun picture(uri: Uri, budget: Int, maxEdge: Int = 1400): PreparedAttachment {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { row ->
                if (row.moveToFirst()) row.getString(0) else null
            }
        }.getOrNull().orEmpty().replace(Regex("[\\r\\n\\t]"), " ").trim().take(150).ifBlank { "图片" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        source(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Invalid image")
        val options = BitmapFactory.Options().apply { inSampleSize = imageSample(bounds, maxEdge) }
        var bitmap = source(uri).use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("Invalid image")
        try {
            val rotation = runCatching { source(uri).use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } }
                .getOrDefault(1).let { when (it) { 6 -> 90f; 3 -> 180f; 8 -> 270f; else -> 0f } }
            if (rotation != 0f) {
                val upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(rotation) }, true)
                if (upright !== bitmap) bitmap.recycle()
                bitmap = upright
            }
            val data = ByteArrayOutputStream(minOf(128_000, budget))
            while (true) {
                for (quality in intArrayOf(87, 74, 61, 48, 36, 28)) {
                    interrupted()
                    data.reset()
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, data) && data.size() <= budget) {
                        val image = data.toByteArray()
                        val thumbnail = decodeAttachmentImage(image, 224)
                        val state = AttachmentUiState(UUID.randomUUID().toString(), name, image.size.toLong(), image = true,
                            thumbnail = thumbnail,
                            details = "将发送压缩图片 · ${bitmap.width} × ${bitmap.height} · ${attachmentSize(image.size)}")
                        return PreparedAttachment(state, Json.of("type", "image", "url", "data:image/jpeg;base64," + Base64.encodeToString(image, Base64.NO_WRAP)))
                    }
                }
                if (maxOf(bitmap.width, bitmap.height) <= 320) throw IOException("Image exceeds budget")
                val smaller = Bitmap.createScaledBitmap(bitmap, (bitmap.width * 3 / 4).coerceAtLeast(1),
                    (bitmap.height * 3 / 4).coerceAtLeast(1), true)
                if (smaller !== bitmap) bitmap.recycle()
                bitmap = smaller
            }
        } finally { bitmap.recycle() }
    }

    private fun copy(input: InputStream, output: OutputStream, limit: Int): Int {
        val buffer = ByteArray(32 * 1024)
        var total = 0
        while (true) {
            interrupted()
            val read = input.read(buffer)
            if (read < 0) break
            require(read <= limit - total) { "这次可添加的单个文件上限为 ${attachmentSize(limit)}。" }
            output.write(buffer, 0, read)
            total += read
        }
        require(total > 0) { "文档没有可发送的内容。" }
        return total
    }

    private fun source(uri: Uri): InputStream = context.contentResolver.openInputStream(uri) ?: throw IOException("Document missing")

    private fun pruneExpired(keep: Set<File>) {
        local.codex.remote.TemporaryFiles.expiredUploads(context.cacheDir, keep)
    }
}

internal fun discardSnapshots(values: Collection<PreparedAttachment>) {
    values.mapNotNull { it.snapshot }.forEach { it.delete() }
}

internal fun decodeAttachmentImage(bytes: ByteArray, maxEdge: Int = 2200): Bitmap? {
    val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
    if (size.outWidth <= 0 || size.outHeight <= 0) return null
    val options = BitmapFactory.Options().apply { inSampleSize = imageSample(size, maxEdge) }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

internal fun decodeAttachmentImage(dataUrl: String): Bitmap? {
    val marker = dataUrl.indexOf(',')
    if (marker < 0 || dataUrl.length > 640_000 || dataUrl.substring(0, marker) !in
        setOf("data:image/png;base64", "data:image/jpeg;base64", "data:image/webp;base64")) return null
    return decodeAttachmentImage(Base64.decode(dataUrl.substring(marker + 1), Base64.DEFAULT))
}

private fun imageSample(size: BitmapFactory.Options, maxEdge: Int): Int {
    var sample = 1
    while (maxOf(size.outWidth, size.outHeight) / sample > maxEdge) sample *= 2
    return sample
}

private fun interrupted() {
    if (Thread.currentThread().isInterrupted) throw IOException("Attachment preparation canceled")
}

internal fun attachmentSize(bytes: Int): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes + 512) / 1024} KiB"
    bytes % (1024 * 1024) == 0 -> "${bytes / (1024 * 1024)} MiB"
    else -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024f * 1024f))
}
