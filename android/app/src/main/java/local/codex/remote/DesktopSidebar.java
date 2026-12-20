package local.codex.remote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

public final class DesktopSidebar {
    public static final String GET = "remote/sidebar/get";
    public static final String CHANGED = "remote/sidebar/changed";
    private static final int MAX_DEPTH = 32;
    private static final int MAX_NODES = 20_000;

    public interface Node {
        String label();
        String locationPart();
    }

    public record Folder(String key, String label, boolean expanded, List<Node> children) implements Node {
        @Override public String locationPart() { return "folder:" + key; }
    }

    public record Thread(String threadId, String label, String projectId, String status, long updatedAt, ThreadAttention attention) implements Node {
        public Thread(String threadId, String label, String projectId, String status, long updatedAt) {
            this(threadId, label, projectId, status, updatedAt, ThreadAttention.NONE);
        }
        @Override public String locationPart() { return "thread:" + threadId; }
    }

    record Row(Node node, String location, int depth, boolean expanded) {}

    private final String revision;
    private final String source;
    private final String warning;
    private final List<Node> roots;
    private final Map<String, Thread> threads;
    private final Map<String, String> projectLabels;
    private final List<Thread> recent;

    private DesktopSidebar(String revision, String source, String warning, List<Node> roots) {
        this.revision = revision;
        this.source = source;
        this.warning = warning;
        this.roots = roots;
        Map<String, Thread> found = new LinkedHashMap<>();
        Map<String, String> labels = new LinkedHashMap<>();
        index(roots, found, labels, MAX_NODES);
        threads = Collections.unmodifiableMap(found);
        projectLabels = Collections.unmodifiableMap(labels);
        List<Thread> ordered = new ArrayList<>(found.values());
        ordered.sort(Comparator.comparingLong(Thread::updatedAt).reversed());
        recent = Collections.unmodifiableList(ordered);
    }

    public String revision() { return revision; }
    public String warning() { return warning; }
    Set<String> threadIds() { return threads.keySet(); }
    Thread thread(String id) { return threads.get(id); }
    public String projectLabel(String id) { return projectLabels.getOrDefault(id, ""); }
    public Map<String, String> projects() { return projectLabels; }
    public List<Thread> recent() { return recent; }
    public List<Node> roots() { return roots; }

    public boolean isPinned(String id) {
        for (Node root : roots) {
            if (root instanceof Folder folder && "pinned".equals(folder.key())) {
                return folder.children().stream().anyMatch(child ->
                    child instanceof Thread thread && id.equals(thread.threadId()));
            }
        }
        return false;
    }

    public static DesktopSidebar parse(JSONObject response) {
        return apply(null, response);
    }

    public static DesktopSidebar apply(DesktopSidebar base, JSONObject response) {
        if (response == null || response.optInt("version") != 1) throw invalid();
        String revision = required(response, "revision");
        JSONArray roots = response.optJSONArray("roots");
        JSONArray patches = response.optJSONArray("patches");
        if (response.optBoolean("unchanged")) {
            if (base == null || !revision.equals(base.revision) || roots != null || patches != null) throw invalid();
            return base;
        }
        String source = Json.string(response, "source");
        String warning = Json.string(response, "warning");
        if (warning.isEmpty() && "native-fallback".equals(source)) warning = "部分桌面目录暂不可读。";
        Parser parser = new Parser();
        if (roots != null && patches == null) {
            return new DesktopSidebar(revision, source, warning, parser.read(roots, 0));
        }
        if (base == null || roots != null || patches == null || patches.length() > MAX_NODES
            || !base.revision.equals(required(response, "baseRevision"))) throw invalid();
        List<Node> updated = base.roots;
        for (int index = 0; index < patches.length(); index++) {
            JSONObject patch = patches.optJSONObject(index);
            if (patch == null) throw invalid();
            List<String> path = keys(patch.optJSONArray("path"), MAX_DEPTH);
            List<String> order = keys(patch.optJSONArray("order"), MAX_NODES);
            List<Node> changes = parser.read(patch.optJSONArray("nodes"), path.size());
            updated = replace(updated, path, 0, order, changes);
        }
        return new DesktopSidebar(revision, source, warning, updated);
    }

    public JSONObject snapshot() {
        return Json.of("version", 1, "revision", revision, "source", source, "warning", warning, "roots", encode(roots));
    }

    private static JSONArray encode(List<Node> nodes) {
        JSONArray rows = new JSONArray();
        for (Node node : nodes) {
            if (node instanceof Folder folder) {
                rows.put(Json.of("kind", "folder", "key", folder.key(), "label", folder.label(),
                    "expanded", folder.expanded(), "children", encode(folder.children())));
            } else if (node instanceof Thread thread) {
                rows.put(Json.of("kind", "thread", "threadId", thread.threadId(), "label", thread.label(),
                    "projectId", thread.projectId(), "status", thread.attention().status(thread.status()),
                    "updatedAt", thread.updatedAt()));
            }
        }
        return rows;
    }

    private static List<String> keys(JSONArray values, int limit) {
        if (values == null || values.length() > limit) throw invalid();
        List<String> keys = new ArrayList<>(values.length());
        for (int index = 0; index < values.length(); index++) {
            if (!(values.opt(index) instanceof String key) || key.isEmpty()) throw invalid();
            keys.add(key);
        }
        return keys;
    }

    private static String siblingKey(Node node) {
        return node instanceof Folder folder ? folder.key() : node.locationPart();
    }

