package local.codex.remote

import android.os.Build
import android.os.Bundle
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import local.codex.remote.data.local.PreferencesStore

class MainActivity : ComponentActivity() {
    private lateinit var workspace: WorkspaceConnection
    private lateinit var dashboard: DashboardHost

    @OptIn(ExperimentalFoundationApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Use each window's native selection toolbar until the Compose context menu works in dialogs.
        ComposeFoundationFlags.isNewContextMenuEnabled = false
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        workspace = WorkspaceConnection.get(this)
        dashboard = DashboardHost(this, workspace, savedInstanceState)
        setContent { dashboard.Content() }
        lifecycleScope.launch(Dispatchers.IO) { TemporaryFiles.cleanAtStartup(cacheDir) }
        if (savedInstanceState == null) {
            dashboard.openAlert(intent)
            dashboard.handleSharedIntent(intent)
        }
        val preferences = PreferencesStore.get(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(preferences.backgroundConnection, workspace.repository().connection) { enabled, connection ->
                    enabled && connection.endpoint != null
                }
                    .distinctUntilChanged()
                    .collect { needed ->
                        if (needed) {
                            try {
                                ContextCompat.startForegroundService(this@MainActivity,
                                    Intent(this@MainActivity, BackgroundConnectionService::class.java))
                            } catch (_: IllegalStateException) {
                                // Android can suppress a start if the app stops being visible between dispatch and launch.
                            }
                        }
                    }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dashboard.openAlert(intent)
        dashboard.handleSharedIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        AlertForeground.visible.value = true
        workspace.setForeground(true)
    }

    override fun onResume() {
        super.onResume()
        workspace.resume()
    }

    override fun onStop() {
        AlertForeground.visible.value = false
        workspace.setForeground(false)
        dashboard.flush()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        dashboard.save(outState)
        super.onSaveInstanceState(outState)
    }
}
