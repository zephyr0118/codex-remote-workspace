package local.codex.remote;

import static local.codex.remote.Ui.*;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.InputFilter;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.text.SimpleDateFormat;
import java.util.Date;

final class ChatScreen {
    private static final int HISTORY_LIMIT = 40;
    private static final int REPLAY_PAGES = 6;
    private static final int MAX_IMAGE_BYTES = 320_000;
    private static final int DRAW_CHARS = 45_000;
    private record Attachment(JSONObject input, String name, String details, Bitmap thumbnail, int bytes) {}
    private record SentAttachment(String name, String details, Bitmap thumbnail, String imageData) {}
    private record SentPayload(String text, List<SentAttachment> attachments) {}
    private final MainActivity app;
    private final Ui ui;
    private final Timeline timeline = new Timeline();
    private final JSONObject thread;
    private final TextView title;
    private final TextView status;
    private final TextView notice;
    private final TextView older;
    private final ImageButton send;
    private final ImageButton stop;
    private final HorizontalScrollView attachmentTray;
    private final LinearLayout attachmentCards;
    private final ImageButton picker;
    private final LinearLayout loadingControls;
    private final TextView[] tabs = new TextView[3];
    private final View[] tabIndicators = new View[3];
    private final LinearLayout approvals;
    private final ListView list;
    private final ScrollView diffScroll;
    private final TextView diffText;
    private final TextView diffFile;
    private final EditText composer;
    private final MessageAdapter adapter = new MessageAdapter();
    private final Set<String> dirty = new HashSet<>();
    private final Map<String, SentPayload> sentAttachments = new LinkedHashMap<>();
    private final Set<String> expandedCommands = new HashSet<>();
    private final SimpleDateFormat timeLabel = new SimpleDateFormat("MM-dd  HH:mm", Locale.getDefault());
    private final Runnable draw = this::render;
    private final Runnable delayedReload = () -> reload(false);
    private final Runnable saveCache = this::persistCache;
    private final EncryptedCache cache;

    final LinearLayout view;
    final String threadId;
    private String screen = "chat";
    private final List<Attachment> attachments = new ArrayList<>();
    private String model = "";
    private String effort = "";
    private String displayedDiff = "";
    private String diffSource = "";
    private String selectedDiff = "";
    private List<DiffPart> diffParts = new ArrayList<>();
    private boolean reading;
    private boolean sending;
    private boolean loadingImage;
    private boolean previewDecoding;
    private boolean closed;
    private boolean scheduled;
    private boolean rebuildRows = true;
    private boolean stickToEnd = true;
    private boolean timelineLoaded;
    private boolean renderingPending;
    private int historyGeneration;
    private boolean legacyHistory;
    private boolean nativeHistory;
    private boolean refreshAfterHistory;
    private String olderCursor = "";
    private String olderAnchor = "";
    private String gapCursor = "";
    private String gapAnchor = "";
    private String forwardCursor = "";
    private String savedMarker = "";
    private String desktopMarker = "";
    private String priorActiveTurn = "";
    private long latestStartedAt;
    private boolean cacheReady;
    private boolean reloadAfterCache;
    private boolean cacheStale;
    private boolean cacheDirty;
    private boolean cacheScheduled;
    private boolean needOlderCursor;
    private boolean resetOlderCursor;
    private long revertedSignal;
    private String seenEpoch = "";
    private long seenSequence;
    private boolean lostEventsWhileReadingCache;
    private record QueuedEvent(String method, JSONObject params, long sequence, String epoch) {}
    private final List<QueuedEvent> eventsWhileReadingCache = new ArrayList<>();

