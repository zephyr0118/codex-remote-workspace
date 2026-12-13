package local.codex.remote.ui.home

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.codex.remote.BuildConfig
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class AppUpdateInfo(
    val version: String,
    val downloadUrl: String,
    val fallbackUrl: String = "",
    val notes: String = "",
    val expectedSha256: String = "",
)

internal sealed interface UpdateCheckOutcome {
    data class Available(val info: AppUpdateInfo) : UpdateCheckOutcome
    data class UpToDate(val currentVersion: String) : UpdateCheckOutcome
    data class Failed(val message: String) : UpdateCheckOutcome
}

private val sha256Pattern = Regex("""(?i)\b([0-9a-f]{64})\b""")
private const val UPDATE_PREFS = "codex-app-update-cache"
private const val CHECK_INTERVAL_MS = 15 * 60_000L

internal fun isNewerVersion(remote: String, current: String): Boolean {
    fun parts(raw: String) = raw.trim().removePrefix("v").removePrefix("V")
        .substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
    val r = parts(remote)
    val c = parts(current)
    val max = maxOf(r.size, c.size)
    for (i in 0 until max) {
        val rv = r.getOrElse(i) { 0 }
        val cv = c.getOrElse(i) { 0 }
        if (rv != cv) return rv > cv
    }
    return false
}

internal fun extractSha256FromNotes(notes: String): String =
    sha256Pattern.find(notes)?.groupValues?.get(1)?.lowercase().orEmpty()

// The raw notes still supply the package digest. Keep release metadata out of the reading area.
internal fun updateSummary(notes: String): String = notes.lineSequence()
    .map { it.trim().trimStart('#').trim() }
    .filterNot { sha256Pattern.containsMatchIn(it) || it in setOf("本次更新", "安装与校验") }
    .map { if (it.startsWith("- ")) "• " + it.drop(2) else it }
    .joinToString("\n").trim()

internal fun relayBaseHttpUrl(endpoint: String?): String? {
    val raw = endpoint?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return null
    val scheme = when (uri.scheme?.lowercase()) {
        "wss", "https" -> "https"
        "ws", "http" -> "http"
        else -> return null
    }
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
    val port = if (uri.port > 0) ":${uri.port}" else ""
    return "$scheme://$host$port"
}

private fun loadCachedUpdate(context: Context): AppUpdateInfo? {
    val prefs = context.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
    val version = prefs.getString("version", "").orEmpty()
    val url = prefs.getString("url", "").orEmpty()
    if (version.isBlank() || url.isBlank() || !isNewerVersion(version, BuildConfig.VERSION_NAME)) return null
    return AppUpdateInfo(
        version = version,
        downloadUrl = url,
        fallbackUrl = prefs.getString("fallbackUrl", "").orEmpty(),
        notes = prefs.getString("notes", "").orEmpty(),
        expectedSha256 = prefs.getString("sha256", "").orEmpty(),
    )
}

private fun saveUpdateCache(context: Context, version: String, url: String, fallbackUrl: String, notes: String, sha: String) {
    context.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
        .putLong("checkedAt", System.currentTimeMillis())
        .putString("version", version)
        .putString("url", url)
        .putString("fallbackUrl", fallbackUrl)
        .putString("notes", notes)
        .putString("sha256", sha)
        .apply()
}

private fun fetchFromRelay(client: OkHttpClient, relayBase: String): AppUpdateInfo? {
    val req = Request.Builder()
        .url("$relayBase/downloads/latest.json")
        .header("Accept", "application/json")
        .header("User-Agent", "codex-remote-android/${BuildConfig.VERSION_NAME}")
        .build()
    return client.newCall(req).execute().use { res ->
        if (!res.isSuccessful) return null
        val json = JSONObject(res.body?.string().orEmpty())
        val version = json.optString("version")
        if (version.isBlank()) return null
        val apk = json.optJSONObject("apk")
        val githubUrl = apk?.optString("githubUrl").orEmpty().ifBlank { json.optString("releaseUrl") }
        val relayApkUrl = "$relayBase/downloads/codex-remote-android.apk"
        val sha = apk?.optString("sha256").orEmpty()
        val notes = json.optString("notes")
        AppUpdateInfo(
            version = version,
            downloadUrl = relayApkUrl,
            fallbackUrl = githubUrl,
            notes = notes,
            expectedSha256 = sha,
        )
    }
}

