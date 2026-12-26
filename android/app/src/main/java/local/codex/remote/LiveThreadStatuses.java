package local.codex.remote;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/** The current bridge epoch's activity, independent of stored directory metadata. */
final class LiveThreadStatuses {
    private record Activity(String status, String turnId, boolean turnEnded, ThreadAttention attention) {}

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
        ThreadAttention attention = ThreadAttention.NONE;
        switch (method) {
            case "turn/started", "turn/completed" -> {
                JSONObject nativeTurn = params.optJSONObject("turn");
                turn = Json.first(Json.string(nativeTurn, "id"), turn);
                boolean started = method.equals("turn/started");
                if (!started && previous != null && Timeline.isRunningStatus(previous.status()) &&
                    !turn.isEmpty() && !previousTurn.isEmpty() && !turn.equals(previousTurn)) return false;
                if (ended && !turn.isEmpty() && turn.equals(previousTurn)) return false;
                status = started ? "inProgress" : Json.string(nativeTurn, "status");
                if (!started && (turn.isEmpty() || !Timeline.terminal(status))) return false;
                ended = !started;
            }
            case "thread/status/changed" -> {
                status = Json.string(params.optJSONObject("status"), "type");
                attention = ThreadAttention.from(params.optJSONObject("status"));
                turn = previousTurn;
            }
            case "thread/closed" -> {
                // The subscription ended. A desktop writer can still publish this turn.
                if (ended) return false;
                status = "unverified";
                turn = previousTurn;
            }
            case "thread/archived", "thread/deleted" -> {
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
                if (previous != null && previousTurn.isEmpty()) attention = previous.attention();
                status = "inProgress";
                ended = false;
            }
            default -> { return false; }
        }
        if (status.isEmpty()) return false;
        Activity next = new Activity(status, Json.first(turn, previousTurn), ended, attention);
        if (next.equals(previous)) return false;
        activities.remove(threadId);
        activities.put(threadId, next);
        if (activities.size() > capacity) {
            String oldest = activities.entrySet().stream()
                .filter(entry -> !Timeline.isRunningStatus(entry.getValue().status()))
                .map(Map.Entry::getKey).findFirst().orElseGet(() -> activities.keySet().iterator().next());
            activities.remove(oldest);
        }
        return previous == null || !previous.status().equals(status) || previous.attention() != attention;
    }

    // A decision can arrive before the next thread/status/changed event.
    // Do not leave a resolved request visible as a status-only hint.
    void resolved(String threadId, String turnId, boolean question) {
        Activity old = activities.get(threadId);
        if (old == null || old.attention() == ThreadAttention.NONE ||
            (!turnId.isEmpty() && !old.turnId().isEmpty() && !turnId.equals(old.turnId()))) return;
        ThreadAttention remaining = question ? ThreadAttention.APPROVAL : ThreadAttention.QUESTION;
        if (old.attention() != remaining) {
            activities.put(threadId, new Activity(old.status(), old.turnId(), old.turnEnded(),
                old.attention() == ThreadAttention.BOTH ? remaining : ThreadAttention.NONE));
        }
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

    Map<String, ThreadAttention> attentionSnapshot() {
        Map<String, ThreadAttention> result = new LinkedHashMap<>();
        activities.forEach((id, activity) -> {
            if (activity.attention() != ThreadAttention.NONE) result.put(id, activity.attention());
        });
        return result;
    }

    void clear() {
        activities.clear();
    }
}
