package local.codex.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import local.codex.remote.data.local.PreferencesStore
import local.codex.remote.data.model.PendingRequestKind
import local.codex.remote.data.model.PendingRequestUiState
import local.codex.remote.data.remote.ControlEvent
import local.codex.remote.data.remote.RemoteRepository
import java.util.UUID

private const val approvalsChannel = "codex-approvals"
private const val completionChannel = "codex-completions"
private const val noticeAction = "local.codex.remote.NOTIFICATION_DECISION"
internal const val openAlertAction = "local.codex.remote.OPEN_NOTIFICATION"

internal data class AlertTarget(val profile: String, val epoch: String, val thread: String, val request: String = "")
internal data class ApprovalTicket(val target: AlertTarget, val decision: String, val issuedAt: Long)

internal fun approvalStillValid(
    target: AlertTarget,
    decision: String,
    profile: String,
    epoch: String,
    pending: List<PendingRequestUiState>,
): Boolean = target.profile == profile && target.epoch.isNotBlank() && target.epoch == epoch &&
    decision in setOf("accept", "decline") && pending.any {
        it.id == target.request && it.threadId == target.thread && it.kind != PendingRequestKind.QUESTION && decision in it.availableDecisions
    }

private object ApprovalTickets {
    private val active = linkedMapOf<String, ApprovalTicket>()

    fun create(target: AlertTarget, decision: String): String = UUID.randomUUID().toString().also {
        active[it] = ApprovalTicket(target, decision, android.os.SystemClock.elapsedRealtime())
        while (active.size > 128) active.remove(active.keys.first())
    }

    fun take(key: String): ApprovalTicket? {
        val ticket = active.remove(key) ?: return null
        remove(ticket.target)
        return ticket.takeIf { android.os.SystemClock.elapsedRealtime() - it.issuedAt < 30 * 60_000L }
    }

    fun remove(target: AlertTarget) { active.entries.removeAll { it.value.target == target } }
}

internal object AlertForeground {
    val visible = MutableStateFlow(false)
}

