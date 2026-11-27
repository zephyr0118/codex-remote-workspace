package local.codex.remote;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.text.InputFilter;
import android.text.TextUtils;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Set;

final class NativeDialogs {
    private NativeDialogs() {}

    static void search(MainActivity app) {
        if (!app.supports("thread/search")) {
            app.toast("当前连接暂不支持搜索会话正文。");
            return;
        }
        new ThreadSearch(app).show();
    }

    static void review(MainActivity app, String threadId) {
        String[] targets = {"当前未提交的改动", "相对于基准分支的改动", "指定提交"};
        new AlertDialog.Builder(app).setTitle("审查代码").setItems(targets, (dialog, selected) -> {
            if (selected == 0) startReview(app, threadId, Json.of("type", "uncommittedChanges"));
            else chooseReviewRef(app, threadId, selected == 1);
        }).setNegativeButton("取消", null).show();
    }

    private static void chooseReviewRef(MainActivity app, String threadId, boolean branch) {
        Ui ui = new Ui(app);
        EditText ref = ui.input(branch ? "基准分支，例如 main" : "提交 SHA", 1);
        ref.setFilters(new InputFilter[]{new InputFilter.LengthFilter(branch ? 256 : 64)});
        LinearLayout box = ui.vertical();
        ui.inset(box, 20, 12, 20, 6);
        box.addView(ref, ui.whole());
        AlertDialog dialog = new AlertDialog.Builder(app).setTitle(branch ? "基准分支" : "指定提交")
            .setView(box).setNegativeButton("取消", null).setPositiveButton("开始审查", null).create();
        dialog.setOnShowListener(open -> dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(clicked -> {
            String value = ref.getText().toString().trim();
            if (value.isEmpty() || !branch && !value.matches("[0-9A-Fa-f]{7,64}")) {
                ref.setError(branch ? "请输入分支名" : "请输入有效的提交 SHA");
                return;
            }
            dialog.dismiss();
            startReview(app, threadId, branch ? Json.of("type", "baseBranch", "branch", value)
                : Json.of("type", "commit", "sha", value));
        }));
        dialog.show();
    }

    private static void startReview(MainActivity app, String threadId, JSONObject target) {
        app.call("review/start", Json.of("threadId", threadId, "target", target, "delivery", "inline"),
            (result, error) -> app.toast(error == null ? "已启动审查" : error));
    }

    private static final class ThreadSearch {
        private final MainActivity app;
        private final Ui ui;
        private static final int PAGE_LIMIT = 20;
        private static final int RESULT_LIMIT = 160;
        private final LinearLayout matches;
        private final EditText query;
        private final TextView archivedButton;
        private final TextView state;
        private final TextView more;
        private final AlertDialog dialog;
        private final Set<String> seen = new HashSet<>();
        private boolean archived;
        private boolean loading;
        private String requested = "";
        private String next = "";
        private int generation;

        ThreadSearch(MainActivity app) {
            this.app = app;
            ui = new Ui(app);
            LinearLayout root = ui.vertical();
            ui.inset(root, 20, 10, 20, 0);
            query = ui.input("关键词或原文片段", 1);
            query.setFilters(new InputFilter[]{new InputFilter.LengthFilter(500)});
            query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            query.setOnEditorActionListener((view, action, event) -> {
                if (action != EditorInfo.IME_ACTION_SEARCH) return false;
                start();
                return true;
            });
            LinearLayout row = ui.horizontal();
            row.addView(query, ui.weight());
            ui.hgap(row, 8);
            row.addView(ui.button("搜索", true, this::start));
            root.addView(row, ui.whole());
            ui.gap(root, 8);
            archivedButton = ui.button("已归档", false, this::toggleArchived);
            root.addView(archivedButton, ui.stand());
            ui.gap(root, 8);
            state = ui.text("查找电脑上此账号的会话内容", 13, Ui.MUTED);
            state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            root.addView(state, ui.whole());
            ui.gap(root, 6);

            matches = ui.vertical();
            root.addView(matches, ui.whole());
            more = ui.button("更多结果", false, () -> load(next));
            more.setVisibility(View.GONE);
            root.addView(more, ui.whole());
            ScrollView scroll = new ScrollView(app);
            scroll.addView(root, ui.whole());
            dialog = new AlertDialog.Builder(app).setTitle("搜索会话内容")
                .setView(scroll).setNegativeButton("关闭", null).create();
            dialog.setOnDismissListener(ignored -> generation++);
        }

