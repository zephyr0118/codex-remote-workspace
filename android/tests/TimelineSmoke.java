package local.codex.remote;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

public final class TimelineSmoke {
    public static void main(String[] args) {
        pageOrdering();
        reconnectGap();
        concurrentSnapshot();
        liveProcess();
        cacheRoundTrip();
        targetedUpdatesAndRevert();
        System.out.println("Timeline smoke tests passed");
    }

    private static void pageOrdering() {
        Timeline timeline = new Timeline();
        String before = "";
        for (int page = 0; page < 16; page++) {
            List<JSONObject> descending = new ArrayList<>();
            for (int index = 639 - page * 40; index >= 600 - page * 40; index--) {
                descending.add(message("m" + index, "内容" + index, true));
            }
            before = timeline.mergeEntries(descending, before, timeline.revision()).oldest();
        }
        equal(640, timeline.display("chat").size());
        equal("m0", timeline.display("chat").get(0).id);
        equal("m639", timeline.display("chat").get(639).id);
        equal("m133", timeline.search("内容133").get(0).id);
    }

    private static void reconnectGap() {
        Timeline timeline = new Timeline();
        timeline.mergeEntries(List.of(message("B", "B", true), message("A", "A", true)), "", 0);
        Timeline.Merge latest = timeline.mergeEntries(List.of(message("F", "F", true), message("E", "E", true)), "", 0);
        equal(false, latest.overlap());
        Timeline.Merge repaired = timeline.mergeEntries(List.of(message("D", "D", true), message("C", "C", true),
            message("B", "B", true)), latest.oldest(), 0);
        equal(true, repaired.overlap());
        equal("A B C D E F", String.join(" ", timeline.display("chat").stream().map(item -> item.id).toList()));
    }

    private static void concurrentSnapshot() {
        Timeline timeline = new Timeline();
        timeline.syncLatestTurn(Json.of("id", "turn", "status", "inProgress"), timeline.revision());
        long requested = timeline.revision();
        timeline.apply("item/agentMessage/delta", Json.of("itemId", "m", "turnId", "turn", "delta", "那之后"));
        timeline.mergeEntries(List.of(message("m", "从这里到那", false)), "", requested);
        equal("从这里到那之后", timeline.at("m").text.toString());
        timeline.apply("item/agentMessage/delta", Json.of("itemId", "m", "turnId", "turn", "delta", "继续"));
        timeline.mergeEntries(List.of(message("m", "从这里到那", false)), "", requested);
        equal("从这里到那之后继续", timeline.at("m").text.toString());
        timeline.apply("item/completed", Json.of("turnId", "turn", "item", Json.of("id", "m", "type", "agentMessage", "text", "最终回复")));
        timeline.mergeEntries(List.of(message("m", "过时的片段", false)), "", requested);
        timeline.apply("item/agentMessage/delta", Json.of("itemId", "m", "turnId", "turn", "delta", "不应追加"));
        equal("最终回复", timeline.at("m").text.toString());
    }

    private static void liveProcess() {
        Timeline timeline = new Timeline();
        timeline.apply("turn/started", Json.of("turn", Json.of("id", "turn")));
        timeline.apply("item/fileChange/patchUpdated", Json.of("turnId", "turn", "itemId", "patch",
            "changes", new org.json.JSONArray().put(Json.of("path", "README.md", "diff", "+改动"))));
        equal("README.md\n+改动\n", timeline.at("patch").text.toString());
        timeline.apply("turn/plan/updated", Json.of("turnId", "turn", "plan", new org.json.JSONArray()
            .put(Json.of("step", "编译", "status", "inProgress"))));
        equal("→ 编译", timeline.at("plan/turn").text.toString());
        timeline.apply("thread/tokenUsage/updated", Json.of("turnId", "turn",
            "tokenUsage", Json.of("total", Json.of("totalTokens", 125), "modelContextWindow", 4096)));
        equal(125L, timeline.totalTokens);
        timeline.apply("turn/completed", Json.of("turn", Json.of("id", "other", "status", "completed")));
        equal("turn", timeline.activeTurn);
    }

    private static void cacheRoundTrip() {
        Timeline nativeTimeline = new Timeline();
        nativeTimeline.syncLatestTurn(Json.of("id", "turn", "status", "inProgress"), 0);
        List<JSONObject> entries = new ArrayList<>();
        for (int i = 240; i >= 0; i--) entries.add(message("persisted" + i, "内容" + i, i != 240));
        nativeTimeline.mergeEntries(entries, "", 0);
        nativeTimeline.mergeUpdates(List.of(message("persisted240", "长".repeat(36_001), false)), 0);
        Timeline.Snapshot snapshot = nativeTimeline.snapshot();
        equal(true, snapshot.trimmed());
        equal(false, snapshot.contains("persisted0"));
        equal(true, snapshot.contains("persisted240"));
        Timeline reopened = new Timeline();
        reopened.restore(snapshot.json());
        equal("turn", reopened.activeTurn);
        equal(200, reopened.display("chat").size());
        equal("persisted240", reopened.display("chat").get(199).id);
        equal(30_000, reopened.at("persisted240").text.length());
        equal(true, reopened.at("persisted240").clipped);
        reopened.mergeUpdates(List.of(message("persisted240", "新变化", false)), reopened.revision());
        equal("新变化", reopened.at("persisted240").text.toString());
        equal(false, reopened.at("persisted240").clipped);
    }

    private static void targetedUpdatesAndRevert() {
        Timeline timeline = new Timeline();
        Timeline.Merge original = timeline.mergeEntries(List.of(turnMessage("2", "B", "two"),
            turnMessage("1", "A", "one")), "", 0);
        equal(true, original.changed());
        Timeline.Merge unchanged = timeline.mergeEntries(List.of(turnMessage("2", "B", "two")), "", 0);
        equal(false, unchanged.changed());
        timeline.mergeUpdates(List.of(turnMessage("2", "B", "two bis"), turnMessage("1", "A", "one bis")), 0);
        equal(List.of("A", "B"), timeline.display("chat").stream().map(item -> item.id).toList());
        equal(true, timeline.isBeforeTurn("1", "2"));
        timeline.keepThroughTurn("1");
        equal(List.of("A"), timeline.display("chat").stream().map(item -> item.id).toList());
        timeline.clear();
        equal(0, timeline.display("chat").size());
    }

    private static JSONObject turnMessage(String turn, String id, String text) {
        return Json.of("turnId", turn, "item", Json.of("id", id, "type", "agentMessage", "text", text),
            "completedAtMs", 100);
    }

    private static JSONObject message(String id, String text, boolean completed) {
        return Json.of("turnId", "turn", "item", Json.of("id", id, "type", "agentMessage", "text", text),
            "completedAtMs", completed ? 100 : null);
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + " but got " + actual);
    }
}
