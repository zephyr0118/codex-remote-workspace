package local.codex.remote

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import local.codex.remote.data.local.PreferencesStore

class BackgroundConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    private var alerts: WorkspaceAlerts? = null

    override fun onCreate() {
        super.onCreate()
        // A queued foreground start must be acknowledged even if preferences changed before delivery.
        val notifications = getSystemService(NotificationManager::class.java)
        notifications?.createNotificationChannel(NotificationChannel(CHANNEL, "桌面连接", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopPending = PendingIntent.getService(this, 1,
            Intent(this, BackgroundConnectionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notice = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("远程工作台保持连接")
            .setContentText("后台连接已开启。网络恢复后会同步状态。")
            .setContentIntent(open)
            .addAction(0, "停止连接", stopPending)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING else 0
        ServiceCompat.startForeground(this, NOTIFICATION, notice, type)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val preferences = PreferencesStore.get(this)
        if (intent?.action == ACTION_STOP) preferences.setBackgroundConnection(false)
        if (!preferences.backgroundConnection.value) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val workspace = WorkspaceConnection.get(this)
        if (alerts == null) alerts = WorkspaceAlerts(this, workspace, preferences).also { it.start(scope) }
        watch?.cancel()
        watch = scope.launch {
            combine(preferences.backgroundConnection, workspace.repository().connection) { enabled, state ->
                enabled && state.endpoint != null
            }.collect { needed ->
                if (!needed) stopSelf(startId)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        alerts?.stop()
        scope.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "codex-desktop-connection"
        const val NOTIFICATION = 83
        const val ACTION_STOP = "local.codex.remote.STOP_BACKGROUND_CONNECTION"
    }
}
