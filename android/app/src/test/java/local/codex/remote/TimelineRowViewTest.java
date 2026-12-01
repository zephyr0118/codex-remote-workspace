package local.codex.remote;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class TimelineRowViewTest {
    @Test public void latestTurnRestoresTheSteeringTargetForRunningStatusVariants() {
        Timeline timeline = new Timeline();
        for (String status : List.of("active", "inProgress", "in_progress", "running")) {
            timeline.syncLatestTurn(Json.of("id", "current-turn", "status", status), timeline.revision());
            assertEquals("current-turn", timeline.view().activeTurn());
        }
        timeline.syncLatestTurn(Json.of("id", "current-turn", "status", "completed"), timeline.revision());
        assertEquals("", timeline.view().activeTurn());
    }

    @Test public void streamingChangesKeepFiveThousandStableRowsAndNeverMutateAnOlderView() {
        Timeline timeline = new Timeline();
        for (int i = 0; i < 5_000; i++) timeline.sent("user-" + i, "消息 " + i);
        timeline.acceptDelta("item/agentMessage/delta", "live-turn", "live", "首字", 0);
        List<Timeline.RenderRow> first = timeline.view().rows();
        assertSame(first, timeline.view().rows());
        timeline.acceptDelta("item/agentMessage/delta", "live-turn", "live", "继续", 0);
        List<Timeline.RenderRow> next = timeline.view().rows();
        assertEquals(5_001, next.size());
        assertSame(first.get(0), next.get(0));
        assertSame(first.get(4_999), next.get(4_999));
        assertEquals("首字", first.get(5_000).text());
        assertEquals("首字继续", next.get(5_000).text());
    }

    @Test public void reasoningBecomesVisibleAtItsOriginalIndexWhenAContributionArrives() {
        Timeline timeline = new Timeline();
        timeline.accept("item/started", Json.of("turnId", "turn",
            "item", Json.of("id", "thought", "type", "reasoning")));
        timeline.sent("user", "问题");
        assertEquals(1, timeline.view().rows().size());
        assertTrue(timeline.acceptDelta("item/reasoning/summaryTextDelta", "turn", "thought", "摘要", 0));
        assertEquals(List.of("thought", "user"), timeline.view().rows().stream().map(Timeline.RenderRow::id).toList());
    }
}
