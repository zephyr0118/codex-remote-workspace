package local.codex.remote;

import org.json.JSONObject;

import java.util.List;
import java.util.Map;

public final class DesktopSidebarSmoke {
    private static final String TREE = """
        {"version":1,"revision":"example","source":"desktop","roots":[
          {"kind":"folder","key":"pinned","label":"已置顶","expanded":true,"children":[
            {"kind":"thread","threadId":"same-original-id","label":"数据库迁移",
             "projectId":"native-id","status":{"type":"active"}}
          ]},
          {"kind":"folder","key":"projects","label":"项目","expanded":true,"children":[
            {"kind":"folder","key":"project:native-id","label":"数据库工作区","expanded":false,"children":[
              {"kind":"folder","key":"section:explicit","label":"自定义分组","expanded":true,"children":[
                {"kind":"thread","threadId":"same-original-id","label":"数据库迁移"},
                {"kind":"thread","threadId":"other-id","label":"发布检查","updatedAt":1700000000000}
              ]}
            ]}
          ]},
          {"kind":"thread","threadId":"root-id","label":"独立会话","updatedAt":1700000001000},
          {"kind":"folder","key":"empty","label":"空目录","expanded":true,"children":[]}
        ]}
        """;

    public static void main(String[] args) throws Exception {
        DesktopSidebar tree = DesktopSidebar.parse(new JSONObject(TREE));
        check(labels(tree.rows("", Map.of(), true, thread -> true, thread -> false))
            .equals(List.of("已置顶", "数据库迁移", "项目", "数据库工作区", "独立会话", "空目录")),
            "Desktop order and collapsed preference");

        var opened = tree.rows("", Map.of("project:native-id", true), true, thread -> true, thread -> false);
        check(labels(opened).equals(List.of("已置顶", "数据库迁移", "项目", "数据库工作区", "自定义分组",
            "数据库迁移", "发布检查", "独立会话", "空目录")), "Manual expansion preserves native nesting");
        var repeated = opened.stream().filter(row -> row.node() instanceof DesktopSidebar.Thread thread
            && thread.threadId().equals("same-original-id")).toList();
        check(repeated.size() == 2 && !repeated.get(0).location().equals(repeated.get(1).location()),
            "One original ID can occupy distinct visual locations");

        var filtered = tree.rows("发布", Map.of("project:native-id", false), false,
            thread -> thread.threadId().equals("other-id"), thread -> false);
        check(labels(filtered).equals(List.of("项目", "数据库工作区", "自定义分组", "发布检查")),
            "Search and status filters preserve only the relevant ancestors");
        check(filtered.get(filtered.size() - 1).location().equals(opened.get(6).location()),
            "Filtering keeps a visible item's row identity");
        check(labels(tree.rows("", Map.of(), false, thread -> thread.threadId().equals("other-id"), thread -> false))
            .equals(labels(filtered)), "Status filtering reveals the results without changing saved expansion");
        check(tree.rows("no-match", Map.of(), true, thread -> true, thread -> false).isEmpty(),
            "Search does not invent a result");

        JSONObject fallback = new JSONObject(TREE).put("source", "native-fallback");
        check(!DesktopSidebar.parse(fallback).warning().isEmpty(), "Fallback is visible");
        JSONObject invalid = new JSONObject(TREE).put("version", 2);
        reject(() -> DesktopSidebar.parse(invalid), "Unknown layout version accepted");

        check(tree.isPinned("same-original-id") && !tree.isPinned("other-id"), "Only direct pinned leaves count");
        check(tree.thread("same-original-id").status().equals("active")
            && tree.projectLabel("native-id").equals("数据库工作区"), "Native thread and project metadata are indexed");
        check(tree.recent().stream().map(DesktopSidebar.Thread::threadId).toList()
            .equals(List.of("root-id", "other-id", "same-original-id")),
            "Recent sessions sort by desktop timestamps and deduplicate repeated placements");
        check(tree.recent().get(2).updatedAt() == 0 && tree.projects().equals(Map.of("native-id", "数据库工作区")),
            "An old-cache leaf without a timestamp and catalog entries retain backward compatibility");
        JSONObject recencyDuplicate = new JSONObject(TREE);
        var occurrence = recencyDuplicate.getJSONArray("roots").getJSONObject(1).getJSONArray("children")
            .getJSONObject(0).getJSONArray("children").getJSONObject(0).getJSONArray("children").getJSONObject(0);
        occurrence.put("updatedAt", 1700000002000L);
        var deduplicated = DesktopSidebar.parse(recencyDuplicate).recent().get(0);
        check(deduplicated.threadId().equals("same-original-id") && deduplicated.projectId().equals("native-id")
            && deduplicated.status().equals("active"), "A newer duplicate contributes its time and preserves indexed metadata");
        JSONObject unchanged = new JSONObject("{\"version\":1,\"revision\":\"example\",\"unchanged\":true}");
        check(DesktopSidebar.apply(tree, unchanged) == tree, "Unchanged response keeps the current tree");
        JSONObject delta = new JSONObject("""
            {"version":1,"revision":"example-2","baseRevision":"example","source":"desktop","patches":[
              {"path":[],"order":["projects","pinned","thread:root-id"],"nodes":[]},
              {"path":["projects","project:native-id","section:explicit"],
               "order":["thread:other-id","thread:new-id"],"nodes":[
                 {"kind":"thread","threadId":"new-id","label":"新会话","projectId":"native-id","status":{"type":"idle"}}
               ]}
            ]}
            """);
        DesktopSidebar changed = DesktopSidebar.apply(tree, delta);
        check(changed.revision().equals("example-2") && changed.thread("new-id").projectId().equals("native-id"),
            "Nested delta applied and indexed while the original is retained");
        check(tree.thread("new-id") == null && changed.isPinned("same-original-id"), "Patch preserves other locations");
        var expanded = Map.of("project:native-id", true);
        var changedRows = changed.rows("", expanded, true, thread -> true, thread -> false);
        check(labels(changedRows).equals(List.of("项目", "数据库工作区", "自定义分组", "发布检查", "新会话",
            "已置顶", "数据库迁移", "独立会话")), "Delta changes order, additions and removals");
        DesktopSidebar reloaded = DesktopSidebar.parse(new JSONObject(changed.snapshot().toString()));
        check(reloaded.revision().equals(changed.revision()) && reloaded.thread("new-id").status().equals("idle")
            && reloaded.rows("", expanded, true, thread -> true, thread -> false).equals(changedRows),
            "Persistent snapshot round trips revision, hierarchy, and leaf metadata");
        reject(() -> DesktopSidebar.apply(changed, delta), "Delta with mismatched base accepted");
        delta.getJSONArray("patches").getJSONObject(1).getJSONArray("order").put("thread:missing-id");
        reject(() -> DesktopSidebar.apply(tree, delta), "Delta referring to missing child accepted");

        System.out.println("Desktop sidebar smoke tests passed.");
    }

    private static List<String> labels(List<DesktopSidebar.Row> rows) {
        return rows.stream().map(row -> row.node().label()).toList();
    }

    private static void check(boolean value, String description) {
        if (!value) throw new AssertionError(description);
    }

    private static void reject(Runnable action, String description) {
        try {
            action.run();
            throw new AssertionError(description);
        } catch (IllegalArgumentException expected) {}
    }
}
