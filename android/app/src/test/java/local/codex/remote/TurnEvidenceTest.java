package local.codex.remote;

import java.util.Random;
import org.junit.Test;
import static org.junit.Assert.*;

public class TurnEvidenceTest {
    @Test public void malformedCompletionCannotCommitAnOutcome() {
        Timeline tl = new Timeline();
        tl.accept("turn/started", Json.of("turn", Json.of("id","alpha")));
        tl.accept("turn/completed", Json.of("turn", Json.of("id","alpha")));
        assertFalse(Timeline.terminal(tl.view().latestStatus()));
        tl.accept("turn/completed", Json.of("turn", Json.of("id","other","status","interrupted")));
        assertEquals("alpha",tl.activeTurn());
        tl.accept("turn/completed", Json.of("turn", Json.of("id","alpha","status","interrupted")));
        assertEquals("interrupted",tl.view().latestStatus());
    }

    @Test public void replayInterruptedSnapshotsAndLateOutput() {
        Random random = new Random(370);
        for (int i=0; i<2000; i++) {
            Timeline tl = new Timeline();
            String id = "turn-" + i;
            var running = Json.of("id", id, "status", "inProgress");
            var ambiguous = Json.of("id", id, "status", random.nextBoolean() ? "interrupted" : "cancelled");
            tl.accept("turn/started", Json.of("turn", running));
            long old = tl.revision();
            tl.syncLatestTurn(ambiguous, old);
            assertEquals("unverified",tl.view().latestStatus());
            tl.acceptDelta("item/agentMessage/delta",id,"answer","CONTINUING",0);
            assertEquals(id, tl.activeTurn());
            tl.syncLatestTurn(ambiguous, old);
            assertEquals(id, tl.activeTurn());
            var item = Json.of("id","answer","type","agentMessage","text","FINAL-370");
            String outcome = i % 3 == 0 ? "interrupted" : i % 3 == 1 ? "completed" : "failed";
            tl.accept("turn/completed", Json.of("turn",Json.of("id",id,"status",outcome)));
            for (int j=0; j<8; j++) {
                tl.syncLatestTurn(random.nextBoolean() ? ambiguous : running, tl.revision());
                tl.accept("item/completed",Json.of("item",item,"turnId",id));
            }
            assertEquals(outcome,tl.view().latestStatus());
            assertEquals("",tl.activeTurn());
            assertEquals(1,tl.view().rows().size());
            assertEquals("FINAL-370",tl.view().rows().get(0).bodyText());
        }
    }
}