internal class WorkspaceAlerts(
    private val context: Context,
    private val workspace: WorkspaceConnection,
    private val preferences: PreferencesStore,
) {
    private val repository = workspace.repository()
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val pendingNotices = linkedMapOf<AlertTarget, Boolean>()
    private val excerpts = linkedMapOf<Pair<String, String>, String>()
    private var pendingJob: Job? = null
    private var completedJob: Job? = null

    fun start(scope: CoroutineScope) {
        notifications?.createNotificationChannels(listOf(
            NotificationChannel(approvalsChannel, "审批与待回答", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(completionChannel, "任务完成与失败", NotificationManager.IMPORTANCE_DEFAULT),
        ))
        pendingJob = scope.launch {
            val connectionProfile = repository.connection.map { it.profileId }.distinctUntilChanged()
            val syncStatus = repository.synchronization.map { it.copy(sequence = 0) }.distinctUntilChanged()
            combine(repository.pending, syncStatus, connectionProfile, AlertForeground.visible,
                preferences.privateNotifications) { list, sync, profile, visible, hideDetails ->
                val requests = if (visible || !sync.ready || profile.isBlank()) emptyMap()
                else parsePending(list).take(20).associateBy {
                    AlertTarget(profile, sync.epoch, it.threadId, it.id)
                }
                requests to hideDetails
            }.collect { (requests, hideDetails) ->
                pendingNotices.keys.filterNot { it in requests }.forEach(::cancel)
                requests.forEach { (target, request) ->
                    if (pendingNotices[target] != hideDetails) {
                        ApprovalTickets.remove(target)
                        approval(target, request, hideDetails)
                        pendingNotices[target] = hideDetails
                    }
                }
            }
        }
        completedJob = scope.launch {
            repository.events.collect { message ->
                if (message !is ControlEvent || (message.method != "item/completed" && message.method != "turn/completed")) return@collect
                val params = message.params()
                val thread = Json.string(params, "threadId")
                if (thread.isBlank()) return@collect
                if (message.method == "item/completed") {
                    val item = params.optJSONObject("item")
                    if (Json.string(item, "type") == "agentMessage") {
                        val id = Json.string(params, "turnId")
                        excerpts[thread to id] = summary(Json.string(item, "text"))
                        while (excerpts.size > 40) excerpts.remove(excerpts.keys.first())
                    }
                    return@collect
                }
                if (message.method != "turn/completed") return@collect
                val turn = params.optJSONObject("turn")
                val id = Json.string(turn, "id")
                val excerpt = excerpts.remove(thread to id).orEmpty()
                if (AlertForeground.visible.value) return@collect
                val profile = repository.connection.value.profileId
                val epoch = repository.synchronization.value.epoch
                if (profile.isBlank() || message.epoch != epoch) return@collect
                val status = Json.string(turn, "status")
                if (status == "interrupted" || status == "cancelled") return@collect
                val failed = status == "failed"
                val label = if (failed) "Codex 任务失败" else "Codex 任务已完成"
                val failure = summary(Json.string(turn?.optJSONObject("error"), "message"))
                val target = AlertTarget(profile, epoch, thread)
                val details = if (failed) failure else excerpt
                publishNotice("completion/$profile/$thread/$id", notice(
                    completionChannel, target, label, details.ifBlank { label }, preferences.privateNotifications.value,
                ).build())
            }
        }
    }

    private fun notice(channel: String, target: AlertTarget, generic: String, details: String, hideDetails: Boolean): NotificationCompat.Builder {
        val record = workspace.threadRecord(Json.of("id", target.thread), workspace.isArchived(target.thread))
        val title = WorkspaceConnection.threadName(record).ifBlank { "Codex" }
        val public = NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(generic)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        return NotificationCompat.Builder(context, channel)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title).setContentText(details)
            .setStyle(NotificationCompat.BigTextStyle().bigText(details))
            .setContentIntent(openActivity(context, target))
            .setCategory(if (channel == approvalsChannel) NotificationCompat.CATEGORY_EVENT else NotificationCompat.CATEGORY_STATUS)
            .setVisibility(if (hideDetails) NotificationCompat.VISIBILITY_PRIVATE else NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(public)
            .setAutoCancel(true).setOnlyAlertOnce(true)
    }

    private fun approval(target: AlertTarget, request: PendingRequestUiState, hideDetails: Boolean) {
        val question = request.kind == PendingRequestKind.QUESTION
        val headline = if (question) "Codex 有问题等你回答" else "Codex 有新的审批请求"
        val details = summary(if (question) request.questions.firstOrNull()?.question.orEmpty()
            else request.command.ifBlank { request.reason }).ifBlank { headline }
        val builder = notice(approvalsChannel, target, headline, details, hideDetails)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (!question && "remote/pending/respond" in repository.capabilities.value.methods) {
            for ((choice, label) in listOf("accept" to "批准", "decline" to "拒绝")) {
                if (choice !in request.availableDecisions) continue
                val nonce = ApprovalTickets.create(target, choice)
                val intent = Intent(context, NotificationActionReceiver::class.java)
                    .setAction(noticeAction).setData(android.net.Uri.parse("codex-remote-notification://decision/$nonce"))
                    .putExtra("ticket", nonce)
                val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
                builder.addAction(0, label, pending)
            }
        }
        publishNotice(approvalTag(target), builder.build())
    }

    private fun publishNotice(tag: String, notification: Notification) {
        try { notifications?.notify(tag, 0, notification) }
        catch (_: SecurityException) { /* Android can revoke notification permission while paired. */ }
    }

    private fun cancel(target: AlertTarget) {
        pendingNotices.remove(target)
        ApprovalTickets.remove(target)
        notifications?.cancel(approvalTag(target), 0)
    }

    fun stop() {
        pendingJob?.cancel()
        completedJob?.cancel()
        pendingNotices.keys.toList().forEach(::cancel)
        excerpts.clear()
    }
}

private fun summary(value: String): String = value.trim().replace(Regex("[\\r\\n\\t]+"), " ").take(80)
private fun approvalTag(target: AlertTarget): String = "approval/${target.profile}/${target.epoch}/${target.request}"
private fun parsePending(items: List<local.codex.remote.data.remote.JsonSnapshot>) =
    items.mapNotNull { PendingRequestUiState.from(it.toJson()) }

private fun openActivity(context: Context, target: AlertTarget): PendingIntent {
    val path = android.net.Uri.Builder().scheme("codex-remote-notification").authority("open")
        .appendPath(target.profile).appendPath(target.epoch).appendPath(target.thread).appendPath(target.request).build()
    val intent = Intent(context, MainActivity::class.java).setAction(openAlertAction).setData(path)
        .putExtra("profile", target.profile).putExtra("epoch", target.epoch)
        .putExtra("thread", target.thread).putExtra("request", target.request)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != noticeAction) return
        val ticket = ApprovalTickets.take(intent.getStringExtra("ticket").orEmpty()) ?: return
        val repository = WorkspaceConnection.get(context).repository()
        val sync = repository.synchronization.value
        val target = ticket.target
        if (!sync.ready || !approvalStillValid(target, ticket.decision, repository.connection.value.profileId,
                sync.epoch, parsePending(repository.pending.value))) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val pending = goAsync()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        scope.launch {
            try {
                repository.call("remote/pending/respond", Json.of("requestId", target.request, "decision", ticket.decision))
                manager?.cancel(approvalTag(target), 0)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                val notice: Notification = NotificationCompat.Builder(context, approvalsChannel)
                    .setSmallIcon(android.R.drawable.stat_notify_error).setContentTitle("请在原会话核对审批")
                    .setContentText("未收到电脑确认。").setContentIntent(openActivity(context, target))
                    .setOnlyAlertOnce(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setAutoCancel(true).build()
                manager?.notify(approvalTag(target), 0, notice)
            } finally { pending.finish() }
        }
    }
}
