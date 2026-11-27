package local.codex.remote;

import static local.codex.remote.Ui.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.client.android.Intents;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class MainActivity extends Activity implements RemoteLink.Listener {
    static final int PICK_IMAGE = 3;
    static final int PICK_FILE = 4;
    private static final int SCAN_PAIRING = 5;
    private static final int TAKE_PHOTO = 6;
    private static final int MAX_THREADS = 800;
    private static final int MAX_EVENTS_DURING_SYNC = 500;
    private static final int MAX_PAGES = 16;
    private static final String SIDEBAR_CACHE = "sidebar-v1";
    private static final Typeface ROW_BODY = Typeface.create("sans-serif", Typeface.NORMAL);
    private static final Typeface ROW_HEADING = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    Ui ui;
    final Handler main = new Handler(Looper.getMainLooper());
    RemoteLink link;
    private ConnectionConfig config;
    private EncryptedCache encryptedCache;
    private LinearLayout root;
    private LinearLayout screen;
    private TextView health;
    private TextView empty;
    private TextView homeSubtitle;
    private TextView searchContents;
    private ListView homeList;
    private HomeAdapter homeAdapter;
    private TextView[] tabs;
    private int styledHomeTab = -1;
    private final Map<String, JSONObject> projects = new LinkedHashMap<>();
    private final Map<String, JSONObject> threads = new LinkedHashMap<>();
    private final Map<String, CachedThread> cachedThreads = new LinkedHashMap<>();
    private final Map<String, JSONObject> archive = new LinkedHashMap<>();
    private final Map<String, JSONObject> sections = new LinkedHashMap<>();
    private final Map<String, String> statuses = new LinkedHashMap<>();
    private final Map<String, JSONObject> prompts = new LinkedHashMap<>();
    private final Set<String> methods = new LinkedHashSet<>();
    private final Set<String> documentExtensions = new LinkedHashSet<>();
    private final Set<String> folded = new LinkedHashSet<>();
    private final Map<String, Boolean> folderExpansion = new LinkedHashMap<>();
    private final Map<String, String> drafts = new LinkedHashMap<>();
    private final List<JSONObject> duringSync = new ArrayList<>();
    private SharedPreferences uiPreferences;
    private String healthText = "";
    private String homeError = "";
    private String sidebarError = "";
    private String query = "";
    private String epoch = "";
    private long lastSequence;
    private int tab;
    private int listGeneration;
    private int catalogGeneration;
    private int connectGeneration;
    private int sidebarGeneration;
    private int firstRow;
    private int firstTop;
    private int documentLimit;
    private int attachmentCount = 1;
    private int attachmentBudget = 389_120;
    private CameraCapture camera;
    private String photoThread = "";
    private boolean ready;
    private boolean syncing;
    private boolean syncOverflow;
    private boolean loadingThreads;
    private boolean loadingSidebar;
    private boolean loadingSidebarCache;
    private boolean sidebarRefreshAgain;
    private boolean sidebarVerified;
    private boolean sidebarCacheDirty;
    private boolean sidebarHasThreadMetadata;
    private boolean catalogsLoaded;
    private boolean destroyed;
    private boolean renderQueued;
    private boolean archivedLoaded;
    private DesktopSidebar desktopSidebar;
    private JSONObject sidebarThreadSeed;
    ChatScreen chat;

    @Override public void onCreate(Bundle restored) {
        super.onCreate(restored);
        ui = new Ui(this);
        camera = new CameraCapture(this);
        uiPreferences = getSharedPreferences("view-state", MODE_PRIVATE);
        folded.addAll(uiPreferences.getStringSet("folded", Collections.emptySet()));
        for (String saved : uiPreferences.getStringSet("desktop-expansion", Collections.emptySet())) {
            if (saved.length() > 1 && (saved.charAt(0) == '+' || saved.charAt(0) == '-')) {
                folderExpansion.put(saved.substring(1), saved.charAt(0) == '+');
            }
        }
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        root = ui.vertical();
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                var keyboard = insets.getInsets(WindowInsets.Type.ime());
                root.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, keyboard.bottom));
            } else {
                root.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);
        link = new RemoteLink(this);
        config = ConnectionConfig.load(this);
        showHome();
        loadSidebarCache();
        link.connect(config);
    }

    @Override protected void onDestroy() {
        destroyed = true;
        saveSidebarCache();
        if (chat != null) chat.close();
        link.close();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override protected void onStop() {
        saveSidebarCache();
        if (chat != null) chat.flushCache();
        super.onStop();
    }

    @Override public void onBackPressed() {
        if (chat != null) showHome();
        else super.onBackPressed();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == TAKE_PHOTO) {
            Uri captured = camera.resolve(result == RESULT_OK);
            if (captured != null && chat != null && chat.threadId.equals(photoThread)) {
                chat.attach(List.of(captured), true, () -> camera.cleanup(captured));
            } else if (captured != null) camera.cleanup(captured);
            photoThread = "";
            return;
        }
        if (request == SCAN_PAIRING) {
            if (result != RESULT_OK || data == null) return;
            try {
                applyPairing(ConnectionConfig.fromPairingQr(data.getStringExtra(Intents.Scan.RESULT)));
            } catch (IllegalArgumentException invalid) {
                toast("配对码无效，请重新扫描电脑上的配对码。");
            } catch (Exception error) {
                toast("配对信息无法写入本机安全存储。");
            }
            return;
        }
        if ((request == PICK_IMAGE || request == PICK_FILE) && result == RESULT_OK && chat != null && data != null) {
            Set<Uri> selected = new LinkedHashSet<>();
            if (data.getClipData() != null) {
                int count = Math.min(data.getClipData().getItemCount(), attachmentCount + 1);
                for (int i = 0; i < count; i++) {
                    Uri uri = data.getClipData().getItemAt(i).getUri();
                    if (uri != null) selected.add(uri);
                }
            } else if (data.getData() != null) selected.add(data.getData());
            chat.attach(new ArrayList<>(selected), request == PICK_IMAGE, () -> {});
        }
    }

    void takePhoto() {
        if (chat == null) return;
        photoThread = chat.threadId;
        if (!camera.launch(TAKE_PHOTO)) {
            photoThread = "";
            toast("当前设备无法打开相机。");
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(request, permissions, grantResults);
        if (request == TAKE_PHOTO && !camera.onPermissionResult(request, grantResults)) {
            photoThread = "";
            toast("无法使用相机。你仍可以上传照片。");
        }
    }

    @Override public void onState(RemoteLink.State state, String detail) {
        if (state != RemoteLink.State.ONLINE) {
            connectGeneration++;
            ready = false;
            syncing = false;
            duringSync.clear();
            loadingThreads = false;
            loadingSidebar = false;
            sidebarRefreshAgain = false;
            sidebarVerified = false;
            main.removeCallbacks(delayedSidebar);
            healthText = switch (state) {
                case UNPAIRED -> "尚未连接";
                case CONNECTING -> "连接服务器…";
                case PEER_OFFLINE -> "等待电脑上线";
                case RETRYING -> "正在重连…";
                case REJECTED -> "请检查配对";
                default -> detail;
            };
            if (state == RemoteLink.State.REJECTED) homeError = detail;
            updateHealth();
            queueHome();
            return;
        }
        establish();
    }

    private void establish() {
        int connection = ++connectGeneration;
        syncing = true;
        ready = false;
        sidebarVerified = false;
        loadingSidebar = false;
        sidebarRefreshAgain = false;
        syncOverflow = false;
        duringSync.clear();
        healthText = "正在同步…";
        updateHealth();
        link.call("remote/status", Json.of(), (result, failure) -> {
            if (connection != connectGeneration) return;
            if (failure != null) {
                syncing = false;
                healthText = "桌面桥接未就绪";
                homeError = failure;
                updateHealth();
                queueHome();
                main.postDelayed(() -> {
                    if (connection == connectGeneration && link.state() == RemoteLink.State.ONLINE) establish();
                }, 3_000);
                return;
            }
            finishEstablish(connection, result);
        });
    }

    private void finishEstablish(int connection, JSONObject result) {
        if (connection != connectGeneration) return;
        String current = Json.string(result, "epoch");
        if (!epoch.equals(current)) {
            lastSequence = 0;
            statuses.clear();
            prompts.clear();
            catalogsLoaded = false;
        }
        epoch = current;
        link.setEpoch(epoch);
        methods.clear();
        JSONArray available = result.optJSONArray("methods");
        if (available != null) for (int i = 0; i < available.length(); i++) methods.add(available.optString(i));
        readFeatures(result.optJSONObject("features"));
        replay(connection, lastSequence, new ArrayList<>(), 0);
    }

    private void readFeatures(JSONObject features) {
        JSONObject sidebar = features == null ? null : features.optJSONObject("sidebar");
        sidebarHasThreadMetadata = sidebar != null && sidebar.optBoolean("threadMetadata");
        documentExtensions.clear();
        documentLimit = 0;
        attachmentCount = 1;
        attachmentBudget = 389_120;
        JSONObject documents = features == null ? null : features.optJSONObject("documentAttachments");
        if (documents == null) return;
        documentLimit = Math.max(0, Math.min(389_120, documents.optInt("maxBytes")));
        if (documents.optBoolean("multiple")) {
            attachmentCount = Math.max(1, Math.min(6, documents.optInt("maxCount", 1)));
            attachmentBudget = Math.max(1, Math.min(409_600, documents.optInt("maxCombinedBytes", 389_120)));
        }
        JSONArray extensions = documents.optJSONArray("extensions");
        if (extensions == null) return;
        for (int i = 0; i < extensions.length(); i++) {
            String suffix = extensions.optString(i).toLowerCase(Locale.ROOT);
            if (suffix.matches("[a-z0-9]{1,8}")) documentExtensions.add(suffix);
        }
    }

    private void replay(int connection, long after, List<JSONObject> batch, int page) {
        link.call("remote/sync", Json.of("after", after, "epoch", epoch), (synced, syncError) -> {
            if (connection != connectGeneration) return;
            long latest = synced == null ? after : synced.optLong("latest", after);
            if (synced != null && synced.optBoolean("complete") && !syncOverflow) {
                batch.addAll(Json.rows(synced.optJSONArray("events")));
                long next = synced.optLong("nextAfter", latest);
                if (next > after && next < latest && page + 1 < MAX_PAGES && batch.size() < MAX_EVENTS_DURING_SYNC) {
                    replay(connection, next, batch, page + 1);
                    return;
                }
            } else if (synced != null) {
                batch.clear();
                lastSequence = Math.max(lastSequence, latest);
            }
            batch.addAll(duringSync);
            duringSync.clear();
            syncing = false;
            batch.sort(Comparator.comparingLong(event -> event.optLong("seq", Long.MAX_VALUE)));
            for (JSONObject event : batch) handleEvent(event);
            ready = true;
            homeError = "";
            healthText = "电脑在线";
            updateHealth();
            refreshHome();
            refreshPending();
            if (chat != null) {
                readSidebarThread();
                chat.reload(false);
            }
        });
    }

    @Override public void onEvent(JSONObject event) {
        if (syncing) {
            if (duringSync.size() < MAX_EVENTS_DURING_SYNC) duringSync.add(event);
            else syncOverflow = true;
            return;
        }
        String incoming = Json.string(event, "epoch");
        long seq = event.optLong("seq");
        boolean changedEpoch = !incoming.isEmpty() && !epoch.isEmpty() && !incoming.equals(epoch);
        boolean gap = ready && lastSequence > 0 && seq > lastSequence + 1;
        if (changedEpoch || gap) {
            establish();
            duringSync.add(event);
            return;
        }
        handleEvent(event);
    }

    private void handleEvent(JSONObject frame) {
        String incoming = Json.string(frame, "epoch");
        if (!epoch.isEmpty() && !incoming.isEmpty() && !epoch.equals(incoming)) return;
        long seq = frame.optLong("seq");
        if (seq > 0 && seq <= lastSequence) return;
        if (seq > 0) lastSequence = seq;
        String method = Json.string(frame, "method");
        if (method.equals(DesktopSidebar.CHANGED)) {
            requestSidebarRefresh();
            return;
        }
        JSONObject params = frame.optJSONObject("params");
        if (params == null) return;
        String thread = Json.string(params, "threadId");
        if (method.equals("thread/started")) {
            JSONObject nativeThread = params.optJSONObject("thread");
            if (nativeThread != null) appendThread(nativeThread);
            requestSidebarRefresh();
            queueHome();
        } else if (method.equals("turn/started") || method.equals("turn/completed")) {
            statuses.put(thread, method.equals("turn/started") ? "inProgress" :
                Json.first(Json.string(params.optJSONObject("turn"), "status"), "completed"));
            queueHome();
        } else if (method.equals("thread/status/changed")) {
            statuses.put(thread, Json.string(params.optJSONObject("status"), "type"));
            queueHome();
        } else if (method.endsWith("requestApproval") || method.endsWith("requestUserInput")) {
            String id = Json.string(params, "requestId");
            if (!id.isEmpty()) {
                prompts.put(id, Json.of("requestId", id, "params", params, "method", method));
                queueHome();
            }
        } else if (method.equals("serverRequest/resolved")) {
            prompts.remove(Json.string(params, "requestId"));
            queueHome();
        } else if (method.equals("thread/name/updated")) {
            JSONObject known = threads.get(thread);
            String title = Json.first(Json.string(params, "name"), Json.string(params, "threadName"));
            if (known != null && !title.isEmpty()) {
                try { known.put("name", title); }
                catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
                if (rememberThread(known)) persistSidebarSoon();
                queueHome();
            }
            requestSidebarRefresh();
        } else if (method.equals("thread/archived") || method.equals("thread/unarchived")) {
            archivedLoaded = false;
            if (method.equals("thread/unarchived")) archive.remove(thread);
            if (tab == 3 || !sidebarHasThreadMetadata) scheduleHomeRefresh();
            else requestSidebarRefresh();
        } else if (method.equals("thread/project/updated") || method.equals("thread/section/changed")) {
            if (sidebarHasThreadMetadata) requestSidebarRefresh();
            else scheduleHomeRefresh();
        } else if (method.equals("project/changed") || method.equals("threadSection/changed")) {
            catalogsLoaded = false;
            scheduleHomeRefresh();
        }
        if (chat != null && (chat.threadId.equals(thread) || method.equals("serverRequest/resolved"))) {
            chat.event(method, params, seq, incoming);
        }
    }

    private final Runnable delayedRefresh = this::refreshHome;
    private final Runnable delayedSidebar = this::refreshSidebar;

    private void scheduleHomeRefresh() {
        main.removeCallbacks(delayedRefresh);
        main.postDelayed(delayedRefresh, 160);
    }

    private void requestSidebarRefresh() {
        if (!supports(DesktopSidebar.GET)) return;
        main.removeCallbacks(delayedSidebar);
        main.postDelayed(delayedSidebar, 160);
    }

    boolean ready() { return ready && link.state() == RemoteLink.State.ONLINE; }
    boolean supports(String method) { return methods.contains(method); }
    EncryptedCache cache() { return encryptedCache; }
    String eventEpoch() { return epoch; }
    long eventSequence() { return lastSequence; }
    boolean isArchived(String thread) { return archive.containsKey(thread); }
    boolean isPinned(String thread) { return desktopSidebar != null && desktopSidebar.isPinned(thread); }
    int documentLimit() { return documentExtensions.isEmpty() ? 0 : documentLimit; }
    int attachmentCount() { return attachmentCount; }
    int attachmentBudget() { return attachmentBudget; }
    Set<String> documentExtensions() { return new LinkedHashSet<>(documentExtensions); }
    String status(String thread) {
        String latest = statuses.getOrDefault(thread, "");
        if (!latest.isEmpty()) return latest;
        DesktopSidebar.Thread leaf = desktopSidebar == null ? null : desktopSidebar.thread(thread);
        return sidebarVerified && leaf != null ? leaf.status() : "";
    }
    String healthText() { return healthText; }

    void call(String method, JSONObject options, RemoteLink.Result reply) {
        if (!ready()) {
            reply.done(null, "电脑尚未连接。");
            return;
        }
        link.call(method, options, reply);
    }

    void queueHome() {
        if (chat != null || homeAdapter == null || renderQueued) return;
        renderQueued = true;
        main.postDelayed(() -> {
            renderQueued = false;
            renderHome();
        }, 90);
    }

    private void showHome() {
        if (chat != null) {
            drafts.put(chat.threadId, chat.draft());
            while (drafts.size() > 20) drafts.remove(drafts.keySet().iterator().next());
            chat.close();
            chat = null;
            sidebarThreadSeed = null;
        }
        root.removeAllViews();
        screen = ui.vertical();
        root.addView(screen, new LinearLayout.LayoutParams(-1, -1));
        LinearLayout header = ui.horizontal();
        ui.inset(header, 20, 10, 14, 10);
        TextView brand = ui.bold("会话", 26, TEXT);
        brand.setMaxLines(1);
        brand.setEllipsize(TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 28) brand.setAccessibilityHeading(true);
        header.addView(brand, ui.weight());
        health = ui.bold("", 12, MUTED);
        health.setGravity(Gravity.CENTER);
        health.setMinHeight(ui.dp(48));
        health.setMinWidth(ui.dp(48));
        health.setMaxWidth(ui.dp(112));
        health.setSingleLine(true);
        health.setEllipsize(TextUtils.TruncateAt.END);
        ui.inset(health, 9, 3, 9, 3);
        health.setFocusable(true);
        health.setBackground(ui.ripple(Color.TRANSPARENT, 22));
        health.setOnClickListener(view -> pairing());
        health.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        header.addView(health, ui.stand());
        addHeaderIcon(header, HomeIcon.Kind.REFRESH, "刷新桌面目录", false, () -> {
            if (link.state() == RemoteLink.State.ONLINE) {
                refreshHome();
                refreshPending();
            } else {
                link.forceReconnect();
            }
        });
        ui.hgap(header, 4);
        addHeaderIcon(header, HomeIcon.Kind.PLUS, "新建会话", true, this::createThread);
        screen.addView(header, ui.whole());

        LinearLayout searchLine = ui.horizontal();
        searchLine.setBackground(ui.shape(PANEL, 15, LINE));
        LinearLayout.LayoutParams searchLayout = ui.whole();
        searchLayout.setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(12));
        HomeIcon magnifier = new HomeIcon(this, ui.dp(17));
        magnifier.show(HomeIcon.Kind.SEARCH, MUTED);
        searchLine.addView(magnifier, new LinearLayout.LayoutParams(ui.dp(38), ui.dp(48)));
        EditText search = ui.input("搜索项目或会话", 1);
        search.setContentDescription("搜索项目、目录或会话");
        search.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        search.setBackground(null);
        ui.inset(search, 0, 8, 8, 8);
        search.setOnFocusChangeListener((view, focused) ->
            searchLine.setBackground(ui.shape(PANEL, 15, focused ? ACCENT : LINE)));
        search.setText(query);
        watch(search, value -> { query = value; queueHome(); });
        searchLine.addView(search, ui.weight());
        searchContents = ui.bold("查内容", 13, ACCENT);
        searchContents.setContentDescription("在电脑上搜索会话内容");
        searchContents.setGravity(Gravity.CENTER);
        searchContents.setMinHeight(ui.dp(48));
        searchContents.setFocusable(true);
        searchContents.setBackground(ui.ripple(Color.TRANSPARENT, 14));
        searchContents.setOnClickListener(click -> NativeDialogs.search(this));
        ui.inset(searchContents, 12, 0, 14, 0);
        searchLine.addView(searchContents, ui.stand());
        screen.addView(searchLine, searchLayout);
        homeSubtitle = ui.text("", 12, MUTED);
        ui.inset(homeSubtitle, 20, 0, 20, 8);
        homeSubtitle.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        screen.addView(homeSubtitle, ui.whole());

        FrameLayout results = new FrameLayout(this);
        homeList = new ListView(this);
        homeList.setDivider(null);
        homeList.setClipToPadding(false);
        homeList.setDrawSelectorOnTop(true);
        homeList.setSelector(ui.ripple(Color.TRANSPARENT, 14));
        ui.inset(homeList, 10, 0, 10, 8);
        homeAdapter = new HomeAdapter();
        homeList.setAdapter(homeAdapter);
        homeList.setOnItemClickListener((parent, view, position, id) -> select(homeAdapter.rows.get(position)));
        results.addView(homeList, new FrameLayout.LayoutParams(-1, -1));
        empty = ui.text("", 15, MUTED);
        empty.setGravity(Gravity.CENTER);
        ui.inset(empty, 28, 20, 28, 20);
        results.addView(empty, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        screen.addView(results, ui.fill());
        attachHomeFilters();
        updateHealth();
        renderHome();
        homeList.setSelectionFromTop(firstRow, firstTop);
    }

    private void addHeaderIcon(LinearLayout header, HomeIcon.Kind kind, String label, boolean primary, Runnable action) {
        HomeIcon icon = new HomeIcon(this, ui.dp(22));
        icon.show(kind, primary ? INK : TEXT);
        icon.setContentDescription(label);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        icon.setFocusable(true);
        icon.setBackground(ui.ripple(primary ? ACCENT : Color.TRANSPARENT, 24));
        icon.setOnClickListener(view -> action.run());
        header.addView(icon, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    }

    private void attachHomeFilters() {
        View border = new View(this);
        border.setBackgroundColor(LINE);
        screen.addView(border, new LinearLayout.LayoutParams(-1, ui.dp(1)));
        LinearLayout filters = ui.horizontal();
        filters.setBackgroundColor(BG);
        ui.inset(filters, 14, 5, 14, 6);
        String[] options = {"全部", "运行中", "待处理", "归档"};
        tabs = new TextView[options.length];
        styledHomeTab = -1;
        for (int i = 0; i < options.length; i++) {
            int selected = i;
            TextView filter = ui.bold(options[i], 13, MUTED);
            filter.setGravity(Gravity.CENTER);
            filter.setMinHeight(ui.dp(48));
            filter.setMaxLines(1);
            filter.setEllipsize(TextUtils.TruncateAt.END);
            filter.setFocusable(true);
            filter.setOnClickListener(view -> {
                tab = selected;
                firstRow = firstTop = 0;
                if (tab == 3 && !archivedLoaded && ready()) refreshHome();
                renderHome();
                homeList.setSelection(0);
            });
            tabs[i] = filter;
            filters.addView(filter, ui.weight());
            if (i + 1 < options.length) ui.hgap(filters, 5);
        }
        screen.addView(filters, ui.whole());
    }

    private void updateHealth() {
        if (health != null) {
            String connection = config == null ? "连接电脑" : Json.first(healthText, "正在连接…");
            health.setText(connection);
            health.setContentDescription(config == null ? connection : connection + "，管理连接");
            health.setTextColor(ready() ? ACCENT : MUTED);
        }
        if (chat != null) chat.statusChanged();
    }

    private void pairing() {
        LinearLayout fields = ui.vertical();
        ui.inset(fields, 22, 10, 22, 12);
        TextView intro = ui.text("扫描电脑上的配对码，或手动填写连接资料。", 14, MUTED);
        fields.addView(intro, ui.whole());
        ui.gap(fields, 12);
        TextView scan = ui.button("扫码连接", true, () -> {});
        fields.addView(scan, ui.whole());
        ui.gap(fields, 12);
        EditText address = ui.input("中转地址（HTTPS 或 WSS）", 1);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText token = ui.input("手机配对令牌", 1);
        token.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        EditText secret = ui.input("端到端配对密钥", 1);
        secret.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (config != null) {
            address.setText(config.endpoint);
            token.setText(config.token);
            secret.setText(config.encodedKey());
        }
        for (EditText child : new EditText[]{address, token, secret}) {
            fields.addView(child, ui.whole());
            ui.gap(fields, 8);
        }
        fields.addView(ui.button("粘贴配对信息", false, () -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            try {
                var clip = clipboard == null ? null : clipboard.getPrimaryClip();
                if (clip == null || clip.getItemCount() == 0) throw new IllegalArgumentException("剪贴板没有配对信息。");
                ConnectionConfig imported = ConnectionConfig.fromPairingText(clip.getItemAt(0).coerceToText(this));
                address.setText(imported.endpoint);
                token.setText(imported.token);
                secret.setText(imported.encodedKey());
            } catch (IllegalArgumentException invalid) { toast(invalid.getMessage()); }
        }), ui.whole());
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(fields);
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle("连接电脑").setView(scroll)
            .setNegativeButton("取消", null).setPositiveButton("保存并连接", null);
        if (config != null) builder.setNeutralButton("解除本机配对", (dialog, which) -> clearPairing());
        AlertDialog dialog = builder.create();
        dialog.show();
        scan.setOnClickListener(button -> {
            if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) {
                toast("这台设备没有可用的摄像头。");
                return;
            }
            Intent scanner = new Intent(this, PairingScannerActivity.class)
                .setAction(Intents.Scan.ACTION)
                .putExtra(Intents.Scan.MODE, Intents.Scan.QR_CODE_MODE)
                .putExtra(Intents.Scan.PROMPT_MESSAGE, "将电脑上的配对码放入框内")
                .putExtra(Intents.Scan.ORIENTATION_LOCKED, true)
                .putExtra(Intents.Scan.BEEP_ENABLED, false)
                .putExtra(Intents.Scan.BARCODE_IMAGE_ENABLED, false)
                .putExtra(Intents.Scan.MISSING_CAMERA_PERMISSION_DIALOG_MESSAGE,
                    "请在系统设置中为「远程工作台」允许相机权限，然后返回重新扫码。");
            try {
                startActivityForResult(scanner, SCAN_PAIRING);
                dialog.dismiss();
            } catch (RuntimeException unavailable) {
                toast("暂时无法打开扫码页，可粘贴配对信息连接。");
            }
        });
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            try {
                ConnectionConfig newConfig = new ConnectionConfig(address.getText().toString(), token.getText().toString(), secret.getText().toString());
                applyPairing(newConfig);
                dialog.dismiss();
            } catch (IllegalArgumentException invalid) {
                toast(invalid.getMessage());
            } catch (Exception error) {
                toast("配对信息无法写入本机安全存储。");
            }
        });
    }

    private void applyPairing(ConnectionConfig newConfig) throws Exception {
        newConfig.save(this);
        EncryptedCache next = EncryptedCache.forPairing(this, newConfig);
        if (encryptedCache == null || !encryptedCache.samePairing(next)) {
            if (encryptedCache != null) encryptedCache.clear();
            encryptedCache = next;
            clearCachedState();
            loadSidebarCache();
        }
        config = newConfig;
        link.connect(config);
    }

    private void clearPairing() {
        new AlertDialog.Builder(this).setTitle("解除此手机配对？")
            .setMessage("再次登录需要手机端配对信息。")
            .setNegativeButton("取消", null).setPositiveButton("解除", (dialog, button) -> {
                ConnectionConfig.forget(this);
                config = null;
                if (encryptedCache != null) encryptedCache.clear();
                encryptedCache = null;
                clearCachedState();
                link.connect(null);
            }).show();
    }

    private void clearCachedState() {
        threads.clear();
        cachedThreads.clear();
        projects.clear();
        sections.clear();
        archive.clear();
        drafts.clear();
        statuses.clear();
        prompts.clear();
        methods.clear();
        readFeatures(null);
        catalogsLoaded = false;
        ready = false;
        syncing = false;
        connectGeneration++;
        homeError = "";
        sidebarError = "";
        epoch = "";
        lastSequence = 0;
        archivedLoaded = false;
        desktopSidebar = null;
        loadingSidebar = false;
        loadingSidebarCache = false;
        sidebarVerified = false;
        sidebarRefreshAgain = false;
        sidebarCacheDirty = false;
        sidebarThreadSeed = null;
        folderExpansion.clear();
        folded.clear();
        uiPreferences.edit().remove("desktop-expansion").remove("folded").apply();
        listGeneration++;
        catalogGeneration++;
        sidebarGeneration++;
        main.removeCallbacks(delayedRefresh);
        main.removeCallbacks(delayedSidebar);
        main.removeCallbacks(saveSidebar);
        if (chat != null) {
            chat.close();
            chat = null;
            showHome();
        }
        queueHome();
    }

    private void loadSidebarCache() {
        if (encryptedCache == null && config != null) encryptedCache = EncryptedCache.forPairing(this, config);
        EncryptedCache cache = encryptedCache;
        if (cache == null) return;
        loadingSidebarCache = true;
        cache.read(SIDEBAR_CACHE, data -> {
            if (destroyed || encryptedCache != cache) return;
            loadingSidebarCache = false;
            if (data != null && data.optInt("version") == 1 && desktopSidebar == null) {
                try {
                    desktopSidebar = DesktopSidebar.parse(data.optJSONObject("sidebar"));
                    for (JSONObject item : Json.rows(data.optJSONArray("threads"))) {
                        CachedThread thread = CachedThread.from(item);
                        if (desktopSidebar.threadIds().contains(thread.id()) && cachedThreads.size() < MAX_THREADS) {
                            cachedThreads.putIfAbsent(thread.id(), thread);
                        }
                    }
                } catch (IllegalArgumentException ignored) {
                    // Cache formats are optional. The next connection will read a full snapshot.
                }
            }
            queueHome();
            refreshSidebar();
        });
    }

    private final Runnable saveSidebar = this::saveSidebarCache;

    private void persistSidebarSoon() {
        if (encryptedCache == null || desktopSidebar == null) return;
        sidebarCacheDirty = true;
        main.removeCallbacks(saveSidebar);
        main.postDelayed(saveSidebar, 750);
    }

    private void saveSidebarCache() {
        EncryptedCache cache = encryptedCache;
        DesktopSidebar sidebar = desktopSidebar;
        if (cache == null || sidebar == null || !sidebarCacheDirty) return;
        sidebarCacheDirty = false;
        List<CachedThread> summaries = new ArrayList<>();
        for (CachedThread thread : cachedThreads.values()) {
            if (sidebar.threadIds().contains(thread.id())) summaries.add(thread);
        }
        cache.write(SIDEBAR_CACHE, () -> {
            JSONArray saved = new JSONArray();
            for (CachedThread summary : summaries) saved.put(summary.toJson());
            return Json.of("version", 1, "sidebar", sidebar.snapshot(), "threads", saved);
        });
    }

    private record CachedThread(String id, String name, String cwd, String projectId) {
        static CachedThread from(JSONObject value) {
            return new CachedThread(Json.string(value, "id"), Timeline.truncate(Json.string(value, "name"), 240),
                Timeline.truncate(Json.string(value, "cwd"), 1024), Json.string(value, "projectId"));
        }

        JSONObject toJson() { return Json.of("id", id, "name", name, "cwd", cwd, "projectId", projectId); }
    }

    private boolean rememberThread(JSONObject value) {
        CachedThread thread = CachedThread.from(value);
        if (thread.id().isEmpty() || thread.equals(cachedThreads.get(thread.id()))) return false;
        if (cachedThreads.size() >= MAX_THREADS && !cachedThreads.containsKey(thread.id())) {
            cachedThreads.remove(cachedThreads.keySet().iterator().next());
        }
        cachedThreads.put(thread.id(), thread);
        return true;
    }

    private void refreshHome() {
        if (!ready()) return;
        refreshSidebar();
        boolean nativeMetadata = supports(DesktopSidebar.GET) && sidebarHasThreadMetadata;
        if (tab != 3 && (!nativeMetadata || !catalogsLoaded)) {
            int generation = ++catalogGeneration;
            catalogsLoaded = true;
            if (supports("project/list")) listCatalog("project/list", projects, "", generation, 0);
            if (supports("threadSection/list")) listCatalog("threadSection/list", sections, "", generation, 0);
            else if (supports("thread/section/list")) listCatalog("thread/section/list", sections, "", generation, 0);
        }
        if (tab == 3 || !nativeMetadata) {
            loadingThreads = true;
            listThreads("", tab == 3, ++listGeneration, 0, new LinkedHashMap<>());
        }
        queueHome();
    }

    private void refreshSidebar() { refreshSidebar(false); }

    private void refreshSidebar(boolean forceFull) {
        if (!ready() || !supports(DesktopSidebar.GET) || loadingSidebarCache) return;
        main.removeCallbacks(delayedSidebar);
        if (loadingSidebar) {
            sidebarRefreshAgain = true;
            return;
        }
        DesktopSidebar previous = desktopSidebar;
        boolean requestDelta = previous != null && !forceFull;
        int request = ++sidebarGeneration;
        int connection = connectGeneration;
        long requestedAfter = lastSequence;
        loadingSidebar = true;
        if (previous == null) queueHome();
        JSONObject options = requestDelta ? Json.of("revision", previous.revision()) : Json.of();
        call(DesktopSidebar.GET, options, (response, error) -> {
            if (request != sidebarGeneration || connection != connectGeneration) return;
            loadingSidebar = false;
            boolean refreshAgain = sidebarRefreshAgain;
            sidebarRefreshAgain = false;
            if (error == null) {
                try {
                    DesktopSidebar next = DesktopSidebar.apply(requestDelta ? previous : null, response);
                    boolean changed = previous == null || !previous.revision().equals(next.revision()) ||
                        !previous.warning().equals(next.warning());
                    if (changed) {
                        desktopSidebar = next;
                        persistSidebarSoon();
                    }
                    boolean clearedStatuses = sidebarHasThreadMetadata && requestedAfter == lastSequence
                        && statuses.keySet().removeIf(id -> {
                            DesktopSidebar.Thread thread = next.thread(id);
                            return thread != null && !thread.status().isEmpty();
                        });
                    if (changed || clearedStatuses || !sidebarVerified || !sidebarError.isEmpty()) queueHome();
                    sidebarVerified = true;
                    sidebarError = "";
                    if (chat != null && (changed || clearedStatuses)) chat.statusChanged();
                } catch (IllegalArgumentException invalid) {
                    if (requestDelta) {
                        refreshSidebar(true);
                        sidebarRefreshAgain = refreshAgain;
                        return;
                    }
                    sidebarError = invalid.getMessage();
                    queueHome();
                }
            } else {
                sidebarError = error;
                queueHome();
            }
            if (refreshAgain) requestSidebarRefresh();
        });
    }

    private void listCatalog(String method, Map<String, JSONObject> target, String cursor, int generation, int page) {
        JSONObject args = cursor.isEmpty() ? Json.of("limit", 80) : Json.of("limit", 80, "cursor", cursor);
        call(method, args, (response, error) -> {
            if (generation != catalogGeneration) return;
            if (error != null) {
                catalogsLoaded = false;
                return;
            }
            if (page == 0) target.clear();
            for (JSONObject entry : Json.rows(response.optJSONArray("data"))) {
                String id = Json.string(entry, "id");
                if (!id.isEmpty()) target.put(id, entry);
            }
            queueHome();
            String next = Json.string(response, "nextCursor");
            if (!next.isEmpty() && page + 1 < MAX_PAGES) listCatalog(method, target, next, generation, page + 1);
        });
    }

    private void listThreads(String cursor, boolean archived, int generation, int page, Map<String, JSONObject> collected) {
        JSONObject args = cursor.isEmpty()
            ? Json.of("limit", 80, "archived", archived)
            : Json.of("limit", 80, "archived", archived, "cursor", cursor);
        call("thread/list", args, (response, error) -> {
            if (generation != listGeneration) return;
            if (error != null) {
                loadingThreads = false;
                homeError = error;
                queueHome();
                return;
            }
            boolean cacheChanged = false;
            for (JSONObject entry : Json.rows(response.optJSONArray("data"))) {
                String id = Json.string(entry, "id");
                if (!id.isEmpty()) {
                    collected.put(id, entry);
                    if (!archived) {
                        statuses.putIfAbsent(id, Json.string(entry.optJSONObject("status"), "type"));
                        cacheChanged |= rememberThread(entry);
                    }
                }
            }
            if (cacheChanged) persistSidebarSoon();
            Map<String, JSONObject> target = archived ? archive : threads;
            target.clear();
            target.putAll(collected);
            homeError = "";
            if (archived) archivedLoaded = true;
            String next = Json.string(response, "nextCursor");
            boolean more = !next.isEmpty() && page + 1 < MAX_PAGES && collected.size() < MAX_THREADS;
            loadingThreads = more;
            queueHome();
            if (more) listThreads(next, archived, generation, page + 1, collected);
        });
    }

    void refreshPending() {
        if (!ready()) return;
        call("remote/pending/list", Json.of(), (response, error) -> {
            if (error != null) return;
            prompts.clear();
            for (JSONObject entry : Json.rows(response.optJSONArray("data"))) {
                String id = Json.string(entry, "requestId");
                if (!id.isEmpty()) prompts.put(id, entry);
            }
            queueHome();
            if (chat != null) chat.pendingChanged();
        });
    }

    List<JSONObject> pending(String id) {
        ArrayList<JSONObject> matching = new ArrayList<>();
        for (JSONObject prompt : prompts.values()) {
            if (id.equals(Json.string(prompt.optJSONObject("params"), "threadId"))) matching.add(prompt);
        }
        return matching;
    }

    private static String threadName(JSONObject value) {
        return Json.first(Json.string(value, "name"), Json.first(Json.string(value, "preview"), "未命名会话"));
    }

    String projectName(JSONObject thread) {
        String id = Json.string(thread, "projectId");
        JSONObject project = projects.get(id);
        if (project != null) return Json.first(Json.string(project, "name"), "项目");
        if (desktopSidebar != null) {
            String label = desktopSidebar.projectLabel(id);
            if (!label.isEmpty()) return label;
        }
        return "未归入项目";
    }

    List<JSONObject> projectChoices() { return new ArrayList<>(projects.values()); }
    List<JSONObject> sectionChoices() { return new ArrayList<>(sections.values()); }

    private void appendThread(JSONObject thread) {
        String id = Json.string(thread, "id");
        if (!id.isEmpty()) {
            threads.put(id, thread);
            statuses.put(id, Json.string(thread.optJSONObject("status"), "type"));
            if (rememberThread(thread)) persistSidebarSoon();
        }
    }

    private void select(HomeRow row) {
        if (row.thread != null) {
            if (row.desktop) {
                boolean needsMetadata = !threads.containsKey(Json.string(row.thread, "id"));
                openChat(row.thread, row.title);
                if (needsMetadata) {
                    sidebarThreadSeed = row.thread;
                    readSidebarThread();
                }
            } else {
                openChat(row.thread);
            }
        } else if (row.folder != null) {
            if (!query.trim().isEmpty() || (row.desktop && tab != 0)) return;
            if (row.desktop) {
                boolean expanded = folderExpansion.getOrDefault(row.folder, row.desktopDefaultExpanded);
                folderExpansion.put(row.folder, !expanded);
                Set<String> stored = new LinkedHashSet<>();
                folderExpansion.forEach((key, value) -> stored.add((value ? "+" : "-") + key));
                uiPreferences.edit().putStringSet("desktop-expansion", stored).apply();
            } else {
                if (!folded.add(row.folder)) folded.remove(row.folder);
                uiPreferences.edit().putStringSet("folded", new LinkedHashSet<>(folded)).apply();
            }
            renderHome();
        }
    }

    void openChat(JSONObject thread) {
        openChat(thread, threadName(thread));
    }

    void openChat(JSONObject thread, boolean fromArchive) {
        String id = Json.string(thread, "id");
        if (fromArchive && !id.isEmpty()) archive.put(id, thread);
        openChat(thread);
    }

    private void openChat(JSONObject thread, String name) {
        String id = Json.string(thread, "id");
        if (id.isEmpty()) return;
        if (homeList != null && chat == null) {
            firstRow = homeList.getFirstVisiblePosition();
            firstTop = homeList.getChildCount() == 0 ? 0 : homeList.getChildAt(0).getTop();
        }
        if (chat != null) {
            drafts.put(chat.threadId, chat.draft());
            chat.close();
        }
        dismissKeyboard();
        sidebarThreadSeed = null;
        root.removeAllViews();
        chat = new ChatScreen(this, thread, name, drafts.getOrDefault(id, ""));
        root.addView(chat.view, new LinearLayout.LayoutParams(-1, -1));
        chat.reload(false);
    }

    private void readSidebarThread() {
        if (sidebarThreadSeed == null || chat == null || !ready()) return;
        ChatScreen selected = chat;
        JSONObject seed = sidebarThreadSeed;
        int connection = connectGeneration;
        call("thread/read", Json.of("threadId", selected.threadId), (response, error) -> {
            if (error != null || chat != selected || connection != connectGeneration) return;
            JSONObject metadata = response == null ? null : response.optJSONObject("thread");
            if (!selected.threadId.equals(Json.string(metadata, "id"))) return;
            metadata.keys().forEachRemaining(key -> {
                try { seed.put(key, metadata.opt(key)); }
                catch (org.json.JSONException invalid) { throw new IllegalStateException(invalid); }
            });
            threads.putIfAbsent(selected.threadId, metadata);
            if (rememberThread(metadata)) persistSidebarSoon();
            String status = Json.string(metadata.optJSONObject("status"), "type");
            if (!status.isEmpty() && status(selected.threadId).isEmpty()) statuses.put(selected.threadId, status);
            sidebarThreadSeed = null;
            selected.statusChanged();
        });
    }
    void backToHome(boolean refresh) {
        dismissKeyboard();
        showHome();
        if (refresh) refreshHome();
    }

    private void createThread() {
        if (!ready()) {
            if (config == null) pairing();
            else toast("电脑上线后即可新建会话。");
            return;
        }
        var options = new ArrayList<>(projects.values());
        if (options.isEmpty()) {
            toast("电脑上没有可用项目。请先打开一个工作区。");
            return;
        }
        List<String> labels = new ArrayList<>();
        for (JSONObject project : options) labels.add(Json.first(Json.string(project, "name"), "未命名项目"));
        new AlertDialog.Builder(this).setTitle("选择电脑上的项目")
            .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                JSONObject args = Json.of("projectId", Json.string(options.get(which), "id"));
                call("thread/start", args, (response, error) -> {
                    if (error != null) { toast(error); return; }
                    newThread(response);
                });
            }).show();
    }

    void newThread(JSONObject response) {
        JSONObject nativeThread = response.optJSONObject("thread");
        if (nativeThread == null || Json.string(nativeThread, "id").isEmpty()) {
            toast("电脑未返回会话，请刷新会话列表。");
            return;
        }
        appendThread(nativeThread);
        openChat(nativeThread);
    }

    private void renderHome() {
        if (chat != null || homeAdapter == null) return;
        if (styledHomeTab != tab) {
            for (int i = 0; i < tabs.length; i++) {
                TextView filter = tabs[i];
                boolean active = i == tab;
                filter.setSelected(active);
                filter.setTextColor(active ? ACCENT : MUTED);
                filter.setBackground(ui.ripple(active ? PANEL : Color.TRANSPARENT, 14));
            }
            styledHomeTab = tab;
        }
        boolean desktop = tab != 3 && showDesktopSidebar();
        searchContents.setVisibility(ready() && supports("thread/search") ? View.VISIBLE : View.GONE);
        String note = "";
        if (desktop && desktopSidebar != null && (!sidebarVerified || !sidebarError.isEmpty())) {
            note = "暂未同步 · 显示上次读取的桌面目录";
        }
        else if (desktop && desktopSidebar != null) note = Timeline.truncate(desktopSidebar.warning(), 140);
        else if (tab != 3 && !desktop && ready()) note = "兼容目录 · 旧版电脑桥接";
        homeSubtitle.setText(note);
        homeSubtitle.setVisibility(note.isEmpty() ? View.GONE : View.VISIBLE);
        List<HomeRow> visible = buildRows();
        homeAdapter.rows = visible;
        homeAdapter.notifyDataSetChanged();
        empty.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
        if (visible.isEmpty()) {
            if (desktop && !sidebarError.isEmpty()) empty.setText(Timeline.truncate(sidebarError, 180));
            else if (!desktop && !homeError.isEmpty()) empty.setText(homeError);
            else if (desktop && desktopSidebar == null && ready()) empty.setText(
                loadingSidebar ? "正在读取桌面目录…" : "等待同步桌面目录。");
            else if (!desktop && loadingThreads) empty.setText("正在读取电脑上的会话…");
            else if (!query.trim().isEmpty()) empty.setText("没有匹配的项目或会话。");
            else if (config == null) empty.setText("点「连接电脑」开始配对");
            else if (!ready()) empty.setText("电脑上线后会自动同步。");
            else empty.setText(tab == 1 ? "当前没有运行中的会话。" :
                tab == 2 ? "当前没有需要处理的请求。" : "此处暂无会话。");
        }
    }

    private List<HomeRow> buildRows() {
        String term = query.trim().toLowerCase(Locale.ROOT);
        Map<String, Integer> waiting = new LinkedHashMap<>();
        for (JSONObject prompt : prompts.values()) {
            String thread = Json.string(prompt.optJSONObject("params"), "threadId");
            waiting.put(thread, waiting.getOrDefault(thread, 0) + 1);
        }
        if (tab != 3 && showDesktopSidebar()) return buildDesktopRows(term, waiting);
        ArrayList<HomeRow> rows = new ArrayList<>();
        Map<String, List<JSONObject>> children = new LinkedHashMap<>();
        Map<String, String> headings = new LinkedHashMap<>();
        if (tab == 0 || tab == 3) {
            for (JSONObject section : sections.values()) headings.put("section:" + Json.string(section, "id"), Json.string(section, "name"));
            for (JSONObject project : projects.values()) headings.put("project:" + Json.string(project, "id"), Json.string(project, "name"));
            headings.put("standalone", "未归入项目");
        }
        for (JSONObject thread : (tab == 3 ? archive : threads).values()) {
            String id = Json.string(thread, "id");
            String status = Json.first(status(id), Json.string(thread.optJSONObject("status"), "type"));
            int waits = waiting.getOrDefault(id, 0);
            if (tab == 1 && !isRunning(status)) continue;
            if (tab == 2 && waits == 0) continue;
            String folder = folderFor(thread, headings);
            String folderName = headings.getOrDefault(folder, "");
            if (!term.isEmpty() && !matches(term, threadName(thread), folderName, projectName(thread), Json.string(thread, "cwd"))) continue;
            if (tab == 1 || tab == 2) rows.add(legacyThreadRow(thread, waits, status, 0));
            else children.computeIfAbsent(folder, key -> new ArrayList<>()).add(thread);
        }
        if (tab == 2 && rows.isEmpty()) {
            for (JSONObject request : prompts.values()) {
                JSONObject params = request.optJSONObject("params");
                String id = Json.string(params, "threadId");
                if (!id.isEmpty() && !threads.containsKey(id)) {
                    JSONObject placeholder = Json.of("id", id, "name", "等待处理的会话");
                    if (term.isEmpty()) rows.add(legacyThreadRow(placeholder, 1, "", 0));
                }
            }
        }
        for (String key : children.keySet()) {
            if (!headings.containsKey(key)) headings.put(key, key.startsWith("cwd:") ? key.substring(4) : "目录");
        }
        if (tab == 0 || tab == 3) {
            for (var heading : headings.entrySet()) {
                String key = heading.getKey();
                String label = Json.first(heading.getValue(), "未命名目录");
                List<JSONObject> list = children.getOrDefault(key, Collections.emptyList());
                if (list.isEmpty() && (!key.startsWith("project:") || tab == 3 || !matches(term, label))) continue;
                boolean hide = folded.contains(key) && term.isEmpty();
                rows.add(new HomeRow("legacy-folder:" + key, key, label, list.size() + " 条会话", null,
                    0, "", 0, false, !hide, true));
                if (!hide) for (JSONObject thread : list) {
                    String id = Json.string(thread, "id");
                    rows.add(legacyThreadRow(thread, waiting.getOrDefault(id, 0), status(id), 1));
                }
            }
        }
        return rows;
    }

    private List<HomeRow> buildDesktopRows(String term, Map<String, Integer> waiting) {
        if (desktopSidebar == null) return Collections.emptyList();
        List<DesktopSidebar.Row> visible = desktopSidebar.rows(term, folderExpansion, tab == 0,
            thread -> switch (tab) {
                case 1 -> isRunning(desktopThreadStatus(thread.threadId()));
                case 2 -> waiting.getOrDefault(thread.threadId(), 0) > 0;
                default -> true;
            },
            thread -> {
                JSONObject metadata = threads.get(thread.threadId());
                if (metadata != null) return matches(term, Json.string(metadata, "cwd"), projectName(metadata));
                CachedThread cached = cachedThreads.get(thread.threadId());
                return cached != null && matches(term, cached.cwd());
            });
        List<HomeRow> rows = new ArrayList<>(visible.size());
        for (DesktopSidebar.Row row : visible) {
            String label = row.node().label().replace('\n', ' ');
            if (row.node() instanceof DesktopSidebar.Folder folder) {
                rows.add(new HomeRow(row.location(), folder.key(), label, "", null, 0, "", row.depth(),
                    true, row.expanded(), folder.expanded()));
            } else if (row.node() instanceof DesktopSidebar.Thread leaf) {
                String id = leaf.threadId();
                JSONObject thread = threads.get(id);
                if (thread == null) {
                    CachedThread cached = cachedThreads.get(id);
                    thread = Json.of("id", id, "name", cached == null ? label : Json.first(cached.name(), label),
                        "cwd", cached == null ? "" : cached.cwd(),
                        "projectId", Json.first(leaf.projectId(), cached == null ? "" : cached.projectId()));
                }
                rows.add(new HomeRow(row.location(), null, label, "", thread, waiting.getOrDefault(id, 0),
                    desktopThreadStatus(id), row.depth(), true, false, false));
            }
        }
        return rows;
    }

    private boolean showDesktopSidebar() {
        return supports(DesktopSidebar.GET) || (desktopSidebar != null && !ready());
    }

    private String desktopThreadStatus(String threadId) {
        if (!ready()) return "";
        String eventStatus = status(threadId);
        if (!eventStatus.isEmpty()) return eventStatus;
        JSONObject metadata = threads.get(threadId);
        return metadata == null ? "" : Json.string(metadata.optJSONObject("status"), "type");
    }

    private static boolean isRunning(String status) {
        return status.equals("active") || status.equals("inProgress") || status.equals("in_progress")
            || status.equals("running");
    }

    private String folderFor(JSONObject thread, Map<String, String> headings) {
        JSONObject section = thread.optJSONObject("section");
        String sectionId = Json.string(section, "id");
        if (!sectionId.isEmpty()) {
            String key = "section:" + sectionId;
            headings.putIfAbsent(key, Json.first(Json.string(section, "name"), "会话分组"));
            return key;
        }
        String project = Json.string(thread, "projectId");
        if (!project.isEmpty()) return "project:" + project;
        if (!projects.isEmpty()) return "standalone";
        String cwd = Json.string(thread, "cwd").replace("\\", "/");
        int bottom = cwd.lastIndexOf('/');
        return cwd.isEmpty() ? "standalone" : "cwd:" + cwd.substring(bottom + 1);
    }

    private static boolean matches(String term, String... values) {
        for (String value : values) if (value.toLowerCase(Locale.ROOT).contains(term)) return true;
        return false;
    }

    private HomeRow legacyThreadRow(JSONObject thread, int pending, String status, int depth) {
        return new HomeRow("legacy-thread:" + Json.string(thread, "id"), null,
            Timeline.truncate(threadName(thread).replace('\n', ' '), 94),
            projectName(thread), thread, pending, status, depth, false, false, false);
    }

    private record HomeRow(String location, String folder, String title, String subtitle, JSONObject thread,
                           int pending, String status, int depth, boolean desktop, boolean expanded,
                           boolean desktopDefaultExpanded) {}

    private record RowViews(LinearLayout body, HomeIcon icon, TextView title, TextView details,
                            TextView state, HomeIcon disclosure) {}

    private final class HomeAdapter extends BaseAdapter {
        List<HomeRow> rows = Collections.emptyList();

        @Override public int getCount() { return rows.size(); }
        @Override public HomeRow getItem(int index) { return rows.get(index); }
        @Override public long getItemId(int index) {
            long hash = 0xcbf29ce484222325L;
            String location = getItem(index).location;
            for (int i = 0; i < location.length(); i++) hash = (hash ^ location.charAt(i)) * 0x100000001b3L;
            return hash;
        }
        @Override public boolean hasStableIds() { return true; }

        @Override public View getView(int index, View reuse, ViewGroup parent) {
            HomeRow row = getItem(index);
            View layout;
            RowViews views;
            if (reuse == null) {
                LinearLayout body = ui.horizontal();
                body.setMinimumHeight(ui.dp(48));
                HomeIcon icon = new HomeIcon(MainActivity.this, ui.dp(18));
                body.addView(icon, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
                ui.hgap(body, 9);
                LinearLayout text = ui.vertical();
                TextView title = ui.bold("", 15, TEXT);
                title.setMaxLines(1);
                title.setEllipsize(TextUtils.TruncateAt.END);
                TextView details = ui.text("", 12, MUTED);
                details.setPadding(0, ui.dp(4), 0, 0);
                details.setMaxLines(1);
                details.setEllipsize(TextUtils.TruncateAt.END);
                text.addView(title, ui.whole());
                text.addView(details, ui.whole());
                body.addView(text, ui.weight());
                TextView state = ui.bold("", 11, ACCENT);
                ui.inset(state, 9, 0, 0, 0);
                state.setSingleLine(true);
                state.setEllipsize(TextUtils.TruncateAt.END);
                body.addView(state, ui.stand());
                HomeIcon arrow = new HomeIcon(MainActivity.this, ui.dp(14));
                body.addView(arrow, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
                views = new RowViews(body, icon, title, details, state, arrow);
                body.setTag(views);
                layout = body;
            } else {
                layout = reuse;
                views = (RowViews) layout.getTag();
            }
            boolean folder = row.folder != null;
            boolean group = folder && row.desktop && row.depth == 0;
            boolean pins = group && "pinned".equals(row.folder);
            int indent = Math.min(row.depth, 7) * 12;
            views.body.setPaddingRelative(ui.dp(8 + indent), ui.dp(group && index > 0 ? 20 : 8), ui.dp(8), ui.dp(8));
            HomeIcon.Kind kind = pins ? HomeIcon.Kind.PIN : group ? HomeIcon.Kind.STACK :
                folder ? HomeIcon.Kind.FOLDER : HomeIcon.Kind.CHAT;
            views.icon.show(kind, pins ? ACCENT : folder ? MUTED : DIM);
            views.disclosure.show(row.expanded ? HomeIcon.Kind.DOWN : HomeIcon.Kind.RIGHT, DIM);
            views.disclosure.setVisibility(folder ? View.VISIBLE : View.GONE);
            views.title.setText(row.title);
            views.title.setTextSize(group ? 13 : 15);
            views.title.setTextColor(group ? MUTED : TEXT);
            views.title.setTypeface(folder ? ROW_HEADING : ROW_BODY);
            String accessibility = folder ? row.title + (row.expanded ? "，已展开" : "，已折叠") : row.title;
            views.title.setContentDescription(accessibility);
            views.details.setText(row.subtitle);
            views.details.setVisibility(row.subtitle.isEmpty() ? View.GONE : View.VISIBLE);
            String state = row.pending > 0 ? row.pending + " 项待处理" : isRunning(row.status) ? "运行中" : "";
            views.state.setText(state);
            views.state.setTextColor(row.pending > 0 ? ALERT : ACCENT);
            views.state.setVisibility(state.isEmpty() ? View.GONE : View.VISIBLE);
            if (Build.VERSION.SDK_INT >= 28) layout.setAccessibilityHeading(folder);
            return layout;
        }
    }

    interface Changed { void changed(String text); }

    static void watch(EditText input, Changed listener) {
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                listener.changed(text.toString());
            }
            @Override public void afterTextChanged(Editable value) {}
        });
    }

    void toast(String message) {
        Toast.makeText(this, Timeline.truncate(message, 220), Toast.LENGTH_SHORT).show();
    }

    void dismissKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) {
            InputMethodManager manager = getSystemService(InputMethodManager.class);
            if (manager != null) manager.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            focus.clearFocus();
        }
    }
}
