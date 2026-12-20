package local.codex.remote;

import org.json.JSONArray;
import org.json.JSONObject;

/** Status hints only. A mobile decision always requires a separate server request. */
public enum ThreadAttention {
    NONE, APPROVAL, QUESTION, BOTH;

    public static ThreadAttention from(JSONObject status) {
        if (!Timeline.isRunningStatus(Json.string(status, "type"))) return NONE;
        JSONArray flags = status.optJSONArray("activeFlags");
        if (flags == null) return NONE;
        boolean approval = false, input = false;
        for (int i = 0; i < flags.length(); i++) {
            switch (flags.optString(i)) {
                case "waitingOnApproval" -> approval = true;
                case "waitingOnUserInput" -> input = true;
            }
        }
        return approval ? (input ? BOTH : APPROVAL) : (input ? QUESTION : NONE);
    }

    JSONObject status(String type) {
        if (this == NONE) return Json.of("type", type);
        JSONArray flags = new JSONArray();
        if (this != QUESTION) flags.put("waitingOnApproval");
        if (this != APPROVAL) flags.put("waitingOnUserInput");
        return Json.of("type", type, "activeFlags", flags);
    }
}