    ChatScreen(MainActivity app, JSONObject thread, String name, String draft) {
        this.app = app;
        this.ui = app.ui;
        this.thread = thread;
        threadId = Json.string(thread, "id");
        cache = app.cache();
        cacheReady = cache == null;
        view = ui.vertical();
        view.setFocusableInTouchMode(true);
        view.setBackgroundColor(BG);

        LinearLayout heading = ui.horizontal();
        ui.inset(heading, 12, 5, 12, 3);
        heading.addView(ui.icon(Symbol.BACK, "返回会话列表", TEXT, PANEL, () -> app.backToHome(false)));
        ui.hgap(heading, 7);
        LinearLayout names = ui.vertical();
        names.setBackground(ui.shape(PANEL, 25, 0));
        ui.inset(names, 14, 7, 14, 7);
        title = ui.bold(name.replace('\n', ' '), 16, TEXT);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(title, ui.whole());
        status = ui.text("", 12, MUTED);
        ui.inset(status, 0, 3, 0, 0);
        status.setMaxLines(1);
        status.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(status, ui.whole());
        heading.addView(names, ui.weight());
        ui.hgap(heading, 7);
        heading.addView(ui.icon(Symbol.MORE, "会话操作", TEXT, PANEL, this::actions));
        view.addView(heading, ui.whole());

        LinearLayout tabBar = ui.horizontal();
        ui.inset(tabBar, 14, 0, 14, 0);
        String[] labels = {"对话", "过程", "变更"};
        String[] codes = {"chat", "activity", "diff"};
        for (int i = 0; i < codes.length; i++) {
            String code = codes[i];
            LinearLayout item = ui.vertical();
            tabs[i] = ui.quietButton(labels[i], () -> showTab(code));
            ui.inset(tabs[i], 8, 6, 8, 6);
            item.addView(tabs[i], ui.whole());
            View marker = new View(app);
            marker.setBackground(ui.shape(ACCENT, 1, 0));
            var indicatorBounds = new LinearLayout.LayoutParams(ui.dp(20), ui.dp(2));
            indicatorBounds.gravity = Gravity.CENTER_HORIZONTAL;
            item.addView(marker, indicatorBounds);
            tabIndicators[i] = marker;
            tabBar.addView(item, new LinearLayout.LayoutParams(ui.dp(72), -2));
        }
        updateTabs();
        view.addView(tabBar, ui.whole());
        View divider = new View(app);
        divider.setBackgroundColor(LINE);
        view.addView(divider, new LinearLayout.LayoutParams(-1, ui.dp(1)));

        approvals = ui.vertical();
        ui.inset(approvals, 16, 4, 16, 0);
        approvals.setVisibility(View.GONE);
        view.addView(approvals, ui.whole());

        loadingControls = ui.horizontal();
        ui.inset(loadingControls, 20, 0, 14, 0);
        notice = ui.text("", 12, MUTED);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        loadingControls.addView(notice, ui.weight());
        older = ui.quietButton("更早消息", () -> reload(true));
        older.setVisibility(View.GONE);
        loadingControls.addView(older, ui.stand());
        view.addView(loadingControls, ui.whole());

        list = new ListView(app);
        ui.inset(list, 18, 10, 18, 14);
        list.setDivider(null);
        list.setClipToPadding(false);
        list.setAdapter(adapter);
        view.addView(list, ui.fill());
        diffFile = ui.button("全部文件", false, this::chooseDiffFile);
        LinearLayout.LayoutParams filterSpace = ui.whole();
        filterSpace.setMargins(ui.dp(14), 0, ui.dp(14), ui.dp(5));
        diffFile.setTextSize(12);
        diffFile.setVisibility(View.GONE);
        view.addView(diffFile, filterSpace);
        diffScroll = new ScrollView(app);
        diffText = ui.text("", 13, CODE);
        diffText.setTypeface(Typeface.MONOSPACE);
        diffText.setTextIsSelectable(true);
        ui.inset(diffText, 14, 13, 14, 14);
        diffScroll.addView(diffText);
        diffScroll.setVisibility(View.GONE);
        view.addView(diffScroll, ui.fill());

        LinearLayout inputCard = ui.vertical();
        ui.inset(inputCard, 3, 3, 3, 3);
        inputCard.setBackground(ui.shape(PANEL, 27, LINE));
        inputCard.setElevation(ui.dp(2));
        composer = ui.chatComposer("发消息给 Codex");
        composer.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24_000)});
        composer.setText(draft);
        composer.setContentDescription("给 Codex 发消息");
        attachmentTray = new HorizontalScrollView(app);
        attachmentTray.setHorizontalScrollBarEnabled(false);
        attachmentTray.setVisibility(View.GONE);
        attachmentCards = ui.horizontal();
        attachmentTray.addView(attachmentCards, new HorizontalScrollView.LayoutParams(-2, -2));
        var attachmentBounds = ui.whole();
        attachmentBounds.setMargins(ui.dp(3), ui.dp(3), ui.dp(3), 0);
        inputCard.addView(attachmentTray, attachmentBounds);
        LinearLayout inputRow = ui.horizontal();
        inputRow.setGravity(Gravity.BOTTOM);
        picker = ui.icon(Symbol.ATTACH, "选择图片或文档附件", TEXT, Color.TRANSPARENT, this::chooseAttachment);
        inputRow.addView(picker);
        inputRow.addView(composer, ui.weight());
        stop = ui.icon(Symbol.STOP, "停止电脑正在执行的轮次", ERROR, Color.TRANSPARENT, this::confirmStop);
        stop.setVisibility(View.GONE);
        inputRow.addView(stop);
        send = ui.icon(Symbol.SEND, "发送给 Codex", INK, ACCENT, this::dispatch);
        inputRow.addView(send);
        inputCard.addView(inputRow, ui.whole());
        LinearLayout.LayoutParams composerBounds = ui.whole();
        composerBounds.setMargins(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(8));
        view.addView(inputCard, composerBounds);
        MainActivity.watch(composer, ignored -> refreshComposer());
        view.requestFocus();
        pendingChanged();
        statusChanged();
        renderNotice(app.ready() ? "正在读取原会话…" : "等待桌面连接");
        if (cache != null) cache.read(cacheRecord(), this::restoreCache);
    }

    String draft() { return composer.getText().toString(); }

    void close() {
        flushCache();
        closed = true;
        app.main.removeCallbacks(draw);
        app.main.removeCallbacks(delayedReload);
        app.main.removeCallbacks(saveCache);
    }

    void flushCache() {
        app.main.removeCallbacks(saveCache);
        if (cacheDirty) persistCache();
    }

    private String cacheRecord() { return "chat-" + threadId; }

    private void restoreCache(JSONObject record) {
        if (closed || cacheReady) return;
        cacheReady = true;
        if (record != null && record.optInt("version") == 1 && threadId.equals(Json.string(record, "threadId"))) {
            JSONObject history = record.optJSONObject("history");
            if (history != null) {
                cacheStale = true;
                timeline.restore(history);
                nativeHistory = record.optBoolean("nativeHistory");
                legacyHistory = record.optBoolean("legacyHistory");
                olderCursor = Json.string(record, "olderCursor");
                olderAnchor = Json.string(record, "olderAnchor");
                gapCursor = Json.string(record, "gapCursor");
                gapAnchor = Json.string(record, "gapAnchor");
                forwardCursor = Json.string(record, "forwardCursor");
                savedMarker = Json.string(record, "savedMarker");
                seenEpoch = Json.string(record, "seenEpoch");
                seenSequence = record.optLong("seenSequence");
                latestStartedAt = record.optLong("latestStartedAt");
                needOlderCursor = record.optBoolean("needOlderCursor");
                String previousTitle = Json.string(record, "title");
                if ((title.length() == 0 || "未命名会话".contentEquals(title.getText())) && !previousTitle.isEmpty()) {
                    title.setText(previousTitle);
                }
                showHistory(true);
            }
        }
        for (QueuedEvent pending : eventsWhileReadingCache) event(pending.method, pending.params, pending.sequence, pending.epoch);
        eventsWhileReadingCache.clear();
        if (lostEventsWhileReadingCache) {
            savedMarker = forwardCursor = "";
            lostEventsWhileReadingCache = false;
        }
        if ((reloadAfterCache || cacheStale) && app.ready()) reload(false);
        else if (cacheStale) statusChanged();
    }

    private void markCacheChanged() {
        if (cache == null) return;
        cacheDirty = true;
        if (!cacheScheduled) {
            cacheScheduled = true;
            app.main.postDelayed(saveCache, 950);
        }
    }

    private void persistCache() {
        cacheScheduled = false;
        if (cache == null || !cacheReady || !cacheDirty || (!nativeHistory && !timeline.hasNativeItems())) return;
        cacheDirty = false;
        Timeline.Snapshot snapshot = timeline.snapshot();
        boolean retainOlder = olderAnchor.isEmpty() ? !snapshot.trimmed() : snapshot.contains(olderAnchor);
        String previous = retainOlder ? olderCursor : "";
        String anchor = retainOlder ? olderAnchor : "";
        String pendingGap = snapshot.contains(gapAnchor) ? gapCursor : "";
        String pendingGapAnchor = pendingGap.isEmpty() ? "" : gapAnchor;
        String forward = forwardCursor;
        String marker = savedMarker;
        String checkpointEpoch = seenEpoch;
        long checkpoint = seenSequence;
        long startedAt = latestStartedAt;
        boolean fullNative = nativeHistory;
        boolean legacy = legacyHistory;
        boolean missingOlder = needOlderCursor || !retainOlder || (!gapCursor.isEmpty() && pendingGap.isEmpty());
        String name = title.getText().toString();
        cache.write(cacheRecord(), () -> Json.of("version", 1, "threadId", threadId, "history", snapshot.json(),
            "title", name, "nativeHistory", fullNative, "legacyHistory", legacy, "olderCursor", previous,
            "olderAnchor", anchor, "gapCursor", pendingGap, "gapAnchor", pendingGapAnchor,
            "forwardCursor", forward, "savedMarker", marker, "latestStartedAt", startedAt,
            "needOlderCursor", missingOlder, "seenEpoch", checkpointEpoch, "seenSequence", checkpoint));
    }

    void statusChanged() {
        if (!app.ready() && timelineLoaded) cacheStale = true;
        String project = app.projectName(thread);
        if (project.equals("未归入项目")) project = "";
        String tokenSummary = screen.equals("activity") && timeline.totalTokens > 0
            ? "  ·  " + compactCount(timeline.totalTokens) + (timeline.contextWindow > 0 ? "/" + compactCount(timeline.contextWindow) : "") + " tokens" : "";
        String connection = cacheStale ? (app.ready() ? "正在核对手机缓存" : "离线 · 手机缓存") : app.healthText();
        String state = app.ready() && !cacheStale
            ? Json.mapStatus(Json.first(timeline.latestStatus, app.status(threadId))) + tokenSummary : connection;
        status.setText(project.isEmpty() ? state : project + "  ·  " + state);
        status.setTextColor(activeStatus() && app.ready() && !cacheStale ? ACCENT : MUTED);
        refreshComposer();
    }

    private static String compactCount(long tokens) {
        if (tokens < 1000) return String.valueOf(tokens);
        return String.format(Locale.ROOT, "%.1fk", tokens / 1000.0);
    }

    void reload(boolean previous) {
        if (!cacheReady) {
            if (!previous) reloadAfterCache = true;
            return;
        }
        if (closed || !app.ready()) return;
        if (reading) {
            if (!previous) refreshAfterHistory = true;
            return;
        }
        if (previous && olderCursor.isEmpty() && gapCursor.isEmpty() && !needOlderCursor) return;
        int generation = ++historyGeneration;
        reading = true;
        renderNotice(previous ? "正在读取更早消息…" : timelineLoaded ? "正在同步…" : "正在读取原会话…");
        if (previous && needOlderCursor && olderCursor.isEmpty() && gapCursor.isEmpty()) {
            needOlderCursor = false;
            resetOlderCursor = true;
            loadRecent(generation, false, true);
        } else if (!previous && app.supports("thread/turns/list")) {
            long requested = timeline.revision();
            app.call("thread/turns/list", Json.of("threadId", threadId, "limit", 1, "itemsView", "notLoaded", "sortDirection", "desc"),
                (response, error) -> {
                    if (closed || generation != historyGeneration) return;
                    if (error != null) {
                        desktopMarker = "";
                        loadRecent(generation, false, false);
                        return;
                    }
                    List<JSONObject> latest = Json.rows(response.optJSONArray("data"));
                    if (latest.isEmpty()) {
                        if (nativeHistory && timeline.revision() == requested) {
                            clearHistoryRecord();
                            nativeHistory = true;
                            showHistory(false);
                        } else if (timeline.revision() != requested) {
                            loadRecent(generation, false, false);
                            return;
                        }
                        finishHistory(null);
                        return;
                    }
                    reconcileLatest(generation, latest.get(0), requested);
                });
        } else {
            if (!previous) desktopMarker = "";
            loadRecent(generation, previous, false);
        }
    }

    private void reconcileLatest(int generation, JSONObject latest, long requested) {
        String previous = timeline.latestTurn();
        String now = Json.string(latest, "id");
        long started = latest.optLong("startedAt");
        boolean olderThanCache = !previous.isEmpty() && !now.equals(previous)
            && (timeline.isBeforeTurn(now, previous) || (latestStartedAt > 0 && started > 0 && started < latestStartedAt));
        priorActiveTurn = timeline.activeTurn;
        if (olderThanCache && timeline.revision() == requested) {
            if (timeline.hasTurn(now)) timeline.keepThroughTurn(now);
            else timeline.clear();
            forwardCursor = savedMarker = olderCursor = olderAnchor = "";
            needOlderCursor = true;
            resetOlderCursor = true;
            if (cache != null) cache.remove(cacheRecord());
            showHistory(false);
            requested = timeline.revision();
        }
        latestStartedAt = started;
        timeline.syncLatestTurn(latest, requested);
        String state = Json.string(latest, "status");
        boolean terminal = state.equals("completed") || state.equals("interrupted") || state.equals("failed");
        desktopMarker = terminal && !now.isEmpty()
            ? now + ":" + state + ":" + Json.string(latest, "completedAt") : "";
        statusChanged();
        if (!desktopMarker.isEmpty() && desktopMarker.equals(savedMarker) && nativeHistory
            && !olderThanCache && gapCursor.isEmpty()) {
            finishHistory(null);
            return;
        }
        if (!forwardCursor.isEmpty() && !legacyHistory && gapCursor.isEmpty() && !olderThanCache && app.supports("thread/items/list")) {
            historyForward(generation, forwardCursor, HISTORY_LIMIT, false, 0);
        } else {
            loadRecent(generation, false, false);
        }
    }

    private void loadRecent(int generation, boolean previous, boolean restoreCursor) {
        if (!legacyHistory && app.supports("thread/items/list")) {
            boolean fillGap = previous && !gapCursor.isEmpty();
            String cursor = previous ? fillGap ? gapCursor : olderCursor : "";
            String anchor = previous ? fillGap ? gapAnchor : olderAnchor : "";
            historyItems(generation, cursor, anchor, HISTORY_LIMIT, false, 0, previous && !fillGap,
                !restoreCursor && (fillGap || (!previous && nativeHistory && timeline.hasNativeItems())), !previous);
        } else if (app.supports("thread/turns/list")) {
            legacyTurns(generation, previous, previous ? olderCursor : "", 8, "full");
        } else {
            finishHistory("当前 Codex 版本未提供历史读取。仍可接收原会话的新输出。");
        }
    }

    private void historyForward(int generation, String cursor, int limit, boolean deferred, int pass) {
        JSONObject args = Json.of("threadId", threadId, "sortDirection", "asc", "limit", limit, "cursor", cursor);
        if (deferred) put(args, "deferOutput", Json.of("commandExecution", true, "mcpToolCall", true));
        long requested = timeline.revision();
        app.call("thread/items/list", args, (response, error) -> {
            if (closed || generation != historyGeneration) return;
            if (error != null) {
                if (tooLarge(error) && limit > 1) {
                    historyForward(generation, cursor, Math.max(1, limit / 4), deferred, pass);
                } else if (tooLarge(error) && !deferred) {
                    historyForward(generation, cursor, 1, true, pass);
                } else {
                    forwardCursor = "";
                    loadRecent(generation, false, false);
                }
                return;
            }
            List<JSONObject> nativeRows = Json.rows(response.optJSONArray("data"));
            java.util.Collections.reverse(nativeRows);
            if (!nativeRows.isEmpty()) {
                Timeline.Merge batch = timeline.mergeEntries(nativeRows, "", requested);
                if (batch.changed()) {
                    showHistory(true);
                    markCacheChanged();
                }
            }
            String next = Json.string(response, "nextCursor");
            if (next.isEmpty()) {
                refreshForwardAnchor(generation, false);
            } else if (!next.equals(cursor) && pass < REPLAY_PAGES * 2) {
                historyForward(generation, next, HISTORY_LIMIT, false, pass + 1);
            } else {
                forwardCursor = "";
                loadRecent(generation, false, false);
            }
        });
    }

    private void refreshForwardAnchor(int generation, boolean deferred) {
        JSONObject args = Json.of("threadId", threadId, "sortDirection", "desc", "limit", 1);
        if (deferred) put(args, "deferOutput", Json.of("commandExecution", true, "mcpToolCall", true));
        long requested = timeline.revision();
        app.call("thread/items/list", args, (response, error) -> {
            if (closed || generation != historyGeneration) return;
            if (error != null && tooLarge(error) && !deferred) {
                refreshForwardAnchor(generation, true);
                return;
            }
            if (error == null) {
                String newCursor = Json.string(response, "backwardsCursor");
                if (!newCursor.equals(forwardCursor)) {
                    forwardCursor = newCursor;
                    markCacheChanged();
                }
                if (timeline.mergeUpdates(Json.rows(response.optJSONArray("data")), requested)) {
                    showHistory(true);
                    markCacheChanged();
                }
            }
            finishActiveItems(generation);
        });
    }

    private void finishActiveItems(int generation) {
        String turn = priorActiveTurn;
        priorActiveTurn = "";
        if (turn.isEmpty()) { finishHistory(null); return; }
        List<String> pendingItems = timeline.unfinishedItems(turn, 4);
        if (pendingItems.isEmpty() || !app.supports("thread/items/read")) { finishHistory(null); return; }
        long requested = timeline.revision();
        app.call("thread/items/read", Json.of("threadId", threadId, "turnId", turn, "itemIds", new JSONArray(pendingItems)),
            (response, error) -> {
                if (closed || generation != historyGeneration) return;
                if (error == null && timeline.mergeUpdates(Json.rows(response.optJSONArray("data")), requested)) {
                    showHistory(true);
                    markCacheChanged();
                }
                finishHistory(null);
            });
    }

    private void clearHistoryRecord() {
        app.main.removeCallbacks(saveCache);
        cacheScheduled = cacheDirty = false;
        if (cache != null) cache.remove(cacheRecord());
        timeline.clear();
        nativeHistory = false;
        olderCursor = olderAnchor = gapCursor = gapAnchor = forwardCursor = savedMarker = desktopMarker = "";
        latestStartedAt = 0;
        resetOlderCursor = needOlderCursor = false;
    }

    private void historyItems(int generation, String cursor, String anchor, int limit, boolean deferred,
                              int page, boolean older, boolean recovering, boolean newest) {
        JSONObject args = Json.of("threadId", threadId, "sortDirection", "desc", "limit", limit);
        if (!cursor.isEmpty()) put(args, "cursor", cursor);
        if (deferred) put(args, "deferOutput", Json.of("commandExecution", true, "mcpToolCall", true));
        long requested = timeline.revision();
        app.call("thread/items/list", args, (response, error) -> {
            if (closed || generation != historyGeneration) return;
            if (error != null) {
                if (tooLarge(error) && limit > 1) {
                    historyItems(generation, cursor, anchor, Math.max(1, limit / 4), deferred, page, older, recovering, newest);
                } else if (tooLarge(error) && !deferred) {
                    historyItems(generation, cursor, anchor, 1, true, page, older, recovering, newest);
                } else if (newest && !tooLarge(error) && (error.contains("turnId") || error.contains("thread/items/list"))
                    && app.supports("thread/turns/list")) {
                    legacyHistory = true;
                    olderCursor = olderAnchor = gapCursor = gapAnchor = "";
                    legacyTurns(generation, false, "", 8, "full");
                } else finishHistory(error);
                return;
            }
            String next = Json.string(response, "nextCursor");
            if (!next.isEmpty() && next.equals(cursor)) { finishHistory("历史游标未前进，请刷新原会话。"); return; }
            Timeline.Merge batch = timeline.mergeEntries(Json.rows(response.optJSONArray("data")), anchor, requested);
            String first = Json.first(batch.oldest(), anchor);
            boolean firstPage = !nativeHistory;
            nativeHistory = true;
            if (newest && cursor.isEmpty()) forwardCursor = Json.string(response, "backwardsCursor");
            if (firstPage || older || resetOlderCursor || (recovering && !batch.overlap() && next.isEmpty())) {
                olderAnchor = first;
                olderCursor = next;
                resetOlderCursor = needOlderCursor = false;
            }
            markCacheChanged();
            showHistory(!older && (newest || recovering));
            if (recovering && !batch.overlap() && !next.isEmpty()) {
                gapCursor = next;
                gapAnchor = first;
                if (page < REPLAY_PAGES) {
                    historyItems(generation, next, first, HISTORY_LIMIT, false, page + 1, false, true, false);
                    return;
                }
            } else {
                gapCursor = gapAnchor = "";
            }
            if (!recovering && !next.isEmpty() && timeline.display("chat").isEmpty() && page < 3) {
                historyItems(generation, next, first, HISTORY_LIMIT, false, page + 1, true, false, false);
                return;
            }
            finishHistory(null);
        });
    }

    private void legacyTurns(int generation, boolean previous, String cursor, int limit, String details) {
        JSONObject args = Json.of("threadId", threadId, "sortDirection", "desc", "itemsView", details, "limit", limit);
        if (!cursor.isEmpty()) put(args, "cursor", cursor);
        long requested = timeline.revision();
        app.call("thread/turns/list", args, (response, error) -> {
            if (closed || generation != historyGeneration) return;
            if (error != null && tooLarge(error) && limit > 1) {
                legacyTurns(generation, previous, cursor, Math.max(1, limit / 4), details);
            } else if (error != null && tooLarge(error) && details.equals("full") && app.supports("thread/items/list")) {
                legacyTurns(generation, previous, cursor, 1, "notLoaded");
            } else if (error != null) {
                finishHistory(error);
            } else {
                List<JSONObject> turns = Json.rows(response.optJSONArray("data"));
                if (!previous && !turns.isEmpty()) timeline.syncLatestTurn(turns.get(0), requested);
                String next = Json.string(response, "nextCursor");
                if (!next.isEmpty() && next.equals(cursor)) { finishHistory("历史游标未前进，请刷新原会话。"); return; }
                legacyItems(generation, turns, 0, next, previous, requested, new ArrayList<>());
            }
        });
    }

    private void legacyItems(int generation, List<JSONObject> turns, int index, String next, boolean previous,
                             long requested, List<JSONObject> entries) {
        if (index == turns.size()) {
            var batch = timeline.mergeEntries(entries, previous ? olderAnchor : "", requested);
            if (previous || !nativeHistory) {
                olderAnchor = Json.first(batch.oldest(), olderAnchor);
                olderCursor = next;
            }
            nativeHistory = true;
            markCacheChanged();
            showHistory(!previous);
            finishHistory(null);
            return;
        }
        JSONObject turn = turns.get(index);
        String id = Json.string(turn, "id");
        List<JSONObject> raw = Json.rows(turn.optJSONArray("items"));
        if ("full".equals(Json.string(turn, "itemsView")) || !app.supports("thread/items/list")) {
            for (int i = raw.size() - 1; i >= 0; i--) {
                JSONObject entry = Json.of("turnId", id, "item", raw.get(i));
                if (!"inProgress".equals(Json.string(turn, "status"))) put(entry, "completedAtMs", 0);
                entries.add(entry);
            }
            legacyItems(generation, turns, index + 1, next, previous, requested, entries);
            return;
        }
        legacyItemPages(generation, turns, index, next, previous, requested, entries, "", 24, false);
    }

    private void legacyItemPages(int generation, List<JSONObject> turns, int index, String next, boolean previous,
                                 long requested, List<JSONObject> entries, String cursor, int limit, boolean deferred) {
        JSONObject args = Json.of("threadId", threadId, "turnId", Json.string(turns.get(index), "id"),
            "sortDirection", "desc", "limit", limit);
        if (!cursor.isEmpty()) put(args, "cursor", cursor);
        if (deferred) put(args, "deferOutput", Json.of("commandExecution", true, "mcpToolCall", true));
        app.call("thread/items/list", args, (response, error) -> {
            if (closed || generation != historyGeneration) return;
            if (error != null && tooLarge(error) && limit > 1) {
                legacyItemPages(generation, turns, index, next, previous, requested, entries, cursor, Math.max(1, limit / 4), deferred);
            } else if (error != null && tooLarge(error) && !deferred) {
                legacyItemPages(generation, turns, index, next, previous, requested, entries, cursor, 1, true);
            } else if (error != null) finishHistory(error);
            else {
                entries.addAll(Json.rows(response.optJSONArray("data")));
                String more = Json.string(response, "nextCursor");
                if (!more.isEmpty() && more.equals(cursor)) finishHistory("历史游标未前进，请刷新原会话。");
                else if (!more.isEmpty()) legacyItemPages(generation, turns, index, next, previous, requested, entries, more, 24, false);
                else legacyItems(generation, turns, index + 1, next, previous, requested, entries);
            }
        });
    }

    private static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); }
        catch (org.json.JSONException impossible) { throw new IllegalArgumentException("Invalid JSON", impossible); }
    }

    private static boolean tooLarge(String error) {
        return error.contains("过大") || error.contains("超过") || error.contains("too large");
    }

    private void showHistory(boolean recent) {
        stickToEnd = recent && (!timelineLoaded || nearBottom());
        timelineLoaded = true;
        rebuildRows = true;
        render();
        statusChanged();
    }

    private void finishHistory(String error) {
        reading = false;
        if (error != null) failure(error);
        else {
            stickyError = false;
            cacheStale = false;
            if (nativeHistory && gapCursor.isEmpty() && !savedMarker.equals(desktopMarker)) {
                savedMarker = desktopMarker;
                markCacheChanged();
            }
            if (!savedMarker.isEmpty() && gapCursor.isEmpty()) {
                String connectedEpoch = app.eventEpoch();
                if (!connectedEpoch.isEmpty() && (!connectedEpoch.equals(seenEpoch) || seenSequence == 0)) {
                    seenEpoch = connectedEpoch;
                    seenSequence = app.eventSequence();
                    markCacheChanged();
                }
            }
            renderNotice("");
        }
        render();
        statusChanged();
        if (refreshAfterHistory) {
            refreshAfterHistory = false;
            if (app.ready()) app.main.post(delayedReload);
        }
    }

    void event(String method, JSONObject params, long sequence, String epoch) {
        if (closed) return;
        if (!cacheReady) {
            if (eventsWhileReadingCache.size() < 600) {
                eventsWhileReadingCache.add(new QueuedEvent(method, params, sequence, epoch));
            } else {
                lostEventsWhileReadingCache = true;
            }
            return;
        }
        if (sequence > 0 && !epoch.isEmpty()) {
            if (epoch.equals(seenEpoch) && sequence <= seenSequence) return;
            seenEpoch = epoch;
            seenSequence = sequence;
        }
        if (method.equals("thread/reverted")) {
            timelineReverted();
            return;
        }
        if (method.endsWith("requestApproval") || method.endsWith("requestUserInput")
            || method.equals("serverRequest/resolved")) pendingChanged();
        if (method.equals("thread/name/updated")) {
            String next = Json.first(Json.string(params, "name"), Json.string(params, "threadName"));
            if (!next.isEmpty()) {
                title.setText(next);
                markCacheChanged();
            }
        }
        if (method.equals("thread/status/changed") || method.startsWith("turn/")) statusChanged();
        if (cacheStale && !app.ready() && timelineLoaded && (sequence <= 0 || epoch.isEmpty())) return;
        Timeline.Item row = timeline.apply(method, params);
        if (row != null) {
            dirty.add(row.id);
            if (screen.equals("chat") == row.chat() && adapter.indexOf(row.id) < 0) rebuildRows = true;
            schedule();
        }
        if (row != null || method.startsWith("turn/") || method.equals("thread/tokenUsage/updated")) {
            savedMarker = desktopMarker = "";
            markCacheChanged();
        }
        if (method.startsWith("turn/") || method.equals("item/completed") || method.equals("thread/tokenUsage/updated")) {
            statusChanged();
            if (screen.equals("diff")) schedule();
        }
        if (method.equals("turn/completed") || method.equals("remote/reload")) {
            app.main.removeCallbacks(delayedReload);
            app.main.postDelayed(delayedReload, 250);
        }
    }

    private void timelineReverted() {
        revertedSignal++;
        historyGeneration++;
        reading = refreshAfterHistory = false;
        cacheReady = true;
        clearHistoryRecord();
        showHistory(false);
        if (app.ready()) reload(false);
    }

    private void refreshComposer() {
        if (closed) return;
        boolean active = !timeline.activeTurn.isEmpty();
        boolean busyUnknown = activeStatus() && !active;
        boolean enabled = app.ready() && !sending && !loadingImage && !busyUnknown
            && (!draft().trim().isEmpty() || !attachments.isEmpty());
        send.setEnabled(enabled);
        send.setAlpha(enabled ? 1f : 0.55f);
        send.setContentDescription(sending ? "正在发送" : active ? "选择发送方式，改方向或排队" : "发送给 Codex");
        stop.setVisibility(active && app.supports("turn/interrupt") ? View.VISIBLE : View.GONE);
        stop.setEnabled(app.ready() && !sending);
        older.setEnabled(!reading && app.ready());
    }

    private boolean activeStatus() {
        return app.status(threadId).equals("active") || app.status(threadId).equals("inProgress");
    }

    private void showTab(String tab) {
        screen = tab;
        stickToEnd = true;
        rebuildRows = true;
        updateTabs();
        render();
        statusChanged();
    }

    private void updateTabs() {
        int selection = screen.equals("chat") ? 0 : screen.equals("activity") ? 1 : 2;
        for (int i = 0; i < tabs.length; i++) {
            boolean selected = i == selection;
            tabs[i].setTextColor(selected ? ACCENT : MUTED);
            tabs[i].setSelected(selected);
            tabIndicators[i].setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
        }
    }

    private boolean nearBottom() {
        return adapter.getCount() == 0 || list.getLastVisiblePosition() >= adapter.getCount() - 2;
    }

    private void schedule() {
        if (scheduled || closed) return;
        scheduled = true;
        stickToEnd = nearBottom();
        app.main.postDelayed(draw, 32);
    }

    private void render() {
        if (closed) return;
        scheduled = false;
        boolean showingDiff = screen.equals("diff");
        list.setVisibility(showingDiff ? View.GONE : View.VISIBLE);
        diffScroll.setVisibility(showingDiff ? View.VISIBLE : View.GONE);
        older.setText(gapCursor.isEmpty() ? "更早消息" : "补齐消息");
        older.setEnabled(!reading && app.ready());
        older.setVisibility(!showingDiff && (!olderCursor.isEmpty() || !gapCursor.isEmpty() || needOlderCursor)
            ? View.VISIBLE : View.GONE);
        if (showingDiff) {
            String diff = Json.first(timeline.diff, collectedChanges());
            if (!diff.equals(diffSource)) {
                diffSource = diff;
                diffParts = splitDiff(diff);
            }
            displayDiff();
            showHistoryControls();
            return;
        }
        diffFile.setVisibility(View.GONE);
        if (rebuildRows) {
            int first = list.getFirstVisiblePosition();
            String anchor = first >= 0 && first < adapter.getCount() ? adapter.getItem(first).id : "";
            int top = list.getChildCount() > 0 ? list.getChildAt(0).getTop() : 0;
            adapter.setRows(timeline.display(screen.equals("chat") ? "conversation" : screen));
            if (stickToEnd && adapter.getCount() > 0) list.setSelection(adapter.getCount() - 1);
            else if (!anchor.isEmpty()) {
                int moved = adapter.indexOf(anchor);
                if (moved >= 0) list.setSelectionFromTop(moved, top);
            }
            rebuildRows = false;
        } else {
            int offset = list.getFirstVisiblePosition();
            for (String id : dirty) {
                int index = adapter.indexOf(id);
                Timeline.Item latest = timeline.at(id);
                if (index < 0 || latest == null) continue;
                adapter.rows.set(index, latest);
                int child = index - offset;
                if (child >= 0 && child < list.getChildCount()) {
                    adapter.bind((MessageAdapter.Holder) list.getChildAt(child).getTag(), latest, index);
                }
            }
        }
        dirty.clear();
        if (timelineLoaded && adapter.getCount() == 0 && !reading && !loadingImage) {
            renderNotice(screen.equals("chat") ? "向这个原会话发出第一条消息" : "暂时没有处理活动");
        } else if (!reading && adapter.getCount() > 0 && !sending && !loadingImage && !stickyError) {
            renderNotice("");
        }
        showHistoryControls();
    }

    private String collectedChanges() {
        StringBuilder changes = new StringBuilder();
        for (Timeline.Item row : timeline.display("activity")) {
            if (row.type.equals("fileChange") && (timeline.latestTurn().isEmpty() || timeline.latestTurn().equals(row.turn))) {
                changes.append(row.text).append("\n");
            }
            if (changes.length() >= 105_000) break;
        }
        return changes.toString().trim();
    }

    private record DiffPart(String file, String patch) {}

    private static List<DiffPart> splitDiff(String diff) {
        List<DiffPart> parts = new ArrayList<>();
        int start = diff.startsWith("diff --git ") ? 0 : diff.indexOf("\ndiff --git ") + 1;
        if (start == 0 && !diff.startsWith("diff --git ")) return parts;
        while (start < diff.length()) {
            int lineEnd = diff.indexOf('\n', start);
            if (lineEnd < 0) break;
            String header = diff.substring(start, lineEnd);
            int right = header.lastIndexOf(" b/");
            String file = right >= 0 ? header.substring(right + 3) : header.substring("diff --git ".length());
            int next = diff.indexOf("\ndiff --git ", lineEnd);
            int end = next < 0 ? diff.length() : next + 1;
            parts.add(new DiffPart(file, diff.substring(start, end)));
            if (next < 0) break;
            start = next + 1;
        }
        return parts;
    }

    private void displayDiff() {
        String selected = diffSource;
        if (!selectedDiff.isEmpty()) {
            boolean found = false;
            for (DiffPart part : diffParts) {
                if (part.file.equals(selectedDiff)) {
                    selected = part.patch;
                    found = true;
                    break;
                }
            }
            if (!found) selectedDiff = "";
        }
        diffFile.setVisibility(diffParts.size() > 1 ? View.VISIBLE : View.GONE);
        diffFile.setText(selectedDiff.isEmpty() ? "查看全部 " + diffParts.size() + " 个文件  ▾" : selectedDiff + "  ▾");
        if (!selected.equals(displayedDiff) || diffText.length() == 0) {
            displayedDiff = selected;
            diffText.setText(selected.isEmpty() ? "当前轮尚无可显示的文件变更。" : colorPatch(Timeline.truncate(selected, 110_000)));
        }
    }

    private void chooseDiffFile() {
        List<String> options = new ArrayList<>();
        List<DiffPart> snapshot = new ArrayList<>(diffParts);
        options.add("全部文件");
        for (DiffPart part : snapshot) options.add(part.file);
        new AlertDialog.Builder(app).setTitle("查看这轮的文件变更")
            .setItems(options.toArray(new String[0]), (dialog, index) -> {
                selectedDiff = index == 0 ? "" : snapshot.get(index - 1).file;
                displayDiff();
                diffScroll.scrollTo(0, 0);
            }).show();
    }

    private boolean stickyError;
    private void failure(String error) {
        stickyError = true;
        renderNotice(error);
    }

    private void renderNotice(String message) {
        notice.setText(message);
        notice.setVisibility(message.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        showHistoryControls();
    }

    private void showHistoryControls() {
        loadingControls.setVisibility(notice.length() == 0 && older.getVisibility() != View.VISIBLE ? View.GONE : View.VISIBLE);
    }

    private void dispatch() {
        if (sending || (draft().trim().isEmpty() && attachments.isEmpty())) return;
        String running = timeline.activeTurn;
        if (running.isEmpty()) {
            send("turn/start", "");
            return;
        }
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<String> commands = new ArrayList<>();
        if (app.supports("turn/steer")) {
            labels.add("调整这一轮的方向");
            commands.add("turn/steer");
        }
        if (attachments.isEmpty() && app.supports("remote/queue")) {
            labels.add("排队，当前轮结束后发送");
            commands.add("remote/queue");
        } else if (!attachments.isEmpty() && attachments.stream().allMatch(item -> Json.string(item.input, "type").equals("image"))
            && app.supports("thread/queue/add")) {
            labels.add("排队，当前轮结束后发送");
            commands.add("thread/queue/add");
        }
        if (commands.isEmpty()) {
            app.toast("当前轮执行中。等待完成后可发送。");
            return;
        }
        new AlertDialog.Builder(app).setTitle("会话进行中")
            .setItems(labels.toArray(new String[0]), (dialog, item) -> send(commands.get(item), running)).show();
    }

    private void send(String method, String running) {
        if (!app.ready() || sending) return;
        String text = draft().trim();
        List<Attachment> selected = new ArrayList<>(attachments);
        if (text.isEmpty() && selected.isEmpty()) return;
        if (selected.size() > app.attachmentCount() || attachmentBytes(selected) > app.attachmentBudget()) {
            app.toast("当前连接的附件上限已变化，请减少附件后再发送。");
            return;
        }
        if (!running.isEmpty() && !running.equals(timeline.activeTurn)) {
            app.toast("原会话已切换到其他轮次。请重新选择发送方式。");
            return;
        }
        String client = UUID.randomUUID().toString();
        JSONArray input = new JSONArray();
        if (!text.isEmpty()) input.put(Json.of("type", "text", "text", text, "text_elements", new JSONArray()));
        for (Attachment item : selected) input.put(item.input);
        JSONObject args;
        if (method.equals("remote/queue")) args = Json.of("threadId", threadId, "text", text);
        else if (method.equals("thread/queue/add")) args = Json.of("threadId", threadId, "input", input);
        else if (method.equals("turn/steer")) args = Json.of("threadId", threadId, "expectedTurnId", running,
            "input", input, "clientUserMessageId", client);
        else if (!model.isEmpty() && !effort.isEmpty()) args = Json.of("threadId", threadId, "input", input, "model", model, "effort", effort,
            "clientUserMessageId", client);
        else if (!model.isEmpty()) args = Json.of("threadId", threadId, "input", input, "model", model, "clientUserMessageId", client);
        else args = Json.of("threadId", threadId, "input", input, "clientUserMessageId", client);
        sending = true;
        stickyError = false;
        refreshComposer();
        renderNotice("等待电脑确认…");
        app.call(method, args, (result, error) -> {
            if (closed) return;
            sending = false;
            if (error != null) {
                failure(error);
                refreshComposer();
                return;
            }
            if (composer.getText().toString().trim().equals(text)) composer.setText("");
            if (attachments.removeAll(selected)) showSelectedAttachments();
            if (method.equals("remote/queue") || method.equals("thread/queue/add")) renderNotice("已进入桌面端待发送队列");
            else {
                JSONObject turn = result.optJSONObject("turn");
                String id = Json.string(turn, "id");
                if (!id.isEmpty()) {
                    timeline.activeTurn = id;
                    timeline.latestStatus = Json.first(Json.string(turn, "status"), "inProgress");
                }
                if (!selected.isEmpty()) rememberSentAttachments(client, text, selected);
                timeline.sent(client, Timeline.inputs(input));
                savedMarker = desktopMarker = "";
                markCacheChanged();
                stickToEnd = true;
                rebuildRows = true;
                render();
            }
            app.dismissKeyboard();
            statusChanged();
        });
    }

    private void confirmStop() {
        String id = timeline.activeTurn;
        if (id.isEmpty()) return;
        new AlertDialog.Builder(app).setTitle("停止原会话的这一轮？")
            .setNegativeButton("继续运行", null).setPositiveButton("停止", (dialog, selected) ->
                app.call("turn/interrupt", Json.of("threadId", threadId, "turnId", id),
                    (result, error) -> { if (error != null) failure(error); else renderNotice("停止请求已送达"); }))
            .show();
    }

    void pendingChanged() {
        if (closed || renderingPending) return;
        renderingPending = true;
        app.main.post(() -> {
            renderingPending = false;
            if (closed) return;
            approvals.removeAllViews();
            List<JSONObject> active = app.pending(threadId);
            if (active.isEmpty()) {
                approvals.setVisibility(View.GONE);
                return;
            }
            approvals.setVisibility(View.VISIBLE);
            JSONObject request = active.get(0);
            String label = active.size() > 1 ? active.size() + " 项待处理请求"
                : Json.string(request, "method").endsWith("requestUserInput") ? "Codex 等待回答" : "Codex 等待审批";
            TextView button = ui.button(label + "  ›", false,
                active.size() == 1 ? () -> pendingDialog(request) : this::pendingList);
            button.setTextColor(ALERT);
            approvals.addView(button, ui.whole());
        });
    }

    private void pendingList() {
        List<JSONObject> records = app.pending(threadId);
        ArrayList<String> labels = new ArrayList<>();
        for (JSONObject item : records) labels.add(Json.string(item, "method").endsWith("requestUserInput") ? "回答问题" : "查看审批");
        if (labels.isEmpty()) {
            app.toast("当前没有待处理请求。");
            return;
        }
        new AlertDialog.Builder(app).setTitle("待处理请求")
            .setItems(labels.toArray(new String[0]), (dialog, position) -> pendingDialog(records.get(position))).show();
    }

    private void pendingDialog(JSONObject record) {
        String requestId = Json.string(record, "requestId");
        JSONObject params = record.optJSONObject("params");
        if (requestId.isEmpty() || params == null) return;
        if (Json.string(record, "method").endsWith("requestUserInput")) {
            answerDialog(requestId, params);
            return;
        }
        ArrayList<String> description = new ArrayList<>();
        for (String field : new String[]{"reason", "command", "cwd", "grantRoot", "permissions"}) {
            String value = Json.string(params, field);
            if (!value.isEmpty()) description.add(Timeline.truncate(value, 3_000));
        }
        new AlertDialog.Builder(app).setTitle("审核桌面 Codex 请求")
            .setMessage(description.isEmpty() ? "Codex 请求批准此轮操作。" : TextUtils.join("\n\n", description))
            .setNeutralButton("稍后", null)
            .setNegativeButton("拒绝", (dialog, button) -> resolve(Json.of("requestId", requestId, "decision", "decline")))
            .setPositiveButton("批准一次", (dialog, button) -> resolve(Json.of("requestId", requestId, "decision", "accept")))
            .show();
    }

    private record Answer(String id, RadioGroup options, EditText custom) {}

    private void answerDialog(String requestId, JSONObject params) {
        LinearLayout questions = ui.vertical();
        ui.inset(questions, 20, 8, 20, 11);
        ArrayList<Answer> answers = new ArrayList<>();
        for (JSONObject question : Json.rows(params.optJSONArray("questions"))) {
            String id = Json.string(question, "id");
            if (id.isEmpty()) continue;
            String label = Json.first(Json.string(question, "question"), Json.string(question, "header"));
            questions.addView(ui.bold(label, 15, TEXT), ui.whole());
            ui.gap(questions, 4);
            RadioGroup options = new RadioGroup(app);
            for (JSONObject item : Json.rows(question.optJSONArray("options"))) {
                String option = Json.string(item, "label");
                RadioButton choice = new RadioButton(app);
                choice.setId(View.generateViewId());
                choice.setTag(option);
                String detail = Json.string(item, "description");
                choice.setText(detail.isEmpty() ? option : option + "\n" + detail);
                options.addView(choice, ui.whole());
            }
            if (options.getChildCount() > 0) questions.addView(options, ui.whole());
            EditText text = null;
            if (options.getChildCount() == 0 || question.optBoolean("isOther")) {
                text = ui.input("输入回答", 3);
                questions.addView(text, ui.whole());
            }
            answers.add(new Answer(id, options, text));
            ui.gap(questions, 14);
        }
        if (answers.isEmpty()) {
            app.toast("此请求没有可填写的问题。");
            return;
        }
        ScrollView scroll = new ScrollView(app);
        scroll.addView(questions);
        AlertDialog dialog = new AlertDialog.Builder(app).setTitle("回答 Codex")
            .setView(scroll).setNegativeButton("取消", null).setPositiveButton("提交", null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            JSONObject response = Json.of();
            try {
                for (Answer answer : answers) {
                    RadioButton chosen = answer.options.findViewById(answer.options.getCheckedRadioButtonId());
                    String text = answer.custom == null ? "" : answer.custom.getText().toString().trim();
                    if (text.isEmpty() && chosen != null) text = (String) chosen.getTag();
                    if (text.isEmpty()) {
                        app.toast("请完成每个问题。");
                        return;
                    }
                    response.put(answer.id, Json.of("answers", new JSONArray().put(text)));
                }
            } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
            resolve(Json.of("requestId", requestId, "answers", response));
            dialog.dismiss();
        });
    }

    private void resolve(JSONObject answer) {
        app.call("remote/pending/respond", answer, (result, error) -> {
            if (error != null) failure(error);
            else {
                renderNotice("已回应桌面请求");
                app.refreshPending();
            }
        });
    }

    private void actions() {
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<Runnable> tasks = new ArrayList<>();
        action(labels, tasks, null, "刷新原会话", () -> reload(false));
        action(labels, tasks, null, "查找已载入的会话内容", this::findContent);
        if (screen.equals("diff") && !displayedDiff.isEmpty()) {
            action(labels, tasks, null, "复制当前显示的差异", () -> copyContent(displayedDiff));
        }
        action(labels, tasks, "thread/name/set", "重命名", this::rename);
        boolean pinned = app.isPinned(threadId);
        action(labels, tasks, "remote/thread/pin", pinned ? "取消置顶" : "置顶会话", () ->
            app.call("remote/thread/pin", Json.of("threadId", threadId, "pinned", !pinned),
                (result, error) -> {
                    if (error != null) failure(error);
                    else app.toast(pinned ? "已取消置顶" : "已置顶");
                }));
        action(labels, tasks, "thread/fork", "从原会话创建分支", () -> app.call("thread/fork", Json.of("threadId", threadId),
            (result, error) -> { if (error != null) failure(error); else app.newThread(result); }));
        action(labels, tasks, "thread/queue/list", "待发送队列", this::inspectQueue);
        action(labels, tasks, "model/list", "选择模型", this::chooseModel);
        action(labels, tasks, "thread/goal/get", "会话目标", this::goal);
        action(labels, tasks, "thread/metadata/update", "移动到项目", () -> moveTo(true));
        action(labels, tasks, "thread/section/move", "移动到分组", () -> moveTo(false));
        action(labels, tasks, "review/start", "代码审查", () -> NativeDialogs.review(app, threadId));
        action(labels, tasks, "thread/compact/start", "整理会话上下文", () -> app.call("thread/compact/start", Json.of("threadId", threadId),
            (result, error) -> { if (error != null) failure(error); else renderNotice("上下文整理已启动"); }));
        if (app.isArchived(threadId)) action(labels, tasks, "thread/unarchive", "恢复会话", () -> archive(false));
        else action(labels, tasks, "thread/archive", "归档会话", () -> archive(true));
        new AlertDialog.Builder(app).setTitle("原会话操作")
            .setItems(labels.toArray(new String[0]), (dialog, entry) -> tasks.get(entry).run()).show();
    }

    private void messageActions(Timeline.Item item) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        action(labels, actions, null, "复制消息", () -> copyContent(item.text));
        action(labels, actions, "thread/fork", "从这轮创建分支", () ->
            app.call("thread/fork", Json.of("threadId", threadId, "lastTurnId", item.turn),
                (result, error) -> { if (error != null) failure(error); else app.newThread(result); }));
        if (timeline.activeTurn.isEmpty() && !activeStatus()) {
            action(labels, actions, "thread/revert", "恢复到这轮之前", () -> confirmRevert(item));
        }
        new AlertDialog.Builder(app).setTitle("原消息操作").setItems(labels.toArray(new String[0]),
            (dialog, index) -> actions.get(index).run()).setNegativeButton("取消", null).show();
    }

    private void confirmRevert(Timeline.Item item) {
        new AlertDialog.Builder(app).setTitle("将原会话恢复到这轮之前？")
            .setMessage("这轮和之后的消息将从原会话中移除，更早的消息会保留。已经写入工作区的文件改动需要单独处理。")
            .setNegativeButton("取消", null).setPositiveButton("恢复原会话", (dialog, button) -> {
                if (!timeline.activeTurn.isEmpty() || activeStatus()) {
                    app.toast("当前会话正在运行，请先等任务结束。");
                    return;
                }
                long observed = revertedSignal;
                app.call("thread/revert", Json.of("threadId", threadId, "beforeTurnId", item.turn),
                    (result, error) -> {
                        if (closed) return;
                        if (error != null) failure(error);
                        else {
                            if (observed == revertedSignal) timelineReverted();
                            app.toast("已恢复原会话");
                        }
                    });
            }).show();
    }

    private void findContent() {
        EditText search = ui.input("输入要查找的文字", 1);
        AlertDialog filter = new AlertDialog.Builder(app).setTitle("查找已载入的会话内容").setView(search)
            .setNegativeButton("取消", null).setPositiveButton("查找", null).create();
        filter.show();
        filter.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String term = search.getText().toString().trim();
            if (term.isEmpty()) return;
            List<Timeline.Item> matches = timeline.search(term);
            if (matches.isEmpty()) { app.toast("已载入的内容中没有找到。可读取更早消息后再查找。"); return; }
            filter.dismiss();
            app.dismissKeyboard();
            ArrayList<String> hints = new ArrayList<>();
            for (Timeline.Item item : matches) {
                String snippet = Json.first(item.text.toString().replace('\n', ' '), item.detail);
                int start = snippet.toLowerCase(Locale.ROOT).indexOf(term.toLowerCase(Locale.ROOT));
                if (start > 32) snippet = "…" + snippet.substring(Math.min(snippet.length(), start - 20));
                hints.add(item.title + " · " + Timeline.truncate(snippet, 104));
            }
            new AlertDialog.Builder(app).setTitle("匹配内容")
                .setItems(hints.toArray(new String[0]), (dialog, index) -> {
                    Timeline.Item item = matches.get(index);
                    showTab(item.chat() ? "chat" : "activity");
                    int result = adapter.indexOf(item.id);
                    if (result >= 0) list.setSelectionFromTop(result, ui.dp(6));
                }).show();
        });
    }

    private void copyContent(CharSequence value) {
        ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
        if (clipboard != null && value.length() > 0) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Codex", value));
            app.toast("已复制");
        }
    }

    private void action(List<String> labels, List<Runnable> actions, String method, String label, Runnable run) {
        if (method == null || app.supports(method)) {
            labels.add(label);
            actions.add(run);
        }
    }

    private void rename() {
        EditText name = ui.input("会话名称", 1);
        name.setText(title.getText());
        name.setSelectAllOnFocus(true);
        new AlertDialog.Builder(app).setTitle("重命名原会话").setView(name)
            .setNegativeButton("取消", null).setPositiveButton("保存", (dialog, index) -> {
                String requested = name.getText().toString().trim();
                if (requested.isEmpty()) return;
                app.call("thread/name/set", Json.of("threadId", threadId, "name", requested), (result, error) -> {
                    if (error != null) failure(error);
                    else title.setText(requested);
                });
            }).show();
    }

    private void archive(boolean archive) {
        new AlertDialog.Builder(app).setTitle(archive ? "归档原会话？" : "恢复原会话？")
            .setNegativeButton("取消", null).setPositiveButton(archive ? "归档" : "恢复", (dialog, index) ->
                app.call(archive ? "thread/archive" : "thread/unarchive", Json.of("threadId", threadId),
                    (result, error) -> { if (error != null) failure(error); else app.backToHome(true); })).show();
    }

    private void moveTo(boolean project) {
        List<JSONObject> options = project ? app.projectChoices() : app.sectionChoices();
        ArrayList<String> labels = new ArrayList<>();
        labels.add(project ? "移出项目" : "移出分组");
        for (JSONObject entry : options) labels.add(Json.first(Json.string(entry, "name"), "未命名"));
        new AlertDialog.Builder(app).setTitle(project ? "移动到电脑项目" : "移动到会话分组")
            .setItems(labels.toArray(new String[0]), (dialog, item) -> {
                String id = item == 0 ? null : Json.string(options.get(item - 1), "id");
                app.call(project ? "thread/metadata/update" : "thread/section/move",
                    Json.of("threadId", threadId, project ? "projectId" : "sectionId", id),
                    (result, error) -> { if (error != null) failure(error); else app.backToHome(true); });
            }).show();
    }

    private void chooseModel() {
        app.call("model/list", Json.of("limit", 60), (result, error) -> {
            if (closed) return;
            if (error != null) { failure(error); return; }
            List<String> names = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            List<JSONObject> modelSettings = new ArrayList<>();
            names.add("沿用桌面设置");
            ids.add("");
            modelSettings.add(null);
            for (JSONObject value : Json.rows(result.optJSONArray("data"))) {
                String id = Json.first(Json.string(value, "model"), Json.string(value, "id"));
                if (!id.isEmpty() && !value.optBoolean("hidden")) {
                    ids.add(id);
                    names.add(Json.first(Json.string(value, "displayName"), id));
                    modelSettings.add(value);
                }
            }
            new AlertDialog.Builder(app).setTitle("下一轮使用的模型")
                .setSingleChoiceItems(names.toArray(new String[0]), Math.max(0, ids.indexOf(model)), (dialog, chosen) -> {
                    model = ids.get(chosen);
                    effort = "";
                    dialog.dismiss();
                    renderNotice(names.get(chosen));
                    JSONObject chosenModel = modelSettings.get(chosen);
                    if (chosenModel != null) chooseEffort(chosenModel);
                }).setNegativeButton("关闭", null).show();
        });
    }

    private void chooseEffort(JSONObject chosen) {
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<String> values = new ArrayList<>();
        labels.add("沿用模型默认");
        values.add("");
        for (JSONObject option : Json.rows(chosen.optJSONArray("supportedReasoningEfforts"))) {
            String mode = Json.string(option, "reasoningEffort");
            if (mode.isEmpty()) continue;
            values.add(mode);
            labels.add(switch (mode) {
                case "low", "minimal" -> "低";
                case "medium" -> "中";
                case "high" -> "高";
                case "xhigh", "max" -> "最高";
                case "none" -> "关闭";
                default -> mode;
            });
        }
        if (values.size() > 1) new AlertDialog.Builder(app).setTitle("推理强度")
            .setItems(labels.toArray(new String[0]), (dialog, index) -> effort = values.get(index))
            .setNegativeButton("使用默认", null).show();
    }

    private void goal() {
        app.call("thread/goal/get", Json.of("threadId", threadId), (result, error) -> {
            if (closed) return;
            if (error != null) { failure(error); return; }
            JSONObject goal = result.optJSONObject("goal");
            EditText text = ui.input("输入目标", 5);
            text.setText(Json.string(goal, "objective"));
            AlertDialog.Builder builder = new AlertDialog.Builder(app).setTitle("原会话目标").setView(text)
                .setNegativeButton("关闭", null);
            if (app.supports("thread/goal/set")) builder.setPositiveButton("保存目标", (dialog, which) -> {
                String objective = text.getText().toString().trim();
                if (!objective.isEmpty()) app.call("thread/goal/set", Json.of("threadId", threadId, "objective", objective),
                    (response, failure) -> { if (failure == null) renderNotice("已更新目标"); else failure(failure); });
            });
            if (goal != null && app.supports("thread/goal/clear")) builder.setNeutralButton("清除目标", (dialog, which) ->
                app.call("thread/goal/clear", Json.of("threadId", threadId),
                    (response, failure) -> { if (failure == null) renderNotice("已清除目标"); else failure(failure); }));
            builder.show();
        });
    }

    private void inspectQueue() {
        readQueue("", 25, new ArrayList<>(), (data, complete) -> {
            if (data.isEmpty()) { app.toast("桌面端待发送队列为空。"); return; }
            ArrayList<String> labels = new ArrayList<>();
            for (int i = 0; i < data.size(); i++) {
                labels.add((i + 1) + "   " + Timeline.truncate(Timeline.inputs(data.get(i).optJSONArray("input")), 180));
            }
            new AlertDialog.Builder(app).setTitle("待发送队列").setItems(labels.toArray(new String[0]),
                (dialog, which) -> inspectQueuedItem(data.get(which), which, complete)).show();
        });
    }

    private interface QueueResult {
        void done(List<JSONObject> items, boolean complete);
    }

    private void readQueue(String cursor, int limit, List<JSONObject> collected, QueueResult result) {
        JSONObject args = Json.of("threadId", threadId, "limit", limit);
        if (!cursor.isEmpty()) put(args, "cursor", cursor);
        app.call("thread/queue/list", args, (response, error) -> {
            if (closed) return;
            if (error != null) {
                if (tooLarge(error) && limit > 1) readQueue(cursor, Math.max(1, limit / 4), collected, result);
                else failure(error);
                return;
            }
            for (JSONObject item : Json.rows(response.optJSONArray("data"))) {
                if (collected.size() >= 100) { result.done(collected, false); return; }
                collected.add(item);
            }
            String next = Json.string(response, "nextCursor");
            if (next.isEmpty()) result.done(collected, true);
            else if (next.equals(cursor) || collected.size() >= 100) result.done(collected, false);
            else readQueue(next, 25, collected, result);
        });
    }

    private void inspectQueuedItem(JSONObject queued, int position, boolean complete) {
        String item = Json.string(queued, "id");
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        labels.add("查看及复制内容");
        actions.add(() -> {
            String text = Timeline.inputs(queued.optJSONArray("input"));
            new AlertDialog.Builder(app).setTitle("排队消息").setMessage(text)
                .setNegativeButton("关闭", null).setPositiveButton("复制", (dialog, index) -> copyContent(text)).show();
        });
        List<JSONObject> original = Json.rows(queued.optJSONArray("input"));
        if (app.supports("thread/queue/update") && !original.isEmpty()
            && original.stream().allMatch(entry -> Json.string(entry, "type").equals("text"))) {
            labels.add("编辑排队消息");
            actions.add(() -> editQueueItem(item, Timeline.inputs(queued.optJSONArray("input"))));
        }
        if (complete && position > 0 && app.supports("thread/queue/reorder")) {
            labels.add("移到队首");
            actions.add(() -> moveQueueItem(item, 0));
            labels.add("向上移动一位");
            actions.add(() -> moveQueueItem(item, -1));
        }
        if (app.supports("thread/queue/delete")) {
            labels.add("移除排队消息");
            actions.add(() -> new AlertDialog.Builder(app).setTitle("移除此条排队消息？")
                .setNegativeButton("取消", null).setPositiveButton("移除", (dialog, button) -> app.call("thread/queue/delete",
                    Json.of("threadId", threadId, "queuedSubmissionId", item), (result, error) -> {
                        if (error != null) failure(error);
                        else inspectQueue();
                    })).show());
        }
        if (timeline.activeTurn.isEmpty() && !activeStatus() && app.supports("thread/queue/start")) {
            labels.add("现在发送");
            actions.add(() -> app.call("thread/queue/start",
                Json.of("threadId", threadId, "queuedSubmissionId", item),
                (result, error) -> { if (error != null) failure(error); else renderNotice("电脑已接受队列消息"); }));
        }
        new AlertDialog.Builder(app).setTitle("排队消息").setItems(labels.toArray(new String[0]),
            (dialog, index) -> actions.get(index).run()).setNegativeButton("关闭", null).show();
    }

    private void editQueueItem(String id, String text) {
        EditText field = ui.input("编辑排队消息", 7);
        field.setText(text);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24_000)});
        new AlertDialog.Builder(app).setTitle("编辑排队消息").setView(field).setNegativeButton("取消", null)
            .setPositiveButton("保存", (dialog, which) -> {
                String next = field.getText().toString().trim();
                if (next.isEmpty()) { app.toast("请输入消息内容。"); return; }
                app.call("thread/queue/update", Json.of("threadId", threadId, "queuedSubmissionId", id,
                    "input", new JSONArray().put(Json.of("type", "text", "text", next, "text_elements", new JSONArray()))),
                    (result, error) -> { if (error != null) failure(error); else inspectQueue(); });
            }).show();
    }

    private void moveQueueItem(String id, int offset) {
        readQueue("", 25, new ArrayList<>(), (rows, complete) -> {
            if (!complete) { app.toast("请先缩短桌面队列，再重新排序。"); return; }
            List<String> ids = new ArrayList<>();
            for (JSONObject row : rows) ids.add(Json.string(row, "id"));
            int current = ids.indexOf(id);
            if (current < 0) { app.toast("此消息已离开桌面队列。"); return; }
            int destination = offset == 0 ? 0 : Math.max(0, current + offset);
            if (current == destination) { inspectQueue(); return; }
            ids.remove(current);
            ids.add(destination, id);
            app.call("thread/queue/reorder", Json.of("threadId", threadId, "queuedSubmissionIds", new JSONArray(ids)),
                (result, error) -> { if (error != null) failure(error); else inspectQueue(); });
        });
    }

    private void chooseAttachment() {
        if (loadingImage) return;
        LinearLayout menu = ui.vertical();
        ui.inset(menu, 6, 7, 6, 7);
        menu.setBackground(ui.shape(PANEL, 21, LINE));
        int width = Math.min(picker.getRootView().getWidth() - ui.dp(28), ui.dp(250));
        if (width <= 0) return;
        PopupWindow popup = new PopupWindow(menu, width, -2, true);
        popup.setBackgroundDrawable(ui.shape(PANEL, 21, 0));
        popup.setElevation(ui.dp(14));
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        if (app.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)) {
            addInputAction(menu, popup, Symbol.CAMERA, "拍照", app::takePhoto);
        }
        addInputAction(menu, popup, Symbol.PHOTO, "上传照片", () -> openPicker(true));
        if (app.documentLimit() > 0) addInputAction(menu, popup, Symbol.FILE, "上传文件", () -> openPicker(false));
        if (app.ready() && app.supports("model/list")) {
            addInputAction(menu, popup, Symbol.MODEL, "选择模型", this::chooseModel);
        }
        menu.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        popup.showAsDropDown(picker, -ui.dp(2), -picker.getHeight() - menu.getMeasuredHeight() - ui.dp(12), Gravity.START);
    }

    private void addInputAction(LinearLayout menu, PopupWindow popup, Symbol symbol, String label, Runnable action) {
        LinearLayout row = ui.horizontal();
        row.setBackground(ui.ripple(Color.TRANSPARENT, 13));
        ImageButton icon = ui.icon(symbol, "", TEXT, Color.TRANSPARENT, () -> {});
        icon.setClickable(false);
        icon.setFocusable(false);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(icon);
        TextView text = ui.bold(label, 15, TEXT);
        row.addView(text, ui.weight());
        row.setFocusable(true);
        row.setOnClickListener(view -> {
            popup.dismiss();
            action.run();
        });
        menu.addView(row, ui.whole());
    }

    private void openPicker(boolean image) {
        if (attachments.size() >= app.attachmentCount()) {
            app.toast("本条消息最多添加 " + app.attachmentCount() + " 个附件。");
            return;
        }
        Intent select = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(image ? "image/*" : "*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, app.attachmentCount() - attachments.size() > 1);
        try { app.startActivityForResult(select, image ? MainActivity.PICK_IMAGE : MainActivity.PICK_FILE); }
        catch (android.content.ActivityNotFoundException missing) { app.toast("系统未提供文件选择器。"); }
    }

    private void preview(Timeline.Item item) {
        app.call("remote/image/read", Json.of("threadId", threadId, "turnId", item.turn, "itemId", item.id),
            (result, error) -> {
                if (closed) return;
                if (error != null) { failure(error); return; }
                openImagePreview(Json.first(Json.string(result, "name"), "截图"), Json.string(result, "image"));
            });
    }

    private void openImagePreview(String name, String image) {
        if (previewDecoding) return;
        int separator = image.indexOf(',');
        if (image.length() > 600_000 || separator < 0 || !image.startsWith("data:image/")) {
            app.toast("图片无法预览。");
            return;
        }
        previewDecoding = true;
        new Thread(() -> {
            Bitmap decoded = null;
            try {
                byte[] encoded = Base64.decode(image.substring(separator + 1), Base64.NO_WRAP);
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(encoded, 0, encoded.length, bounds);
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = imageSample(bounds, 1800);
                decoded = BitmapFactory.decodeByteArray(encoded, 0, encoded.length, options);
            } catch (IllegalArgumentException invalid) {
                // Show the same unavailable state for malformed image data.
            }
            Bitmap result = decoded;
            app.main.post(() -> {
                previewDecoding = false;
                if (closed) {
                    if (result != null) result.recycle();
                    return;
                }
                if (result == null) app.toast("图片无法解码。");
                else AttachmentPreview.openImage(app, ui, name, result);
            });
        }, "attachment-preview").start();
    }

    private void showSelectedAttachments() {
        attachmentCards.removeAllViews();
        attachmentTray.setVisibility(attachments.isEmpty() ? View.GONE : View.VISIBLE);
        composer.setMaxLines(attachments.isEmpty() ? 4 : 2);
        for (Attachment item : attachments) {
            AttachmentPreview card = new AttachmentPreview(app, ui, null, () -> {
                attachments.remove(item);
                showSelectedAttachments();
                refreshComposer();
            });
            card.show(item.name, item.details, item.thumbnail, () -> previewAttachment(item.name, item.details,
                Json.string(item.input, "url")));
            attachmentCards.addView(card.view, new LinearLayout.LayoutParams(ui.dp(228), -2));
        }
        if (!attachments.isEmpty()) attachmentTray.post(() -> attachmentTray.smoothScrollTo(attachmentCards.getWidth(), 0));
    }

    private void rememberSentAttachments(String client, String text, List<Attachment> selected) {
        if (sentAttachments.size() >= 4) sentAttachments.remove(sentAttachments.keySet().iterator().next());
        List<SentAttachment> media = new ArrayList<>();
        for (Attachment item : selected) {
            media.add(new SentAttachment(item.name, item.details, item.thumbnail, Json.string(item.input, "url")));
        }
        sentAttachments.put(client, new SentPayload(text, media));
    }

    private void previewAttachment(String name, String details, String image) {
        if (!image.isEmpty()) openImagePreview(name, image);
        else new AlertDialog.Builder(app).setTitle("文档附件").setMessage(name + "\n\n" + details)
            .setPositiveButton("关闭", null).show();
    }

    void attach(List<Uri> uris, boolean imagesOnly, Runnable cleanup) {
        if (closed || loadingImage || uris.isEmpty()) {
            cleanup.run();
            return;
        }
        int slots = app.attachmentCount() - attachments.size();
        if (uris.size() > slots) {
            cleanup.run();
            app.toast(slots > 0 ? "还可以添加 " + slots + " 个附件，请少选一些。" : "附件已达到数量上限。");
            return;
        }
        int budget = app.attachmentBudget() - attachmentBytes(attachments);
        if (budget <= 0) {
            cleanup.run();
            app.toast("附件已达到大小上限。请先移除一个附件。");
            return;
        }
        loadingImage = true;
        renderNotice("正在准备 " + uris.size() + " 个附件…");
        refreshComposer();
        int maxDocument = app.documentLimit();
        Set<String> extensions = app.documentExtensions();
        new Thread(() -> {
            List<Attachment> prepared = null;
            String issue = null;
            try {
                prepared = prepareAttachments(uris, imagesOnly, maxDocument, extensions, budget);
            } catch (IllegalArgumentException invalid) { issue = invalid.getMessage(); }
            catch (Exception unreadable) {
                issue = "有附件无法读取，或压缩后仍超过大小限制。";
            } finally {
                cleanup.run();
            }
            List<Attachment> files = prepared;
            String error = issue;
            app.main.post(() -> {
                if (closed) return;
                loadingImage = false;
                renderNotice("");
                if (files == null) app.toast(error);
                else attachments.addAll(files);
                showSelectedAttachments();
                refreshComposer();
            });
        }, "image-picker").start();
    }

    private List<Attachment> prepareAttachments(List<Uri> uris, boolean imagesOnly, int documentLimit,
                                                 Set<String> extensions, int budget) throws IOException {
        Attachment[] result = new Attachment[uris.size()];
        int images = 0;
        int remaining = budget;
        for (int i = 0; i < uris.size(); i++) {
            Uri uri = uris.get(i);
            String type = imagesOnly ? "image/*" : app.getContentResolver().getType(uri);
            if (type != null && type.startsWith("image/")) images++;
            else {
                result[i] = document(uri, documentLimit, extensions);
                remaining -= result[i].bytes;
                if (remaining < 0) throw new IllegalArgumentException("所有附件超过本次剩余的 " + attachmentSize(budget) + "。");
            }
        }
        for (int i = 0; i < result.length; i++) {
            if (result[i] != null) continue;
            int imageBudget = Math.min(MAX_IMAGE_BYTES, remaining / images--);
            if (imageBudget < 1024) throw new IllegalArgumentException("附件大小不足以加入这些照片。");
            result[i] = imageAttachment(uris.get(i), imageBudget);
            remaining -= result[i].bytes;
        }
        return List.of(result);
    }

    private static int attachmentBytes(List<Attachment> values) {
        return values.stream().mapToInt(Attachment::bytes).sum();
    }

    private Attachment document(Uri uri, int max, Set<String> extensions) throws IOException {
        String name = null;
        try (var metadata = app.getContentResolver().query(uri,
            new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (metadata != null && metadata.moveToFirst()) {
                int nameColumn = metadata.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeColumn = metadata.getColumnIndex(OpenableColumns.SIZE);
                if (nameColumn >= 0) name = metadata.getString(nameColumn);
                if (sizeColumn >= 0 && !metadata.isNull(sizeColumn) && metadata.getLong(sizeColumn) > max) {
                    throw new IllegalArgumentException("文档最大允许 " + (max / 1024) + " KiB。");
                }
            }
        }
        if (name == null || max <= 0 || name.length() > 150 || name.contains("/") || name.contains("\\")
            || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("此文档的文件名无效。");
        }
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || !extensions.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("支持的文档格式为 " + TextUtils.join("、", extensions) + "。");
        }
        ByteArrayOutputStream content = new ByteArrayOutputStream(Math.min(32_768, max));
        byte[] block = new byte[8_192];
        try (InputStream source = app.getContentResolver().openInputStream(uri)) {
            if (source == null) throw new IOException("Missing document");
            int bytes;
            while ((bytes = source.read(block)) >= 0) {
                if (content.size() + bytes > max) throw new IllegalArgumentException("文档最大允许 " + (max / 1024) + " KiB。");
                content.write(block, 0, bytes);
            }
        }
        if (content.size() == 0) throw new IllegalArgumentException("文档没有可发送的内容。");
        return new Attachment(Json.of("type", "file", "name", name,
            "base64", Base64.encodeToString(content.toByteArray(), Base64.NO_WRAP)), name,
            name.substring(dot + 1).toUpperCase(Locale.ROOT) + "  ·  " + attachmentSize(content.size()), null, content.size());
    }

    private Attachment imageAttachment(Uri image, int budget) throws IOException {
        String name = "图片";
        try (var metadata = app.getContentResolver().query(image, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (metadata != null && metadata.moveToFirst()) {
                name = Timeline.truncate(Json.first(metadata.getString(0), name).replaceAll("[\\r\\n\\t]", " "), 150);
            }
        } catch (RuntimeException unavailable) {
            // Providers may allow reading the image without exposing its display name.
        }
        BitmapFactory.Options size = new BitmapFactory.Options();
        size.inJustDecodeBounds = true;
        try (InputStream stream = app.getContentResolver().openInputStream(image)) {
            if (stream == null) throw new IOException("Image missing");
            BitmapFactory.decodeStream(stream, null, size);
        }
        if (size.outWidth <= 0 || size.outHeight <= 0) throw new IOException("Not an image");
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = imageSample(size, 1400);
        Bitmap bitmap;
        try (InputStream stream = app.getContentResolver().openInputStream(image)) {
            bitmap = BitmapFactory.decodeStream(stream, null, options);
        }
        if (bitmap == null) throw new IOException("Decode failed");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(128_000);
            int rotation = imageRotation(image);
            if (rotation != 0) {
                Matrix alignment = new Matrix();
                alignment.postRotate(rotation);
                Bitmap upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), alignment, true);
                if (upright != bitmap) bitmap.recycle();
                bitmap = upright;
            }
            while (true) {
                for (int quality : new int[]{87, 74, 61, 48, 36, 28}) {
                    bytes.reset();
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bytes) && bytes.size() <= budget) {
                        byte[] encoded = bytes.toByteArray();
                        String imageUrl = "data:image/jpeg;base64," + Base64.encodeToString(encoded, Base64.NO_WRAP);
                        BitmapFactory.Options thumbnailSize = new BitmapFactory.Options();
                        thumbnailSize.outWidth = bitmap.getWidth();
                        thumbnailSize.outHeight = bitmap.getHeight();
                        thumbnailSize.inSampleSize = imageSample(thumbnailSize, 224);
                        Bitmap thumbnail = BitmapFactory.decodeByteArray(encoded, 0, encoded.length, thumbnailSize);
                        return new Attachment(Json.of("type", "image", "url", imageUrl), name,
                            "图片  ·  " + attachmentSize(encoded.length), thumbnail, encoded.length);
                    }
                }
                if (Math.max(bitmap.getWidth(), bitmap.getHeight()) <= 320) throw new IOException("Image too large");
                Bitmap smaller = Bitmap.createScaledBitmap(bitmap, Math.max(1, bitmap.getWidth() * 3 / 4),
                    Math.max(1, bitmap.getHeight() * 3 / 4), true);
                bitmap.recycle();
                bitmap = smaller;
            }
        } finally {
            bitmap.recycle();
        }
    }

    private int imageRotation(Uri uri) {
        try (InputStream stream = app.getContentResolver().openInputStream(uri)) {
            if (stream == null) return 0;
            int tag = new android.media.ExifInterface(stream).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1);
            return switch (tag) { case 6 -> 90; case 3 -> 180; case 8 -> 270; default -> 0; };
        } catch (IOException | RuntimeException unavailable) { return 0; }
    }

    private static int imageSample(BitmapFactory.Options image, int maxEdge) {
        int sample = 1;
        int size = Math.max(image.outWidth, image.outHeight);
        while (size / sample > maxEdge) sample *= 2;
        return sample;
    }

    private static String attachmentSize(int bytes) {
        return bytes < 1024 ? bytes + " B" : Math.round(bytes / 1024f) + " KB";
    }

    private static CharSequence colorPatch(String diff) {
        SpannableString styled = new SpannableString(diff);
        int offset = 0;
        int highlighted = 0;
        while (offset < diff.length() && highlighted < 1_200) {
            int newline = diff.indexOf('\n', offset);
            int end = newline < 0 ? diff.length() : newline;
            char kind = diff.charAt(offset);
            if (end > offset && (kind == '+' || kind == '-' || kind == '@')) {
                styled.setSpan(new ForegroundColorSpan(kind == '+' ? ACCENT : kind == '-' ? ERROR : ALERT),
                    offset, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                highlighted++;
            }
            offset = end + 1;
        }
        return styled;
    }

    private void openOutput(Timeline.Item item) {
        boolean canReloadClipped = item.clipped && item.nativeSeen && !item.turn.isEmpty() && app.supports("thread/items/read");
        if (!item.outputDeferred && !canReloadClipped) {
            showOutput(item.title, item.text.toString() + (item.clipped ? "\n\n… 单项内容达到手机显示上限" : ""));
            return;
        }
        if (!app.supports("thread/items/read")) { app.toast("当前 Codex 版本未提供单项完整输出。"); return; }
        long requested = timeline.revision();
        app.call("thread/items/read", Json.of("threadId", threadId, "turnId", item.turn,
            "itemIds", new JSONArray().put(item.id)), (response, error) -> {
                if (closed) return;
                if (error != null) { failure(error); return; }
                List<JSONObject> rows = Json.rows(response.optJSONArray("data"));
                if (rows.isEmpty()) { app.toast("电脑没有返回这项输出。"); return; }
                if (timeline.mergeUpdates(rows, requested)) markCacheChanged();
                Timeline.Item loaded = timeline.at(item.id);
                if (loaded != null) {
                    dirty.add(loaded.id);
                    schedule();
                    showOutput(loaded.title, loaded.text.toString() + (loaded.clipped ? "\n\n… 单项内容达到手机显示上限" : ""));
                }
            });
    }

    private void showOutput(String title, String value) {
        TextView body = ui.text(value, 14, TEXT);
        body.setTextIsSelectable(true);
        body.setLineSpacing(ui.dp(3), 1f);
        ui.inset(body, 18, 10, 18, 14);
        ScrollView scroll = new ScrollView(app);
        scroll.addView(body);
        new AlertDialog.Builder(app).setTitle(title).setView(scroll).setNegativeButton("关闭", null)
            .setPositiveButton("复制", (dialog, which) -> copyContent(value)).show();
    }

    private final class MessageAdapter extends BaseAdapter {
        private final Map<String, Integer> indexes = new HashMap<>();
        private List<Timeline.Item> rows = new ArrayList<>();
        private record Holder(LinearLayout line, LinearLayout bubble, TextView time, TextView title, TextView command,
                              TextView detail, TextView body, LinearLayout media, TextView image, TextView more,
                              ImageButton action, ImageButton copy) {}

        void setRows(List<Timeline.Item> rows) {
            this.rows = rows;
            indexes.clear();
            for (int i = 0; i < rows.size(); i++) indexes.put(rows.get(i).id, i);
            notifyDataSetChanged();
        }

        int indexOf(String id) {
            return indexes.getOrDefault(id, -1);
        }

        @Override public int getCount() { return rows.size(); }
        @Override public Timeline.Item getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return rows.get(i).id.hashCode(); }
        @Override public boolean hasStableIds() { return true; }

        @Override public View getView(int index, View reuse, ViewGroup parent) {
            LinearLayout outer;
            Holder holder;
            if (reuse == null) {
                outer = ui.vertical();
                ui.inset(outer, 0, 5, 0, 9);
                TextView time = ui.text("", 11, DIM);
                time.setGravity(Gravity.CENTER);
                ui.inset(time, 0, 8, 0, 9);
                outer.addView(time, ui.whole());
                LinearLayout line = ui.horizontal();
                line.setGravity(Gravity.END | Gravity.TOP);
                ImageButton action = ui.icon(Symbol.MORE, "原消息操作", DIM, Color.TRANSPARENT, () -> {});
                line.addView(action);
                LinearLayout bubble = ui.vertical();
                TextView title = ui.bold("", 13, MUTED);
                bubble.addView(title, ui.whole());
                TextView command = ui.quietButton("命令执行", () -> {});
                command.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                ui.inset(command, 0, 0, 12, 0);
                bubble.addView(command, ui.whole());
                TextView detail = ui.text("", 12, MUTED);
                ui.inset(detail, 0, 6, 0, 0);
                detail.setTextIsSelectable(true);
                bubble.addView(detail, ui.whole());
                TextView body = ui.text("", 15, TEXT);
                body.setLineSpacing(ui.dp(4), 1.10f);
                body.setTextIsSelectable(true);
                MarkdownText.enableLinks(body);
                bubble.addView(body, ui.whole());
                LinearLayout media = ui.vertical();
                bubble.addView(media, ui.whole());
                TextView image = ui.button("查看截图", false, () -> {});
                bubble.addView(image, ui.stand());
                TextView more = ui.quietButton("查看输出", () -> {});
                bubble.addView(more, ui.stand());
                ImageButton copy = ui.icon(Symbol.COPY, "复制回复", MUTED, Color.TRANSPARENT, () -> {});
                bubble.addView(copy);
                line.addView(bubble, ui.whole());
                outer.addView(line, ui.whole());
                holder = new Holder(line, bubble, time, title, command, detail, body, media, image, more, action, copy);
                outer.setTag(holder);
            } else {
                outer = (LinearLayout) reuse;
                holder = (Holder) outer.getTag();
            }
            bind(holder, getItem(index), index);
            return outer;
        }

        void bind(Holder holder, Timeline.Item item, int index) {
            boolean mine = item.type.equals("userMessage");
            boolean reply = item.type.equals("agentMessage");
            boolean inline = screen.equals("chat") && item.type.equals("commandExecution");
            boolean collapsed = inline && !expandedCommands.contains(item.id);
            boolean code = inline || item.type.equals("commandExecution") || item.type.equals("fileChange");
            boolean leading = index == 0 || !rows.get(index - 1).turn.equals(item.turn);
            holder.time.setVisibility(leading && item.startedAtMs > 0 ? View.VISIBLE : View.GONE);
            if (leading && item.startedAtMs > 0) holder.time.setText(timeLabel.format(new Date(item.startedAtMs)));
            LinearLayout.LayoutParams bounds = (LinearLayout.LayoutParams) holder.bubble.getLayoutParams();
            int width = mine ? -2 : -1;
            if (bounds.width != width) {
                bounds.width = width;
                holder.bubble.setLayoutParams(bounds);
            }
            holder.line.setPaddingRelative(mine ? ui.dp(16) : 0, 0, 0, 0);
            holder.bubble.setBackground(mine ? ui.shape(BUBBLE, 22, 0)
                : reply || inline ? null : ui.shape(PANEL, 15, LINE));
            if (reply || inline) ui.inset(holder.bubble, 0, 0, 0, 0);
            else ui.inset(holder.bubble, 14, 11, 14, 11);
            holder.title.setVisibility(mine || inline || reply && item.settled ? View.GONE : View.VISIBLE);
            holder.title.setText(reply ? "正在回复" : item.title + (item.status.isEmpty() ? "" : "  ·  " + Json.mapStatus(item.status)));
            holder.title.setTextColor(reply ? ACCENT : MUTED);
            holder.title.setOnLongClickListener(view -> { copyContent(item.text); return true; });
            holder.command.setVisibility(inline ? View.VISIBLE : View.GONE);
            if (inline) {
                holder.command.setText(item.title + (collapsed ? "  ›" : "  ⌄"));
                holder.command.setContentDescription((collapsed ? "展开" : "收起") + "命令执行");
                holder.command.setOnClickListener(view -> {
                    if (!expandedCommands.add(item.id)) expandedCommands.remove(item.id);
                    bind(holder, item, index);
                });
            }
            boolean canAct = mine && item.nativeSeen && !item.turn.isEmpty() && app.ready()
                && (app.supports("thread/fork") || app.supports("thread/revert"));
            holder.action.setVisibility(canAct ? View.VISIBLE : View.GONE);
            if (canAct) holder.action.setOnClickListener(view -> messageActions(item));
            holder.detail.setText(item.detail);
            holder.detail.setVisibility(collapsed || item.detail.isEmpty() ? View.GONE : View.VISIBLE);
            SentPayload sent = mine ? sentAttachments.get(item.id) : null;
            String value = Timeline.truncate(sent == null ? item.text.toString() : sent.text, DRAW_CHARS);
            holder.body.setTypeface(code ? Typeface.MONOSPACE : Typeface.DEFAULT);
            holder.body.setTextSize(code ? 12 : item.chat() ? 16 : 14);
            holder.body.setTextColor(code ? CODE : TEXT);
            boolean rendered = item.type.equals("agentMessage") || item.type.equals("plan");
            holder.body.setText(rendered && (item.settled || value.length() <= 5_000) ? MarkdownText.format(value) : value);
            ui.inset(holder.body, 0, holder.title.getVisibility() == View.VISIBLE ? 6 : 0, 0, 0);
            holder.body.setVisibility(collapsed || value.isEmpty() ? View.GONE : View.VISIBLE);
            holder.copy.setVisibility(reply && item.settled && !value.isEmpty() ? View.VISIBLE : View.GONE);
            if (reply && item.settled) holder.copy.setOnClickListener(view -> copyContent(item.text));
            bindMedia(holder.media, sent);
            boolean canOpen = item.type.equals("imageView") && !item.turn.isEmpty() && app.supports("remote/image/read");
            holder.image.setVisibility(canOpen ? View.VISIBLE : View.GONE);
            if (canOpen) holder.image.setOnClickListener(view -> preview(item));
            boolean expandable = !collapsed && (item.outputDeferred || item.text.length() > DRAW_CHARS);
            holder.more.setVisibility(expandable ? View.VISIBLE : View.GONE);
            if (expandable) {
                holder.more.setText(item.outputDeferred ? "从电脑读取完整输出" : item.clipped ? "展开已载入内容" : "展开完整内容");
                holder.more.setOnClickListener(view -> openOutput(item));
            }
        }

        private void bindMedia(LinearLayout media, SentPayload sent) {
            if (media.getTag() == sent) return;
            media.setTag(sent);
            media.removeAllViews();
            media.setVisibility(sent == null ? View.GONE : View.VISIBLE);
            if (sent == null) return;
            for (SentAttachment item : sent.attachments) {
                AttachmentPreview card = new AttachmentPreview(app, ui, null, null);
                card.show(item.name, item.details, item.thumbnail, () -> previewAttachment(item.name, item.details, item.imageData));
                media.addView(card.view, ui.whole());
            }
        }
    }
}