        void show() {
            dialog.show();
        }

        private void toggleArchived() {
            archived = !archived;
            ui.selected(archivedButton, archived);
            if (query.length() > 0) start();
        }

        private void start() {
            String value = query.getText().toString().trim();
            if (value.isEmpty()) {
                app.toast("请输入关键词。");
                return;
            }
            generation++;
            loading = false;
            requested = value;
            next = "";
            seen.clear();
            matches.removeAllViews();
            load("");
        }

        private void load(String cursor) {
            if (loading || requested.isEmpty()) return;
            loading = true;
            more.setVisibility(View.GONE);
            state.setText("正在电脑上搜索…");
            int current = generation;
            JSONObject params = Json.of("searchTerm", requested, "archived", archived, "limit", PAGE_LIMIT,
                "sortKey", "updated_at", "sortDirection", "desc", "cursor", cursor.isEmpty() ? null : cursor);
            if (cursor.isEmpty()) params.remove("cursor");
            app.call("thread/search", params, (response, error) -> {
                if (current != generation || !dialog.isShowing()) return;
                loading = false;
                if (error != null) {
                    state.setText(error);
                    more.setVisibility(cursor.isEmpty() ? View.GONE : View.VISIBLE);
                    return;
                }
                JSONArray data = response == null ? null : response.optJSONArray("data");
                for (int i = 0; data != null && i < data.length() && seen.size() < RESULT_LIMIT; i++) {
                    JSONObject result = data.optJSONObject(i);
                    JSONObject thread = result == null ? null : result.optJSONObject("thread");
                    String id = Json.string(thread, "id");
                    if (id.isEmpty() || !seen.add(id)) continue;
                    addMatch(thread, Json.string(result, "snippet"));
                }
                next = Json.string(response, "nextCursor");
                boolean limitReached = seen.size() == RESULT_LIMIT;
                if (next.equals(cursor) || limitReached) next = "";
                state.setText(seen.isEmpty() ? "未找到匹配的会话" : limitReached
                    ? "已显示 " + RESULT_LIMIT + " 个会话，可缩小搜索范围"
                    : "已找到 " + seen.size() + " 个会话");
                more.setVisibility(next.isEmpty() ? View.GONE : View.VISIBLE);
            });
        }

        private void addMatch(JSONObject thread, String snippet) {
            LinearLayout row = ui.vertical();
            row.setBackground(ui.ripple(Ui.CARD, 12));
            ui.inset(row, 12, 11, 12, 11);
            row.setMinimumHeight(ui.dp(52));
            String title = Json.string(thread, "name");
            if (title.codePoints().allMatch(Character::isWhitespace)) title = Json.string(thread, "preview");
            if (title.codePoints().allMatch(Character::isWhitespace)) title = "未命名会话";
            TextView name = ui.bold(title, 15, Ui.TEXT);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(name, ui.whole());
            if (snippet.codePoints().anyMatch(point -> !Character.isWhitespace(point))) {
                TextView quote = ui.text(snippet, 13, Ui.MUTED);
                quote.setMaxLines(2);
                quote.setEllipsize(TextUtils.TruncateAt.END);
                ui.gap(row, 5);
                row.addView(quote, ui.whole());
            }
            row.setFocusable(true);
            row.setOnClickListener(view -> {
                dialog.dismiss();
                app.openChat(thread, archived);
            });
            matches.addView(row, ui.whole());
            ui.gap(matches, 5);
        }
    }
}
