package local.codex.remote

import android.Manifest
import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.zxing.client.android.Intents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Activity-scoped intent launchers. Delivery is restricted to the chat that requested it. */
internal class WorkspaceDeviceRequests(
    private val activity: ComponentActivity,
    private val workspace: WorkspaceConnection,
    restored: Bundle?,
    private val onPair: (ConnectionConfig) -> Unit,
    private val onAttachment: (String, List<Uri>, Boolean, Runnable) -> Unit,
    private val notify: (String) -> Unit,
) {
    private val camera = CameraCapture(activity)
    private var attachmentScope = restored?.getString("attachment-scope").orEmpty()
    private fun accepts(thread: String) = thread.isNotEmpty() && attachmentScope.isNotEmpty() &&
        attachmentScope == workspace.attachmentScope()

    private var galleryThread = restored?.getString("device-gallery-thread").orEmpty()
    private var documentsThread = restored?.getString("device-documents-thread").orEmpty()
    private var photoThread = restored?.getString("device-photo-thread").orEmpty()

    private val gallery = activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val thread = galleryThread.also { galleryThread = "" }
        if (accepts(thread) && uris.isNotEmpty()) onAttachment(thread, uris.take(7), true, Runnable {})
    }
    private val documents = activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val thread = documentsThread.also { documentsThread = "" }
        if (accepts(thread) && uris.isNotEmpty()) onAttachment(thread, uris.take(7), false, Runnable {})
    }
    private val photo = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val thread = photoThread.also { photoThread = "" }
        val uri = camera.resolve(result.resultCode == Activity.RESULT_OK) ?: return@registerForActivityResult
        if (accepts(thread)) onAttachment(thread, listOf(uri), true, Runnable { camera.cleanup(uri) })
        else camera.cleanup(uri)
    }
    private val cameraPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && accepts(photoThread)) launchPhoto()
        else {
            photoThread = ""
            notify("无法使用相机。可以选取已有照片。")
        }
    }
    private val pairingFile = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val previous = workspace.pairing()
        activity.lifecycleScope.launch {
            val config = try {
                withContext(Dispatchers.IO) { parsePairingFile(uri) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (workspace.pairing() === previous) notify("无法读取配对文件。请选择电脑生成的配对 JSON。")
                return@launch
            }
            if (workspace.pairing() === previous) onPair(config)
        }
    }
    private val pairingScanner = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val config = try { ConnectionConfig.fromPairingQr(result.data?.getStringExtra(Intents.Scan.RESULT)) }
        catch (_: IllegalArgumentException) {
            notify("配对码无效，请重新扫描电脑上的配对码。")
            return@registerForActivityResult
        }
        onPair(config)
    }

    fun save(state: Bundle) {
        state.putString("attachment-scope", attachmentScope)
        state.putString("device-gallery-thread", galleryThread)
        state.putString("device-documents-thread", documentsThread)
        state.putString("device-photo-thread", photoThread)
    }

    fun resetAttachmentRequests() {
        attachmentScope = ""
        galleryThread = ""
        documentsThread = ""
        photoThread = ""
    }

    fun gallery(threadId: String) {
        attachmentScope = workspace.attachmentScope()
        galleryThread = threadId
        try { gallery.launch(arrayOf("image/*")) }
        catch (_: RuntimeException) { galleryThread = ""; notify("暂时无法打开图片选择器。") }
    }

    fun documents(threadId: String) {
        attachmentScope = workspace.attachmentScope()
        documentsThread = threadId
        try { documents.launch(arrayOf("*/*")) }
        catch (_: RuntimeException) { documentsThread = ""; notify("暂时无法打开文件选择器。") }
    }

    fun photo(threadId: String) {
        attachmentScope = workspace.attachmentScope()
        photoThread = threadId
        if (activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) launchPhoto()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun launchPhoto() {
        val intent = camera.prepare()
        if (intent != null) {
            try {
                photo.launch(intent)
                return
            } catch (_: RuntimeException) {
                camera.resolve(false)
            }
        }
        photoThread = ""
        notify("暂时无法打开相机。")
    }

    fun pickPairing() {
        try { pairingFile.launch(arrayOf("application/json")) }
        catch (_: RuntimeException) { notify("暂时无法打开文件选择器，可从剪贴板导入。") }
    }

    fun scanPairing() {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
            notify("这台设备没有可用的摄像头。")
            return
        }
        val intent = Intent(activity, PairingScannerActivity::class.java).setAction(Intents.Scan.ACTION)
            .putExtra(Intents.Scan.MODE, Intents.Scan.QR_CODE_MODE)
            .putExtra(Intents.Scan.PROMPT_MESSAGE, "将电脑上的配对码放入框内")
            .putExtra(Intents.Scan.ORIENTATION_LOCKED, true)
            .putExtra(Intents.Scan.BEEP_ENABLED, false)
            .putExtra(Intents.Scan.BARCODE_IMAGE_ENABLED, false)
            .putExtra(Intents.Scan.MISSING_CAMERA_PERMISSION_DIALOG_MESSAGE, "请在系统设置中为远程工作台允许相机权限。")
        try { pairingScanner.launch(intent) }
        catch (_: RuntimeException) { notify("暂时无法打开扫码页，可从剪贴板导入。") }
    }

    fun pastePairing(): ConnectionConfig? {
        val clip = activity.getSystemService(ClipboardManager::class.java)?.primaryClip
        if (clip == null || clip.itemCount == 0) {
            notify("剪贴板没有配对信息。")
            return null
        }
        return try { ConnectionConfig.fromPairingText(clip.getItemAt(0).coerceToText(activity) ?: "") }
        catch (invalid: IllegalArgumentException) {
            notify(invalid.message ?: "无法识别配对信息。")
            null
        }
    }

    private fun parsePairingFile(uri: Uri): ConnectionConfig {
        val buffer = ByteArray(4097)
        val count = requireNotNull(activity.contentResolver.openInputStream(uri)).use { input ->
            var size = 0
            while (size < buffer.size) {
                val read = input.read(buffer, size, buffer.size - size)
                if (read <= 0) break
                size += read
            }
            size
        }
        require(count < buffer.size)
        return ConnectionConfig.fromPairingText(buffer.decodeToString(endIndex = count).removePrefix("\uFEFF"))
    }
}
