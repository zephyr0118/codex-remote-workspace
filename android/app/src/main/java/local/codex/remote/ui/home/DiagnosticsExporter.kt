package local.codex.remote.ui.home

import android.content.Context
import android.content.Intent
import android.os.Build
import local.codex.remote.BuildConfig
import local.codex.remote.data.model.HomeUiState
import java.time.Instant

private val secretPatterns = listOf(
    Regex("""(?i)(bearer\s+)[A-Za-z0-9._\-+/=]{12,}"""),
    Regex("""(?i)("(?:token|key|secret|password|authorization|sealed)"\s*:\s*")[^"]+(")"""),
    Regex("""\b[A-Za-z0-9+/]{43}=\b"""),
    Regex("""\b[0-9a-fA-F]{40,}\b"""),
)

internal fun sanitizeDiagnostics(raw: String): String {
    var out = raw
    out = secretPatterns[0].replace(out, "$1[REDACTED]")
    out = secretPatterns[1].replace(out, "$1[REDACTED]$2")
    out = secretPatterns[2].replace(out, "[REDACTED_KEY]")
    out = secretPatterns[3].replace(out, "[REDACTED_HEX]")
    return out
}

internal fun buildSanitizedDiagnosticsReport(state: HomeUiState): String {
    val endpointHost = state.connection.endpoint?.let { raw ->
        runCatching { java.net.URI(raw).host }.getOrNull() ?: "configured"
    } ?: "unpaired"
    val transitions = state.connection.transitions.takeLast(8).joinToString("\n") {
        "  - ${Instant.ofEpochMilli(it.timeMs)} | ${it.state.name} | fallback=${it.fallback}"
    }.ifBlank { "  (none)" }
    val raw = buildString {
        appendLine("=== Codex Remote Workspace 脱敏诊断报告 ===")
        appendLine("Time: ${Instant.now()}")
        appendLine("App: v${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE})")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
        appendLine("Connection: ${state.connection.state.name} | LAN=${state.connection.lanMode} | RTT=${state.connection.rttMs ?: -1}ms")
        appendLine("RelayHost: $endpointHost")
        appendLine("SyncReady: ${state.synchronization.ready} | Seq=${state.synchronization.sequence}")
        appendLine("MethodsCount: ${state.methods.size} | ActiveThreads=${state.threads.size} | Pending=${state.pending.size}")
        if (state.warning.isNotBlank()) appendLine("Warning: ${state.warning}")
        if (state.actionError.isNotBlank()) appendLine("LastError: ${state.actionError}")
        appendLine("RecentTransitions:")
        appendLine(transitions)
    }
    return sanitizeDiagnostics(raw)
}

internal fun shareDiagnosticsReport(context: Context, state: HomeUiState) {
    val report = buildSanitizedDiagnosticsReport(state)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Codex Remote 脱敏诊断报告 v${BuildConfig.VERSION_NAME}")
        putExtra(Intent.EXTRA_TEXT, report)
    }
    runCatching {
        context.startActivity(Intent.createChooser(intent, "分享脱敏诊断报告"))
    }
}
