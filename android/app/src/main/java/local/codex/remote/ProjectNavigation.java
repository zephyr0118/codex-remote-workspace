package local.codex.remote;

import static local.codex.remote.Ui.*;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.os.Build;
import android.text.InputFilter;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

final class ProjectNavigation {
    record Entry(String key, String title, String detail, HomeIcon.Kind icon, boolean selected, Runnable action) {
        static Entry heading(String key, String title) {
            return new Entry(key, title, "", null, false, null);
        }
    }

    final LinearLayout view;
    private final Entries entries;
    private final TextView connection;
    private final TextView createChat;

    ProjectNavigation(MainActivity app, Runnable close, Runnable newChat, Runnable settings, Runnable refresh,
                      Consumer<String> onQuery) {
        Ui ui = app.ui;
        view = ui.vertical();
        view.setBackgroundColor(PANEL);
        view.setFocusableInTouchMode(true);
        view.setClickable(true);
        if (Build.VERSION.SDK_INT >= 28) view.setAccessibilityPaneTitle("导航");

        LinearLayout header = ui.horizontal();
        ui.inset(header, 18, 5, 6, 2);
        TextView title = ui.bold("工作台", 22, TEXT);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        header.addView(title, ui.weight());
        header.addView(iconButton(app, HomeIcon.Kind.CLOSE, "关闭导航", false, close));
        view.addView(header, ui.whole());

        LinearLayout shortcuts = ui.vertical();
        ui.inset(shortcuts, 14, 2, 14, 4);
        createChat = ui.button("新建会话", true, newChat);
        shortcuts.addView(createChat, ui.whole());
        ui.gap(shortcuts, 9);
        EditText search = ui.input("搜索项目或会话", 1);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((editor, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            app.dismissKeyboard();
            return true;
        });
        MainActivity.watch(search, onQuery::accept);
        shortcuts.addView(search, ui.whole());
        view.addView(shortcuts, ui.whole());

        entries = new Entries(app);
        ListView list = list(app, entries);
        ui.inset(list, 8, 2, 8, 8);
        view.addView(list, ui.fill());

        View divider = new View(app);
        divider.setBackgroundColor(LINE);
        view.addView(divider, new LinearLayout.LayoutParams(-1, ui.dp(1)));
        LinearLayout footer = ui.horizontal();
        ui.inset(footer, 9, 4, 8, 5);
        footer.addView(iconButton(app, HomeIcon.Kind.COMPUTER, "管理电脑连接", false, settings));
        connection = ui.quietButton("连接电脑", settings);
        connection.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        connection.setSingleLine(true);
        connection.setEllipsize(TextUtils.TruncateAt.END);
        footer.addView(connection, ui.weight());
        footer.addView(iconButton(app, HomeIcon.Kind.REFRESH, "刷新目录或重新连接", false, refresh));
        view.addView(footer, ui.whole());
    }

    void update(List<Entry> rows, String connectionName, boolean online, String startLabel) {
        entries.replace(rows);
        connection.setText(connectionName);
        connection.setTextColor(online ? ACCENT : TEXT);
        createChat.setText(startLabel);
    }

    static HomeIcon iconButton(MainActivity app, HomeIcon.Kind kind, String label, boolean primary, Runnable action) {
        Ui ui = app.ui;
        HomeIcon icon = new HomeIcon(app, ui.dp(21));
        icon.show(kind, primary ? INK : TEXT);
        icon.setContentDescription(label);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        icon.setFocusable(true);
        if (Build.VERSION.SDK_INT >= 26) icon.setTooltipText(label);
        icon.setBackground(ui.ripple(primary ? ACCENT : Color.TRANSPARENT, 24));
        icon.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        icon.setOnClickListener(click -> action.run());
        return icon;
    }

    static void pick(MainActivity app, List<JSONObject> projects, String selected,
                     Consumer<String> select, Runnable addProject) {
        Ui ui = app.ui;
        LinearLayout pane = ui.vertical();
        pane.setFocusableInTouchMode(true);
        ui.inset(pane, 16, 10, 16, 4);
        EditText filter = ui.input("按名称或文件夹搜索", 1);
        pane.addView(filter, ui.whole());
        ui.gap(pane, 6);
        Entries entries = new Entries(app);
        ListView list = list(app, entries);
        int height = Math.max(106, Math.min(340, app.getResources().getConfiguration().screenHeightDp - 300));
        pane.addView(list, new LinearLayout.LayoutParams(-1, ui.dp(height)));
        AlertDialog.Builder builder = new AlertDialog.Builder(app).setTitle("选择会话所在项目")
            .setView(pane).setNegativeButton("取消", null);
        if (addProject != null) builder.setNeutralButton("新增项目", (d, b) -> addProject.run());
        AlertDialog dialog = builder.create();
        Consumer<String> filterProjects = raw -> {
            String term = raw.trim().toLowerCase(Locale.ROOT);
            List<Entry> rows = new ArrayList<>();
            for (JSONObject project : projects) {
                String id = Json.string(project, "id");
                String label = Json.first(Json.string(project, "name"), "未命名项目");
                String path = firstRoot(project);
                if (!label.toLowerCase(Locale.ROOT).contains(term) && !path.toLowerCase(Locale.ROOT).contains(term)) {
                    continue;
                }
                rows.add(new Entry(id, label, path, HomeIcon.Kind.FOLDER, id.equals(selected), () -> {
                    dialog.dismiss();
                    select.accept(id);
                }));
            }
            if (rows.isEmpty()) rows.add(Entry.heading("empty", term.isEmpty() ? "电脑上还没有项目" : "没找到匹配的项目"));
            entries.replace(rows);
        };
        MainActivity.watch(filter, filterProjects::accept);
        filterProjects.accept("");
        dialog.setOnShowListener(ignored -> {
            pane.requestFocus();
            if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        });
        dialog.show();
    }

