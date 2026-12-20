package local.codex.remote;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LiveThreadStatusesTest {
    @Test public void activeFlagsPublishEvenWhenThreadRemainsActive() {
        var states = new LiveThreadStatuses(8);
        var flags = new org.json.JSONArray().put("waitingOnApproval");
        var event = Json.of("status", Json.of("type", "active", "activeFlags", flags));
        assertTrue(states.accept("thread/status/changed", "s", event));
        assertEquals(ThreadAttention.APPROVAL, states.attentionSnapshot().get("s"));
        flags.put("waitingOnUserInput");
        assertTrue(states.accept("thread/status/changed", "s", event));
        assertEquals(ThreadAttention.BOTH, states.attentionSnapshot().get("s"));
        assertFalse(states.accept("thread/status/changed", "s", event));
        states.resolved("s", "", true);
        assertEquals(ThreadAttention.APPROVAL, states.attentionSnapshot().get("s"));
        assertTrue(states.accept("thread/status/changed", "s", Json.of("status", Json.of("type", "active"))));
        assertTrue(states.attentionSnapshot().isEmpty());
        assertTrue(states.hasRunning());
        assertTrue(states.accept("thread/status/changed", "s", event));
        assertTrue(states.accept("turn/completed", "s", Json.of()));
        assertTrue(states.attentionSnapshot().isEmpty());
        assertFalse(states.hasRunning());
    }

    @Test public void openingThePhoneMidTurnDetectsDesktopActivityAndClearsOnCompletion() {
        LiveThreadStatuses states = new LiveThreadStatuses(800);
        var originalActivity = Json.of("turnId", "original-turn", "itemId", "command-1", "delta", "running");
        assertTrue(states.accept("item/commandExecution/outputDelta", "desktop-chat", originalActivity));
        assertTrue(states.hasRunning());
        assertEquals(Map.of("desktop-chat", "inProgress"), states.snapshot());
        assertFalse(states.accept("item/commandExecution/outputDelta", "desktop-chat", originalActivity));

        var previousTurn = Json.of("turn", Json.of("id", "previous-turn", "status", "completed"));
        assertFalse(states.accept("turn/completed", "desktop-chat", previousTurn));
        assertTrue(states.hasRunning());

        var currentTurn = Json.of("turn", Json.of("id", "original-turn", "status", "completed"));
        assertTrue(states.accept("turn/completed", "desktop-chat", currentTurn));
        assertFalse(states.hasRunning());
        assertFalse(states.accept("item/commandExecution/outputDelta", "desktop-chat", originalActivity));
        assertEquals(Map.of("desktop-chat", "completed"), states.snapshot());

        states.clear();
        assertTrue(states.snapshot().isEmpty());
    }
}
