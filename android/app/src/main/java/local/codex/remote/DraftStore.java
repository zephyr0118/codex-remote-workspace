package local.codex.remote;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Keeps recent text drafts in the encrypted cache belonging to the paired desktop. */
final class DraftStore {
    private static final String RECORD = "drafts-v1";
    private static final int MAX_DRAFTS = 20;
    private static final int PERSISTED_CHARACTERS = 280_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, String> drafts = new LinkedHashMap<>();
    private final Set<String> editedBeforeLoad = new HashSet<>();
    private final Runnable persist = this::flush;
    private EncryptedCache cache;
    private boolean loading;
    private boolean dirty;

    void setCache(EncryptedCache next, Runnable ready) {
        if (cache == next) return;
        main.removeCallbacks(persist);
        drafts.clear();
        editedBeforeLoad.clear();
        cache = next;
        dirty = false;
        loading = next != null;
        if (!loading) return;

        next.read(RECORD, saved -> {
            if (cache != next) return;
            Map<String, String> recentEdits = new LinkedHashMap<>(drafts);
            drafts.clear();
            if (saved != null) {
                saved.keys().forEachRemaining(id -> {
                    String text = saved.optString(id, "");
                    if (!editedBeforeLoad.contains(id) && !text.isEmpty()) drafts.put(id, text);
                });
            }
            drafts.putAll(recentEdits);
            trim();
            editedBeforeLoad.clear();
            loading = false;
            flush();
            ready.run();
        });
    }

    String get(String id) {
        return drafts.getOrDefault(id, "");
    }

    void remember(String id, String text) {
        if (id == null || id.isEmpty()) return;
        if (loading) editedBeforeLoad.add(id);
        if (get(id).equals(text) && !loading) return;
        drafts.remove(id);
        if (!text.isEmpty()) {
            drafts.put(id, text);
            trim();
        }
        dirty = true;
        main.removeCallbacks(persist);
        main.postDelayed(persist, 400);
    }

    void flush() {
        main.removeCallbacks(persist);
        if (loading || !dirty || cache == null) return;
        dirty = false;
        var entries = new ArrayList<>(drafts.entrySet());
        // Keep the newest drafts if the snapshot approaches the encrypted record limit.
        cache.write(RECORD, () -> {
            var retained = new ArrayList<Map.Entry<String, String>>();
            int remaining = PERSISTED_CHARACTERS;
            for (int i = entries.size() - 1; i >= 0; i--) {
                var entry = entries.get(i);
                if (entry.getValue().length() > remaining) continue;
                retained.add(entry);
                remaining -= entry.getValue().length();
            }
            Collections.reverse(retained);
            Map<String, String> snapshot = new LinkedHashMap<>();
            for (var entry : retained) snapshot.put(entry.getKey(), entry.getValue());
            return new JSONObject(snapshot);
        });
    }

    private void trim() {
        while (drafts.size() > MAX_DRAFTS) drafts.remove(drafts.keySet().iterator().next());
    }
}
