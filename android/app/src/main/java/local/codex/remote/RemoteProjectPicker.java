package local.codex.remote;

import android.app.AlertDialog;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static local.codex.remote.Ui.*;

final class RemoteProjectPicker {
    static final String LIST = "remote/fs/list";
    static final String CREATE = "remote/project/createFromPath";

    private record Folder(String rootId, String relativePath, String name) {}

    private final MainActivity app;
    private final Ui ui;
    private final Runnable desktopPicker;
    private final Consumer<JSONObject> onCreated;
    private final List<Folder> route = new ArrayList<>();
    private AlertDialog dialog;
    private TextView breadcrumb;
    private TextView status;
    private TextView up;
    private TextView useFolder;
    private TextView newFolder;
    private ScrollView scroll;
    private LinearLayout rows;
    private int generation;

    RemoteProjectPicker(MainActivity app, Runnable desktopPicker, Consumer<JSONObject> onCreated) {
        this.app = app;
        this.ui = new Ui(app);
        this.desktopPicker = desktopPicker;
        this.onCreated = onCreated;
    }

    void show() {
        LinearLayout contents = ui.vertical();
        ui.inset(contents, 18, 0, 18, 6);
        LinearLayout header = ui.horizontal();
        up = ui.quietButton("上一级", () -> {
            if (!route.isEmpty()) route.remove(route.size() - 1);
            load("");
        });
        header.addView(up, ui.stand());
        breadcrumb = ui.text("", 14, TEXT);
        header.addView(breadcrumb, ui.weight());
        contents.addView(header, ui.whole());
        status = ui.text("", 13, MUTED);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        contents.addView(status, ui.whole());
        ui.gap(contents, 4);

        rows = ui.vertical();
        scroll = new ScrollView(app);
        scroll.addView(rows, new ScrollView.LayoutParams(-1, -2));
        contents.addView(scroll, new LinearLayout.LayoutParams(-1, ui.dp(238)));
        useFolder = ui.button("使用此文件夹", true, () -> projectForm(false));
        newFolder = ui.quietButton("新建子文件夹", () -> projectForm(true));
        contents.addView(useFolder, ui.whole());
        contents.addView(newFolder, ui.whole());
        AlertDialog.Builder builder = new AlertDialog.Builder(app).setTitle("选取电脑文件夹").setView(contents)
            .setNegativeButton("取消", null);
        if (desktopPicker != null) builder.setNeutralButton("在电脑选择", (closed, button) -> desktopPicker.run());
        dialog = builder.show();
        dialog.setOnDismissListener(closed -> generation++);
        load("");
    }

    private void load(String cursor) {
        int request = ++generation;
        Folder folder = current();
        if (cursor.isEmpty()) {
            rows.removeAllViews();
            scroll.scrollTo(0, 0);
        }
        String location = "可浏览的电脑目录";
        if (folder != null) {
            String relative = folder.relativePath.replace('/', '／');
            location = route.get(0).name + (relative.isEmpty() ? "" : "／" + relative);
        }
        breadcrumb.setText(location);
        up.setVisibility(folder == null ? View.GONE : View.VISIBLE);
        useFolder.setVisibility(folder == null ? View.GONE : View.VISIBLE);
        newFolder.setVisibility(folder == null ? View.GONE : View.VISIBLE);
        useFolder.setEnabled(false);
        newFolder.setEnabled(false);
        setStatus("正在读取目录…");
        JSONObject args = folder == null ? Json.of() : Json.of("rootId", folder.rootId, "relativePath", folder.relativePath);
        if (!cursor.isEmpty()) {
            try { args.put("cursor", cursor); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        app.call(LIST, args, (result, error) -> {
            if (app.isDestroyed() || !dialog.isShowing() || generation != request) return;
            if (error != null || result == null) {
                setStatus(Json.first(error, "电脑未返回目录。"));
                rows.addView(ui.quietButton("重试", () -> {
                    if (!cursor.isEmpty()) rows.removeViewAt(rows.getChildCount() - 1);
                    load(cursor);
                }), ui.whole());
                return;
            }
            List<JSONObject> items = Json.rows(result.optJSONArray(folder == null ? "roots" : "entries"));
            String empty = folder == null ? "电脑还没有配置可浏览的目录。" : "此处没有子文件夹。";
            setStatus(items.isEmpty() && cursor.isEmpty() ? empty : "");
            for (JSONObject item : items) {
                String rootId = folder == null ? Json.string(item, "id") : folder.rootId;
                String name = Json.string(item, "name");
                if (rootId.isEmpty() || name.isEmpty()) continue;
                String path = folder == null ? "" : Json.string(item, "relativePath");
                if (folder != null && path.isEmpty()) continue;
                TextView row = ui.quietButton(name + "  ›", () -> {
                    route.add(new Folder(rootId, path, name));
                    load("");
                });
                row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                rows.addView(row, ui.whole());
            }
            String next = Json.string(result, "nextCursor");
            if (!next.isEmpty()) {
                TextView more = ui.quietButton("加载更多", () -> {
                    rows.removeViewAt(rows.getChildCount() - 1);
                    load(next);
                });
                rows.addView(more, ui.whole());
            }
            useFolder.setEnabled(folder != null);
            newFolder.setEnabled(folder != null);
        });
    }

    private void projectForm(boolean createChild) {
        Folder folder = current();
        if (folder == null) return;
        LinearLayout fields = ui.vertical();
        ui.inset(fields, 20, 8, 20, 8);
        EditText child = createChild ? ui.input("子文件夹名称", 1) : null;
        EditText name = ui.input(createChild ? "项目名称（可与文件夹相同）" : "项目名称", 1);
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(80)});
        if (child != null) {
            child.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
            fields.addView(child, ui.whole());
            ui.gap(fields, 8);
        } else name.setText(Timeline.truncate(folder.name, 80));
        fields.addView(name, ui.whole());
        AlertDialog form = new AlertDialog.Builder(app).setTitle(createChild ? "新建子文件夹" : "添加到电脑项目")
            .setView(fields).setNegativeButton("取消", null).setPositiveButton("添加项目", null).show();
        form.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(action -> {
            String childName = child == null ? "" : child.getText().toString().trim();
            if (child != null && childName.isEmpty()) {
                child.setError("请输入子文件夹名称");
                return;
            }
            String displayName = Json.first(name.getText().toString().trim(), childName);
            if (displayName.isEmpty()) {
                name.setError("请输入项目名称");
                return;
            }
            JSONObject args = Json.of("rootId", folder.rootId, "relativePath", folder.relativePath, "name", displayName);
            if (child != null) {
                try { args.put("folderName", childName); }
                catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
            }
            action.setEnabled(false);
            form.setCancelable(false);
            form.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
            app.call(CREATE, args, (result, error) -> {
                if (app.isDestroyed() || !form.isShowing()) return;
                JSONObject project = result == null ? null : result.optJSONObject("project");
                if (error != null || Json.string(project, "id").isEmpty()) {
                    action.setEnabled(true);
                    form.setCancelable(true);
                    form.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                    app.toast(Json.first(error, "电脑未返回新项目。"));
                } else {
                    form.dismiss();
                    dialog.dismiss();
                    onCreated.accept(project);
                }
            });
        });
    }

    private Folder current() { return route.isEmpty() ? null : route.get(route.size() - 1); }

    private void setStatus(String text) {
        status.setText(text);
        status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }
}
