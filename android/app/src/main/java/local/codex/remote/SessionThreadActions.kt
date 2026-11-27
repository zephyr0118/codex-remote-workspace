package local.codex.remote

import org.json.JSONObject

internal data class ThreadDestination(val id: String, val name: String)

/** Operations that organize an existing desktop chat. The wire shapes match the desktop bridge. */
internal class SessionThreadActions(
    private val workspace: WorkspaceConnection,
    private val thread: JSONObject,
) {
    val threadId: String = Json.string(thread, "id")
    val pinned: Boolean get() = workspace.isPinned(threadId)
    val archived: Boolean get() = workspace.isArchived(threadId)

    fun projects(): List<ThreadDestination> = destinations(workspace.projectChoices())
    fun sections(): List<ThreadDestination> = destinations(workspace.sectionChoices())

    suspend fun rename(name: String) {
        call("thread/name/set", "name", name)
    }

    suspend fun pin(pinned: Boolean) {
        call("remote/thread/pin", "pinned", pinned)
    }

    suspend fun archive(archived: Boolean) {
        val response = call(if (archived) "thread/archive" else "thread/unarchive")
        workspace.archiveChanged(response.optJSONObject("thread") ?: thread, archived)
    }

    suspend fun fork(beforeTurn: String? = null): JSONObject {
        val response = if (beforeTurn.isNullOrEmpty()) call("thread/fork") else call("thread/fork", "lastTurnId", beforeTurn)
        return requireNotNull(response.optJSONObject("thread")) { "电脑未返回新会话。" }
    }

    suspend fun revert(beforeTurnId: String) {
        call("thread/revert", "beforeTurnId", beforeTurnId)
    }

    suspend fun moveToProject(id: String?) {
        call("thread/metadata/update", "projectId", id)
    }

    suspend fun moveToSection(id: String?) {
        call("thread/section/move", "sectionId", id)
    }

    suspend fun objective(): String {
        val response = call("thread/goal/get")
        return Json.first(Json.string(response.optJSONObject("goal"), "objective"), Json.string(response, "objective"))
    }

    suspend fun saveObjective(objective: String) {
        if (objective.isEmpty()) call("thread/goal/clear")
        else call("thread/goal/set", "objective", objective)
    }

    suspend fun review(kind: String, reference: String) {
        val target = when (kind) {
            "baseBranch" -> Json.of("type", kind, "branch", reference)
            "commit" -> Json.of("type", kind, "sha", reference)
            else -> Json.of("type", "uncommittedChanges")
        }
        call("review/start", "target", target, "delivery", "inline")
    }

    suspend fun compact() {
        call("thread/compact/start")
    }

    private suspend fun call(method: String, vararg fields: Any?): JSONObject {
        return workspace.repository().call(method, Json.of("threadId", threadId, *fields))
    }

    private fun destinations(data: List<JSONObject>): List<ThreadDestination> = data.mapNotNull {
        val id = Json.string(it, "id").ifBlank { return@mapNotNull null }
        ThreadDestination(id, Json.first(Json.string(it, "name"), "未命名"))
    }
}
