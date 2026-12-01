package local.codex.remote.ui.home

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.codex.remote.BuildConfig
import local.codex.remote.ui.theme.CodexShapes
import local.codex.remote.ui.theme.CodexSpacing
import local.codex.remote.ui.theme.CodexTheme
import local.codex.remote.ui.theme.CodexTypography
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal data class AppUpdateInfo(val version: String, val downloadUrl: String)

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

private suspend fun fetchLatestRelease(): AppUpdateInfo? = withContext(Dispatchers.IO) {
    runCatching {
        val client = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder()
            .url("https://api.github.com/repos/zephyr0118/codex-remote-workspace/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "codex-remote-android/${BuildConfig.VERSION_NAME}")
            .build()
        client.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return@runCatching null
            val body = res.body?.string().orEmpty()
            val json = JSONObject(body)
            val tag = json.optString("tag_name")
            if (!isNewerVersion(tag, BuildConfig.VERSION_NAME)) return@runCatching null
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
            if (url.isBlank()) null else AppUpdateInfo(tag, url)
        }
    }.getOrNull()
}

@Composable
internal fun AppUpdateBanner() {
    val colors = CodexTheme.colors
    val context = LocalContext.current
    var update by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var dismissed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!dismissed) update = fetchLatestRelease()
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
            Text(
                "发现新版本 ${info.version}",
                Modifier.weight(1f),
                style = CodexTypography.captionMeta,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                }
            }) { Text("下载") }
            IconButton(onClick = { dismissed = true }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Rounded.Close, "忽略", Modifier.size(16.dp), tint = colors.textSecondary)
            }
        }
    }
}