private fun fetchFromGitHub(client: OkHttpClient): AppUpdateInfo? {
    val req = Request.Builder()
        .url("https://api.github.com/repos/zephyr0118/codex-remote-workspace/releases/latest")
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "codex-remote-android/${BuildConfig.VERSION_NAME}")
        .build()
    return client.newCall(req).execute().use { res ->
        if (!res.isSuccessful) return null
        val json = JSONObject(res.body?.string().orEmpty())
        val tag = json.optString("tag_name")
        if (tag.isBlank()) return null
        val body = json.optString("body")
        val assets = json.optJSONArray("assets")
        var apkUrl = ""
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url")
                    break
                }
            }
        }
        val url = apkUrl.ifBlank { json.optString("html_url") }
        if (url.isBlank()) null
        else AppUpdateInfo(tag, url, json.optString("html_url"), body, extractSha256FromNotes(body))
    }
}

internal suspend fun checkLatestRelease(
    context: Context,
    relayEndpoint: String?,
    force: Boolean = false,
): UpdateCheckOutcome = withContext(Dispatchers.IO) {
    val prefs = context.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
    val lastChecked = prefs.getLong("checkedAt", 0L)
    if (!force && System.currentTimeMillis() - lastChecked < CHECK_INTERVAL_MS) {
        val cached = loadCachedUpdate(context)
        return@withContext if (cached != null) UpdateCheckOutcome.Available(cached)
        else UpdateCheckOutcome.UpToDate(BuildConfig.VERSION_NAME)
    }
    val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()
    val relayBase = relayBaseHttpUrl(relayEndpoint)
    val fetched = (if (relayBase != null) runCatching { fetchFromRelay(client, relayBase) }.getOrNull() else null)
        ?: runCatching { fetchFromGitHub(client) }.getOrNull()
    if (fetched == null) {
        val cached = loadCachedUpdate(context)
        return@withContext if (cached != null) UpdateCheckOutcome.Available(cached)
        else UpdateCheckOutcome.Failed("暂时无法连接更新服务，请稍后重试。")
    }
    saveUpdateCache(context, fetched.version, fetched.downloadUrl, fetched.fallbackUrl, fetched.notes, fetched.expectedSha256)
    if (isNewerVersion(fetched.version, BuildConfig.VERSION_NAME)) UpdateCheckOutcome.Available(fetched)
    else UpdateCheckOutcome.UpToDate(BuildConfig.VERSION_NAME)
}

private fun certSha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

@Suppress("DEPRECATION")
private fun signingDigests(pm: PackageManager, info: android.content.pm.PackageInfo?): Set<String> {
    if (info == null) return emptySet()
    val sigs = if (Build.VERSION.SDK_INT >= 28) {
        info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
    } else info.signatures
    return sigs?.map { certSha256Hex(it.toByteArray()) }?.toSet().orEmpty()
}

@Suppress("DEPRECATION")
private fun verifyApkArchive(context: Context, file: File, expectedSha256: String): String? {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
    if (expectedSha256.isNotEmpty() && !actualSha.equals(expectedSha256, ignoreCase = true)) {
        return "安装包 SHA-256 校验失败，已中止安装。"
    }
    val pm = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
        ?: return "下载的安装包无效或已损坏。"
    if (archive.packageName != context.packageName) {
        return "安装包标识不匹配（${archive.packageName}），已阻止安装。"
    }
    val archiveCode = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
    if (archiveCode <= BuildConfig.VERSION_CODE.toLong()) {
        return "安装包版本号（$archiveCode）不高于当前版本。"
    }
    val installed = pm.getPackageInfo(context.packageName, flags)
    val installedCerts = signingDigests(pm, installed)
    val archiveCerts = signingDigests(pm, archive)
    if (installedCerts.isNotEmpty() && archiveCerts.isNotEmpty() && installedCerts != archiveCerts) {
        return "签名证书与当前应用不一致，已拒绝安装。"
    }
    return null
}

