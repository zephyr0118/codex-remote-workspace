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
import android.graphics.drawable.InsetDrawable;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.InputFilter;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.SpannedString;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.Base64;
import android.util.LruCache;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.text.SimpleDateFormat;
import java.util.Date;

final class ChatScreen {
    private static final int HISTORY_LIMIT = 40;
    private static final int REPLAY_PAGES = 6;
    private static final int MAX_IMAGE_BYTES = 320_000;
    private static final String SNAPSHOT_PREFIX = "codex-upload-";
    private static final int DRAW_CHARS = 16_000;
    private static final int DRAW_CODE_CHARS = 6_000;
    private static final int MESSAGE_ACTION_MENU_ID = 42;
    private record Attachment(JSONObject input, String name, String details, Bitmap thumbnail, int bytes, File snapshot) {
        boolean staged() { return snapshot != null; }
    }
    private record PendingSend(String method, String running, String typed, String quote, String text, List<Attachment> selected,
                               String model, String effort) {}
    private record Preparation(Thread worker, AtomicReference<List<Attachment>> ready) {}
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
    private final LinearLayout transferControls;
    private final ProgressBar transferProgress;
    private final TextView transferStatus;
    private final ImageButton picker;
    private final ImageButton newChat;
    private final ImageButton moreActions;
    private final LinearLayout loadingControls;
    private final LinearLayout tabBar;
    private final TextView[] tabs = new TextView[3];
    private final LinearLayout approvals;
    private final ListView list;
    private final TextView jump;
    private final LinearLayout empty;
    private final TextView emptyTitle;
    private final ScrollView diffScroll;
    private final TextView diffText;
    private final TextView diffFile;
    private final EditText composer;
    private final LinearLayout inputCard;
    private final LinearLayout replyBar;
    private final TextView replyExcerpt;
    private final MessageAdapter adapter = new MessageAdapter();
    private final Set<String> dirty = new HashSet<>();
    private final Map<String, SentPayload> sentAttachments = new LinkedHashMap<>();
    private final Set<String> expandedCommands = new HashSet<>();
    private final Map<String, Integer> commandsPerTurn = new HashMap<>();
    private final Set<String> conversationCommands = new HashSet<>();
    private final Map<String, ScrollPosition> tabPositions = new HashMap<>(2);
    private final SimpleDateFormat timeLabel = new SimpleDateFormat("MM-dd  HH:mm", Locale.getDefault());
    private final SimpleDateFormat dateLabel = new SimpleDateFormat("M月d日", Locale.getDefault());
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
    private boolean sendingAnswer;
    private String replyQuote = "";
    private boolean loadingImage;
    private Preparation preparingAttachments;
    private AttachmentTransfer attachmentTransfer;
    private boolean previewDecoding;
    private DesktopImageDownload desktopImageDownload;
    private String previewingImage;
    private int imagePreviewPercent = -1;
    private boolean closed;
    private boolean draftEdited;
    private boolean restoringDraft;
    private boolean scheduled;
    private boolean rebuildRows = true;
    private boolean stickToEnd = true;
    private boolean scrolling;
    private boolean unseenUpdates;
    private boolean pendingJump;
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
    private record ScrollPosition(String id, int top, boolean follow) {}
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
        ui.inset(heading, 10, 6, 10, 6);
        heading.addView(ui.icon(Symbol.MENU, "打开导航", TEXT, Color.TRANSPARENT, app::openNavigation));
        ui.hgap(heading, 4);
        LinearLayout names = ui.vertical();
        ui.inset(names, 2, 4, 4, 4);
        title = ui.bold(name.replace('\n', ' '), 17, TEXT);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        if (android.os.Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        names.addView(title, ui.whole());
        status = ui.text("", 12, MUTED);
        ui.inset(status, 0, 3, 0, 0);
        status.setMaxLines(1);
        status.setEllipsize(TextUtils.TruncateAt.END);
        names.addView(status, ui.whole());
        heading.addView(names, ui.weight());
        newChat = ui.icon(Symbol.NEW_CHAT, "新建会话", TEXT, Color.TRANSPARENT, () -> app.startChatFrom(thread));
        heading.addView(newChat);
        moreActions = ui.icon(Symbol.MORE, "会话操作", TEXT, Color.TRANSPARENT, this::actions);
        heading.addView(moreActions);
        view.addView(heading, ui.whole());

        tabBar = ui.horizontal();
        ui.inset(tabBar, 5, 0, 5, 0);
        tabBar.setBackground(ui.shape(CARD, 15, 0));
        String[] labels = {"对话", "执行过程", "文件变更"};
        String[] codes = {"chat", "activity", "diff"};
        for (int i = 0; i < codes.length; i++) {
            String code = codes[i];
            tabs[i] = ui.quietButton(labels[i], () -> showTab(code));
            ui.inset(tabs[i], 4, 6, 4, 6);
            tabs[i].setMaxLines(1);
            tabBar.addView(tabs[i], ui.weight());
        }
        LinearLayout.LayoutParams tabBounds = ui.whole();
        tabBounds.setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(4));
        view.addView(tabBar, tabBounds);

        approvals = ui.vertical();
        ui.inset(approvals, 16, 4, 16, 0);
        approvals.setVisibility(View.GONE);
        view.addView(approvals, ui.whole());

        loadingControls = ui.horizontal();
        ui.inset(loadingControls, 20, 0, 14, 0);
        notice = ui.text("", 12, MUTED);
        ui.inset(notice, 0, 5, 0, 5);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        loadingControls.addView(notice, ui.weight());
        older = ui.quietButton("更早消息", () -> reload(true));
        older.setVisibility(View.GONE);
        loadingControls.addView(older, ui.stand());
        view.addView(loadingControls, ui.whole());

        list = new ListView(app);
        ui.inset(list, 18, 9, 18, 16);
        list.setDivider(null);
        list.setClipToPadding(false);
        list.setOverscrollFooter(null);
        list.setVerticalScrollBarEnabled(false);
        list.setSelector(android.R.color.transparent);
        list.setAdapter(adapter);
        FrameLayout transcript = new FrameLayout(app);
        transcript.addView(list, new FrameLayout.LayoutParams(-1, -1));
        empty = ui.vertical();
        empty.setGravity(Gravity.CENTER);
        ui.inset(empty, 28, 10, 28, 10);
        emptyTitle = ui.bold("", 21, TEXT);
        emptyTitle.setGravity(Gravity.CENTER);
        empty.addView(emptyTitle, ui.whole());
        empty.setVisibility(View.GONE);
        transcript.addView(empty, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        jump = ui.button("↓   回到最新", false, this::jumpToLatest);
        jump.setElevation(ui.dp(4));
        jump.setVisibility(View.GONE);
        FrameLayout.LayoutParams jumpBounds = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        jumpBounds.bottomMargin = ui.dp(6);
        transcript.addView(jump, jumpBounds);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView source, int state) {
                if (state == SCROLL_STATE_TOUCH_SCROLL) pendingJump = false;
                scrolling = state != SCROLL_STATE_IDLE;
                if (!scrolling) updateScrollPosition();
            }

