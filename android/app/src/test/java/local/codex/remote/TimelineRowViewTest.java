package local.codex.remote;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class TimelineRowViewTest {
    @Test public void newMessageEndsOnlyEarlierVisualStreamsAndAllowsLateText() {
        Timeline t = new Timeline();
        t.accept("turn/started", Json.of("turn", Json.of("id", "live")));
        t.acceptDelta("item/agentMessage/delta", "live", "first", "正在", 0);
        var first = t.view().rows().get(0);
        assertFalse(first.settled());
        t.acceptDelta("item/commandExecution/outputDelta", "live", "tool", "ok", 0);
        assertFalse(t.view().rows().get(0).settled());
        t.sent("steer", "live", "补充", List.of(), false, "first");
        assertTrue(t.view().rows().get(0).settled());
        assertTrue(t.acceptDelta("item/agentMessage/delta", "live", "first", "检查", 0));
        t.acceptDelta("item/agentMessage/delta", "live", "second", "继续", 0);
        assertEquals("正在检查", t.view().rows().get(0).text());
        assertTrue(t.view().rows().get(0).settled());
        assertFalse(t.view().rows().get(3).settled());
        assertFalse(first.settled());
        t.accept("item/completed", Json.of("turnId", "live", "item",
            Json.of("type", "agentMessage", "id", "first", "text", "正在检查结果")));
        assertEquals("正在检查结果", t.view().rows().get(0).text());
        assertFalse(t.view().rows().get(3).settled());
    }

    @Test public void historyWithoutCompletionCannotRestorePreviousSpinner() {
        Timeline t = new Timeline();
        var first = Json.of("turnId", "live", "item", Json.of("type", "agentMessage", "id", "a", "text", "一"));
        var next = Json.of("turnId", "live", "item", Json.of("type", "agentMessage", "id", "b", "text", "二"));
        t.mergeLiveTail(List.of(next, first), t.revision());
        assertTrue(t.view().rows().get(0).settled());
        assertFalse(t.view().rows().get(1).settled());
        t.mergeLiveTail(List.of(first), t.revision());
        assertTrue(t.view().rows().get(0).settled());
    }

    @Test public void partialHistoryCannotMoveALocalPromptOrSteerBelowItsReply() {
        Timeline timeline = new Timeline();
        var previous = Json.of("turnId", "previous", "item", Json.of("id", "old", "type", "agentMessage", "text", "上一轮"));
        timeline.mergeEntries(List.of(previous), "", timeline.revision());
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")));
        timeline.sent("prompt", "live", "我的问题", List.of(), true, "");
        var first = Json.of("turnId", "live", "item", Json.of("id", "p1", "type", "agentMessage", "text", "第一步"));
        timeline.mergeEntries(List.of(first, previous), "", timeline.revision());
        assertEquals(List.of("old", "prompt", "p1"), timeline.view().rows().stream().map(Timeline.RenderRow::id).toList());
        timeline.sent("steer", "live", "补充要求", List.of(), false, "p1");
        timeline.acceptDelta("item/agentMessage/delta", "live", "p2", "继续", 0);
        var second = Json.of("turnId", "live", "item", Json.of("id", "p2", "type", "agentMessage", "text", "继续"));
        timeline.mergeLiveTail(List.of(second, first), timeline.revision());
        assertEquals(List.of("old", "prompt", "p1", "steer", "p2"),
            timeline.view().rows().stream().map(Timeline.RenderRow::id).toList());
    }

    @Test public void newOutputCannotJumpBeforeAnUnindexedPreviousTurn() {
        Timeline timeline = new Timeline();
        timeline.sent("old", "previous", "旧问题", List.of(), true, "");
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")));
        timeline.sent("new", "live", "新问题", List.of(), true, "");
        timeline.mergeEntries(List.of(Json.of("turnId", "live", "item",
            Json.of("id", "reply", "type", "agentMessage", "text", "正在执行"))), "", timeline.revision());
        assertEquals(List.of("old", "new", "reply"), timeline.view().rows().stream().map(Timeline.RenderRow::id).toList());
    }

    @Test public void blankUserEchoKeepsTheAcknowledgedBodyInBothArrivalOrders() {
        for (boolean receiptFirst : List.of(true, false)) {
            Timeline timeline = new Timeline();
            var echo = Json.of("turnId", "t", "item", Json.of("type", "userMessage", "id", "desktop", "clientId", "local"));
            if (receiptFirst) timeline.sent("local", "t", "发送的原文", List.of(), true, "");
            timeline.accept("item/started", echo);
            if (!receiptFirst) timeline.sent("local", "t", "发送的原文", List.of(), true, "");
            assertEquals("发送的原文", timeline.renderedItem("local").bodyText());
            timeline.mergeLiveTail(List.of(echo), timeline.revision());
            assertEquals("发送的原文", timeline.renderedItem("local").bodyText());
            assertEquals(1, timeline.view().rows().size());
        }
    }

    @Test public void sendReceiptOrdersThePromptBeforeAnEarlyReplyWithoutMovingEarlierSteeringContext() {
        Timeline timeline = new Timeline();
        timeline.sent("older", "之前的会话");
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")));
        timeline.acceptDelta("item/agentMessage/delta", "live", "early", "早到的回复", 0);
        timeline.sent("prompt", "live", "新一轮的提问", List.of(), true, "");
        String anchor = timeline.lastChatItemInTurn("live");
        timeline.acceptDelta("item/agentMessage/delta", "live", "next", "跟进的回复", 0);
        timeline.sent("steer", "live", "补充说明", List.of(), false, anchor);
        assertEquals(List.of("older", "prompt", "early", "steer", "next"),
            timeline.view().rows().stream().map(Timeline.RenderRow::id).toList());
    }

    @Test public void lateDesktopPromptMovesBeforeItsOwnReply() {
        Timeline timeline = new Timeline();
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")));
        timeline.acceptDelta("item/agentMessage/delta", "live", "reply", "已开始", 0);
        timeline.accept("item/completed", Json.of("turnId", "live", "item", Json.of("id", "prompt", "type", "userMessage")));
        assertEquals(List.of("prompt", "reply"), timeline.view().rows().stream().map(Timeline.RenderRow::id).toList());
    }

    @Test public void currentThreadStatusDoesNotOverrideANewerTurnEvent() {
        Timeline timeline = new Timeline();
        long before = timeline.revision();
        timeline.accept("turn/started", Json.of("turn", Json.of("id", "live")));
        assertFalse(timeline.confirmThreadStatus("idle", before));
        assertEquals("live", timeline.view().activeTurn());
        assertTrue(timeline.confirmThreadStatus("idle", timeline.revision()));
        assertEquals("", timeline.view().activeTurn());
    }

    @Test public void liveTailRecoversMissingProcessTextWithoutMovingCachedMessages() {
        Timeline timeline = new Timeline();
        timeline.sent("cached", "以前的提问");
        timeline.acceptDelta("item/agentMessage/delta", "live", "progress", "先", 0);
        assertTrue(timeline.mergeLiveTail(List.of(Json.of("turnId", "live", "item", Json.of(
            "id", "progress", "type", "agentMessage", "phase", "commentary", "text", "先检查工作区"))), timeline.revision()));
        assertEquals(List.of("cached", "progress"), timeline.view().rows().stream().map(Timeline.RenderRow::id).toList());
        assertEquals("先检查工作区", timeline.renderedItem("progress").text());
        assertEquals("commentary", timeline.renderedItem("progress").phase());
    }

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
