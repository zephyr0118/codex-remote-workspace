package local.codex.remote.ui.chat

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.format.Formatter
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import local.codex.remote.Json
import local.codex.remote.Timeline
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal data class PhoneFile(val source: String, val name: String, val bitmap: Bitmap? = null,
    val media: Timeline.MessageMedia? = null, val turn: String = "") {
    val filename = name.substringAfterLast('/').substringAfterLast('\\').trim().trimStart('.')
        .filterNot { it.isISOControl() || it in "\u202a\u202b\u202c\u202d\u202e" }.ifBlank { "文件" }
    val mime: String get() = MimeTypeMap.getSingleton().getMimeTypeFromExtension(filename.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"
}

internal data class FileProgress(val file: PhoneFile, val done: Long = 0, val total: Long = -1,
    val uri: Uri? = null, val error: String = "", val savedName: String = "")

internal suspend fun receiveFile(args: JSONObject, output: OutputStream, progress: (Long, Long) -> Unit,
    call: suspend (String, JSONObject) -> JSONObject) {
    val info = call("remote/file/open", args)
    val size = info.getLong("size")
    val id = info.getString("id")
    require(size >= 0 && id.isNotBlank()) { "电脑返回的文件信息无效" }
    val decoder = Base64.getDecoder()
    val digest = MessageDigest.getInstance("SHA-256")
    var offset = 0L
    progress(0, size)
    while (offset < size) {
        currentCoroutineContext().ensureActive()
        val chunk = call("remote/file/chunk", Json.of("threadId", args.getString("threadId"), "id", id, "offset", offset))
        val bytes = decoder.decode(chunk.getString("data"))
        check(chunk.getString("id") == id && chunk.getLong("offset") == offset && bytes.isNotEmpty() &&
            bytes.size <= size - offset && digest.digest(bytes).joinToString("") { "%02x".format(it) } == chunk.getString("sha256")) {
            "文件分块校验失败，请重新下载"
        }
        output.write(bytes)
        offset += bytes.size
        progress(offset, size)
    }
}

private val webClient by lazy { OkHttpClient.Builder().followSslRedirects(false).build() }

private suspend fun receiveWebFile(url: String, out: OutputStream, progress: (Long, Long) -> Unit) {
    val request = Request.Builder().url(url).build()
    require(request.isHttps) { "请使用浏览器打开此链接" }
    webClient.newCall(request).execute().use { response ->
        check(response.isSuccessful) { "下载失败（${response.code}），请在浏览器中打开原链接" }
        val body = checkNotNull(response.body)
        val total = body.contentLength()
        val input = body.byteStream()
        val bytes = ByteArray(65536)
        var done = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(bytes)
            if (count == -1) break
            out.write(bytes, 0, count)
            done += count
            progress(done, total)
        }
        check(total < 0 || done == total) { "文件传输不完整" }
    }
}

internal class PhoneDownloads(private val scope: CoroutineScope) {
    val state = MutableStateFlow<FileProgress?>(null)
    private var job: Job? = null
    var pending: PhoneFile? = null

    fun start(context: Context, file: PhoneFile, destination: Uri?,
        prepare: suspend () -> String, remote: suspend (OutputStream, (Long, Long) -> Unit) -> Unit) {
        if (job?.isActive == true) return
        val resolver = context.contentResolver
        state.value = FileProgress(file)
        job = scope.launch(Dispatchers.IO) {
            var uri = destination
            var published = false
            try {
                val resolved = if (file.media != null) file.copy(name = prepare()) else file
                val target = if (Build.VERSION.SDK_INT >= 29 && destination == null) {
                    resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, resolved.filename)
                        put(MediaStore.MediaColumns.MIME_TYPE, resolved.mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/远程工作台")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    })
                } else destination
                uri = target
                checkNotNull(target) { "无法创建文件，请检查手机存储空间" }
                val progress: (Long, Long) -> Unit = { n, size -> state.value = FileProgress(file, n, size) }
                checkNotNull(resolver.openOutputStream(target, "w")).buffered().use { out ->
                    when {
                        file.bitmap != null -> check(file.bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "图片保存失败" }
                        file.source.startsWith("https://", true) -> receiveWebFile(file.source, out, progress)
                        else -> remote(out, progress)
                    }
                }
                ensureActive()
                if (Build.VERSION.SDK_INT >= 29 && destination == null) {
                    check(resolver.update(target, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1) {
                        "下载文件保存失败"
                    }
                }
                published = true
                val name = runCatching { resolver.query(target, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull()
                state.value = FileProgress(resolved, uri = target, savedName = name ?: resolved.filename)
            } catch (cancelled: CancellationException) {
                state.value = null
                throw cancelled
            } catch (failure: Exception) {
                state.value = FileProgress(file, error = failure.message?.take(220) ?: "下载失败，请检查连接和存储空间")
            } finally {
                if (!published && destination == null) uri?.let { runCatching { resolver.delete(it, null, null) } }
            }
        }
    }

    fun dismiss() {
        if (state.value?.let { it.uri == null && it.error.isEmpty() } == true) job?.cancel()
        state.value = null
    }
}

@Composable
internal fun rememberPhoneDownload(vm: ChatViewModel): (PhoneFile) -> Unit {
    val context = LocalContext.current
    val downloads = vm.downloads
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val pending = downloads.pending
        downloads.pending = null
        if (pending != null && uri != null) vm.download(context.applicationContext, pending, uri)
    }
    return remember(vm, context) {
        { file ->
            if (Build.VERSION.SDK_INT >= 29) vm.download(context.applicationContext, file, null)
            else { downloads.pending = file; picker.launch(file.filename) }
        }
    }
}

@Composable
internal fun DownloadStatus(downloads: PhoneDownloads, retry: (PhoneFile) -> Unit) {
    val current by downloads.state.collectAsState()
    val value = current ?: return
    val context = LocalContext.current
    val busy = value.uri == null && value.error.isEmpty()
    AlertDialog(onDismissRequest = { if (!busy) downloads.dismiss() },
        title = { Text(when { busy -> "正在下载"; value.uri != null -> "已保存到手机"; else -> "下载失败" }) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(value.savedName.ifBlank { value.file.filename })
                when {
                    value.error.isNotEmpty() -> ChatSheetError(value.error)
                    value.uri != null -> if (Build.VERSION.SDK_INT >= 29) Text("下载 / 远程工作台")
                    value.total > 0 -> {
                        LinearProgressIndicator(progress = { value.done.toFloat() / value.total }, modifier = Modifier.fillMaxWidth())
                        Text(Formatter.formatShortFileSize(context, value.done) + " / " + Formatter.formatShortFileSize(context, value.total))
                    }
                    else -> LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        },
        dismissButton = { TextButton(onClick = downloads::dismiss) { Text(if (busy) "取消下载" else "关闭") } },
        confirmButton = {
            if (value.uri != null) TextButton(onClick = {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(value.uri, value.file.mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    downloads.dismiss()
                } catch (_: Exception) { Toast.makeText(context, "文件已保存，手机上没有可用的打开方式", Toast.LENGTH_LONG).show() }
            }) { Text("打开文件") }
            else if (!busy) TextButton(onClick = { downloads.dismiss(); retry(value.file) }) { Text("重试") }
        })
}