    static String firstRoot(JSONObject project) {
        if (project == null) return "";
        for (JSONObject root : Json.rows(project.optJSONArray("roots"))) {
            String path = Json.string(root, "path");
            if (!path.isEmpty()) return path;
        }
        return "";
    }

    static void projectName(MainActivity app, boolean creating, String current, Consumer<String> submit) {
        Ui ui = app.ui;
        LinearLayout pane = ui.vertical();
        ui.inset(pane, 20, 8, 20, 6);
        if (creating) {
            TextView instruction = ui.text("提交名称后，请在电脑弹出的窗口中选择现有文件夹，或新建文件夹。", 14, MUTED);
            pane.addView(instruction, ui.whole());
            ui.gap(pane, 12);
        }
        EditText name = ui.input("项目名称", 1);
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
        name.setText(current);
        name.setSelectAllOnFocus(!creating);
        name.setImeOptions(EditorInfo.IME_ACTION_DONE);
        pane.addView(name, ui.whole());
        AlertDialog dialog = new AlertDialog.Builder(app).setTitle(creating ? "新增电脑项目" : "重命名项目")
            .setView(pane).setNegativeButton("取消", null)
            .setPositiveButton(creating ? "在电脑选文件夹" : "保存", null).create();
        Runnable confirm = () -> {
            String value = name.getText().toString().trim();
            if (value.isEmpty()) {
                name.setError("请输入项目名称");
                return;
            }
            dialog.dismiss();
            submit.accept(value);
        };
        name.setOnEditorActionListener((editor, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            confirm.run();
            return true;
        });
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(button -> confirm.run());
            name.requestFocus();
            if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        });
        dialog.show();
    }

    private static ListView list(MainActivity app, Entries adapter) {
        ListView list = new ListView(app);
        list.setDivider(null);
        list.setClipToPadding(false);
        list.setSelector(app.ui.ripple(Color.TRANSPARENT, 14));
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= adapter.getCount() || adapter.getItemId(position) != id) return;
            Runnable action = adapter.getItem(position).action();
            if (action != null) action.run();
        });
        return list;
    }

    private static final class Entries extends BaseAdapter {
        private final MainActivity app;
        private List<Entry> items = Collections.emptyList();

        Entries(MainActivity app) { this.app = app; }

        void replace(List<Entry> rows) {
            items = rows;
            notifyDataSetChanged();
        }

        @Override public int getCount() { return items.size(); }
        @Override public Entry getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return getItem(position).key().hashCode(); }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return getItem(position).action() != null; }

        @Override public View getView(int position, View reuse, ViewGroup parent) {
            Ui ui = app.ui;
            LinearLayout row;
            EntryViews views;
            if (reuse == null) {
                row = ui.horizontal();
                HomeIcon icon = new HomeIcon(app, ui.dp(20));
                LinearLayout.LayoutParams iconSize = new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24));
                iconSize.setMarginEnd(ui.dp(12));
                row.addView(icon, iconSize);
                LinearLayout body = ui.vertical();
                TextView title = ui.bold("", 15, TEXT);
                title.setMaxLines(1);
                title.setEllipsize(TextUtils.TruncateAt.END);
                body.addView(title, ui.whole());
                TextView detail = ui.text("", 12, MUTED);
                detail.setPadding(0, ui.dp(4), 0, 0);
                detail.setMaxLines(1);
                detail.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                body.addView(detail, ui.whole());
                row.addView(body, ui.weight());
                views = new EntryViews(icon, title, detail);
                row.setTag(views);
            } else {
                row = (LinearLayout) reuse;
                views = (EntryViews) row.getTag();
            }
            Entry item = getItem(position);
            boolean heading = item.action() == null;
            row.setMinimumHeight(ui.dp(heading ? 38 : 48));
            ui.inset(row, 12, heading ? 8 : 5, 12, 5);
            row.setBackground(item.selected() ? ui.shape(CARD, 14, 0) : null);
            row.setSelected(item.selected());
            views.title().setTextColor(heading ? MUTED : item.selected() ? ACCENT : TEXT);
            views.title().setTextSize(heading ? 13 : 15);
            views.title().setText(item.title());
            views.detail().setText(item.detail());
            views.detail().setVisibility(item.detail().isEmpty() ? View.GONE : View.VISIBLE);
            views.icon().setVisibility(item.icon() == null ? View.GONE : View.VISIBLE);
            if (item.icon() != null) views.icon().show(item.icon(), item.selected() ? ACCENT : MUTED);
            if (Build.VERSION.SDK_INT >= 28) row.setAccessibilityHeading(heading);
            return row;
        }
    }

    private record EntryViews(HomeIcon icon, TextView title, TextView detail) {}
}
