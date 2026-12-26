package local.codex.remote;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.AbstractList;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.regex.Pattern;

public final class Timeline {
    private static final int MAX_TEXT = 131_072;
    private static final int MAX_STREAM_OVERLAP = 2_048;
    private static final int CACHE_ROWS = 200;
    private static final int CACHE_TOTAL_CHARS = 152_000;
    private static final int CACHE_ITEM_CHARS = 30_000;
    private static final int CONVERSATION_CACHE_ROWS = 4_000;
    private static final int CONVERSATION_CACHE_CHARS = 900_000;
    private static final int RETAINED_IMAGE_CHARS = 6_000_000;
    private static final String ATTACHMENT_PREFIX = "手机发送的附件（本地路径）：";
    private static final Pattern ATTACHMENT_BASENAME = Pattern.compile(
        "^([a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})-([\\p{L}\\p{N}_-]+\\.(?:[a-z0-9]+|env\\.example))$",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern DRIVE_PATH = Pattern.compile("^[A-Za-z]:/.*$");

    static final class Item {
        final String id;
        final String turn;
        final String type;
        String title;
        String detail = "";
        String status = "";
        String phase = "";
        boolean outputDeferred;
        boolean nativeSeen;
        boolean deltaOnly;
        boolean settled;
        // A later message ends the visual stream, but late deltas and the final
        // native text must still be accepted until the real completion arrives.
        boolean superseded;
        boolean clipped;
        long changed;
        long startedAtMs;
        Integer exitCode;
        String body;
        int summarizedPart = -1;
        final StringBuilder text = new StringBuilder();
        List<ConversationQuestions.Question> questions = Collections.emptyList();
        List<ConversationQuestions.Reply> questionReplies = Collections.emptyList();
        List<FilePatch> fileChanges = Collections.emptyList();
        List<MessageMedia> media = Collections.emptyList();
        List<Integer> bridgeAttachmentOffsets;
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
            boolean done = settled || superseded;
            if (rendered == null || rendered.revision() != changed || rendered.fromHistory() != nativeSeen || rendered.settled() != done) {
                String display = displayText().toString();
                rendered = new RenderRow(id, turn, type, title, display, detail, status, done,
                    outputDeferred, clipped, nativeSeen, startedAtMs, changed, questions, questionReplies,
                    ConversationQuestions.isQuestionFallback(text, questions),
                    body == null || !questionReplies.isEmpty() ? display : body, exitCode, fileChanges, media, phase);
            }
            return rendered;
        }
    }

    private final LinkedHashMap<String, Item> items = new LinkedHashMap<>();
    private final Map<String, Integer> rowOffsets = new HashMap<>();
    private final Set<String> changedRows = new HashSet<>();
    private RowView rowView = new RowView(Collections.emptyList(), 0);
    private boolean changedOrder = true;
    private long revision;
    private long turnChanged;
    String activeTurn = "";
    private String latestTurn = "";
    private String awaitingInitialUser = "";
    String diff = "";
    String latestStatus = "";
    long totalTokens;
    long latestRequestTokens;
    long contextWindow;

    public record Merge(String oldest, boolean overlap, int count, boolean changed) {}

    public record RenderRow(String id, String turnId, String type, String title, String text, String detail, String status,
                            boolean settled, boolean outputDeferred, boolean clipped, boolean fromHistory, long startedAtMs,
                            long revision, List<ConversationQuestions.Question> questions,
                            List<ConversationQuestions.Reply> questionReplies, boolean questionFallback, String bodyText,
                            Integer exitCode, List<FilePatch> fileChanges, List<MessageMedia> media, String phase) {}

    public record FilePatch(String path, String diff) {}

    public record MessageMedia(String kind, String name, String imageData, String filePath, String sourceItem, int sourceIndex) {
        public MessageMedia(String kind, String name, String imageData) { this(kind, name, imageData, "", "", -1); }
        public MessageMedia {
            if (!"image".equals(kind) || !safeInlineImage(imageData)) imageData = "";
        }

        @Override public String toString() { return "MessageMedia(" + kind + ")"; }
    }

    public record View(List<RenderRow> rows, String activeTurn, String latestTurn, String latestStatus, String diff,
                       long totalTokens, long latestRequestTokens, long contextWindow) {}

    /** Freezes the mutable reducer for UI observers without copying unchanged output. */
    public View view() {
        if (!changedOrder) {
            for (String id : changedRows) {
                if (visible(items.get(id)) != rowOffsets.containsKey(id)) {
                    changedOrder = true;
                    break;
                }
            }
        }
        if (changedOrder) {
            rowOffsets.clear();
            Map<String, Item> latestChat = new HashMap<>();
            for (Item item : items.values()) {
                if (!item.chat() || item.turn.isEmpty()) continue;
                item.superseded = false;
                Item prior = latestChat.put(item.turn, item);
                if (prior != null && prior.type.equals("agentMessage")) prior.superseded = true;
            }
            List<RenderRow[]> chunks = new ArrayList<>();
            int size = 0;
            for (Item item : items.values()) {
                if (!visible(item)) continue;
                int index = size % RowView.CHUNK_SIZE;
                if (index == 0) chunks.add(new RenderRow[RowView.CHUNK_SIZE]);
                chunks.get(chunks.size() - 1)[index] = item.render();
                rowOffsets.put(item.id, size++);
            }
            rowView = new RowView(chunks, size);
            changedOrder = false;
        } else if (!changedRows.isEmpty()) {
            List<RenderRow[]> chunks = new ArrayList<>(rowView.chunks);
            for (String id : changedRows) {
                Integer offset = rowOffsets.get(id);
                if (offset == null) continue;
                int chunk = offset / RowView.CHUNK_SIZE;
                RenderRow[] rows = chunks.get(chunk);
                if (rows == rowView.chunks.get(chunk)) {
                    rows = rows.clone();
                    chunks.set(chunk, rows);
                }
                rows[offset % RowView.CHUNK_SIZE] = items.get(id).render();
            }
            rowView = new RowView(chunks, rowView.size());
        }
        changedRows.clear();
        return new View(rowView, activeTurn, latestTurn, latestStatus, diff, totalTokens,
            latestRequestTokens, contextWindow);
    }

