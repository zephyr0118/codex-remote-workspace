package local.codex.remote;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/** The current bridge epoch's activity, independent of stored directory metadata. */
final class LiveThreadStatuses {
    private record Activity(String status, String turnId, boolean turnEnded) {}

    private final int capacity;
    private final Map<String, Activity> activities = new LinkedHashMap<>();

    LiveThreadStatuses(int capacity) {
        this.capacity = capacity;
    }

    boolean accept(String method, String threadId, JSONObject params) {
        if (threadId.isEmpty()) return false;
        Activity previous = activities.get(threadId);
        String previousTurn = previous == null ? "" : previous.turnId();
        String turn = Json.string(params, "turnId");
        boolean ended = previous != null && previous.turnEnded();
        String status;
        switch (method) {
            case "turn/started", "turn/completed" -> {
                JSONObject nativeTurn = params.optJSONObject("turn");
                turn = Json.first(Json.string(nativeTurn, "id"), turn);
                boolean started = method.equals("turn/started");
                if (!started && previous != null && Timeline.isRunningStatus(previous.status()) &&
                    !turn.isEmpty() && !previousTurn.isEmpty() && !turn.equals(previousTurn)) return false;
                status = started ? "inProgress" : Json.first(Json.string(nativeTurn, "status"), "completed");
                ended = !started;
            }
            case "thread/status/changed" -> {
                status = Json.string(params.optJSONObject("status"), "type");
                turn = previousTurn;
            }
            case "thread/closed", "thread/archived", "thread/deleted" -> {
                status = "idle";
                turn = previousTurn;
                ended = true;
            }
            case "item/started", "item/agentMessage/delta", "item/reasoning/summaryTextDelta",
                 "item/commandExecution/outputDelta", "item/fileChange/outputDelta", "item/plan/delta",
                 "item/mcpToolCall/progress", "item/commandExecution/requestApproval",
                 "item/fileChange/requestApproval", "item/permissions/requestApproval",
                 "item/tool/requestUserInput", "tool/requestUserInput" -> {
                if (turn.isEmpty()) return false;
                if (previous != null && turn.equals(previousTurn) &&
                    (ended || Timeline.isRunningStatus(previous.status()))) return false;
                status = "inProgress";
                ended = false;
            }
            default -> { return false; }
        }
        if (status.isEmpty()) return false;
        Activity next = new Activity(status, Json.first(turn, previousTurn), ended);
        if (next.equals(previous)) return false;
        activities.remove(threadId);
        activities.put(threadId, next);
        if (activities.size() > capacity) {
            String oldest = activities.entrySet().stream()
                .filter(entry -> !Timeline.isRunningStatus(entry.getValue().status()))
                .map(Map.Entry::getKey).findFirst().orElseGet(() -> activities.keySet().iterator().next());
            activities.remove(oldest);
        }
        return previous == null || !previous.status().equals(status);
    }

    String get(String threadId) {
        Activity activity = activities.get(threadId);
        return activity == null ? "" : activity.status();
    }

    boolean hasRunning() {
        return activities.values().stream().anyMatch(activity -> Timeline.isRunningStatus(activity.status()));
    }

    Map<String, String> snapshot() {
        Map<String, String> statuses = new LinkedHashMap<>();
        activities.forEach((id, activity) -> statuses.put(id, activity.status()));
        return statuses;
    }

    void clear() {
        activities.clear();
    }
}
