package local.codex.remote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Timeline {
    private static final int MAX_TEXT = 131_072;
    private static final int MAX_STREAM_OVERLAP = 2_048;
    private static final int CACHE_ROWS = 200;
    private static final int CACHE_TOTAL_CHARS = 152_000;
    private static final int CACHE_ITEM_CHARS = 30_000;

    static final class Item {
        final String id;
        final String turn;
        final String type;
        String title;
        String detail = "";
        String status = "";
        boolean outputDeferred;
        boolean nativeSeen;
        boolean deltaOnly;
        boolean settled;
        boolean clipped;
        long changed;
        long startedAtMs;
        int summarizedPart = -1;
        final StringBuilder text = new StringBuilder();
        List<ConversationQuestions.Question> questions = Collections.emptyList();
        List<ConversationQuestions.Reply> questionReplies = Collections.emptyList();
        private String answerText = "";
        private RenderRow rendered;

        Item(String id, String turn, String type, String title) {
            this.id = id;
            this.turn = turn;
            this.type = type;
            this.title = title;
        }

        void put(String value) {
            text.setLength(0);
            clipped = false;
            append(value);
            if (type.equals("userMessage")) {
                questionReplies = ConversationQuestions.decode(value);
                if (!questionReplies.isEmpty()) {
                    ArrayList<String> answers = new ArrayList<>();
                    for (ConversationQuestions.Reply reply : questionReplies) answers.add(reply.answer());
                    answerText = String.join("\n\n", answers);
                } else answerText = "";
            }
        }

        void append(String value) {
            int length = Math.min(value.length(), MAX_TEXT - text.length());
            if (length > 0) text.append(value, 0, length);
            if (length < value.length()) clipped = true;
        }

        boolean chat() {
            return type.equals("userMessage") || type.equals("agentMessage");
        }

        CharSequence displayText() {
            return questionReplies.isEmpty() ? text : answerText;
        }

        RenderRow render() {
            if (rendered == null || rendered.revision() != changed || rendered.fromHistory() != nativeSeen) {
                rendered = new RenderRow(id, turn, type, title, displayText().toString(), detail, status, settled,
                    outputDeferred, clipped, nativeSeen, startedAtMs, changed, questions, questionReplies,
                    ConversationQuestions.isQuestionFallback(text, questions));
            }
            return rendered;
        }
    }

    private final LinkedHashMap<String, Item> items = new LinkedHashMap<>();
    private long revision;
    private long turnChanged;
    String activeTurn = "";
    private String latestTurn = "";
    String diff = "";
    String latestStatus = "";
    long totalTokens;
    long latestRequestTokens;
    long contextWindow;

    public record Merge(String oldest, boolean overlap, int count, boolean changed) {}

    public record RenderRow(String id, String turnId, String type, String title, String text, String detail, String status,
                            boolean settled, boolean outputDeferred, boolean clipped, boolean fromHistory, long startedAtMs,
                            long revision, List<ConversationQuestions.Question> questions,
                            List<ConversationQuestions.Reply> questionReplies, boolean questionFallback) {}

    public record View(List<RenderRow> rows, String activeTurn, String latestTurn, String latestStatus, String diff,
                       long totalTokens, long latestRequestTokens, long contextWindow) {}

    /** Freezes the mutable reducer for UI observers without copying unchanged output. */
    public View view() {
        List<RenderRow> rows = new ArrayList<>();
        for (Item item : items.values()) {
            if (item.type.equals("reasoning") && item.text.length() == 0 && !item.outputDeferred) continue;
            rows.add(item.render());
        }
        return new View(Collections.unmodifiableList(rows), activeTurn, latestTurn, latestStatus, diff, totalTokens,
            latestRequestTokens, contextWindow);
    }

    public boolean accept(String method, JSONObject params) {
        return apply(method, params) != null;
    }

    public RenderRow renderedItem(String id) {
        Item item = items.get(id);
        return item == null ? null : item.render();
    }

    public boolean hasQuestionReply(String id, int index, String title) {
        for (Item item : items.values()) {
            for (ConversationQuestions.Reply reply : item.questionReplies) {
                if (reply.itemId().equals(id) && reply.index() == index && reply.question().equals(title)) return true;
            }
        }
        return false;
    }

    public JSONObject cacheSnapshot() { return snapshot().json(); }

    private record SavedItem(String id, String turn, String type, String title, String text, String detail,
                             String status, boolean deferred, boolean seen, boolean deltaOnly, boolean settled,
                             boolean clipped, long startedAt, List<ConversationQuestions.Question> questions) {
        JSONObject json() {
            return Json.of("id", id, "turn", turn, "type", type, "title", title, "text", text, "detail", detail,
                "status", status, "deferred", deferred, "seen", seen, "deltaOnly", deltaOnly,
                "settled", settled, "clipped", clipped, "startedAt", startedAt,
                "questions", questions.isEmpty() ? null : ConversationQuestions.toJson(questions));
        }
    }

    record Snapshot(List<SavedItem> items, String activeTurn, String latestTurn, String latestStatus, String diff,
                    long totalTokens, long latestRequestTokens, long contextWindow, boolean trimmed) {
        JSONObject json() {
            JSONArray rows = new JSONArray();
            for (SavedItem item : items) rows.put(item.json());
            return Json.of("rows", rows, "activeTurn", activeTurn, "latestTurn", latestTurn,
                "latestStatus", latestStatus, "diff", diff, "totalTokens", totalTokens,
                "latestRequestTokens", latestRequestTokens, "contextWindow", contextWindow,
                "trimmed", trimmed);
        }

        boolean contains(String id) {
            for (SavedItem item : items) if (item.id.equals(id)) return true;
            return false;
        }

    }

    Snapshot snapshot() {
        List<Item> all = new ArrayList<>(items.values());
        List<SavedItem> saved = new ArrayList<>();
        int budget = CACHE_TOTAL_CHARS;
        for (int i = all.size() - 1; i >= 0 && saved.size() < CACHE_ROWS && budget > 256; i--) {
            Item item = all.get(i);
            int keep = Math.min(item.text.length(), Math.min(CACHE_ITEM_CHARS, budget));
            int questionChars = 0;
            for (ConversationQuestions.Question question : item.questions) {
                questionChars += question.title().length() + 64;
                for (String option : question.options()) questionChars += option.length() + 8;
            }
            List<ConversationQuestions.Question> questions = questionChars <= budget - keep ? item.questions : Collections.emptyList();
            saved.add(new SavedItem(item.id, item.turn, item.type, item.title, item.text.substring(0, keep),
                truncate(item.detail, 768), item.status, item.outputDeferred, item.nativeSeen, item.deltaOnly,
                item.settled, item.clipped || keep < item.text.length(), item.startedAtMs, questions));
            budget -= keep + Math.min(item.detail.length(), 768) + 180 + (questions.isEmpty() ? 0 : questionChars);
        }
        Collections.reverse(saved);
        return new Snapshot(saved, activeTurn, latestTurn, latestStatus, truncate(diff, 16_000),
            totalTokens, latestRequestTokens, contextWindow, saved.size() < all.size());
    }

    public void restore(JSONObject cache) {
        LinkedHashMap<String, Item> saved = new LinkedHashMap<>();
        for (JSONObject row : Json.rows(cache.optJSONArray("rows"))) {
            String id = Json.string(row, "id");
            String type = Json.string(row, "type");
            if (id.isEmpty() || type.isEmpty() || saved.size() >= CACHE_ROWS) continue;
            Item item = new Item(id, Json.string(row, "turn"), type, Json.first(Json.string(row, "title"), label(type)));
            item.put(Json.string(row, "text"));
            item.questions = ConversationQuestions.read(row.optJSONArray("questions"));
            item.detail = Json.string(row, "detail");
            item.status = Json.string(row, "status");
            item.outputDeferred = row.optBoolean("deferred");
            item.nativeSeen = row.optBoolean("seen");
            item.deltaOnly = row.optBoolean("deltaOnly");
            item.settled = row.optBoolean("settled");
            item.clipped = row.optBoolean("clipped");
            item.startedAtMs = row.optLong("startedAt");
            saved.put(id, item);
        }
        saved.putAll(items);
        items.clear();
        items.putAll(saved);
        if (turnChanged == 0) {
            activeTurn = Json.string(cache, "activeTurn");
            latestTurn = Json.string(cache, "latestTurn");
            latestStatus = Json.string(cache, "latestStatus");
            diff = Json.first(diff, Json.string(cache, "diff"));
            if (totalTokens == 0) totalTokens = cache.optLong("totalTokens");
            if (latestRequestTokens == 0) latestRequestTokens = cache.optLong("latestRequestTokens");
            if (contextWindow == 0) contextWindow = cache.optLong("contextWindow");
        }
    }

    public void clear() {
        items.clear();
        activeTurn = latestTurn = latestStatus = diff = "";
        totalTokens = latestRequestTokens = contextWindow = 0;
        turnChanged = ++revision;
    }

    public boolean hasTurn(String id) {
        for (Item item : items.values()) if (item.turn.equals(id)) return true;
        return false;
    }

    public boolean isBeforeTurn(String first, String last) {
        boolean sawFirst = false;
        for (Item item : items.values()) {
            if (item.turn.equals(first)) sawFirst = true;
            if (item.turn.equals(last)) return sawFirst;
        }
        return false;
    }

    public List<String> unfinishedItems(String turn, int maximum) {
        List<String> unfinished = new ArrayList<>();
        for (Item item : items.values()) {
            if (item.nativeSeen && !item.settled && !item.chat() && item.turn.equals(turn)) unfinished.add(item.id);
            if (unfinished.size() >= maximum) return unfinished;
        }
        return unfinished;
    }

    public void keepThroughTurn(String id) {
        boolean reached = false;
        var iter = items.values().iterator();
        while (iter.hasNext()) {
            Item item = iter.next();
            if (item.turn.equals(id)) reached = true;
            else if (reached) iter.remove();
        }
        diff = "";
    }

    public long revision() { return revision; }

    public void syncLatestTurn(JSONObject turn, long requested) {
        String id = Json.string(turn, "id");
        if (id.isEmpty() || turnChanged > requested) return;
        latestTurn = id;
        latestStatus = Json.string(turn, "status");
        activeTurn = latestStatus.equals("inProgress") ? id : "";
    }

    public Merge mergeEntries(List<JSONObject> descendingEntries, String before, long requested) {
        List<JSONObject> chronological = new ArrayList<>(descendingEntries);
        Collections.reverse(chronological);
        LinkedHashMap<String, Item> fetched = new LinkedHashMap<>();
        boolean overlap = false;
        boolean changed = false;
        for (JSONObject entry : chronological) {
            Item item = fromEntry(entry);
            if (item == null) continue;
            Item previous = items.get(item.id);
            overlap |= previous != null && previous.nativeSeen;
            Item merged = reconcile(item, previous, requested);
            changed |= !equalItem(previous, merged);
            fetched.put(item.id, merged);
        }
        if (fetched.isEmpty()) return new Merge("", overlap, 0, changed);
        String anchor = before;
        if (anchor.isEmpty()) {
            for (Item previous : items.values()) {
                if (fetched.containsKey(previous.id) || !previous.nativeSeen) {
                    anchor = previous.id;
                    break;
                }
            }
        }
        LinkedHashMap<String, Item> merged = new LinkedHashMap<>();
        boolean inserted = false;
        for (Item item : items.values()) {
            if (!inserted && (item.id.equals(anchor) || fetched.containsKey(item.id))) {
                merged.putAll(fetched);
                inserted = true;
            }
            if (!fetched.containsKey(item.id)) merged.put(item.id, item);
        }
        if (!inserted) merged.putAll(fetched);
        items.clear();
        items.putAll(merged);
        return new Merge(fetched.keySet().iterator().next(), overlap, fetched.size(), changed);
    }

    public boolean mergeUpdates(List<JSONObject> entries, long requested) {
        boolean changed = false;
        for (JSONObject entry : entries) {
            Item incoming = fromEntry(entry);
            if (incoming == null) continue;
            Item existing = items.get(incoming.id);
            Item merged = reconcile(incoming, existing, requested);
            changed |= !equalItem(existing, merged);
            items.put(merged.id, merged);
        }
        return changed;
    }

    private static Item fromEntry(JSONObject entry) {
        JSONObject raw = entry.optJSONObject("item");
        String status = Json.string(raw, "status");
        boolean completed = !entry.isNull("completedAtMs") || status.equals("completed")
            || status.equals("failed") || status.equals("declined");
        Item item = read(raw, Json.string(entry, "turnId"), completed);
        if (item != null) {
            item.nativeSeen = true;
            item.startedAtMs = entry.optLong("startedAtMs");
            item.outputDeferred = !entry.isNull("outputDeferred");
        }
        return item;
    }

    private static boolean equalItem(Item left, Item right) {
        return left == right || (left != null && right.title.equals(left.title) && right.type.equals(left.type)
            && right.turn.equals(left.turn) && right.detail.equals(left.detail) && right.status.equals(left.status)
            && right.settled == left.settled && right.nativeSeen == left.nativeSeen && right.startedAtMs == left.startedAtMs
            && right.outputDeferred == left.outputDeferred && right.clipped == left.clipped
            && right.questions.equals(left.questions)
            && right.text.toString().contentEquals(left.text));
    }

    public boolean hasNativeItems() {
        for (Item item : items.values()) if (item.nativeSeen) return true;
        return false;
    }

    private static Item reconcile(Item fetched, Item current, long requested) {
        if (current == null) return fetched;
        boolean mutated = current.changed > requested;
        String prefix = fetched.text.toString();
        String rendered = current.text.toString();
        if (fetched.outputDeferred && !rendered.isEmpty() && !current.outputDeferred) {
            fetched.put(rendered);
            fetched.outputDeferred = false;
            fetched.clipped = current.clipped;
        } else if (mutated && current.settled) {
            current.nativeSeen = true;
            return current;
        } else if (mutated && !fetched.settled) {
            if (rendered.startsWith(prefix)) {
                fetched.put(rendered);
                fetched.clipped = current.clipped;
            } else if (!prefix.startsWith(rendered) && current.deltaOnly) {
                String combined = stitch(prefix, rendered);
                fetched.put(combined);
            } else if (!prefix.startsWith(rendered)) {
                fetched.put(rendered);
                fetched.clipped = current.clipped;
            }
            if (!current.status.isEmpty()) fetched.status = current.status;
        }
        fetched.changed = current.changed;
        if (fetched.startedAtMs == 0) fetched.startedAtMs = current.startedAtMs;
        fetched.summarizedPart = current.summarizedPart;
        return fetched;
    }

    private static String stitch(String base, String tail) {
        for (int overlap = Math.min(MAX_STREAM_OVERLAP, Math.min(base.length(), tail.length())); overlap > 0; overlap--) {
            if (base.regionMatches(base.length() - overlap, tail, 0, overlap)) return base + tail.substring(overlap);
        }
        return base + tail;
    }

    List<Item> display(String page) {
        ArrayList<Item> visible = new ArrayList<>();
        for (Item item : items.values()) {
            boolean include = page.equals("conversation") ? item.chat() || item.type.equals("commandExecution")
                : page.equals("chat") == item.chat();
            if (item.type.equals("reasoning") && item.text.length() == 0 && !item.outputDeferred) continue;
            if (include) visible.add(item);
        }
        return visible;
    }

    List<Item> search(String query) {
        ArrayList<Item> results = new ArrayList<>();
        String term = query.trim().toLowerCase(java.util.Locale.ROOT);
        if (term.isEmpty()) return results;
        for (Item item : items.values()) {
            if (item.title.toLowerCase(java.util.Locale.ROOT).contains(term)
                || item.detail.toLowerCase(java.util.Locale.ROOT).contains(term)
                || item.displayText().toString().toLowerCase(java.util.Locale.ROOT).contains(term)) results.add(item);
            if (results.size() >= 100) break;
        }
        return results;
    }

    public String latestTurn() { return latestTurn; }
    public String activeTurn() { return activeTurn; }

    Item at(String id) {
        return items.get(id);
    }

    public void sent(String userId, String text) {
        if (items.containsKey(userId)) return;
        Item item = new Item(userId, activeTurn, "userMessage", "你");
        item.put(text);
        items.put(userId, item);
    }

    Item apply(String method, JSONObject params) {
        if (params == null) return null;
        String turnId = Json.string(params, "turnId");
        if (method.equals("turn/started") || method.equals("turn/completed")) {
            JSONObject turn = params.optJSONObject("turn");
            turnId = Json.first(Json.string(turn, "id"), turnId);
            if (method.equals("turn/started")) {
                activeTurn = turnId;
                latestTurn = turnId;
                latestStatus = "inProgress";
                diff = "";
                totalTokens = latestRequestTokens = contextWindow = 0;
            } else if (latestTurn.isEmpty() || latestTurn.equals(turnId)) {
                if (activeTurn.equals(turnId)) activeTurn = "";
                latestStatus = Json.first(Json.string(turn, "status"), "completed");
            }
            turnChanged = ++revision;
            return null;
        }
        if (method.equals("turn/diff/updated")) {
            if (latestTurn.isEmpty() || latestTurn.equals(turnId)) diff = truncate(Json.string(params, "diff"), MAX_TEXT * 2);
            return null;
        }
        if (method.equals("thread/tokenUsage/updated")) {
            JSONObject usage = params.optJSONObject("tokenUsage");
            JSONObject total = usage == null ? null : usage.optJSONObject("total");
            if (total != null && (latestTurn.isEmpty() || latestTurn.equals(turnId))) {
                totalTokens = total.optLong("totalTokens");
                JSONObject last = usage.optJSONObject("last");
                latestRequestTokens = last == null ? 0 : last.optLong("totalTokens");
                contextWindow = usage.optLong("modelContextWindow");
            }
            return null;
        }
        if (method.equals("item/started") || method.equals("item/completed")) {
            Item read = read(params.optJSONObject("item"), turnId, method.equals("item/completed"));
            if (read == null) return null;
            Item old = items.get(read.id);
            if (old != null) {
                read.nativeSeen = old.nativeSeen;
                read.startedAtMs = old.startedAtMs;
                if (read.text.length() == 0) read.append(old.text.toString());
            }
            read.changed = ++revision;
            items.put(read.id, read);
            return read;
        }
        if (method.equals("item/fileChange/patchUpdated")) {
            String id = Json.string(params, "itemId");
            if (id.isEmpty()) return null;
            Item item = items.get(id);
            if (item == null) {
                item = new Item(id, turnId, "fileChange", "文件变更");
                items.put(id, item);
            }
            item.put(patchText(params.optJSONArray("changes")));
            if (!item.settled) item.status = "inProgress";
            item.changed = ++revision;
            return item;
        }
        if (method.equals("turn/plan/updated")) {
            String id = "plan/" + turnId;
            Item plan = items.get(id);
            if (plan == null) {
                plan = new Item(id, turnId, "plan", "执行计划");
                items.put(id, plan);
            }
            StringBuilder body = new StringBuilder(Json.string(params, "explanation"));
            for (JSONObject step : Json.rows(params.optJSONArray("plan"))) {
                body.append("\n")
                    .append(switch (Json.string(step, "status")) {
                        case "completed" -> "✓ ";
                        case "inProgress" -> "→ ";
                        default -> "○ ";
                    })
                    .append(Json.string(step, "step"));
            }
            plan.put(body.toString().trim());
            plan.changed = ++revision;
            return plan;
        }
        String type = switch (method) {
            case "item/agentMessage/delta" -> "agentMessage";
            case "item/reasoning/summaryTextDelta" -> "reasoning";
            case "item/plan/delta" -> "plan";
            case "item/commandExecution/outputDelta" -> "commandExecution";
            case "item/fileChange/outputDelta" -> "fileChange";
            case "item/mcpToolCall/progress" -> "mcpToolCall";
            default -> "";
        };
        String itemId = Json.string(params, "itemId");
        if (type.isEmpty() || itemId.isEmpty()) return null;
        Item item = items.get(itemId);
        if (item == null) {
            item = new Item(itemId, turnId, type, label(type));
            item.deltaOnly = true;
            items.put(itemId, item);
        }
        if (item.settled) return null;
        if (method.equals("item/reasoning/summaryTextDelta")) {
            int section = params.optInt("summaryIndex", 0);
            if (section > item.summarizedPart && item.summarizedPart >= 0 && item.text.length() > 0) item.append("\n\n");
            item.summarizedPart = Math.max(section, item.summarizedPart);
        }
        String contribution = method.equals("item/mcpToolCall/progress")
            ? Json.string(params, "message") + "\n" : Json.string(params, "delta");
        item.append(contribution);
        item.changed = ++revision;
        return item;
    }

    private static Item read(JSONObject raw, String turn, boolean completed) {
        if (raw == null) return null;
        String type = Json.string(raw, "type");
        String id = Json.string(raw, "id");
        if (type.equals("userMessage")) id = Json.first(Json.string(raw, "clientId"), id);
        if (type.isEmpty() || id.isEmpty()) return null;
        Item item = new Item(id, turn, type, label(type));
        item.settled = completed;
        item.status = Json.string(raw, "status");
        switch (type) {
            case "userMessage" -> item.put(inputs(raw.optJSONArray("content")));
            case "agentMessage" -> {
                item.put(Json.string(raw, "text"));
                if (Json.string(raw, "delivery").equals("async") && ConversationQuestions.isAsyncItem(id)) {
                    item.questions = ConversationQuestions.read(raw.optJSONArray("questions"));
                }
            }
            case "plan" -> item.put(Json.string(raw, "text"));
            case "reasoning" -> item.put(strings(raw.optJSONArray("summary")));
            case "commandExecution" -> {
                item.detail = truncate(Json.string(raw, "command"), 4_096);
                item.put(Json.string(raw, "aggregatedOutput"));
                if (!raw.isNull("exitCode")) item.status = Json.mapStatus(item.status) + " · " + raw.optInt("exitCode");
            }
            case "fileChange" -> item.put(patchText(raw.optJSONArray("changes")));
            case "mcpToolCall", "dynamicToolCall" -> {
                item.detail = Json.string(raw, "tool");
                if (!Json.string(raw, "server").isEmpty()) item.detail = Json.string(raw, "server") + " / " + item.detail;
                item.put(Json.first(Json.string(raw, "error"), Json.string(raw, "result")));
            }
            case "imageView", "imageGeneration" -> item.detail = Json.first(Json.string(raw, "path"), "图像");
            case "webSearch" -> item.detail = Json.string(raw, "query");
            case "subAgentActivity", "collabAgentToolCall" -> item.detail =
                Json.first(Json.string(raw, "message"), Json.string(raw, "tool"));
            default -> {
                if (!completed) item.status = Json.first(item.status, "inProgress");
            }
        }
        return item;
    }

    private static String patchText(JSONArray changes) {
        StringBuilder body = new StringBuilder();
        for (JSONObject change : Json.rows(changes)) {
            body.append(Json.string(change, "path")).append("\n");
            String patch = Json.string(change, "diff");
            if (!patch.isEmpty()) body.append(truncate(patch, 36_000)).append("\n");
            if (body.length() >= MAX_TEXT) break;
        }
        return body.toString();
    }

    static String inputs(JSONArray values) {
        StringBuilder result = new StringBuilder();
        for (JSONObject item : Json.rows(values)) {
            if (result.length() > 0) result.append("\n");
            switch (Json.string(item, "type")) {
                case "text" -> result.append(Json.string(item, "text"));
                case "image", "localImage" -> result.append("▧ 图片");
                case "audio", "localAudio" -> result.append("♪ 音频");
                case "file" -> result.append("▤ ").append(Json.first(Json.string(item, "name"), "附件"));
                default -> result.append(Json.first(Json.string(item, "name"), Json.string(item, "type")));
            }
            if (result.length() >= MAX_TEXT) break;
        }
        return truncate(result.toString(), MAX_TEXT);
    }

    private static String strings(JSONArray values) {
        StringBuilder result = new StringBuilder();
        if (values != null) {
            for (int i = 0; i < values.length(); i++) {
                if (i > 0) result.append("\n");
                result.append(values.optString(i));
                if (result.length() >= MAX_TEXT) break;
            }
        }
        return truncate(result.toString(), MAX_TEXT);
    }

    static String truncate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "\n…";
    }

    static String label(String type) {
        return switch (type) {
            case "userMessage" -> "你";
            case "agentMessage" -> "Codex";
            case "commandExecution" -> "终端命令";
            case "fileChange" -> "文件变更";
            case "reasoning" -> "处理摘要";
            case "plan" -> "执行计划";
            case "mcpToolCall", "dynamicToolCall" -> "工具调用";
            case "imageView", "imageGeneration" -> "图像";
            case "webSearch" -> "网页检索";
            case "collabAgentToolCall", "subAgentActivity" -> "子任务";
            case "contextCompaction" -> "整理会话上下文";
            case "enteredReviewMode", "exitedReviewMode" -> "代码审查";
            case "sleep" -> "等待";
            default -> "任务活动";
        };
    }
}