// The hosted relay can require a separate download password. Prefer its versioned
// GitHub asset without trying to install the browser-only release page.
private fun AppUpdateInfo.apkDownloadUrls(): List<String> {
    val releases = "https://github.com/zephyr0118/codex-remote-workspace/releases/"
    fun isReleaseApk(url: String) = url.startsWith(releases + "download/") &&
        url.substringBefore('?').substringBefore('#').endsWith(".apk", ignoreCase = true)
    return listOf(downloadUrl, fallbackUrl)
        .filter { it.isNotBlank() && (!it.startsWith(releases) || isReleaseApk(it)) }
        .distinct()
        .sortedBy { if (isReleaseApk(it)) 0 else 1 }
}

private suspend fun downloadAndVerifyApk(
    context: Context,
    info: AppUpdateInfo,
    onProgress: (Float) -> Unit,
): Result<File> = withContext(Dispatchers.IO) {
    runCatching {
        val dir = File(context.cacheDir, "apk_updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val safeVer = info.version.replace(Regex("[^a-zA-Z0-9._-]"), "")
        val target = File(dir, "codex-remote-android-$safeVer.apk")
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val candidates = info.apkDownloadUrls()
        if (candidates.isEmpty()) error("安装包尚未发布，请用浏览器查看发布页。")
        var lastErr: Exception? = null
        var downloaded = false
        for (url in candidates) {
            onProgress(0f)
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "codex-remote-android/${BuildConfig.VERSION_NAME}")
                    .build()
                client.newCall(req).execute().use { res ->
                    if (!res.isSuccessful) error("下载失败（HTTP ${res.code}）")
                    val body = res.body ?: error("空响应体")
                    val total = body.contentLength()
                    var copied = 0L
                    body.byteStream().use { input ->
                        target.outputStream().use { output ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                copied += n
                                if (total > 0) onProgress((copied.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                downloaded = true
                break
            } catch (e: Exception) {
                lastErr = e
            }
        }
        if (!downloaded) throw (lastErr ?: IllegalStateException("下载失败"))
        val err = verifyApkArchive(context, target, info.expectedSha256)
        if (err != null) {
            target.delete()
            error(err)
        }
        target
    }
}

@Composable
internal fun AppUpdateBanner(relayEndpoint: String?) {
    val colors = CodexTheme.colors
    val context = LocalContext.current
    var update by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var dismissed by rememberSaveable { mutableStateOf(false) }
    var showSheet by remember { mutableStateOf(false) }

    LaunchedEffect(relayEndpoint) {
        if (!dismissed) {
            val outcome = checkLatestRelease(context, relayEndpoint, force = false)
            if (outcome is UpdateCheckOutcome.Available) update = outcome.info
        }
    }
    val info = update?.takeIf { !dismissed } ?: return
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = CodexSpacing.pageHorizontal, vertical = 4.dp),
        shape = CodexShapes.card,
        color = colors.accentSoftBg,
        border = BorderStroke(CodexSpacing.hairline, colors.accentPrimary.copy(alpha = 0.25f)),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = CodexSpacing.compact, end = 4.dp, top = 4.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.SystemUpdate, null, Modifier.size(18.dp), tint = colors.accentPrimary)
            TextButton(
                onClick = { showSheet = true },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) {
                Text("发现新版本 ${info.version} · 查看更新", color = colors.textPrimary)
            }
            IconButton(onClick = { dismissed = true }, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Rounded.Close, "关闭更新提示", Modifier.size(20.dp), tint = colors.textSecondary)
            }
        }
    }

    if (showSheet) {
        AppUpdateSheet(info = info, onDismiss = { showSheet = false })
    }
}

internal fun stackUpdateActions(contentWidthDp: Float, fontScale: Float): Boolean =
    contentWidthDp < 324f || fontScale > 1.15f