    private static boolean visible(Item item) {
        return item != null && (!item.type.equals("reasoning") || item.text.length() > 0 || item.outputDeferred);
    }

    private void putItem(Item item) {
        Item previous = items.put(item.id, item);
        if (previous == null || !previous.type.equals(item.type) || !previous.turn.equals(item.turn)) changedOrder = true;
        else item.superseded = previous.superseded;
        changedRows.add(item.id);
    }

    private void markItem(Item item) {
        item.changed = ++revision;
        changedRows.add(item.id);
    }

    private static final class RowView extends AbstractList<RenderRow> implements RandomAccess {
        private static final int CHUNK_SIZE = 64;
        private final List<RenderRow[]> chunks;
        private final int size;

        private RowView(List<RenderRow[]> chunks, int size) {
            this.chunks = chunks;
            this.size = size;
        }

        @Override public RenderRow get(int index) {
            if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index + " of " + size);
            return chunks.get(index / CHUNK_SIZE)[index % CHUNK_SIZE];
        }

        @Override public int size() { return size; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof RowView rows)) return super.equals(other);
            if (size != rows.size) return false;
            for (int i = 0; i < chunks.size(); i++) {
                if (!Arrays.equals(chunks.get(i), rows.chunks.get(i))) return false;
            }
            return true;
        }
    }

    /** Immutable snapshots share unchanged chunks. Never infer equality from IDs or text length. */
    public static boolean sameRowPrefix(List<RenderRow> left, List<RenderRow> right, int length) {
        if (length < 0 || length > left.size() || length > right.size()) return false;
        if (left == right) return true;
        int offset = 0;
        if (left instanceof RowView a && right instanceof RowView b) {
            while (offset + RowView.CHUNK_SIZE <= length) {
                int index = offset / RowView.CHUNK_SIZE;
                if (a.chunks.get(index) != b.chunks.get(index)) return false;
                offset += RowView.CHUNK_SIZE;
            }
        }
        for (; offset < length; offset++) if (left.get(offset) != right.get(offset)) return false;
        return true;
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
                             boolean clipped, long startedAt, List<ConversationQuestions.Question> questions,
                             List<Integer> bridgeAttachmentOffsets, String phase) {
        static SavedItem read(JSONObject row, String id, String type) {
            JSONArray offsets = row.optJSONArray("bridgeAttachmentOffsets");
            List<Integer> positions = null;
            if (offsets != null) {
                positions = new ArrayList<>();
                for (int i = 0; i < offsets.length(); i++) positions.add(offsets.optInt(i, -1));
                positions = Collections.unmodifiableList(positions);
            }
            return new SavedItem(id, Json.string(row, "turn"), type, Json.string(row, "title"),
                Json.string(row, "text"), Json.string(row, "detail"), Json.string(row, "status"),
                row.optBoolean("deferred"), row.optBoolean("seen"), row.optBoolean("deltaOnly"),
                row.optBoolean("settled"), row.optBoolean("clipped"), row.optLong("startedAt"),
                ConversationQuestions.read(row.optJSONArray("questions")), positions, Json.string(row, "phase"));
        }

        long retainedCharacters() {
            long size = 180L + id.length() + turn.length() + type.length() + title.length() + text.length()
                + detail.length() + status.length();
            for (ConversationQuestions.Question question : questions) {
                size += 64L + question.title().length();
                for (String option : question.options()) size += 8L + option.length();
            }
            if (bridgeAttachmentOffsets != null) size += 10L * bridgeAttachmentOffsets.size();
            return size;
        }

        Item restore() {
            Item item = new Item(id, turn, type, Json.first(title, label(type)));
            item.put(text);
            if (type.equals("userMessage")) restoreAttachmentProjection(item, bridgeAttachmentOffsets);
            item.questions = questions;
            item.detail = detail;
            item.status = status;
            item.phase = phase;
            if (type.equals("commandExecution")) item.exitCode = cachedExitCode(status);
            item.outputDeferred = deferred;
            item.nativeSeen = seen;
            item.deltaOnly = deltaOnly;
            item.settled = settled;
            item.clipped = clipped;
            item.startedAtMs = startedAt;
            return item;
        }

        JSONObject json() {
            return Json.of("id", id, "turn", turn, "type", type, "title", title, "text", text, "detail", detail,
                "status", status, "deferred", deferred, "seen", seen, "deltaOnly", deltaOnly,
                "settled", settled, "clipped", clipped, "startedAt", startedAt, "phase", phase.isEmpty() ? null : phase,
                "questions", questions.isEmpty() ? null : ConversationQuestions.toJson(questions),
                "bridgeAttachmentOffsets", bridgeAttachmentOffsets == null ? null : new JSONArray(bridgeAttachmentOffsets));
        }
    }

    public record Snapshot(List<SavedItem> items, String activeTurn, String latestTurn, String latestStatus, String diff,
                           long totalTokens, long latestRequestTokens, long contextWindow, boolean trimmed) {
        public Snapshot {
            items = Collections.unmodifiableList(new ArrayList<>(items));
        }

        public long retainedCharacters() {
            long size = (long) activeTurn.length() + latestTurn.length() + latestStatus.length() + diff.length();
            for (SavedItem item : items) size += item.retainedCharacters();
            return size;
        }

        public static Snapshot read(JSONObject cache) {
            LinkedHashMap<String, SavedItem> saved = new LinkedHashMap<>();
            for (JSONObject row : Json.rows(cache.optJSONArray("rows"))) {
                String id = Json.string(row, "id");
                String type = Json.string(row, "type");
                if (id.isEmpty() || type.isEmpty() || saved.size() >= CONVERSATION_CACHE_ROWS) continue;
                saved.put(id, SavedItem.read(row, id, type));
            }
            return new Snapshot(new ArrayList<>(saved.values()), Json.string(cache, "activeTurn"),
                Json.string(cache, "latestTurn"), Json.string(cache, "latestStatus"), Json.string(cache, "diff"),
                cache.optLong("totalTokens"), cache.optLong("latestRequestTokens"), cache.optLong("contextWindow"),
                cache.optBoolean("trimmed"));
        }

        public JSONObject json() {
            JSONArray rows = new JSONArray();
            for (SavedItem item : items) rows.put(item.json());
            return Json.of("rows", rows, "activeTurn", activeTurn, "latestTurn", latestTurn,
                "latestStatus", latestStatus, "diff", diff, "totalTokens", totalTokens,
                "latestRequestTokens", latestRequestTokens, "contextWindow", contextWindow,
                "trimmed", trimmed);
        }

        public boolean contains(String id) {
            for (SavedItem item : items) if (item.id.equals(id)) return true;
            return false;
        }

        public Snapshot conversationOnly() {
            List<SavedItem> text = new ArrayList<>();
            for (SavedItem item : items) if (item.type.equals("userMessage") || item.type.equals("agentMessage")) text.add(item);
            return new Snapshot(text, activeTurn, latestTurn, latestStatus, "", totalTokens, latestRequestTokens, contextWindow, trimmed);
        }

    }

    public Snapshot snapshot() {
        return snapshot(false);
    }

    public Snapshot conversationSnapshot() {
        return snapshot(true);
    }

    private Snapshot snapshot(boolean conversationOnly) {
        int rowLimit = conversationOnly ? CONVERSATION_CACHE_ROWS : CACHE_ROWS;
        int budget = conversationOnly ? CONVERSATION_CACHE_CHARS : CACHE_TOTAL_CHARS;
        var recent = new ArrayDeque<Item>(Math.min(items.size(), rowLimit));
        int eligible = 0;
        for (Item item : items.values()) {
            if (conversationOnly && !item.chat()) continue;
            eligible++;
            if (recent.size() == rowLimit) recent.removeFirst();
            recent.addLast(item);
        }
        List<SavedItem> saved = new ArrayList<>(recent.size());
        for (var rows = recent.descendingIterator(); rows.hasNext() && budget > 256;) {
            Item item = rows.next();
            int keep = Math.min(item.text.length(), Math.min(conversationOnly ? MAX_TEXT : CACHE_ITEM_CHARS, budget));
            // Keep whole conversation messages; a trimmed cache resumes from the desktop.
            if (conversationOnly && keep < item.text.length()) {
                break;
            }
            int questionChars = 0;
            for (ConversationQuestions.Question question : item.questions) {
                questionChars += question.title().length() + 64;
                for (String option : question.options()) questionChars += option.length() + 8;
            }
            List<ConversationQuestions.Question> questions = questionChars <= budget - keep ? item.questions : Collections.emptyList();
            saved.add(new SavedItem(item.id, item.turn, item.type, item.title, item.text.substring(0, keep),
                truncate(item.detail, 768), item.status, item.outputDeferred, item.nativeSeen, item.deltaOnly,
                item.settled, item.clipped || keep < item.text.length(), item.startedAtMs, questions,
                item.bridgeAttachmentOffsets, item.phase));
            budget -= keep + Math.min(item.detail.length(), 768) + 180 + (questions.isEmpty() ? 0 : questionChars);
        }
        Collections.reverse(saved);
        return new Snapshot(saved, activeTurn, latestTurn, latestStatus, conversationOnly ? "" : truncate(diff, 16_000),
            totalTokens, latestRequestTokens, contextWindow, saved.size() < eligible);
    }

    public void restore(JSONObject cache) {
        restore(Snapshot.read(cache));
    }

    public void restore(Snapshot snapshot) {
        LinkedHashMap<String, Item> saved = new LinkedHashMap<>();
        for (SavedItem row : snapshot.items()) saved.put(row.id(), row.restore());
        saved.putAll(items);
        items.clear();
        items.putAll(saved);
        changedOrder = true;
        if (turnChanged == 0) {
            activeTurn = snapshot.activeTurn();
            latestTurn = snapshot.latestTurn();
            latestStatus = snapshot.latestStatus();
            if ("cancelled".equals(latestStatus) || "interrupted".equals(latestStatus)) latestStatus = "unverified";
            diff = Json.first(diff, snapshot.diff());
            if (totalTokens == 0) totalTokens = snapshot.totalTokens();
            if (latestRequestTokens == 0) latestRequestTokens = snapshot.latestRequestTokens();
            if (contextWindow == 0) contextWindow = snapshot.contextWindow();
        }
    }

    public void clear() {
        items.clear();
        changedOrder = true;
        activeTurn = latestTurn = latestStatus = diff = awaitingInitialUser = "";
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
            else if (reached) {
                iter.remove();
                changedOrder = true;
            }
        }
        diff = "";
    }

    public long revision() { return revision; }

    public static boolean isRunningStatus(String status) {
        return "active".equals(status) || "inProgress".equals(status)
            || "in_progress".equals(status) || "running".equals(status);
    }

    public static boolean terminal(String status) {
        return "completed".equals(status) || "failed".equals(status) || "interrupted".equals(status);
    }

    public static String historyStatus(JSONObject turn) {
        String status = Json.string(turn, "status");
        // A reconstructed interrupted summary with no completion timestamp
        // can belong to a writer on a different connection.
        if ("interrupted".equals(status) && turn.optLong("completedAt") <= 0) return "unverified";
        return terminal(status) || isRunningStatus(status) ? status : "unverified";
    }

    public void syncLatestTurn(JSONObject turn, long requested) {
        String id = Json.string(turn, "id");
        if (id.isEmpty() || turnChanged > requested) return;
        if (id.equals(latestTurn) && terminal(latestStatus)) return;
        latestTurn = id;
        latestStatus = historyStatus(turn);
        activeTurn = isRunningStatus(latestStatus) ? id : "";
    }

    public boolean confirmThreadStatus(String status, long requested) {
        if (turnChanged > requested) return false;
        if (!isRunningStatus(status)) {
            activeTurn = "";
            if (isRunningStatus(latestStatus)) latestStatus = "unverified";
        }
        return true;
    }

    public Merge mergeEntries(List<JSONObject> descendingEntries, String before, long requested) {
        return mergeEntries(descendingEntries, before, requested, true);
    }

    public boolean mergeLiveTail(List<JSONObject> descendingEntries, long requested) {
        return mergeEntries(descendingEntries, "", requested, false).changed();
    }

    private Merge mergeEntries(List<JSONObject> descendingEntries, String before, long requested, boolean anchorToHistory) {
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
            // A concurrent delta invalidates only its own snapshot. Other rows
            // in the page may be the only source of missed progress messages.
            Item merged = !anchorToHistory && previous != null && previous.changed > requested
                ? previous : reconcile(item, previous, requested);
            changed |= !equalItem(previous, merged);
            fetched.put(item.id, merged);
        }
        if (fetched.isEmpty()) return new Merge("", overlap, 0, changed);
        // A partial page may contain the replies on either side of an unindexed phone
        // message. Merge at shared IDs instead of moving the entire page ahead of it.
        LinkedHashMap<String, Item> merged = new LinkedHashMap<>();
        ArrayDeque<Item> pending = new ArrayDeque<>(fetched.values());
        int shared = 0;
        for (String id : fetched.keySet()) if (items.containsKey(id)) shared++;
        boolean anchored = false;
        for (Item item : items.values()) {
            if (fetched.containsKey(item.id)) {
                shared--;
                anchored = true;
                if (!merged.containsKey(item.id)) {
                    while (!pending.isEmpty()) {
                        Item next = pending.removeFirst();
                        merged.put(next.id, next);
                        if (next.id.equals(item.id)) break;
                    }
                }
                continue;
            }
            if (shared == 0 && !pending.isEmpty()) {
                // A new tail can arrive before any older phone message is indexed.
                // In that case the first unindexed row may belong to a much older turn.
                Item head = pending.peekFirst();
                boolean livePage = !activeTurn.isEmpty() && activeTurn.equals(head.turn);
                boolean insertHere = anchored || item.id.equals(before) ||
                    (before.isEmpty() && anchorToHistory && (livePage
                        ? item.turn.equals(activeTurn) && head.type.equals("userMessage")
                        : !item.nativeSeen && !head.turn.equals(latestTurn)));
                if (insertHere) {
                    // Leave a phone prompt or steer ahead of new output from its turn.
                    while (!pending.isEmpty()) {
                        Item next = pending.peekFirst();
                        if (before.isEmpty() && item.type.equals("userMessage") && !item.turn.isEmpty() &&
                            item.turn.equals(next.turn) && !next.type.equals("userMessage")) break;
                        pending.removeFirst();
                        merged.put(next.id, next);
                    }
                    anchored = true;
                }
            }
            merged.put(item.id, item);
        }
        for (Item next : pending) merged.put(next.id, next);
        if (!changed && !new ArrayList<>(items.keySet()).equals(new ArrayList<>(merged.keySet()))) changed = true;
        items.clear();
        items.putAll(merged);
        changedOrder = true;
        boundRetainedImageData();
        return new Merge(fetched.keySet().iterator().next(), overlap, fetched.size(), changed);
    }

    // Replace only slots covered by a contiguous desktop scan. Local prompts,
    // live deltas and tool rows outside the scan retain their positions.
    public boolean orderConversation(Set<String> newestFirst) {
        ArrayDeque<Item> ordered = new ArrayDeque<>();
        for (String id : newestFirst) {
            Item item = items.get(id);
            if (item != null && item.chat()) ordered.addFirst(item);
        }
        if (ordered.size() < 2) return false;
        boolean moved = false;
        LinkedHashMap<String, Item> result = new LinkedHashMap<>();
        for (Item item : items.values()) {
            Item next = item.chat() && newestFirst.contains(item.id) ? ordered.removeFirst() : item;
            moved |= next != item;
            result.put(next.id, next);
        }
        if (moved) {
            items.clear();
            items.putAll(result);
            changedOrder = true;
        }
        return moved;
    }

    public boolean mergeUpdates(List<JSONObject> entries, long requested) {
        boolean changed = false;
        for (JSONObject entry : entries) {
            Item incoming = fromEntry(entry);
            if (incoming == null) continue;
            Item existing = items.get(incoming.id);
            Item merged = reconcile(incoming, existing, requested);
            changed |= !equalItem(existing, merged);
            putItem(merged);
        }
        if (changed) boundRetainedImageData();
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
            && right.phase.equals(left.phase)
            && right.settled == left.settled && right.nativeSeen == left.nativeSeen && right.startedAtMs == left.startedAtMs
            && right.outputDeferred == left.outputDeferred && right.clipped == left.clipped
            && right.questions.equals(left.questions) && right.fileChanges.equals(left.fileChanges)
            && right.media.equals(left.media) && Objects.equals(right.exitCode, left.exitCode)
            && Objects.equals(right.body, left.body)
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
        // Quiet-stream polls can trail the last delta even when no event raced the request.
        boolean stalePartial = !fetched.settled && (current.settled ||
            (rendered.length() > prefix.length() && rendered.startsWith(prefix)));
        if (current.type.equals("agentMessage") && !rendered.isEmpty() && (prefix.isEmpty() || stalePartial)) {
            fetched.put(rendered);
            fetched.clipped = current.clipped;
            if (current.settled) {
                fetched.settled = true;
                fetched.status = current.status;
            }
        } else if (fetched.outputDeferred && !rendered.isEmpty() && !current.outputDeferred) {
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
        if (fetched.phase.isEmpty()) fetched.phase = current.phase;
        if (fetched.startedAtMs == 0) fetched.startedAtMs = current.startedAtMs;
        fetched.summarizedPart = current.summarizedPart;
        retainUserText(fetched, current);
        inheritMedia(fetched, current);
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
        sent(userId, text, Collections.emptyList());
    }

    public void sent(String userId, String body, List<MessageMedia> media) {
        sent(userId, activeTurn, body, media, false, "");
    }

    public String lastChatItemInTurn(String turn) {
        String result = "";
        for (Item item : items.values()) {
            if (item.turn.equals(turn) && item.chat()) result = item.id;
        }
        return result;
    }

    public void sent(String userId, String turn, String body, List<MessageMedia> media, boolean startsTurn, String after) {
        Item existing = items.get(userId);
        if (existing != null) {
            if (existing.type.equals("userMessage") && !body.isBlank() && existing.render().bodyText().isBlank()) {
                if (existing.text.length() == 0) existing.put(body);
                existing.body = body;
                markItem(existing);
            }
            if (existing.type.equals("userMessage") && !media.isEmpty()) {
                existing.media = Collections.unmodifiableList(new ArrayList<>(media));
                existing.body = body;
                markItem(existing);
                boundRetainedImageData();
            }
            if (existing.type.equals("userMessage") && existing.turn.equals(turn)) placeSentItem(existing, startsTurn, after);
            return;
        }
        Item item = new Item(userId, turn, "userMessage", "你");
        item.startedAtMs = System.currentTimeMillis();
        item.put(body);
        item.bridgeAttachmentOffsets = Collections.emptyList();
        if (!media.isEmpty()) {
            item.media = Collections.unmodifiableList(new ArrayList<>(media));
            item.body = body;
        }
        putItem(item);
        placeSentItem(item, startsTurn, after);
        if (!media.isEmpty()) boundRetainedImageData();
    }

    private void placeSentItem(Item message, boolean startsTurn, String after) {
        if (message.turn.isEmpty() || !startsTurn && after.isEmpty()) return;
        if (startsTurn && message.turn.equals(awaitingInitialUser)) awaitingInitialUser = "";
        LinkedHashMap<String, Item> ordered = new LinkedHashMap<>();
        for (Item item : items.values()) {
            if (item.id.equals(message.id)) continue;
            if (startsTurn && item.turn.equals(message.turn)) ordered.putIfAbsent(message.id, message);
            ordered.put(item.id, item);
            if (!startsTurn && item.id.equals(after) && item.turn.equals(message.turn)) ordered.put(message.id, message);
        }
        if (!ordered.containsKey(message.id)) return;
        items.clear();
        items.putAll(ordered);
        changedOrder = true;
    }

    Item apply(String method, JSONObject params) {
        if (params == null) return null;
        String turnId = Json.string(params, "turnId");
        if (method.equals("turn/started") || method.equals("turn/completed")) {
            JSONObject turn = params.optJSONObject("turn");
            turnId = Json.first(Json.string(turn, "id"), turnId);
            if (turnId.isEmpty() || (turnId.equals(latestTurn) && terminal(latestStatus))) return null;
            if (method.equals("turn/started")) {
                if (!turnId.equals(latestTurn)) {
                    awaitingInitialUser = turnId;
                    for (Item item : items.values()) {
                        if (item.turn.equals(turnId) && item.type.equals("userMessage")) {
                            awaitingInitialUser = "";
                            break;
                        }
                    }
                }
                activeTurn = turnId;
                latestTurn = turnId;
                latestStatus = "inProgress";
                diff = "";
                totalTokens = latestRequestTokens = contextWindow = 0;
            } else if (latestTurn.isEmpty() || latestTurn.equals(turnId)) {
                String outcome = Json.string(turn, "status");
                if (!terminal(outcome)) return null;
                latestTurn = turnId;
                activeTurn = "";
                latestStatus = outcome;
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
            read.startedAtMs = params.optLong("startedAtMs");
            if (read.startedAtMs <= 0 && old != null) read.startedAtMs = old.startedAtMs;
            if (read.startedAtMs <= 0 && method.equals("item/started")) read.startedAtMs = System.currentTimeMillis();
            if (old != null) {
                read.nativeSeen = old.nativeSeen;
                if (read.phase.isEmpty()) read.phase = old.phase;
                retainUserText(read, old);
                if (read.text.length() == 0 || read.type.equals("agentMessage") &&
                        old.text.length() > read.text.length() && old.text.toString().startsWith(read.text.toString())) {
                    read.put(old.text.toString());
                }
                if (old.settled && read.type.equals("agentMessage") && method.equals("item/started")) return old;
                inheritMedia(read, old);
            }
            markItem(read);
            putItem(read);
            if (read.type.equals("userMessage") && !read.turn.isEmpty() && read.turn.equals(awaitingInitialUser)) {
                placeSentItem(read, true, "");
            }
            if (!read.media.isEmpty()) boundRetainedImageData();
            return read;
        }
        if (method.equals("item/fileChange/patchUpdated")) {
            String id = Json.string(params, "itemId");
            if (id.isEmpty()) return null;
            Item item = items.get(id);
            if (item == null) {
                item = new Item(id, turnId, "fileChange", "文件变更");
                putItem(item);
            }
            item.fileChanges = patches(params.optJSONArray("changes"));
            item.put(patchText(item.fileChanges));
            if (!item.settled) item.status = "inProgress";
            markItem(item);
            return item;
        }
        if (method.equals("turn/plan/updated")) {
            String id = "plan/" + turnId;
            Item plan = items.get(id);
            if (plan == null) {
                plan = new Item(id, turnId, "plan", "执行计划");
                putItem(plan);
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
            markItem(plan);
            return plan;
        }
        String contribution = method.equals("item/mcpToolCall/progress")
            ? Json.string(params, "message") + "\n" : Json.string(params, "delta");
        return appendDelta(method, turnId, Json.string(params, "itemId"), contribution, params.optInt("summaryIndex", 0));
    }

    public boolean acceptDelta(String method, String turnId, String itemId, String contribution, int summaryIndex) {
        return appendDelta(method, turnId, itemId, contribution, summaryIndex) != null;
    }

    private Item appendDelta(String method, String turnId, String itemId, String contribution, int summaryIndex) {
        String type = switch (method) {
            case "item/agentMessage/delta" -> "agentMessage";
            case "item/reasoning/summaryTextDelta" -> "reasoning";
            case "item/plan/delta" -> "plan";
            case "item/commandExecution/outputDelta" -> "commandExecution";
            case "item/fileChange/outputDelta" -> "fileChange";
            case "item/mcpToolCall/progress" -> "mcpToolCall";
            default -> "";
        };
        if (type.isEmpty() || itemId.isEmpty()) return null;
        Item item = items.get(itemId);
        if (item == null) {
            item = new Item(itemId, turnId, type, label(type));
            item.deltaOnly = true;
            putItem(item);
        }
        if (item.settled || !turnId.equals(item.turn)) return null;
        if (!turnId.isEmpty() && turnId.equals(latestTurn) && "unverified".equals(latestStatus)) {
            activeTurn = turnId;
            latestStatus = "inProgress";
            turnChanged = ++revision;
        }
        if (method.equals("item/reasoning/summaryTextDelta")) {
            if (summaryIndex > item.summarizedPart && item.summarizedPart >= 0 && item.text.length() > 0) item.append("\n\n");
            item.summarizedPart = Math.max(summaryIndex, item.summarizedPart);
        }
        item.append(contribution);
        markItem(item);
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
            case "userMessage" -> {
                JSONArray content = raw.optJSONArray("content");
                item.put(inputs(content));
                collectUserPresentation(item, content, Json.string(raw, "id"));
            }
            case "agentMessage" -> {
                item.phase = Json.string(raw, "phase");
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
                if (!raw.isNull("exitCode")) {
                    item.exitCode = raw.optInt("exitCode");
                    item.status = Json.mapStatus(item.status) + " · " + item.exitCode;
                }
            }
            case "fileChange" -> {
                item.fileChanges = patches(raw.optJSONArray("changes"));
                item.put(patchText(item.fileChanges));
            }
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

    private static List<FilePatch> patches(JSONArray changes) {
        List<FilePatch> result = new ArrayList<>();
        int budget = MAX_TEXT;
        for (JSONObject change : Json.rows(changes)) {
            String path = Json.string(change, "path");
            String diff = truncate(Json.string(change, "diff"), 36_000);
            result.add(new FilePatch(path, diff));
            budget -= path.length() + diff.length() + 2;
            if (budget <= 0) break;
        }
        return Collections.unmodifiableList(result);
    }

    private static String patchText(List<FilePatch> changes) {
        StringBuilder body = new StringBuilder();
        for (FilePatch change : changes) {
            body.append(change.path()).append("\n");
            if (!change.diff().isEmpty()) body.append(change.diff()).append("\n");
            if (body.length() >= MAX_TEXT) break;
        }
        return body.toString();
    }

    private static Integer cachedExitCode(String status) {
        int separator = status.lastIndexOf(" · ");
        if (separator < 0) return null;
        try { return Integer.valueOf(status.substring(separator + 3)); }
        catch (NumberFormatException invalid) { return null; }
    }

    private static boolean safeInlineImage(String data) {
        return data != null && data.length() <= 600_000 && (data.startsWith("data:image/png;base64,")
            || data.startsWith("data:image/jpeg;base64,") || data.startsWith("data:image/webp;base64,"));
    }

    private record BridgeAttachment(String operationId, String name, String path) {}

    private static BridgeAttachment bridgeAttachment(String line) {
        if (!line.startsWith(ATTACHMENT_PREFIX) || line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) return null;
        String encoded = line.substring(ATTACHMENT_PREFIX.length());
        if (encoded.length() < 2 || encoded.charAt(0) != '"' || encoded.charAt(encoded.length() - 1) != '"') return null;
        try {
            JSONTokener tokens = new JSONTokener(encoded);
            if (!(tokens.nextValue() instanceof String path) || tokens.nextClean() != 0 ||
                path.chars().anyMatch(Character::isISOControl)) return null;
            String normalized = path.replace('\\', '/');
            if (!normalized.startsWith("/") && !DRIVE_PATH.matcher(normalized).matches()) return null;
            int separator = normalized.lastIndexOf('/');
            if (separator < 1 || !normalized.substring(0, separator).endsWith("/.codex-remote-attachments")) return null;
            var file = ATTACHMENT_BASENAME.matcher(normalized.substring(separator + 1));
            if (!file.matches() || file.group(2).isBlank()) return null;
            return new BridgeAttachment(file.group(1), file.group(2), path);
        } catch (JSONException invalid) { return null; }
    }

    private static boolean numberedAttachmentGroup(BridgeAttachment document, List<BridgeAttachment> documents) {
        int position = 0;
        for (BridgeAttachment related : documents) {
            if (related.operationId().equalsIgnoreCase(document.operationId()) && !related.name().startsWith(++position + "-")) return false;
        }
        return position > 1;
    }

    private static MessageMedia documentMedia(BridgeAttachment file, List<BridgeAttachment> files) {
        String name = file.name();
        if (numberedAttachmentGroup(file, files)) name = name.substring(name.indexOf('-') + 1);
        return new MessageMedia("file", name, "", file.path(), "", -1);
    }

    private static void collectUserPresentation(Item row, JSONArray values, String sourceId) {
        List<JSONObject> entries = Json.rows(values);
        Map<Integer, BridgeAttachment> documents = new LinkedHashMap<>();
        for (int index = 0; index < entries.size(); index++) {
            JSONObject value = entries.get(index);
            if (!"text".equals(Json.string(value, "type"))) continue;
            BridgeAttachment document = bridgeAttachment(Json.string(value, "text"));
            if (document != null) documents.put(index, document);
        }
        List<BridgeAttachment> files = new ArrayList<>(documents.values());
        List<MessageMedia> result = new ArrayList<>();
        List<Integer> offsets = new ArrayList<>();
        StringBuilder body = new StringBuilder();
        int position = 0;
        for (int index = 0; index < entries.size(); index++) {
            JSONObject value = entries.get(index);
            if (position != 0) position++;
            String source = inputText(value);
            BridgeAttachment document = documents.get(index);
            if (document != null) {
                offsets.add(position);
                result.add(documentMedia(document, files));
                position += source.length();
                continue;
            }
            switch (Json.string(value, "type")) {
                case "image" -> result.add(new MessageMedia("image", "图片", Json.string(value, "url"), "", sourceId, index));
                case "localImage" -> result.add(new MessageMedia("image", "图片", "", "", sourceId, index));
                case "audio", "localAudio" -> result.add(new MessageMedia("audio", "音频", "", "", sourceId, index));
                case "file" -> result.add(new MessageMedia("file", Json.first(Json.string(value, "name"), "附件"), "", "", sourceId, index));
                default -> {
                    if (body.length() > 0) body.append('\n');
                    body.append(source);
                }
            }
            position += source.length();
            if (position >= MAX_TEXT) break;
        }
        row.bridgeAttachmentOffsets = Collections.unmodifiableList(offsets);
        row.media = Collections.unmodifiableList(result);
        if (!result.isEmpty()) row.body = truncate(body.toString(), MAX_TEXT);
    }

    private static void restoreAttachmentProjection(Item row, List<Integer> storedOffsets) {
        if (storedOffsets != null && storedOffsets.isEmpty()) {
            row.bridgeAttachmentOffsets = Collections.emptyList();
            return;
        }
        String[] lines = row.text.toString().split("\n", -1);
        int[] offsets = new int[lines.length];
        for (int index = 1; index < lines.length; index++) offsets[index] = offsets[index - 1] + lines[index - 1].length() + 1;
        Map<Integer, BridgeAttachment> documents = new LinkedHashMap<>();
        if (storedOffsets != null) {
            Set<Integer> stored = new HashSet<>(storedOffsets);
            for (int index = 0; index < lines.length; index++) {
                BridgeAttachment document = stored.contains(offsets[index]) ? bridgeAttachment(lines[index]) : null;
                if (document != null) documents.put(index, document);
            }
        } else {
            // Old encrypted snapshots flatten content items. Recover only exact references
            // at the end of the message, interleaved with the legacy attachment labels.
            int first = lines.length;
            while (first > 0) {
                String line = lines[first - 1];
                if (!line.isEmpty() && !line.equals("▧ 图片") && !line.equals("♪ 音频") &&
                    !line.startsWith("▤ ") && bridgeAttachment(line) == null) break;
                first--;
            }
            for (int index = first; index < lines.length; index++) {
                BridgeAttachment document = bridgeAttachment(lines[index]);
                if (document != null) documents.put(index, document);
            }
        }
        List<Integer> confirmedOffsets = new ArrayList<>();
        for (int index : documents.keySet()) confirmedOffsets.add(offsets[index]);
        row.bridgeAttachmentOffsets = Collections.unmodifiableList(confirmedOffsets);
        if (documents.isEmpty()) return;
        List<BridgeAttachment> files = new ArrayList<>(documents.values());
        List<MessageMedia> media = new ArrayList<>();
        List<String> body = new ArrayList<>();
        for (int index = 0; index < lines.length; index++) {
            BridgeAttachment file = documents.get(index);
            if (file == null) body.add(lines[index]); else media.add(documentMedia(file, files));
        }
        row.body = String.join("\n", body);
        row.media = Collections.unmodifiableList(media);
    }

    private static void retainUserText(Item row, Item previous) {
        if (!row.type.equals("userMessage") || !previous.type.equals("userMessage")) return;
        // Acknowledgements and deferred history sometimes carry only the ID or media.
        if (row.text.length() == 0 && previous.text.length() > 0) {
            row.put(previous.text.toString());
            row.bridgeAttachmentOffsets = previous.bridgeAttachmentOffsets;
            row.body = previous.body;
        } else if (row.body != null && row.body.isBlank() && !previous.render().bodyText().isBlank()) {
            row.body = previous.render().bodyText();
        }
    }

    private static void inheritMedia(Item row, Item previous) {
        if (previous.media.isEmpty() || !row.type.equals("userMessage")) return;
        boolean previousPreview = previous.media.stream().anyMatch(media -> !media.imageData().isEmpty());
        boolean nextPreview = row.media.stream().anyMatch(media -> !media.imageData().isEmpty());
        if (row.media.isEmpty() || previousPreview && !nextPreview) {
            row.media = previous.media;
            if (row.body == null) row.body = previous.body;
        }
    }

    private void boundRetainedImageData() {
        List<Item> chronological = new ArrayList<>(items.values());
        int remaining = RETAINED_IMAGE_CHARS;
        for (int rowIndex = chronological.size() - 1; rowIndex >= 0; rowIndex--) {
            Item row = chronological.get(rowIndex);
            List<MessageMedia> adjusted = null;
            for (int index = 0; index < row.media.size(); index++) {
                MessageMedia media = row.media.get(index);
                int length = media.imageData().length();
                if (length <= remaining) remaining -= length;
                else {
                    if (adjusted == null) adjusted = new ArrayList<>(row.media);
                    adjusted.set(index, new MessageMedia(media.kind(), media.name(), "", media.filePath(), media.sourceItem(), media.sourceIndex()));
                }
            }
            if (adjusted != null) {
                row.media = Collections.unmodifiableList(adjusted);
                row.rendered = null;
                changedRows.add(row.id);
            }
        }
    }

    private static String inputText(JSONObject item) {
        return switch (Json.string(item, "type")) {
            case "text" -> Json.string(item, "text");
            case "image", "localImage" -> "▧ 图片";
            case "audio", "localAudio" -> "♪ 音频";
            case "file" -> "▤ " + Json.first(Json.string(item, "name"), "附件");
            default -> Json.first(Json.string(item, "name"), Json.string(item, "type"));
        };
    }

    public static String inputs(JSONArray values) {
        StringBuilder result = new StringBuilder();
        for (JSONObject item : Json.rows(values)) {
            if (result.length() > 0) result.append("\n");
            result.append(inputText(item));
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