    private static List<Node> replace(List<Node> siblings, List<String> path, int depth,
                                      List<String> order, List<Node> changes) {
        if (depth < path.size()) {
            int found = -1;
            for (int index = 0; index < siblings.size(); index++) {
                if (siblings.get(index) instanceof Folder folder && folder.key().equals(path.get(depth))) {
                    if (found >= 0) throw invalid();
                    found = index;
                }
            }
            if (found < 0) throw invalid();
            Folder folder = (Folder) siblings.get(found);
            List<Node> updated = new ArrayList<>(siblings);
            updated.set(found, new Folder(folder.key(), folder.label(), folder.expanded(),
                replace(folder.children(), path, depth + 1, order, changes)));
            return Collections.unmodifiableList(updated);
        }
        Map<String, Node> nodes = new HashMap<>();
        for (Node existing : siblings) {
            if (nodes.put(siblingKey(existing), existing) != null) throw invalid();
        }
        Map<String, Node> changed = new HashMap<>();
        for (Node entry : changes) {
            if (changed.put(siblingKey(entry), entry) != null) throw invalid();
        }
        nodes.putAll(changed);
        List<Node> updated = new ArrayList<>(order.size());
        for (String key : order) {
            Node child = nodes.remove(key);
            if (child == null) throw invalid();
            changed.remove(key);
            updated.add(child);
        }
        if (!changed.isEmpty()) throw invalid();
        return Collections.unmodifiableList(updated);
    }

    private static int index(List<Node> nodes, Map<String, Thread> threads, Map<String, String> labels, int remaining) {
        for (Node node : nodes) {
            if (--remaining < 0) throw invalid();
            if (node instanceof Folder folder) {
                String key = folder.key();
                if (key.startsWith("project:")) labels.putIfAbsent(key.substring(8), folder.label());
                else if (key.startsWith("pinned-project:")) labels.putIfAbsent(key.substring(15), folder.label());
                remaining = index(folder.children(), threads, labels, remaining);
            } else if (node instanceof Thread thread) {
                threads.merge(thread.threadId(), thread, (first, duplicate) -> new Thread(first.threadId(), first.label(),
                    Json.first(first.projectId(), duplicate.projectId()), Json.first(first.status(), duplicate.status()),
                    Math.max(first.updatedAt(), duplicate.updatedAt()),
                    first.status().isEmpty() ? duplicate.attention() : first.attention()));
            }
        }
        return remaining;
    }

    List<Row> rows(String query, Map<String, Boolean> expansion, boolean keepEmptyFolders,
                   Predicate<Thread> threadFilter, Predicate<Thread> metadataMatches) {
        String term = query.trim().toLowerCase(Locale.ROOT);
        List<Row> result = new ArrayList<>();
        new Projection(term, expansion, keepEmptyFolders, threadFilter, metadataMatches, result)
            .append(roots, "", 0, true, term.isEmpty());
        return result;
    }

    private record Projection(String term, Map<String, Boolean> expansion, boolean keepEmptyFolders,
                              Predicate<Thread> threadFilter, Predicate<Thread> metadataMatches,
                              List<Row> result) {
        boolean append(List<Node> nodes, String ancestor, int depth, boolean render, boolean ancestorMatches) {
            Map<String, Integer> occurrences = new HashMap<>();
            boolean hasMatches = false;
            for (Node node : nodes) {
                String part = node.locationPart();
                int occurrence = occurrences.merge(part, 1, Integer::sum);
                String location = ancestor + "/" + part.length() + ":" + part + "#" + occurrence;
                boolean matches = ancestorMatches || node.label().toLowerCase(Locale.ROOT).contains(term);
                if (node instanceof Thread thread) {
                    if (threadFilter.test(thread) && (matches || metadataMatches.test(thread))) {
                        if (render) result.add(new Row(thread, location, depth, false));
                        hasMatches = true;
                    }
                } else if (node instanceof Folder folder) {
                    boolean expanded = !term.isEmpty() || !keepEmptyFolders
                        || expansion.getOrDefault(folder.key(), folder.expanded());
                    int position = result.size();
                    if (render) result.add(null);
                    boolean childMatches = append(folder.children(), location, depth + 1, render && expanded, matches);
                    boolean include = childMatches || (keepEmptyFolders && matches);
                    if (render) {
                        if (include) result.set(position, new Row(folder, location, depth, expanded));
                        else result.remove(position);
                    }
                    hasMatches |= include;
                }
            }
            return hasMatches;
        }
    }

    private static String required(JSONObject item, String field) {
        Object value = item.opt(field);
        if (!(value instanceof String string) || string.trim().isEmpty()) throw invalid();
        return string;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("电脑返回的目录格式无效。");
    }

    private static final class Parser {
        private int remaining = MAX_NODES;

        List<Node> read(JSONArray items, int depth) {
            if (items == null || depth > MAX_DEPTH || items.length() > remaining) throw invalid();
            List<Node> nodes = new ArrayList<>(items.length());
            for (int index = 0; index < items.length(); index++) {
                JSONObject item = items.optJSONObject(index);
                if (item == null || --remaining < 0) throw invalid();
                String label = required(item, "label");
                switch (required(item, "kind")) {
                    case "folder" -> {
                        if (!(item.opt("expanded") instanceof Boolean expanded)) throw invalid();
                        nodes.add(new Folder(required(item, "key"), label, expanded,
                            read(item.optJSONArray("children"), depth + 1)));
                    }
                    case "thread" -> nodes.add(new Thread(required(item, "threadId"), label,
                        Json.string(item, "projectId"), Json.string(item.optJSONObject("status"), "type"),
                        Math.max(0, item.optLong("updatedAt")), ThreadAttention.from(item.optJSONObject("status"))));
                    default -> throw invalid();
                }
            }
            return Collections.unmodifiableList(nodes);
        }
    }
}
