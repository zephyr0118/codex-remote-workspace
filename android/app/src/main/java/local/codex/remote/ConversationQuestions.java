package local.codex.remote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

public final class ConversationQuestions {
    private static final String TOOL = "request_user_input_async";
    private static final String OPEN = "<send_user_message_question_reply>\n";
    private static final String CLOSE = "\n</send_user_message_question_reply>";
    private static final Pattern CALL_ID = Pattern.compile("call_[A-Za-z0-9_-]+");

    public record Question(int index, String title, List<String> options) {}
    public record Reply(String itemId, int index, String question, String answer) {}

    private ConversationQuestions() {}

    static List<Question> read(JSONArray raw) {
        if (raw == null) return Collections.emptyList();
        ArrayList<Question> result = new ArrayList<>();
        for (int i = 0; i < raw.length(); i++) {
            JSONObject question = raw.optJSONObject(i);
            String title = Json.string(question, "title");
            if (title.trim().isEmpty()) continue;
            ArrayList<String> choices = new ArrayList<>();
            JSONArray options = question.optJSONArray("options");
            for (int n = 0; options != null && n < options.length(); n++) {
                if (options.opt(n) instanceof String option && !option.trim().isEmpty()) choices.add(option);
            }
            result.add(new Question(question.optInt("index", i), title, Collections.unmodifiableList(choices)));
        }
        return Collections.unmodifiableList(result);
    }

    static JSONArray toJson(List<Question> questions) {
        JSONArray rows = new JSONArray();
        for (Question question : questions) {
            rows.put(Json.of("index", question.index, "title", question.title, "options", new JSONArray(question.options)));
        }
        return rows;
    }

    static boolean isAsyncItem(String id) {
        return CALL_ID.matcher(id).matches();
    }

    // Desktop uses normal user text to carry the answers. The index is the original
    // position within the async question item, including questions answered separately.
    public static String encode(List<Reply> replies) {
        JSONArray rows = new JSONArray();
        for (Reply reply : replies) {
            String id = new JSONArray().put(TOOL).put(reply.itemId).put(reply.index).toString();
            rows.put(Json.of("questionItemId", id, "question", reply.question, "answer", reply.answer));
        }
        return OPEN + rows + CLOSE;
    }

    static List<Reply> decode(String text) {
        if (!text.startsWith(OPEN)) return Collections.emptyList();
        String value = text.trim();
        if (!value.endsWith(CLOSE)) return Collections.emptyList();
        try {
            String payload = value.substring(OPEN.length(), value.length() - CLOSE.length());
            JSONArray rows = new JSONArray(payload);
            ArrayList<Reply> replies = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.getJSONObject(i);
                JSONArray id = new JSONArray(row.getString("questionItemId"));
                String itemId = id.getString(1);
                int index = id.getInt(2);
                String question = row.getString("question");
                String answer = row.getString("answer");
                if (id.length() != 3 || !id.getString(0).equals(TOOL) || !isAsyncItem(itemId)
                    || index < 0 || question.trim().isEmpty() || answer.trim().isEmpty()) return Collections.emptyList();
                replies.add(new Reply(itemId, index, question, answer));
            }
            return Collections.unmodifiableList(replies);
        } catch (JSONException | IndexOutOfBoundsException malformed) {
            return Collections.emptyList();
        }
    }

    static boolean isQuestionFallback(CharSequence text, List<Question> questions) {
        if (questions.isEmpty()) return false;
        ArrayList<String> sections = new ArrayList<>();
        for (Question question : questions) {
            StringBuilder section = new StringBuilder(question.title);
            for (String option : question.options) section.append("\n- ").append(option);
            sections.add(section.toString());
        }
        return text.toString().trim().equals(String.join("\n\n", sections));
    }
}