            @Override public void onScroll(AbsListView source, int first, int visible, int total) {
                updateOlderControl();
                if (scrolling) updateScrollPosition();
                else updateJump();
            }
        });
        list.addOnLayoutChangeListener((source, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int width = right - left;
            if (width != oldRight - oldLeft) {
                int margin = Math.max(0, width - ui.dp(660)) / 2 + ui.dp(18);
                list.setPaddingRelative(margin, ui.dp(9), margin, ui.dp(16));
            }
            if (stickToEnd && bottom - top != oldBottom - oldTop) followLayout();
        });
        view.addView(transcript, ui.fill());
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

        inputCard = ui.vertical();
        ui.inset(inputCard, 4, 2, 4, 2);
        inputCard.setBackground(ui.shape(PANEL, 24, LINE));
        inputCard.setElevation(ui.dp(2));
        transferControls = ui.vertical();
        ui.inset(transferControls, 10, 0, 5, 0);
        LinearLayout transferRow = ui.horizontal();
        transferStatus = ui.text("", 13, MUTED);
        transferRow.addView(transferStatus, ui.weight());
        transferRow.addView(ui.quietButton("取消", this::cancelAttachmentWork), ui.stand());
        transferControls.addView(transferRow, ui.whole());
        transferProgress = new ProgressBar(app, null, android.R.attr.progressBarStyleHorizontal);
        transferProgress.setMax(100);
        transferProgress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        transferControls.addView(transferProgress, new LinearLayout.LayoutParams(-1, ui.dp(4)));
        transferControls.setVisibility(View.GONE);
        inputCard.addView(transferControls, ui.whole());
        composer = ui.chatComposer("问问 Codex");
        composer.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24_000)});
        composer.setText(draft);
        composer.setContentDescription("给 Codex 发消息");
        replyBar = ui.horizontal();
        replyBar.setGravity(Gravity.CENTER_VERTICAL);
        replyBar.setBackground(ui.shape(BUBBLE, 13, 0));
        ui.inset(replyBar, 11, 0, 0, 0);
        replyExcerpt = ui.text("", 13, MUTED);
        replyExcerpt.setMaxLines(2);
        replyExcerpt.setEllipsize(TextUtils.TruncateAt.END);
        replyBar.addView(replyExcerpt, ui.weight());
        replyBar.addView(ui.icon(Symbol.CLOSE, "移除引用", MUTED, Color.TRANSPARENT, () -> setReplyQuote("")));
        LinearLayout.LayoutParams replyBounds = ui.whole();
        replyBounds.setMargins(ui.dp(5), ui.dp(5), ui.dp(5), 0);
        inputCard.addView(replyBar, replyBounds);
        replyBar.setVisibility(View.GONE);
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
        picker = ui.icon(Symbol.ATTACH, "添加附件或选择模型", TEXT, Color.TRANSPARENT, this::chooseAttachment);
        inputRow.addView(picker);
        inputRow.addView(composer, ui.weight());
        stop = ui.icon(Symbol.STOP, "停止当前执行", ERROR, Color.TRANSPARENT, this::confirmStop);
        stop.setVisibility(View.GONE);
        inputRow.addView(stop);
        send = ui.icon(Symbol.SEND, "发送给 Codex", INK, ACCENT, this::dispatch);
        send.setBackground(new InsetDrawable(ui.ripple(ACCENT, 22), ui.dp(4)));
        inputRow.addView(send);
        inputCard.addView(inputRow, ui.whole());
        LinearLayout.LayoutParams composerBounds = ui.whole();
        composerBounds.setMargins(ui.dp(13), ui.dp(3), ui.dp(13), ui.dp(9));
        view.addView(inputCard, composerBounds);
        updateTabs();
        MainActivity.watch(composer, typedText -> {
            refreshComposer();
            if (!restoringDraft) {
                draftEdited = true;
                app.rememberDraft(threadId, typedText);
            }
        });
        view.requestFocus();
        pendingChanged();
        statusChanged();
        renderNotice(app.ready() ? "正在读取原会话…" : "等待桌面连接");
        if (cache != null) cache.read(cacheRecord(), this::restoreCache);
    }

    String draft() { return composer.getText().toString(); }
    String projectId() { return Json.string(thread, "projectId"); }

    void restoreDraft(String text) {
        if (closed || draftEdited || text.isEmpty() || composer.length() > 0) return;
        restoringDraft = true;
        try {
            composer.setText(text);
            composer.setSelection(composer.length());
        } finally {
            restoringDraft = false;
        }
    }

    void close() {
        flushCache();
        closed = true;
        cancelAttachmentWork();
        if (desktopImageDownload != null) desktopImageDownload.cancel();
        discardSnapshots(attachments);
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
        String tokenSummary = screen.equals("activity") && timeline.latestRequestTokens > 0
            ? "  ·  最近使用 " + compactCount(timeline.latestRequestTokens) + " tokens" : "";
        String connection = cacheStale ? (app.ready() ? "正在核对手机缓存" : "离线 · 手机缓存") : app.healthText();
        boolean ready = app.ready();
        boolean running = activeStatus() || !timeline.activeTurn.isEmpty();
        String latest = Json.mapStatus(timeline.latestStatus);
        String state = ready && !cacheStale ? (running ? "Codex 正在处理"
            : latest.equals("失败") || latest.equals("已停止") ? "上次" + latest : "桌面已连接") + tokenSummary : connection;
        String context = project.isEmpty() ? state : !ready || cacheStale || running
            ? state + " · " + project : project + " · " + state;
        setLabel(status, context);
        status.setTextColor(ready && running && !cacheStale ? ACCENT : MUTED);
        newChat.setEnabled(ready && app.supports("thread/start"));
        newChat.setAlpha(newChat.isEnabled() ? 1f : 0.45f);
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
                        if (!finishUnmaterializedHistory(error, "thread/turns/list")) loadRecent(generation, false, false);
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
                        if (!timelineLoaded) showHistory(true);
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
                if (newest && cursor.isEmpty() && finishUnmaterializedHistory(error, "thread/items/list")) return;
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
            if (!previous && cursor.isEmpty() && finishUnmaterializedHistory(error, "thread/turns/list")) return;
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

    private boolean finishUnmaterializedHistory(String error, String method) {
        if (error == null) return false;
        String unmaterialized = "thread " + threadId + " is not materialized yet; " + method
            + " is unavailable before first user message";
        String message = error.trim();
        if (!message.equals(unmaterialized) && !message.equals(unmaterialized + ".")) return false;
        showHistory(true);
        finishHistory(null);
        return true;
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
        if (cacheStale && !app.ready() && timelineLoaded && (sequence <= 0 || epoch.isEmpty())) return;
        Timeline.Item row = timeline.apply(method, params);
        if (row != null) {
            boolean inChat = screen.equals("chat");
            boolean newCommand = inChat && row.type.equals("commandExecution") && conversationCommands.add(row.id);
            if (screen.equals("diff")) {
                if (row.type.equals("fileChange") && timeline.diff.isEmpty()) schedule();
            } else if (inChat ? row.chat() || newCommand : !row.chat()) {
                dirty.add(row.id);
                if (newCommand || adapter.indexOf(row.id) < 0 || !row.questionReplies.isEmpty()) rebuildRows = true;
                if (!stickToEnd) unseenUpdates = true;
                schedule();
            }
        }
        if (row != null || method.startsWith("turn/") || method.equals("thread/tokenUsage/updated")) {
            savedMarker = desktopMarker = "";
            markCacheChanged();
        }
        if (method.equals("thread/status/changed") || method.equals("turn/started") || method.equals("turn/completed")
            || method.equals("thread/tokenUsage/updated")) {
            statusChanged();
        }
        if (screen.equals("diff") && method.startsWith("turn/")) schedule();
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
        boolean enabled = app.ready() && !sending && !sendingAnswer && !loadingImage && !busyUnknown
            && (TextUtils.getTrimmedLength(composer.getText()) > 0 || !attachments.isEmpty());
        send.setEnabled(enabled);
        send.setAlpha(enabled ? 1f : 0.40f);
        send.setContentDescription(sending ? "正在发送" : active ? "选择发送方式，改方向或排队" : "发送给 Codex");
        picker.setEnabled(!loadingImage && !sending);
        picker.setAlpha(picker.isEnabled() ? 1f : 0.50f);
        stop.setVisibility(active && app.supports("turn/interrupt") ? View.VISIBLE : View.GONE);
        stop.setEnabled(app.ready() && !sending);
        older.setEnabled(!reading && app.ready());
    }

    private boolean activeStatus() {
        return app.status(threadId).equals("active") || app.status(threadId).equals("inProgress");
    }

    private void showTab(String tab) {
        if (tab.equals(screen)) return;
        if (!screen.equals("diff")) tabPositions.put(screen, currentPosition());
        if (screen.equals("chat")) app.dismissKeyboard();
        screen = tab;
        scrolling = pendingJump = unseenUpdates = false;
        ScrollPosition saved = tabPositions.get(tab);
        stickToEnd = saved == null || saved.follow;
        rebuildRows = true;
        updateTabs();
        render(saved);
        statusChanged();
    }

    private void updateTabs() {
        boolean conversation = screen.equals("chat");
        tabBar.setVisibility(conversation ? View.GONE : View.VISIBLE);
        updateInputVisibility();
        int selection = screen.equals("chat") ? 0 : screen.equals("activity") ? 1 : 2;
        for (int i = 0; i < tabs.length; i++) {
            ui.selected(tabs[i], i == selection);
        }
    }

    private void updateInputVisibility() {
        inputCard.setVisibility(screen.equals("chat") || transferControls.getVisibility() == View.VISIBLE
            ? View.VISIBLE : View.GONE);
    }

    boolean backToConversation() {
        if (screen.equals("chat")) return false;
        showTab("chat");
        return true;
    }

    private boolean nearBottom() {
        if (adapter.getCount() == 0) return true;
        int children = list.getChildCount();
        return children > 0 && list.getLastVisiblePosition() == adapter.getCount() - 1
            && list.getChildAt(children - 1).getBottom() <= list.getHeight() - list.getPaddingBottom() + ui.dp(32);
    }

    private void updateScrollPosition() {
        if (!screen.equals("diff")) stickToEnd = nearBottom();
        updateJump();
    }

    private void updateJump() {
        boolean visible = !screen.equals("diff") && adapter.getCount() > 0 && !stickToEnd && !nearBottom();
        jump.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) setLabel(jump, unseenUpdates ? "↓   有新内容" : "↓   回到最新");
        else if (stickToEnd) unseenUpdates = false;
    }

    private ScrollPosition currentPosition() {
        int first = list.getFirstVisiblePosition();
        String id = first >= 0 && first < adapter.getCount() ? adapter.getItem(first).id : "";
        int top = list.getChildCount() == 0 ? 0 : list.getChildAt(0).getTop() - list.getPaddingTop();
        return new ScrollPosition(id, top, stickToEnd);
    }

    private void jumpToLatest() {
        if (closed || screen.equals("diff") || adapter.getCount() == 0) return;
        stickToEnd = true;
        unseenUpdates = scrolling = false;
        list.setSelection(adapter.getCount() - 1);
        followLayout();
        updateJump();
    }

    private void followLayout() {
        if (pendingJump || scrolling) return;
        pendingJump = true;
        ViewTreeObserver observer = list.getViewTreeObserver();
        observer.addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                ViewTreeObserver next = list.getViewTreeObserver();
                if (next.isAlive()) next.removeOnPreDrawListener(this);
                if (observer != next && observer.isAlive()) observer.removeOnPreDrawListener(this);
                if (!pendingJump) return true;
                pendingJump = false;
                int children = list.getChildCount();
                if (!closed && stickToEnd && !scrolling && !screen.equals("diff") && children > 0
                    && list.getLastVisiblePosition() == adapter.getCount() - 1) {
                    int overflow = list.getChildAt(children - 1).getBottom() - list.getHeight() + list.getPaddingBottom();
                    if (overflow > 0) {
                        View last = list.getChildAt(children - 1);
                        list.setSelectionFromTop(adapter.getCount() - 1, last.getTop() - overflow - list.getPaddingTop());
                    }
                }
                return true;
            }
        });
    }

    private void revealRow(String tab, String id) {
        if (!tab.equals(screen)) showTab(tab);
        int index = adapter.indexOf(id);
        if (index < 0) return;
        stickToEnd = pendingJump = false;
        list.setSelectionFromTop(index, 0);
        updateJump();
    }

    private void schedule() {
        if (scheduled || closed) return;
        scheduled = true;
        app.main.postDelayed(draw, 32);
    }

    private void render() { render(null); }

    private void render(ScrollPosition savedPosition) {
        if (closed) return;
        if (scheduled) app.main.removeCallbacks(draw);
        scheduled = false;
        boolean showingDiff = screen.equals("diff");
        ((View) list.getParent()).setVisibility(showingDiff ? View.GONE : View.VISIBLE);
        diffScroll.setVisibility(showingDiff ? View.VISIBLE : View.GONE);
        setLabel(older, gapCursor.isEmpty() ? "更早消息" : "补齐消息");
        older.setEnabled(!reading && app.ready());
        updateOlderControl();
        if (showingDiff) {
            String diff = timeline.diff.isEmpty() ? collectedChanges() : timeline.diff;
            if (!diff.equals(diffSource)) {
                diffSource = diff;
                diffParts = splitDiff(diff);
            }
            displayDiff();
            showHistoryControls();
            dirty.clear();
            return;
        }
        diffFile.setVisibility(View.GONE);
        boolean rowsChanged = rebuildRows || !dirty.isEmpty();
        if (rebuildRows) {
            ScrollPosition anchor = savedPosition == null ? currentPosition() : savedPosition;
            adapter.setRows(screen.equals("chat") ? conversationRows() : timeline.display("activity"));
            if (!stickToEnd && !anchor.id.isEmpty()) {
                int moved = adapter.indexOf(anchor.id);
                if (moved >= 0) list.setSelectionFromTop(moved, anchor.top);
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
                    MessageAdapter.Holder holder = (MessageAdapter.Holder) list.getChildAt(child).getTag();
                    // ListView can still show the previous layout after a structural update.
                    if (holder.item.id.equals(latest.id)) adapter.bind(holder, latest, index);
                }
            }
        }
        dirty.clear();
        if (rowsChanged && stickToEnd && !scrolling && adapter.getCount() > 0) {
            if (list.getLastVisiblePosition() != adapter.getCount() - 1) list.setSelection(adapter.getCount() - 1);
            followLayout();
        }
        boolean emptyTimeline = timelineLoaded && adapter.getCount() == 0 && !reading && !loadingImage;
        if (emptyTimeline) setLabel(emptyTitle, screen.equals("chat") ? "问问 Codex" : "还没有执行活动");
        empty.setVisibility(emptyTimeline ? View.VISIBLE : View.GONE);
        if (!reading && !sending && !loadingImage && !stickyError) {
            renderNotice("");
        }
        updateJump();
        showHistoryControls();
    }

    private List<Timeline.Item> conversationRows() {
        List<Timeline.Item> rows = new ArrayList<>();
        commandsPerTurn.clear();
        conversationCommands.clear();
        for (Timeline.Item item : timeline.display("conversation")) {
            if (item.chat()) rows.add(item);
            else {
                conversationCommands.add(item.id);
                if (item.turn.isEmpty() || commandsPerTurn.merge(item.turn, 1, Integer::sum) == 1) rows.add(item);
            }
        }
        return rows;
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
        setLabel(diffFile, selectedDiff.isEmpty() ? "查看全部 " + diffParts.size() + " 个文件  ▾" : selectedDiff + "  ▾");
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
        setLabel(notice, message);
        notice.setVisibility(message.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        showHistoryControls();
    }

    private static void setLabel(TextView field, String value) {
        if (!TextUtils.equals(field.getText(), value)) field.setText(value);
    }

    private void showHistoryControls() {
        loadingControls.setVisibility(notice.length() == 0 && older.getVisibility() != View.VISIBLE ? View.GONE : View.VISIBLE);
    }

    private boolean hasEarlierMessages() {
        return !olderCursor.isEmpty() || !gapCursor.isEmpty() || needOlderCursor;
    }

    private void updateOlderControl() {
        boolean visible = !screen.equals("diff") && hasEarlierMessages()
            && (!screen.equals("chat") || list.getFirstVisiblePosition() == 0);
        int target = visible ? View.VISIBLE : View.GONE;
        if (older.getVisibility() != target) {
            older.setVisibility(target);
            showHistoryControls();
        }
    }

    private void dispatch() {
        if (sending || sendingAnswer || (draft().trim().isEmpty() && attachments.isEmpty())) return;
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
        if (!app.ready() || sending || sendingAnswer || loadingImage) return;
        String typed = draft();
        String text = typed.trim();
        List<Attachment> selected = new ArrayList<>(attachments);
        if (text.isEmpty() && selected.isEmpty()) return;
        String quote = replyQuote;
        if (!quote.isEmpty()) text = "> " + quote + (text.isEmpty() ? "" : "\n\n" + text);
        int inline = attachmentBytes(selected, false);
        int staged = attachmentBytes(selected, true);
        int uploadBudget = app.documentUploadBudget();
        if (selected.size() > app.attachmentCount() || inline > app.attachmentBudget()
            || staged > 0 && staged + inline > uploadBudget
            || selected.stream().anyMatch(item -> item.staged() && item.bytes > app.documentUploadLimit())) {
            app.toast("当前连接的附件上限已变化，请减少附件后再发送。");
            return;
        }
        if (!running.isEmpty() && !running.equals(timeline.activeTurn)) {
            app.toast("原会话已切换到其他轮次。请重新选择发送方式。");
            return;
        }
        PendingSend pending = new PendingSend(method, running, typed, quote, text, selected, model, effort);
        sending = true;
        stickyError = false;
        refreshComposer();
        if (staged == 0) {
            dispatchTurn(pending, Collections.emptyList(), app::call);
            return;
        }

        ArrayList<AttachmentTransfer.Part> parts = new ArrayList<>();
        for (Attachment item : selected) {
            if (item.staged()) parts.add(new AttachmentTransfer.Part(item.name, item.snapshot, item.bytes));
        }
        String epoch = app.eventEpoch();
        AttachmentTransfer.Call sameDesktop = (operation, params, callback) -> {
            if (epoch.equals(app.eventEpoch())) app.call(operation, params, callback);
            else callback.done(null, "桌面连接已更新，请重试发送。");
        };
        attachmentTransfer = new AttachmentTransfer(app.main, sameDesktop, threadId, parts, app.documentUploadChunk(),
            new AttachmentTransfer.Listener() {
                @Override public void progress(int sent, int total) {
                    if (!closed) showTransfer("正在上传 " + attachmentSize(sent) + " / " + attachmentSize(total),
                        (int) (sent * 100L / total));
                }
                @Override public void done(List<String> ids, String error, boolean canceled) {
                    attachmentTransfer = null;
                    if (closed) {
                        AttachmentTransfer.release(app.main, sameDesktop, ids);
                        return;
                    }
                    hideTransfer();
                    if (canceled || error != null) {
                        sending = false;
                        refreshComposer();
                        if (error != null) failure(error);
                        else app.toast("已取消附件上传，可以重新发送。");
                        return;
                    }
                    if (!pending.running.isEmpty() && !pending.running.equals(timeline.activeTurn)
                        || pending.method.equals("turn/start") && (!timeline.activeTurn.isEmpty() || activeStatus())) {
                        AttachmentTransfer.release(app.main, sameDesktop, ids);
                        sending = false;
                        refreshComposer();
                        failure("上传期间会话状态发生变化，请重新选择发送方式。");
                        return;
                    }
                    dispatchTurn(pending, ids, sameDesktop);
                }
            });
        renderNotice("");
        showTransfer("准备上传 " + attachmentSize(staged), 0);
        attachmentTransfer.start();
    }

    private void dispatchTurn(PendingSend pending, List<String> ids, AttachmentTransfer.Call remote) {
        String method = pending.method;
        String text = pending.text;
        List<Attachment> selected = pending.selected;
        String client = UUID.randomUUID().toString();
        JSONArray input = new JSONArray();
        if (!text.isEmpty()) input.put(Json.of("type", "text", "text", text, "text_elements", new JSONArray()));
        int uploaded = 0;
        for (Attachment item : selected) {
            input.put(item.staged() ? Json.of("type", "file", "name", item.name, "uploadId", ids.get(uploaded++)) : item.input);
        }
        JSONObject args;
        if (method.equals("remote/queue")) args = Json.of("threadId", threadId, "text", text);
        else if (method.equals("thread/queue/add")) args = Json.of("threadId", threadId, "input", input);
        else if (method.equals("turn/steer")) args = Json.of("threadId", threadId, "expectedTurnId", pending.running,
            "input", input, "clientUserMessageId", client);
        else if (!pending.model.isEmpty() && !pending.effort.isEmpty()) args = Json.of("threadId", threadId, "input", input,
            "model", pending.model, "effort", pending.effort,
            "clientUserMessageId", client);
        else if (!pending.model.isEmpty()) args = Json.of("threadId", threadId, "input", input, "model", pending.model, "clientUserMessageId", client);
        else args = Json.of("threadId", threadId, "input", input, "clientUserMessageId", client);
        renderNotice("等待电脑确认…");
        remote.send(method, args, (result, error) -> {
            if (error != null) AttachmentTransfer.release(app.main, remote, ids);
            if (closed) return;
            sending = false;
            if (error != null) {
                failure(error);
                refreshComposer();
                return;
            }
            if (draft().equals(pending.typed) && replyQuote.equals(pending.quote)) {
                composer.setText("");
                setReplyQuote("");
                app.dismissKeyboard();
            }
            if (attachments.removeAll(selected)) showSelectedAttachments();
            discardSnapshots(selected);
            if (method.equals("remote/queue") || method.equals("thread/queue/add")) {
                renderNotice("");
                app.toast("已加入待发送队列");
            } else {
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

    void showPendingRequest() {
        List<JSONObject> requests = app.pending(threadId);
        if (requests.size() == 1) pendingDialog(requests.get(0));
        else pendingList();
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

    private record AnswerChoice(String label, String detail) {}
    private record AnswerPrompt(String id, String title, List<AnswerChoice> choices, boolean allowCustom) {}
    private record AnswerField(RadioGroup options, EditText custom) {
        String value() {
            RadioButton selected = options.findViewById(options.getCheckedRadioButtonId());
            if (custom != null && custom.getVisibility() == View.VISIBLE) return custom.getText().toString().trim();
            return selected != null && selected.getTag() instanceof String option ? option : "";
        }
    }

    private void answerDialog(String requestId, JSONObject params) {
        ArrayList<AnswerPrompt> prompts = new ArrayList<>();
        for (JSONObject question : Json.rows(params.optJSONArray("questions"))) {
            String id = Json.string(question, "id");
            if (id.isEmpty()) continue;
            String label = Json.first(Json.string(question, "question"), Json.string(question, "header"));
            ArrayList<AnswerChoice> choices = new ArrayList<>();
            for (JSONObject item : Json.rows(question.optJSONArray("options"))) {
                String option = Json.string(item, "label");
                if (!option.trim().isEmpty()) choices.add(new AnswerChoice(option, Json.string(item, "description")));
            }
            prompts.add(new AnswerPrompt(id, label, choices, choices.isEmpty() || question.optBoolean("isOther")));
        }
        if (prompts.isEmpty()) {
            app.toast("此请求没有可填写的问题。");
            return;
        }
        answerForm(prompts, null, (answers, done) -> {
            JSONObject response = Json.of();
            try {
                for (int i = 0; i < prompts.size(); i++) {
                    response.put(prompts.get(i).id, Json.of("answers", new JSONArray().put(answers.get(i))));
                }
            } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
            app.call("remote/pending/respond", Json.of("requestId", requestId, "answers", response), done);
        });
    }

    private void answerForm(List<AnswerPrompt> prompts, String preselected,
                            BiConsumer<List<String>, RemoteLink.Result> submit) {
        LinearLayout fields = ui.vertical();
        ui.inset(fields, 22, 10, 22, 12);
        ArrayList<AnswerField> answers = new ArrayList<>();
        EditText initialInput = null;
        for (AnswerPrompt prompt : prompts) {
            fields.addView(ui.bold(prompt.title, 16, TEXT), ui.whole());
            ui.gap(fields, 6);
            RadioGroup options = new RadioGroup(app);
            for (AnswerChoice choice : prompt.choices) {
                RadioButton button = answerChoice(choice.detail.isEmpty() ? choice.label : choice.label + "\n" + choice.detail);
                button.setTag(choice.label);
                options.addView(button);
                if (choice.label.equals(preselected)) options.check(button.getId());
            }
            EditText custom = prompt.allowCustom ? ui.input("输入你的回答", 4) : null;
            if (!prompt.choices.isEmpty() && custom != null) {
                RadioButton other = answerChoice("自己填写");
                options.addView(other);
                options.setOnCheckedChangeListener((group, id) -> {
                    custom.setVisibility(id == other.getId() ? View.VISIBLE : View.GONE);
                    if (id == other.getId() && group.isShown()) focusInput(custom);
                });
                if ("".equals(preselected)) options.check(other.getId());
                custom.setVisibility(options.getCheckedRadioButtonId() == other.getId() ? View.VISIBLE : View.GONE);
            }
            if (options.getChildCount() > 0) fields.addView(options, ui.whole());
            if (custom != null) {
                fields.addView(custom, ui.whole());
                if (initialInput == null && custom.getVisibility() == View.VISIBLE) initialInput = custom;
            }
            ui.gap(fields, 14);
            answers.add(new AnswerField(options, custom));
        }
        ScrollView scroll = new ScrollView(app);
        scroll.addView(fields);
        AlertDialog dialog = new AlertDialog.Builder(app).setTitle("回答 Codex")
            .setView(scroll).setNegativeButton("取消", null).setPositiveButton("发送回答", null).create();
        dialog.show();
        if (dialog.getWindow() != null && prompts.stream().anyMatch(AnswerPrompt::allowCustom)) {
            dialog.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        if (initialInput != null) focusInput(initialInput);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            List<String> values = new ArrayList<>();
            for (AnswerField field : answers) {
                String value = field.value();
                if (value.isEmpty()) {
                    app.toast("请选择选项或填写回答。");
                    return;
                }
                values.add(value);
            }
            button.setEnabled(false);
            dialog.setCancelable(false);
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
            submit.accept(values, (result, error) -> {
                if (!dialog.isShowing()) return;
                if (error != null) {
                    app.toast(error);
                    button.setEnabled(true);
                    dialog.setCancelable(true);
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(true);
                } else {
                    dialog.dismiss();
                    app.toast("回答已发送");
                    app.refreshPending();
                }
            });
        });
    }

    private RadioButton answerChoice(String label) {
        RadioButton option = new RadioButton(app);
        option.setId(View.generateViewId());
        option.setText(label);
        option.setTextSize(15);
        option.setMinHeight(ui.dp(48));
        return option;
    }

    private void focusInput(EditText input) {
        input.requestFocus();
        input.post(() -> {
            InputMethodManager keyboard = app.getSystemService(InputMethodManager.class);
            if (keyboard != null && input.hasFocus()) keyboard.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void openQuestion(Timeline.Item item, ConversationQuestions.Question question, String preselected) {
        if (!app.ready()) {
            app.toast("电脑当前未连接，请连接后回答。");
            return;
        }
        List<AnswerChoice> options = new ArrayList<>();
        for (String label : question.options()) options.add(new AnswerChoice(label, ""));
        AnswerPrompt prompt = new AnswerPrompt("", question.title(), options, true);
        answerForm(Collections.singletonList(prompt), preselected, (values, done) -> sendQuestionReply(item.id, question, values.get(0), done));
    }

    private void sendQuestionReply(String itemId, ConversationQuestions.Question question, String answer, RemoteLink.Result done) {
        if (!app.ready() || sending || sendingAnswer) {
            done.done(null, "电脑未就绪，请稍后重试。");
            return;
        }
        if (adapter.answered(itemId, question)) {
            done.done(null, "这道题已在原会话中回答。关闭窗口即可看到更新。");
            return;
        }
        ConversationQuestions.Reply reply = new ConversationQuestions.Reply(itemId, question.index(), question.title(), answer);
        String text = ConversationQuestions.encode(Collections.singletonList(reply));
        if (text.length() > 40_000) {
            done.done(null, "回答超过电脑端的消息长度限制，请缩短后重试。");
            return;
        }
        String client = UUID.randomUUID().toString();
        JSONArray input = new JSONArray().put(Json.of("type", "text", "text", text, "text_elements", new JSONArray()));
        JSONObject params = Json.of("threadId", threadId, "input", input, "clientUserMessageId", client);
        String active = timeline.activeTurn;
        boolean steer = !active.isEmpty() && app.supports("turn/steer");
        if (steer) {
            try { params.put("expectedTurnId", active); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        sendingAnswer = true;
        refreshComposer();
        app.call(steer ? "turn/steer" : "turn/start", params, (result, error) -> {
            sendingAnswer = false;
            if (!closed) {
                if (error == null) {
                    JSONObject turn = result.optJSONObject("turn");
                    String turnId = Json.string(turn, "id");
                    if (!turnId.isEmpty() && Json.string(turn, "status").equals("inProgress")) timeline.activeTurn = turnId;
                    timeline.sent(client, text);
                    savedMarker = desktopMarker = "";
                    markCacheChanged();
                    rebuildRows = true;
                    schedule();
                }
                refreshComposer();
            }
            done.done(result, error);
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
        action(labels, tasks, null, "执行过程", () -> showTab("activity"));
        action(labels, tasks, null, "文件变更", () -> showTab("diff"));
        if (hasEarlierMessages()) {
            action(labels, tasks, null, gapCursor.isEmpty() ? "加载更早消息" : "补齐消息", () -> reload(true));
        }
        if (!timeline.activeTurn.isEmpty() && app.supports("turn/interrupt")) {
            action(labels, tasks, null, "停止当前执行", this::confirmStop);
        }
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
        PopupMenu menu = new PopupMenu(app, moreActions, Gravity.END);
        for (int i = 0; i < labels.size(); i++) menu.getMenu().add(Menu.NONE, i, i, labels.get(i));
        menu.setOnMenuItemClickListener(item -> {
            tasks.get(item.getItemId()).run();
            return true;
        });
        menu.show();
    }

    private void messageActions(Timeline.Item item) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        action(labels, actions, null, "复制消息", () -> copyContent(item.displayText()));
        if (item.type.equals("agentMessage")) action(labels, actions, null, "回复这条消息", () -> replyTo(item));
        if (item.nativeSeen && !item.turn.isEmpty() && app.ready()) {
            action(labels, actions, "thread/fork", "从这轮创建分支", () ->
                app.call("thread/fork", Json.of("threadId", threadId, "lastTurnId", item.turn),
                    (result, error) -> { if (error != null) failure(error); else app.newThread(result); }));
            if (timeline.activeTurn.isEmpty() && !activeStatus()) {
                action(labels, actions, "thread/revert", "恢复到这轮之前", () -> confirmRevert(item));
            }
        }
        new AlertDialog.Builder(app).setTitle("原消息操作").setItems(labels.toArray(new String[0]),
            (dialog, index) -> actions.get(index).run()).setNegativeButton("取消", null).show();
    }

    private void replyTo(Timeline.Item item) {
        String excerpt = Json.first(item.text.toString(), item.title).replaceAll("\\s+", " ").trim();
        setReplyQuote(Timeline.truncate(excerpt, 150));
        composer.setSelection(composer.length());
        focusInput(composer);
    }

    private void setReplyQuote(String excerpt) {
        replyQuote = excerpt;
        boolean quoting = !excerpt.isEmpty();
        replyBar.setVisibility(quoting ? View.VISIBLE : View.GONE);
        setLabel(replyExcerpt, excerpt);
        composer.setHint(quoting ? "填写回复" : "问问 Codex");
        composer.setContentDescription(quoting ? "填写回复" : "给 Codex 发消息");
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
                String snippet = Json.first(item.displayText().toString().replace('\n', ' '), item.detail);
                int start = snippet.toLowerCase(Locale.ROOT).indexOf(term.toLowerCase(Locale.ROOT));
                if (start > 32) snippet = "…" + snippet.substring(Math.min(snippet.length(), start - 20));
                hints.add(item.title + " · " + Timeline.truncate(snippet, 104));
            }
            new AlertDialog.Builder(app).setTitle("匹配内容")
                .setItems(hints.toArray(new String[0]), (dialog, index) -> {
                    Timeline.Item item = matches.get(index);
                    revealRow(item.chat() ? "chat" : "activity", item.id);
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
                    (result, error) -> {
                        if (error != null) failure(error);
                        else {
                            app.archiveChanged(thread, archive);
                            app.backToHome(true);
                        }
                    })).show();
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
        TextView heading = ui.bold("添加到消息", 12, MUTED);
        ui.inset(heading, 13, 9, 13, 5);
        if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        menu.addView(heading, ui.whole());
        if (app.getPackageManager().hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)) {
            addInputAction(menu, popup, Symbol.CAMERA, "拍照", app::takePhoto);
        }
        addInputAction(menu, popup, Symbol.PHOTO, "上传照片", () -> openPicker(true));
        int maximumDocument = Math.max(app.documentLimit(), app.documentUploadLimit());
        if (maximumDocument > 0) {
            addInputAction(menu, popup, Symbol.FILE, "上传文件 · 最大 " + attachmentSize(maximumDocument), () -> openPicker(false));
        }
        if (app.ready() && app.supports("model/list")) {
            addInputAction(menu, popup, Symbol.MODEL, model.isEmpty() ? "选择模型" : "模型 · " + model, this::chooseModel);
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
        text.setMaxLines(1);
        text.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(text, ui.weight());
        row.setFocusable(true);
        row.setContentDescription(label);
        text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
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
        if (closed || previewDecoding) return;
        if (previewingImage != null) {
            if (item.id.equals(previewingImage) && desktopImageDownload != null) {
                desktopImageDownload.cancel();
                desktopImageDownload = null;
                updateImagePreview(null, -1);
            }
            return;
        }
        updateImagePreview(item.id, -1);
        if (canDownloadDesktopImage()) {
            String epoch = app.eventEpoch();
            AttachmentTransfer.Call sameDesktop = (method, params, callback) -> {
                if (epoch.equals(app.eventEpoch())) app.call(method, params, callback);
                else callback.done(null, "桌面连接已更新，请重新打开预览。");
            };
            desktopImageDownload = new DesktopImageDownload(app.main, sameDesktop, threadId, item.turn, item.id,
                new DesktopImageDownload.Listener() {
                    @Override public void progress(int percent) {
                        updateImagePreview(item.id, percent);
                    }

                    @Override public void done(DesktopImageDownload.Preview image, String error) {
                        desktopImageDownload = null;
                        updateImagePreview(null, -1);
                        if (error != null) failure(error);
                        else decodeImagePreview(image.name(), image.mime(), image::bytes);
                    }
                });
            desktopImageDownload.start();
            return;
        }
        app.call("remote/image/read", Json.of("threadId", threadId, "turnId", item.turn, "itemId", item.id),
            (result, error) -> {
                if (closed) return;
                updateImagePreview(null, -1);
                if (error != null) { failure(error); return; }
                openImagePreview(Json.first(Json.string(result, "name"), "截图"), Json.string(result, "image"));
            });
    }

    private boolean canDownloadDesktopImage() {
        return app.supports(DesktopImageDownload.INFO) && app.supports(DesktopImageDownload.CHUNK);
    }

    private void updateImagePreview(String itemId, int percent) {
        if (previewingImage != null) dirty.add(previewingImage);
        previewingImage = itemId;
        imagePreviewPercent = percent;
        if (itemId != null) dirty.add(itemId);
        schedule();
    }

    private void openImagePreview(String name, String image) {
        int separator = image.indexOf(',');
        if (image.length() > 600_000 || separator < 12 || !image.startsWith("data:image/")
            || !image.substring(0, separator).endsWith(";base64")) {
            app.toast("图片无法预览。");
            return;
        }
        String mime = image.substring(5, separator - 7);
        decodeImagePreview(name, mime, () -> Base64.decode(image.substring(separator + 1), Base64.NO_WRAP));
    }

    private void decodeImagePreview(String name, String mime, Supplier<byte[]> source) {
        if (closed || previewDecoding || previewingImage != null) return;
        previewDecoding = true;
        new Thread(() -> {
            Bitmap decoded = null;
            try {
                byte[] encoded = source.get();
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                if (DesktopImageDownload.supportedMime(mime) && encoded.length >= 12
                    && encoded.length <= DesktopImageDownload.MAX_IMAGE_BYTES) {
                    BitmapFactory.decodeByteArray(encoded, 0, encoded.length, bounds);
                }
                if (mime.equals(bounds.outMimeType) && bounds.outWidth > 0 && bounds.outHeight > 0
                    && bounds.outWidth <= 32_768 && bounds.outHeight <= 32_768) {
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = imageSample(bounds, 1800);
                    decoded = BitmapFactory.decodeByteArray(encoded, 0, encoded.length, options);
                }
            } catch (IllegalArgumentException | OutOfMemoryError invalid) {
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
                if (sending) {
                    app.toast(attachmentTransfer != null ? "取消上传后可移除附件。" : "正在等待电脑确认发送。");
                    return;
                }
                if (!attachments.remove(item)) return;
                discardSnapshots(Collections.singletonList(item));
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

    private void showTransfer(String message, int percent) {
        setLabel(transferStatus, message);
        transferProgress.setIndeterminate(percent < 0);
        if (percent >= 0) transferProgress.setProgress(percent);
        transferControls.setVisibility(View.VISIBLE);
        updateInputVisibility();
    }

    private void hideTransfer() {
        transferControls.setVisibility(View.GONE);
        updateInputVisibility();
    }

    private void cancelAttachmentWork() {
        if (attachmentTransfer != null) attachmentTransfer.cancel();
        if (preparingAttachments != null) {
            preparingAttachments.worker.interrupt();
            List<Attachment> pending = preparingAttachments.ready.getAndSet(null);
            if (pending != null) discardSnapshots(pending);
            preparingAttachments = null;
            loadingImage = false;
            hideTransfer();
            if (!closed) refreshComposer();
        }
    }

    void attach(List<Uri> uris, boolean imagesOnly, Runnable cleanup) {
        if (closed || loadingImage || sending || uris.isEmpty()) {
            cleanup.run();
            return;
        }
        int slots = app.attachmentCount() - attachments.size();
        if (uris.size() > slots) {
            cleanup.run();
            app.toast(slots > 0 ? "还可以添加 " + slots + " 个附件，请少选一些。" : "附件已达到数量上限。");
            return;
        }
        int inlineUsed = attachmentBytes(attachments, false);
        int inlineRemaining = app.attachmentBudget() - inlineUsed;
        int uploadLimit = app.documentUploadLimit();
        int totalRemaining = uploadLimit <= 0 ? inlineRemaining
            : app.documentUploadBudget() - inlineUsed - attachmentBytes(attachments, true);
        if (totalRemaining <= 0 || imagesOnly && inlineRemaining <= 0) {
            cleanup.run();
            app.toast("附件已达到大小上限。请先移除一个附件。");
            return;
        }
        loadingImage = true;
        showTransfer("正在准备 " + uris.size() + " 个附件…", -1);
        refreshComposer();
        int maxDocument = app.documentLimit();
        Set<String> extensions = app.documentExtensions();
        Set<File> selectedSnapshots = new HashSet<>();
        for (Attachment item : attachments) if (item.staged()) selectedSnapshots.add(item.snapshot);
        AtomicReference<List<Attachment>> ready = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            Thread current = Thread.currentThread();
            List<Attachment> prepared = null;
            String issue = null;
            try {
                if (uploadLimit > 0) deleteExpiredSnapshots(selectedSnapshots);
                prepared = prepareAttachments(uris, imagesOnly, maxDocument, uploadLimit, extensions, inlineRemaining, totalRemaining);
            } catch (IllegalArgumentException invalid) { issue = invalid.getMessage(); }
            catch (Exception unreadable) {
                issue = "有附件无法读取，或压缩后仍超过大小限制。";
            } finally {
                cleanup.run();
            }
            ready.set(prepared);
            if (current.isInterrupted()) {
                List<Attachment> canceled = ready.getAndSet(null);
                if (canceled != null) discardSnapshots(canceled);
                return;
            }
            String error = issue;
            app.main.post(() -> {
                List<Attachment> files = ready.getAndSet(null);
                if (closed || preparingAttachments == null || preparingAttachments.worker != current) {
                    if (files != null) discardSnapshots(files);
                    return;
                }
                preparingAttachments = null;
                loadingImage = false;
                hideTransfer();
                if (files == null) app.toast(error);
                else attachments.addAll(files);
                showSelectedAttachments();
                refreshComposer();
            });
        }, "attachment-picker");
        preparingAttachments = new Preparation(worker, ready);
        worker.start();
    }

    private List<Attachment> prepareAttachments(List<Uri> uris, boolean imagesOnly, int inlineLimit, int uploadLimit,
                                                 Set<String> extensions, int inlineRemaining, int totalRemaining) throws IOException {
        Attachment[] result = new Attachment[uris.size()];
        int images = 0;
        boolean completed = false;
        try {
            for (int i = 0; i < uris.size(); i++) {
                checkPreparation();
                Uri uri = uris.get(i);
                String type = imagesOnly ? "image/*" : app.getContentResolver().getType(uri);
                // The document picker keeps negotiated image files as originals. The photo picker
                // still prepares an inline preview, with the same fallback for older bridges.
                boolean inlineImage = switch (type == null ? "" : type) {
                    case "image/png" -> !extensions.contains("png");
                    case "image/jpeg" -> !extensions.contains("jpg") && !extensions.contains("jpeg");
                    case "image/webp" -> !extensions.contains("webp");
                    case "image/svg+xml" -> false;
                    default -> type != null && type.startsWith("image/");
                };
                if (inlineImage) images++;
                else {
                    boolean staged = uploadLimit > 0;
                    int max = staged ? Math.min(uploadLimit, totalRemaining)
                        : Math.min(inlineLimit, Math.min(inlineRemaining, totalRemaining));
                    if (max <= 0) throw new IllegalArgumentException("附件已达到大小上限。请先移除一个附件。");
                    result[i] = document(uri, max, extensions, staged);
                    totalRemaining -= result[i].bytes;
                    if (!staged) inlineRemaining -= result[i].bytes;
                }
            }
            for (int i = 0; i < result.length; i++) {
                checkPreparation();
                if (result[i] != null) continue;
                int imageBudget = Math.min(MAX_IMAGE_BYTES, Math.min(inlineRemaining, totalRemaining) / images--);
                if (imageBudget < 1024) throw new IllegalArgumentException("剩余附件空间不足以加入这些照片。");
                result[i] = imageAttachment(uris.get(i), imageBudget);
                inlineRemaining -= result[i].bytes;
                totalRemaining -= result[i].bytes;
            }
            completed = true;
            return Collections.unmodifiableList(Arrays.asList(result));
        } finally {
            if (!completed) for (Attachment item : result) {
                if (item != null && item.staged()) item.snapshot.delete();
            }
        }
    }

    private static int attachmentBytes(List<Attachment> values, boolean staged) {
        return values.stream().filter(item -> item.staged() == staged).mapToInt(Attachment::bytes).sum();
    }

    private void deleteExpiredSnapshots(Set<File> selected) {
        File[] files = app.getCacheDir().listFiles((folder, name) -> name.startsWith(SNAPSHOT_PREFIX) && name.endsWith(".part"));
        if (files == null) return;
        long oldest = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
        for (File file : files) {
            if (!selected.contains(file) && file.isFile() && file.lastModified() < oldest) file.delete();
        }
    }

    private static void discardSnapshots(List<Attachment> items) {
        ArrayList<File> snapshots = new ArrayList<>();
        for (Attachment item : items) if (item.staged()) snapshots.add(item.snapshot);
        if (!snapshots.isEmpty()) {
            new Thread(() -> {
                for (File snapshot : snapshots) snapshot.delete();
            }, "attachment-cleanup").start();
        }
    }

    private static void checkPreparation() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Attachment preparation cancelled");
    }

    private Attachment document(Uri uri, int max, Set<String> extensions, boolean staged) throws IOException {
        String name = null;
        try (var metadata = app.getContentResolver().query(uri,
            new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (metadata != null && metadata.moveToFirst()) {
                int nameColumn = metadata.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeColumn = metadata.getColumnIndex(OpenableColumns.SIZE);
                if (nameColumn >= 0) name = metadata.getString(nameColumn);
                if (sizeColumn >= 0 && !metadata.isNull(sizeColumn) && metadata.getLong(sizeColumn) > max) {
                    throw new IllegalArgumentException("这次可添加的单个文件上限为 " + attachmentSize(max) + "。");
                }
            }
        }
        if (name == null || max <= 0 || name.length() > 150 || name.contains("/") || name.contains("\\")
            || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("此文档的文件名无效。");
        }
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        String extension = lower.equals("env.example") || lower.endsWith(".env.example")
            ? "env.example" : dot > 0 ? lower.substring(dot + 1) : "";
        if (!extensions.contains(extension)) {
            throw new IllegalArgumentException("支持的文档格式为 " + TextUtils.join("、", extensions) + "。");
        }
        String label = extension.toUpperCase(Locale.ROOT);
        if (staged) return snapshotDocument(uri, name, label, max);
        ByteArrayOutputStream content = new ByteArrayOutputStream(Math.min(32_768, max));
        try (InputStream source = app.getContentResolver().openInputStream(uri)) {
            copyDocument(source, content, max);
        }
        return new Attachment(Json.of("type", "file", "name", name,
            "base64", Base64.encodeToString(content.toByteArray(), Base64.NO_WRAP)), name,
            label + " · " + attachmentSize(content.size()), null, content.size(), null);
    }

    private Attachment snapshotDocument(Uri uri, String name, String label, int max) throws IOException {
        File snapshot = File.createTempFile(SNAPSHOT_PREFIX, ".part", app.getCacheDir());
        boolean retained = false;
        try {
            int size;
            try (InputStream source = app.getContentResolver().openInputStream(uri);
                 FileOutputStream output = new FileOutputStream(snapshot)) {
                size = copyDocument(source, output, max);
            }
            Attachment result = new Attachment(Json.of("type", "file", "name", name), name,
                label + " · " + attachmentSize(size), null, size, snapshot);
            retained = true;
            return result;
        } finally {
            if (!retained) snapshot.delete();
        }
    }

    private static int copyDocument(InputStream source, OutputStream output, int max) throws IOException {
        if (source == null) throw new IOException("Missing document");
        byte[] block = new byte[32 * 1024];
        int total = 0;
        while (true) {
            checkPreparation();
            int bytes = source.read(block);
            if (bytes < 0) break;
            if (bytes > max - total) {
                throw new IllegalArgumentException("这次可添加的单个文件上限为 " + attachmentSize(max) + "。");
            }
            output.write(block, 0, bytes);
            total += bytes;
        }
        if (total == 0) throw new IllegalArgumentException("文档没有可发送的内容。");
        return total;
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
                            "图片  ·  " + attachmentSize(encoded.length), thumbnail, encoded.length, null);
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
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return Math.round(bytes / 1024f) + " KiB";
        if (bytes % (1024 * 1024) == 0) return bytes / (1024 * 1024) + " MiB";
        return String.format(Locale.ROOT, "%.1f MiB", bytes / (1024f * 1024f));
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
            showOutput(item.title, item.displayText().toString() + (item.clipped ? "\n\n… 单项内容达到手机显示上限" : ""));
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
                    showOutput(loaded.title, loaded.displayText().toString() + (loaded.clipped ? "\n\n… 单项内容达到手机显示上限" : ""));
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
        private final Map<String, Map<Integer, ConversationQuestions.Reply>> answers = new HashMap<>();
        private List<Timeline.Item> rows = new ArrayList<>();
        private record Formatted(String source, CharSequence text) {}
        private final LruCache<String, Formatted> markdown = new LruCache<>(160_000) {
            @Override protected int sizeOf(String key, Formatted formatted) { return formatted.source.length() + 1; }
        };

        private final class Holder {
            final LinearLayout line;
            final LinearLayout bubble;
            final TextView time;
            final TextView title;
            final TextView command;
            final TextView detail;
            final TextView body;
            final LinearLayout questions;
            final LinearLayout media;
            final TextView image;
            final TextView more;
            final ImageButton copy;
            final LinearLayout messageTools;
            Timeline.Item item;
            int index;
            String styling = "";
            String bodySource = "";
            boolean styledBody;
            List<ConversationQuestions.Question> shownQuestions = Collections.emptyList();
            Map<Integer, ConversationQuestions.Reply> shownAnswers = Collections.emptyMap();
            String questionItemId = "";

            Holder(LinearLayout line, LinearLayout bubble, TextView time, TextView title, TextView command,
                   TextView detail, TextView body, LinearLayout questions, LinearLayout media, TextView image, TextView more,
                   ImageButton copy, LinearLayout messageTools, TextView reply) {
                this.line = line;
                this.bubble = bubble;
                this.time = time;
                this.title = title;
                this.command = command;
                this.detail = detail;
                this.body = body;
                this.questions = questions;
                this.media = media;
                this.image = image;
                this.more = more;
                this.copy = copy;
                this.messageTools = messageTools;
                copy.setOnClickListener(view -> copyContent(item.displayText()));
                reply.setOnClickListener(view -> replyTo(item));
                image.setOnClickListener(view -> preview(item));
                more.setOnClickListener(view -> openOutput(item));
                bubble.setOnLongClickListener(clicked -> {
                    if (!canUseMessageActions(item)) return false;
                    messageActions(item);
                    return true;
                });
                body.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
                    @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) { return true; }
                    @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                        boolean available = canUseMessageActions(item);
                        boolean present = menu.findItem(MESSAGE_ACTION_MENU_ID) != null;
                        if (available && !present) menu.add(Menu.NONE, MESSAGE_ACTION_MENU_ID, Menu.NONE, "消息操作");
                        if (!available && present) menu.removeItem(MESSAGE_ACTION_MENU_ID);
                        return available != present;
                    }
                    @Override public boolean onActionItemClicked(ActionMode mode, MenuItem menuItem) {
                        if (menuItem.getItemId() != MESSAGE_ACTION_MENU_ID || !canUseMessageActions(item)) return false;
                        mode.finish();
                        messageActions(item);
                        return true;
                    }
                    @Override public void onDestroyActionMode(ActionMode mode) {}
                });
                command.setOnClickListener(view -> {
                    if (screen.equals("chat")) revealRow("activity", item.id);
                    else {
                        if (!expandedCommands.add(item.id)) expandedCommands.remove(item.id);
                        bind(this, item, index);
                    }
                });
            }
        }

        void setRows(List<Timeline.Item> rows) {
            this.rows = rows;
            indexes.clear();
            answers.clear();
            for (int i = 0; i < rows.size(); i++) {
                Timeline.Item item = rows.get(i);
                indexes.put(item.id, i);
                for (ConversationQuestions.Reply reply : item.questionReplies) {
                    answers.computeIfAbsent(reply.itemId(), ignored -> new HashMap<>()).putIfAbsent(reply.index(), reply);
                }
            }
            notifyDataSetChanged();
        }

        boolean answered(String itemId, ConversationQuestions.Question question) {
            return answered(answers.getOrDefault(itemId, Collections.emptyMap()), question);
        }

        private boolean answered(Map<Integer, ConversationQuestions.Reply> replies, ConversationQuestions.Question question) {
            ConversationQuestions.Reply reply = replies.get(question.index());
            return reply != null && reply.question().equals(question.title());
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
                TextView time = ui.text("", 11, DIM);
                time.setGravity(Gravity.CENTER);
                ui.inset(time, 0, 10, 0, 8);
                outer.addView(time, ui.whole());
                LinearLayout line = ui.horizontal();
                line.setGravity(Gravity.START | Gravity.TOP);
                LinearLayout bubble = ui.vertical();
                TextView title = ui.bold("", 13, MUTED);
                bubble.addView(title, ui.whole());
                TextView command = ui.quietButton("命令执行", () -> {});
                command.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                ui.inset(command, 0, 0, 10, 0);
                bubble.addView(command, ui.stand());
                TextView detail = ui.text("", 12, MUTED);
                ui.inset(detail, 0, 6, 0, 0);
                detail.setTextIsSelectable(true);
                bubble.addView(detail, ui.whole());
                TextView body = ui.text("", 16, TEXT);
                body.setLineSpacing(ui.dp(4), 1.08f);
                body.setTextIsSelectable(true);
                MarkdownText.enableLinks(body);
                bubble.addView(body, ui.whole());
                LinearLayout questions = ui.vertical();
                questions.setVisibility(View.GONE);
                bubble.addView(questions, ui.whole());
                LinearLayout media = ui.vertical();
                media.setVisibility(View.GONE);
                bubble.addView(media, ui.whole());
                TextView image = ui.button("查看截图", false, () -> {});
                bubble.addView(image, ui.stand());
                TextView more = ui.quietButton("查看完整内容", () -> {});
                bubble.addView(more, ui.stand());
                ImageButton copy = ui.icon(Symbol.COPY, "复制回复", MUTED, Color.TRANSPARENT, () -> {});
                LinearLayout messageTools = ui.horizontal();
                messageTools.addView(copy);
                TextView reply = ui.quietButton("回复", () -> {});
                reply.setContentDescription("回复这条消息");
                messageTools.addView(reply, ui.stand());
                bubble.addView(messageTools, ui.whole());
                line.addView(bubble, ui.whole());
                outer.addView(line, ui.whole());
                holder = new Holder(line, bubble, time, title, command, detail, body, questions, media, image, more, copy, messageTools, reply);
                outer.setTag(holder);
            } else {
                outer = (LinearLayout) reuse;
                holder = (Holder) outer.getTag();
            }
            bind(holder, getItem(index), index);
            return outer;
        }

        void bind(Holder holder, Timeline.Item item, int index) {
            holder.item = item;
            holder.index = index;
            boolean chatView = screen.equals("chat");
            boolean mine = item.type.equals("userMessage");
            boolean reply = item.type.equals("agentMessage");
            boolean command = item.type.equals("commandExecution");
            boolean summary = chatView && command;
            boolean collapsed = summary || command && !expandedCommands.contains(item.id);
            boolean code = command || item.type.equals("fileChange");
            boolean leading = index == 0 || !rows.get(index - 1).turn.equals(item.turn);
            String date = leading && item.startedAtMs > 0 ? separator(item.startedAtMs, index, chatView) : "";
            holder.time.setVisibility(date.isEmpty() ? View.GONE : View.VISIBLE);
            if (!date.isEmpty()) setLabel(holder.time, date);
            String style = screen + "|" + item.type;
            if (!style.equals(holder.styling)) {
                holder.styling = style;
                boolean flush = reply || summary;
                holder.line.setGravity((mine ? Gravity.END : Gravity.START) | Gravity.TOP);
                int readingWidth = Math.min(660, app.getResources().getConfiguration().screenWidthDp);
                holder.line.setPaddingRelative(mine ? ui.dp(Math.max(48, (readingWidth - 36) / 5)) : 0,
                    ui.dp(mine ? 10 : summary ? 2 : 8), 0, ui.dp(mine ? 8 : summary ? 2 : 12));
                holder.bubble.setLayoutParams(mine ? ui.stand() : ui.whole());
                holder.bubble.setBackground(mine ? ui.shape(BUBBLE, 19, 0)
                    : flush ? null : ui.shape(PANEL, 16, LINE));
                if (flush) ui.inset(holder.bubble, 0, 0, 0, 0);
                else ui.inset(holder.bubble, 15, 11, 15, 11);
                holder.body.setTypeface(code ? Typeface.MONOSPACE : Typeface.DEFAULT);
                holder.body.setTextSize(code ? 12 : item.chat() ? 16 : 14);
                holder.body.setTextColor(code ? CODE : TEXT);
                holder.detail.setMaxLines(command ? 4 : 12);
            }
            boolean labelled = !mine && !reply && !command;
            holder.title.setVisibility(labelled ? View.VISIBLE : View.GONE);
            if (labelled) setLabel(holder.title, item.title + (item.status.isEmpty() ? "" : " · " + Json.mapStatus(item.status)));
            holder.command.setVisibility(command ? View.VISIBLE : View.GONE);
            if (summary) {
                int count = commandsPerTurn.getOrDefault(item.turn, 1);
                setLabel(holder.command, "命令执行" + (count == 1 ? "" : " · " + count + " 项") + "  ›");
                holder.command.setContentDescription(count + " 项命令执行，查看执行过程");
            } else if (command) {
                String statusLabel = item.status.isEmpty() ? "" : " · " + Json.mapStatus(item.status);
                setLabel(holder.command, item.title + statusLabel + (collapsed ? "   ＋" : "   −"));
                holder.command.setContentDescription((collapsed ? "展开" : "收起") + "命令输出" + statusLabel);
            }
            holder.bubble.setLongClickable(canUseMessageActions(item));
            if (!summary) setLabel(holder.detail, item.detail);
            holder.detail.setVisibility(summary || item.detail.isEmpty() ? View.GONE : View.VISIBLE);
            SentPayload sent = mine ? sentAttachments.get(item.id) : null;
            int limit = code ? DRAW_CODE_CHARS : DRAW_CHARS;
            CharSequence content = item.displayText();
            boolean structured = reply && !item.questions.isEmpty();
            boolean fallback = structured && ConversationQuestions.isQuestionFallback(content, item.questions);
            String value = collapsed || fallback ? "" : sent == null ? messagePreview(content, limit, reply && !item.settled)
                : Timeline.truncate(sent.text, limit);
            boolean format = reply && item.settled || item.type.equals("plan");
            if (holder.styledBody != format || !holder.bodySource.equals(value)) {
                holder.styledBody = format;
                holder.bodySource = value;
                holder.body.setText(format ? format(item.id, value) : value);
            }
            int top = labelled || command ? ui.dp(6) : 0;
            if (holder.body.getPaddingTop() != top) holder.body.setPadding(0, top, 0, 0);
            holder.body.setVisibility(collapsed || value.isEmpty() ? View.GONE : View.VISIBLE);
            holder.messageTools.setVisibility(reply && item.settled && (!value.isEmpty() || structured) ? View.VISIBLE : View.GONE);
            bindQuestions(holder, item);
            bindMedia(holder.media, sent);
            boolean canOpen = item.type.equals("imageView") && !item.turn.isEmpty()
                && (canDownloadDesktopImage() || app.supports("remote/image/read"));
            holder.image.setVisibility(canOpen ? View.VISIBLE : View.GONE);
            if (canOpen) {
                boolean downloading = item.id.equals(previewingImage);
                String label = imagePreviewPercent < 0 ? "正在读取截图…" : "正在读取截图 " + imagePreviewPercent + "%";
                if (downloading && desktopImageDownload != null) label += " · 取消";
                setLabel(holder.image, downloading ? label : "查看截图");
            }
            boolean expandable = !collapsed && (item.outputDeferred || content.length() > limit);
            holder.more.setVisibility(expandable ? View.VISIBLE : View.GONE);
            if (expandable) setLabel(holder.more, item.outputDeferred ? "从电脑读取完整输出"
                : item.clipped ? "查看已载入内容" : reply ? "查看完整回复" : "查看完整内容");
        }

        private void bindQuestions(Holder holder, Timeline.Item item) {
            Map<Integer, ConversationQuestions.Reply> replies = answers.getOrDefault(item.id, Collections.emptyMap());
            if (holder.questionItemId.equals(item.id) && holder.shownQuestions.equals(item.questions)
                && holder.shownAnswers.equals(replies)) return;
            holder.questionItemId = item.id;
            holder.shownQuestions = item.questions;
            holder.shownAnswers = replies;
            holder.questions.removeAllViews();
            holder.questions.setVisibility(item.questions.isEmpty() ? View.GONE : View.VISIBLE);
            for (ConversationQuestions.Question question : item.questions) {
                LinearLayout card = ui.vertical();
                ui.inset(card, 14, 12, 14, 9);
                card.setBackground(ui.shape(PANEL, 16, LINE));
                boolean answered = answered(replies, question);
                TextView prompt = ui.bold("", 16, TEXT);
                prompt.setText(MarkdownText.format(question.title()));
                prompt.setLineSpacing(ui.dp(3), 1f);
                if (!answered) {
                    prompt.setOnClickListener(view -> openQuestion(item, question, null));
                    prompt.setFocusable(true);
                }
                card.addView(prompt, ui.whole());
                ui.gap(card, 8);
                if (answered) card.addView(ui.text("已回答", 13, MUTED), ui.whole());
                else {
                    for (String option : question.options()) {
                        TextView choice = ui.button(option, false, () -> openQuestion(item, question, option));
                        choice.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                        LinearLayout.LayoutParams bounds = ui.whole();
                        bounds.bottomMargin = ui.dp(5);
                        card.addView(choice, bounds);
                    }
                    card.addView(ui.quietButton(question.options().isEmpty() ? "填写回答" : "自己填写",
                        () -> openQuestion(item, question, "")), ui.stand());
                }
                LinearLayout.LayoutParams bounds = ui.whole();
                bounds.topMargin = ui.dp(7);
                holder.questions.addView(card, bounds);
            }
        }

        private String separator(long timestamp, int index, boolean conversation) {
            Date date = new Date(timestamp);
            if (!conversation) return timeLabel.format(date);
            if (index == 0 || rows.get(index - 1).startedAtMs <= 0) return "";
            String day = dateLabel.format(date);
            return day.equals(dateLabel.format(new Date(rows.get(index - 1).startedAtMs))) ? "" : day;
        }

        private boolean canUseMessageActions(Timeline.Item item) {
            if (item == null) return false;
            if (item.type.equals("agentMessage")) return item.settled;
            return item.type.equals("userMessage") && item.nativeSeen && !item.turn.isEmpty() && app.ready()
                && (app.supports("thread/fork") || app.supports("thread/revert"));
        }

        private CharSequence format(String id, String source) {
            Formatted saved = markdown.get(id);
            if (saved != null && saved.source.equals(source)) return saved.text;
            CharSequence parsed = MarkdownText.format(source);
            if (parsed instanceof android.text.Spanned) parsed = new SpannedString(parsed);
            markdown.put(id, new Formatted(source, parsed));
            return parsed;
        }

        private String messagePreview(CharSequence text, int limit, boolean trailing) {
            if (text.length() <= limit) return text.toString();
            if (trailing) {
                int start = text.length() - limit + 2;
                if (Character.isLowSurrogate(text.charAt(start))) start++;
                return "…\n" + text.subSequence(start, text.length());
            }
            int end = limit - 1;
            if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
            return text.subSequence(0, end) + "…";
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
