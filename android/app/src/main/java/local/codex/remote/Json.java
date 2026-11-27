package local.codex.remote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public final class Json {
    private Json() {}

    public static JSONObject of(Object... fields) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) {
                result.put((String) fields[i], fields[i + 1] == null ? JSONObject.NULL : fields[i + 1]);
            }
        } catch (JSONException bad) {
            throw new IllegalArgumentException("Invalid JSON argument", bad);
        }
        return result;
    }

    public static List<JSONObject> rows(JSONArray data) {
        List<JSONObject> rows = new ArrayList<>();
        if (data != null) {
            for (int i = 0; i < data.length(); i++) {
                JSONObject row = data.optJSONObject(i);
                if (row != null) rows.add(row);
            }
        }
        return rows;
    }

    public static String string(JSONObject object, String key) {
        return object == null || object.isNull(key) ? "" : object.optString(key, "");
    }

    public static String first(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value;
    }

    public static String mapStatus(String status) {
        return switch (status) {
            case "active", "inProgress", "in_progress", "running" -> "进行中";
            case "completed" -> "已完成";
            case "failed", "systemError" -> "失败";
            case "interrupted" -> "已停止";
            case "declined" -> "已拒绝";
            case "idle", "notLoaded", "" -> "空闲";
            default -> status;
        };
    }
}
