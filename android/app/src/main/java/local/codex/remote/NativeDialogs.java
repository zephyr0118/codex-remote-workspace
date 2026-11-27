package local.codex.remote;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.text.InputFilter;
import android.widget.EditText;
import android.widget.LinearLayout;

import org.json.JSONObject;

final class NativeDialogs {
    private NativeDialogs() {}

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

}