internal fun updateFailureMessage(error: Throwable): String = when (error) {
    is java.net.SocketTimeoutException -> "下载超时，请重试或切换网络。"
    is java.net.UnknownHostException, is java.net.ConnectException -> "无法连接下载服务，请检查网络后重试。"
    is java.io.IOException -> "未能保存完整安装包，请检查网络和剩余空间后重试。"
    is IllegalStateException -> error.message?.takeIf { it.startsWith("安装包") || it.startsWith("签名证书") ||
        it.startsWith("下载的安装包") || it.startsWith("下载失败（HTTP") }
        ?: "无法完成下载和校验，请稍后重试。"
    else -> "无法完成下载和校验，请稍后重试。"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppUpdateSheet(info: AppUpdateInfo, onDismiss: () -> Unit) {
    val colors = CodexTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloading by remember(info.version) { mutableStateOf(false) }
    var progress by remember(info.version) { mutableStateOf(0f) }
    var statusError by remember(info.version) { mutableStateOf("") }

    val openBrowser: () -> Unit = {
        val browserUrl = info.fallbackUrl.ifBlank { info.downloadUrl }
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(browserUrl)))
        }.onFailure { statusError = "无法打开浏览器，请使用“校验并安装”。" }
    }
    val installUpdate: () -> Unit = {
        if (!downloading) {
            downloading = true
            progress = 0f
            statusError = ""
            scope.launch {
                val res = downloadAndVerifyApk(context, info) { progress = it }
                downloading = false
                res.onSuccess { apkFile ->
                    runCatching {
                        val uri = FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.session-export",
                            apkFile,
                        )
                        val install = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        context.startActivity(install)
                    }.onSuccess { onDismiss() }.onFailure {
                        statusError = "无法打开系统安装器，请检查安装权限或使用浏览器下载。"
                    }
                }.onFailure { statusError = updateFailureMessage(it) }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!downloading) onDismiss() },
        sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { !downloading || it != SheetValue.Hidden },
        ),
        shape = CodexShapes.sheet,
        containerColor = colors.surfaceBase,
        contentColor = colors.textPrimary,
    ) {
        // One scroll owner keeps the retry and install actions reachable in landscape and at 200% text.
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = CodexSpacing.pageHorizontal, vertical = CodexSpacing.small),
            verticalArrangement = Arrangement.spacedBy(CodexSpacing.small),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("更新到 ${info.version}", Modifier.weight(1f).semantics { heading() },
                    style = CodexTypography.screenTitle, color = colors.textPrimary)
                IconButton(onClick = onDismiss, enabled = !downloading, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Rounded.Close, "关闭更新", Modifier.size(20.dp))
                }
            }
            Text("当前版本 v${BuildConfig.VERSION_NAME}", style = CodexTypography.captionMeta,
                color = colors.textSecondary)
            Text(
                remember(info.notes) { updateSummary(info.notes) }.ifBlank { "下载后会自动校验安装包和签名证书。" },
                style = CodexTypography.bodyDefault,
                color = colors.textSecondary,
            )
            if (downloading) {
                if (progress > 0f && progress < 1f) {
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    when {
                        progress >= 1f -> "正在校验安装包和签名…"
                        progress > 0f -> "正在下载… ${(progress * 100).toInt()}%"
                        else -> "正在下载安装包…"
                    },
                    style = CodexTypography.captionMeta, color = colors.textSecondary,
                )
            }
            if (statusError.isNotEmpty()) {
                Text(statusError, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = CodexTypography.bodyDefault, color = colors.diffDelText)
            }
            BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom = CodexSpacing.large)) {
                val install: @Composable (Modifier) -> Unit = { modifier ->
                    Button(onClick = installUpdate, enabled = !downloading,
                        modifier = modifier.heightIn(min = 48.dp)) {
                        Text(if (statusError.isNotEmpty()) "重试校验并安装" else "校验并安装")
                    }
                }
                val browser: @Composable (Modifier) -> Unit = { modifier ->
                    OutlinedButton(onClick = openBrowser, enabled = !downloading,
                        modifier = modifier.heightIn(min = 48.dp)) { Text("浏览器下载") }
                }
                if (stackUpdateActions(maxWidth.value, LocalDensity.current.fontScale)) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                        install(Modifier.fillMaxWidth())
                        browser(Modifier.fillMaxWidth())
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(CodexSpacing.small)) {
                        browser(Modifier.weight(1f))
                        install(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
