package local.codex.remote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Validates a fixed replay range before it can become the UI's accepted watermark. */
final class ReplayWindow {
    private final String epoch;
    private final int eventLimit;
    private final List<JSONObject> events = new ArrayList<>();
    private long cursor;
    private long target = -1;

    ReplayWindow(String epoch, long after, int eventLimit) {
        this.epoch = epoch;
        this.cursor = after;
        this.eventLimit = eventLimit;
    }

    JSONObject request() {
        return target < 0 ? Json.of("after", cursor, "epoch", epoch)
            : Json.of("after", cursor, "epoch", epoch, "through", target);
    }

    boolean append(JSONObject page) {
        if (page == null || !epoch.equals(Json.string(page, "epoch")) || page.optBoolean("fullResyncRequired") ||
            !page.optBoolean("windowAvailable", page.optBoolean("complete"))) throw invalid();
        long latest = page.optLong("latest", -1);
        if (latest < cursor) throw invalid();
        if (target < 0) target = latest;
        else if (page.has("target") && page.optLong("target", -1) != target) throw invalid();
        JSONArray rows = page.optJSONArray("events");
        if (rows == null || rows.length() > eventLimit - events.size()) throw invalid();
        long before = cursor;
        for (int index = 0; index < rows.length(); index++) {
            JSONObject event = rows.optJSONObject(index);
            if (event == null || event.optLong("seq", -1) != cursor + 1 || !current(event)) throw invalid();
            cursor++;
            if (cursor > latest) throw invalid();
            events.add(event);
        }
        if (page.optLong("nextAfter", -1) != cursor || (cursor < target && cursor <= before)) throw invalid();
        if (page.has("hasMore") && page.optBoolean("hasMore") != (cursor < target)) throw invalid();
        return cursor >= target;
    }

    List<JSONObject> finish(List<JSONObject> live) {
        List<JSONObject> merged = new ArrayList<>(events);
        long sequence = cursor;
        List<JSONObject> ordered = new ArrayList<>(live);
        ordered.sort(Comparator.comparingLong(event -> event.optLong("seq", -1)));
        for (JSONObject event : ordered) {
            if (!current(event)) throw invalid();
            long next = event.optLong("seq", -1);
            if (next <= 0) throw invalid();
            if (next <= sequence) continue;
            if (next != sequence + 1) throw invalid();
            merged.add(event);
            sequence = next;
        }
        return merged;
    }

    private boolean current(JSONObject event) {
        String incoming = Json.string(event, "epoch");
        return incoming.isEmpty() || epoch.equals(incoming);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("电脑历史需要重新同步。");
    }
}
