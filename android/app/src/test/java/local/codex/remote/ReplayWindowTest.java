package local.codex.remote;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ReplayWindowTest {
    @Test public void capturesTargetAndDeduplicatesBufferedEvents() {
        var window = new ReplayWindow("epoch", 0, 500);
        assertFalse(window.append(page(3, 2, event(1), event(2))));
        assertEquals(3, window.request().optLong("through"));
        assertTrue(window.append(page(5, 3, event(3))));
        assertEquals(List.of(event(1).toString(), event(2).toString(), event(3).toString(), event(4).toString(), event(5).toString()),
            window.finish(List.of(event(5), event(2), event(4))).stream().map(JSONObject::toString).toList());
    }

    @Test public void replayBudgetCannotMarkPartialWindowComplete() {
        var window = new ReplayWindow("epoch", 0, 500);
        var rows = new JSONArray();
        for (int seq = 1; seq <= 500; seq++) rows.put(event(seq));
        assertFalse(window.append(Json.of("epoch", "epoch", "complete", true, "latest", 501, "nextAfter", 500, "events", rows)));
        assertThrows(IllegalArgumentException.class, () -> window.append(page(501, 501, event(501))));
    }

    @Test public void rejectsGapStalledPageAndWrongEpoch() {
        assertThrows(IllegalArgumentException.class, () -> new ReplayWindow("epoch", 0, 500).append(page(3, 3, event(1), event(3))));
        assertThrows(IllegalArgumentException.class, () -> new ReplayWindow("epoch", 0, 500).append(page(3, 0)));
        assertThrows(IllegalArgumentException.class, () -> new ReplayWindow("other", 0, 500).append(page(1, 1, event(1))));
        assertThrows(IllegalArgumentException.class, () -> new ReplayWindow("epoch", 1, 0).finish(List.of(event(3))));
    }

    private static JSONObject event(long sequence) { return Json.of("epoch", "epoch", "seq", sequence, "type", "event"); }
    private static JSONObject page(long latest, long cursor, JSONObject... events) {
        return Json.of("epoch", "epoch", "complete", true, "latest", latest, "nextAfter", cursor, "events", new JSONArray(List.of(events)));
    }
}
