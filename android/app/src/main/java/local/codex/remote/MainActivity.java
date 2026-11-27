package local.codex.remote;

import static local.codex.remote.Ui.*;

import android.app.AlertDialog;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.Network;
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
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.EdgeToEdge;

import com.google.zxing.client.android.Intents;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import local.codex.remote.data.remote.RemoteRepository;

public final class MainActivity extends ComponentActivity implements RemoteLink.Listener {
    static final int PICK_IMAGE = 3;
    static final int PICK_FILE = 4;
    private static final int SCAN_PAIRING = 5;
    private static final int TAKE_PHOTO = 6;
    private static final int IMPORT_PAIRING = 7;
    private static final int MAX_THREADS = 800;
    private static final int MAX_EVENTS_DURING_SYNC = 500;
    private static final int MAX_PAGES = 16;
    private static final int RECENT_ROW_LIMIT = 80;
    private static final String SIDEBAR_CACHE = "sidebar-v1";
    private static final String CREATE_PROJECT = "remote/project/create";
    private static final String CREATE_PROJECT_RESULT = "remote/project/create/result";
    private static final Typeface ROW_BODY = Typeface.create("sans-serif", Typeface.NORMAL);
    private static final Typeface ROW_HEADING = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    Ui ui;
    final Handler main = new Handler(Looper.getMainLooper());
    RemoteLink link;
    private RemoteRepository repository;
    private DesktopSidebar publishedSidebar;
    private JSONObject publishedSidebarJson;
    private ConnectivityManager connectivity;
    private Network defaultNetwork;
    private final ConnectivityManager.NetworkCallback networkCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            if (destroyed) return;
            boolean changed = !network.equals(defaultNetwork);
            defaultNetwork = network;
            if (changed || link.state() == RemoteLink.State.RETRYING) link.onNetworkAvailable();
        }

        @Override public void onLost(Network network) {
            if (network.equals(defaultNetwork)) defaultNetwork = null;
        }
    };
    private ConnectionConfig config;
    private EncryptedCache encryptedCache;
    private FrameLayout window;
    private LinearLayout root;
    private LinearLayout screen;
    private TextView health;
    private TextView homeTitle;
    private LinearLayout emptyPanel;
    private TextView emptyTitle;
    private TextView emptyDetail;
    private TextView emptyAction;
    private TextView homeSubtitle;
    private TextView searchContents;
    private HomeIcon clearSearch;
    private ListView homeList;
    private HomeAdapter homeAdapter;
    private FrameLayout navigationOverlay;
    private ProjectNavigation navigation;
    private View previousFocus;
    private int previousFocusability;
    private String navigationQuery = "";
    private final Map<String, JSONObject> projects = new LinkedHashMap<>();
    private final Map<String, JSONObject> threads = new LinkedHashMap<>();
    private final Map<String, CachedThread> cachedThreads = new LinkedHashMap<>();
    private final Map<String, JSONObject> archive = new LinkedHashMap<>();
    private final Map<String, JSONObject> sections = new LinkedHashMap<>();
    private final Map<String, String> statuses = new LinkedHashMap<>();
    private final Map<String, JSONObject> prompts = new LinkedHashMap<>();
    private final Map<String, JSONObject> earlyProjectResults = new LinkedHashMap<>();
    private final Set<String> methods = new LinkedHashSet<>();
    private final Set<String> documentExtensions = new LinkedHashSet<>();
    private final Set<String> folded = new LinkedHashSet<>();
    private final Map<String, Boolean> folderExpansion = new LinkedHashMap<>();
    private final DraftStore drafts = new DraftStore();
    private final Set<String> openedThreads = new LinkedHashSet<>();
    private final List<JSONObject> duringSync = new ArrayList<>();
    private SharedPreferences uiPreferences;
    private String healthText = "";
    private String homeError = "";
    private String archiveError = "";
    private String sidebarError = "";
    private String query = "";
    private String epoch = "";
    private String selectedProject = "";
    private String lastProject = "";
    private String startingProject = "";
    private String pendingProjectRequest = "";
    private boolean requestingProject;
    private LinearLayout projectRequestScreen;
    private HomeView homeView = HomeView.RECENT;
    private long lastSequence;
    private int listGeneration;
    private int archiveGeneration;
    private int catalogGeneration;
    private int connectGeneration;
    private int sidebarGeneration;
    private int firstRow;
    private int firstTop;
    private int documentLimit;
    private int documentUploadLimit;
    private int documentUploadBudget;
    private int documentUploadChunk;
    private int attachmentCount = 1;
    private int attachmentBudget = 389_120;
    private CameraCapture camera;
    private String photoThread = "";
    private boolean ready;
    private boolean syncing;
    private boolean syncOverflow;
    private boolean loadingThreads;
    private boolean loadingArchive;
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

    private enum HomeView { RECENT, PROJECT, DESKTOP, ARCHIVE }

    @Override public void onCreate(Bundle restored) {
        super.onCreate(restored);
        EdgeToEdge.enable(this);
        ui = new Ui(this);
        camera = new CameraCapture(this);
        uiPreferences = getSharedPreferences("view-state", MODE_PRIVATE);
        folded.addAll(uiPreferences.getStringSet("folded", Collections.emptySet()));
        for (String saved : uiPreferences.getStringSet("desktop-expansion", Collections.emptySet())) {
            if (saved.length() > 1 && (saved.charAt(0) == '+' || saved.charAt(0) == '-')) {
                folderExpansion.put(saved.substring(1), saved.charAt(0) == '+');
            }
        }
        window = new FrameLayout(this);
        window.setBackgroundColor(BG);
        root = ui.vertical();
        root.setBackgroundColor(BG);
        window.addView(root, new FrameLayout.LayoutParams(-1, -1));
        window.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                var keyboard = insets.getInsets(WindowInsets.Type.ime());
                window.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, keyboard.bottom));
            } else {
                window.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(window);
        repository = RemoteRepository.get(this);
        link = repository.getLink();
        config = repository.loadSavedPairing();
        if (restored != null && config != null) {
            int destination = restored.getInt("home-view");
            if (destination >= 0 && destination < HomeView.values().length) homeView = HomeView.values()[destination];
            selectedProject = restored.getString("selected-project", "");
            query = restored.getString("catalog-query", "");
            if (restored.getInt("catalog-tab") == 3) {
                homeView = HomeView.ARCHIVE;
                selectedProject = "";
            }
            pendingProjectRequest = restored.getString("pending-project-request", "");
            requestingProject = !pendingProjectRequest.isEmpty();
            if (requestingProject) main.postDelayed(projectTimeout, 150_000);
        }
        showHome();
        loadSidebarCache();
        repository.connect(config);
        repository.attachLegacyObserver(this);
        connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity != null) {
            defaultNetwork = connectivity.getActiveNetwork();
            connectivity.registerDefaultNetworkCallback(networkCallback, main);
        }
    }

    @Override protected void onDestroy() {
        destroyed = true;
        connectGeneration++;
        if (connectivity != null) connectivity.unregisterNetworkCallback(networkCallback);
        drafts.flush();
        saveSidebarCache();
        if (chat != null) chat.close();
        repository.detachLegacyObserver(this);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        link.onForegroundResume();
    }

    @Override protected void onStop() {
        drafts.flush();
        saveSidebarCache();
        if (chat != null) chat.flushCache();
        super.onStop();
    }

    @Override public void onBackPressed() {
        if (navigation != null) closeNavigation();
        else if (chat != null) {
            if (!chat.backToConversation()) showHome();
        }
        else if (homeView != HomeView.RECENT || !query.isEmpty()) navigate(HomeView.RECENT, "");
        else super.onBackPressed();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("home-view", homeView.ordinal());
        state.putString("selected-project", selectedProject);
        state.putString("catalog-query", query);
        state.putString("pending-project-request", pendingProjectRequest);
        super.onSaveInstanceState(state);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == IMPORT_PAIRING) {
            if (result == RESULT_OK && data != null && data.getData() != null) importPairing(data.getData());
            return;
        }
        if (request == TAKE_PHOTO) {
            Uri captured = camera.resolve(result == RESULT_OK);
            if (captured != null && chat != null && chat.threadId.equals(photoThread)) {
                chat.attach(Collections.singletonList(captured), true, () -> camera.cleanup(captured));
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
            repository.publishSynchronization(epoch, lastSequence, false);
            syncing = false;
            duringSync.clear();
            loadingThreads = false;
            loadingArchive = false;
            archivedLoaded = false;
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
        repository.publishSynchronization(epoch, lastSequence, false);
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
        repository.publishSynchronization(epoch, lastSequence, false);
        repository.publishCapabilities(result);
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
        documentUploadLimit = documentUploadBudget = documentUploadChunk = 0;
        attachmentCount = 1;
        attachmentBudget = 389_120;
        JSONObject documents = features == null ? null : features.optJSONObject("documentAttachments");
        if (documents == null) return;
        documentLimit = Math.max(0, Math.min(389_120, documents.optInt("maxBytes")));
        int uploadBudget = Math.max(0, Math.min(64 * 1024 * 1024, documents.optInt("uploadMaxTotalBytes")));
        int uploadLimit = Math.max(0, Math.min(Math.min(uploadBudget, 32 * 1024 * 1024), documents.optInt("uploadMaxBytes")));
        int uploadChunk = Math.max(0, Math.min(Math.min(uploadLimit, 256 * 1024), documents.optInt("uploadChunkBytes")));
        if (uploadChunk > 0) {
            documentUploadLimit = uploadLimit;
            documentUploadBudget = uploadBudget;
            documentUploadChunk = uploadChunk;
        }
        if (documents.optBoolean("multiple")) {
            attachmentCount = Math.max(1, Math.min(6, documents.optInt("maxCount", 1)));
            attachmentBudget = Math.max(1, Math.min(409_600, documents.optInt("maxCombinedBytes", 389_120)));
        }
        JSONArray extensions = documents.optJSONArray("extensions");
        if (extensions == null) return;
        for (int i = 0; i < extensions.length(); i++) {
            String suffix = extensions.optString(i).toLowerCase(Locale.ROOT);
            if (suffix.equals("env.example") || suffix.matches("[a-z0-9]{1,8}")) documentExtensions.add(suffix);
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
            repository.publishSynchronization(epoch, lastSequence, true);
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
        repository.publishEvent(frame);
        String method = Json.string(frame, "method");
        if (method.equals(DesktopSidebar.CHANGED)) {
            requestSidebarRefresh();
            return;
        }
        JSONObject params = frame.optJSONObject("params");
        if (params == null) return;
        if (method.equals(CREATE_PROJECT_RESULT)) {
            projectCreated(params);
            return;
        }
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
            JSONObject metadata = params.optJSONObject("thread");
            archiveChanged(Json.first(thread, Json.string(metadata, "id")), metadata, method.equals("thread/archived"));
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

    void archiveChanged(JSONObject thread, boolean archived) {
        archiveChanged(Json.string(thread, "id"), thread, archived);
    }

    private void archiveChanged(String id, JSONObject metadata, boolean archived) {
        if (id.isEmpty()) return;
        archivedLoaded = false;
        loadingArchive = false;
        archiveError = "";
        archiveGeneration++;
        if (archived) {
            JSONObject known = threads.remove(id);
            if (known == null) known = metadata;
            if (known == null && desktopSidebar != null) {
                DesktopSidebar.Thread leaf = desktopSidebar.thread(id);
                if (leaf != null) known = Json.of("id", id, "name", leaf.label(), "projectId", leaf.projectId());
            }
            archive.putIfAbsent(id, known == null ? Json.of("id", id) : known);
            openedThreads.remove(id);
        } else {
            JSONObject restored = archive.remove(id);
            if (metadata != null) restored = metadata;
            if (restored != null && id.equals(Json.string(restored, "id"))) appendThread(restored);
        }
        if (homeView == HomeView.ARCHIVE || !sidebarHasThreadMetadata) scheduleHomeRefresh();
        else requestSidebarRefresh();
        queueHome();
    }
    boolean isPinned(String thread) { return desktopSidebar != null && desktopSidebar.isPinned(thread); }
    int documentLimit() { return documentExtensions.isEmpty() ? 0 : documentLimit; }
    int documentUploadLimit() { return documentExtensions.isEmpty() ? 0 : documentUploadLimit; }
    int documentUploadBudget() { return documentExtensions.isEmpty() ? 0 : documentUploadBudget; }
    int documentUploadChunk() { return documentExtensions.isEmpty() ? 0 : documentUploadChunk; }
    int attachmentCount() { return attachmentCount; }
    int attachmentBudget() { return attachmentBudget; }
    Set<String> documentExtensions() { return new LinkedHashSet<>(documentExtensions); }
    void rememberDraft(String id, String text) { drafts.remember(id, text); }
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
        if (destroyed || renderQueued) return;
        renderQueued = true;
        main.postDelayed(() -> {
            renderQueued = false;
            if (publishedSidebar != desktopSidebar) {
                publishedSidebar = desktopSidebar;
                publishedSidebarJson = desktopSidebar == null ? null : desktopSidebar.snapshot();
            }
            repository.publishCatalog(publishedSidebarJson, projects.values(), threads.values(), archive.values(),
                sidebarVerified, loadingSidebar || loadingThreads || loadingArchive, Json.first(sidebarError, homeError));
            repository.publishPending(prompts.values());
            if ((chat != null || homeAdapter == null) && navigation == null) return;
            renderHome();
            updateNavigation();
        }, 90);
    }

    private void showHome() {
        if (chat != null) {
            chat.close();
            chat = null;
            sidebarThreadSeed = null;
        }
        closeNavigation();
        root.removeAllViews();
        screen = ui.vertical();
        screen.setFocusableInTouchMode(true);
        root.addView(screen, new LinearLayout.LayoutParams(-1, -1));
        LinearLayout header = ui.horizontal();
        ui.inset(header, 9, 7, 12, 9);
        header.addView(ProjectNavigation.iconButton(this, HomeIcon.Kind.MENU, "打开导航", false, this::openNavigation));
        ui.hgap(header, 6);
        LinearLayout heading = ui.vertical();
        homeTitle = ui.bold("最近会话", 23, TEXT);
        homeTitle.setMaxLines(1);
        homeTitle.setEllipsize(TextUtils.TruncateAt.END);
        if (Build.VERSION.SDK_INT >= 28) homeTitle.setAccessibilityHeading(true);
        heading.addView(homeTitle, ui.whole());
        health = ui.bold("", 12, MUTED);
        ui.inset(health, 0, 4, 0, 0);
        health.setSingleLine(true);
        health.setEllipsize(TextUtils.TruncateAt.END);
        health.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        heading.addView(health, ui.whole());
        header.addView(heading, ui.weight());
        if (homeView == HomeView.PROJECT) {
            header.addView(ProjectNavigation.iconButton(this, HomeIcon.Kind.MORE, "管理项目", false, this::projectActions));
        } else {
            header.addView(ProjectNavigation.iconButton(this, HomeIcon.Kind.COMPUTER, "管理电脑连接", false, this::pairing));
        }
        if (homeView != HomeView.ARCHIVE) {
            ui.hgap(header, 4);
            header.addView(ProjectNavigation.iconButton(this, HomeIcon.Kind.COMPOSE, "新建会话", true, this::createThread));
        }
        screen.addView(header, ui.whole());

        LinearLayout searchLine = ui.horizontal();
        searchLine.setBackground(ui.shape(PANEL, 15, LINE));
        LinearLayout.LayoutParams searchLayout = ui.whole();
        searchLayout.setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(5));
        HomeIcon magnifier = new HomeIcon(this, ui.dp(17));
        magnifier.show(HomeIcon.Kind.SEARCH, MUTED);
        searchLine.addView(magnifier, new LinearLayout.LayoutParams(ui.dp(38), ui.dp(48)));
        String searchHint = switch (homeView) {
            case PROJECT -> "搜索本项目的会话";
            case ARCHIVE -> "搜索已归档会话";
            default -> "搜索项目或会话";
        };
        EditText search = ui.input(searchHint, 1);
        search.setContentDescription(searchHint);
        search.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        search.setBackground(null);
        ui.inset(search, 0, 8, 8, 8);
        search.setOnFocusChangeListener((view, focused) ->
            searchLine.setBackground(ui.shape(PANEL, 15, focused ? ACCENT : LINE)));
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((editor, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            dismissKeyboard();
            return true;
        });
        search.setText(query);
        watch(search, value -> {
            query = value;
            if (homeList != null) homeList.setSelection(0);
            queueHome();
        });
        searchLine.addView(search, ui.weight());
        clearSearch = ProjectNavigation.iconButton(this, HomeIcon.Kind.CLOSE, "清空搜索", false,
            () -> search.setText(""));
        searchLine.addView(clearSearch);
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
        HomeAdapter adapter = new HomeAdapter();
        homeAdapter = adapter;
        homeList.setAdapter(adapter);
        homeList.setOnItemClickListener((parent, view, position, id) -> {
            if (parent == homeList && position >= 0 && position < adapter.getCount() && adapter.getItemId(position) == id) {
                select(adapter.getItem(position));
            }
        });
        results.addView(homeList, new FrameLayout.LayoutParams(-1, -1));
        emptyPanel = ui.vertical();
        emptyPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        ui.inset(emptyPanel, 30, 16, 30, 16);
        emptyTitle = ui.bold("", 20, TEXT);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyPanel.addView(emptyTitle, ui.whole());
        ui.gap(emptyPanel, 9);
        emptyDetail = ui.text("", 14, MUTED);
        emptyDetail.setGravity(Gravity.CENTER);
        emptyPanel.addView(emptyDetail, ui.whole());
        ui.gap(emptyPanel, 15);
        emptyAction = ui.button("连接电脑", true, this::pairing);
        emptyPanel.addView(emptyAction, ui.stand());
        results.addView(emptyPanel, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        screen.addView(results, ui.fill());
        screen.requestFocus();
        updateHealth();
        renderHome();
        homeList.setSelectionFromTop(firstRow, firstTop);
    }

    private void updateHealth() {
        if (health != null) {
            health.setText(connectionLabel());
            health.setTextColor(ready() ? ACCENT : MUTED);
        }
        if (chat != null) chat.statusChanged();
        updateNavigation();
    }

    private String connectionLabel() {
        return config == null ? "尚未连接电脑" : Json.first(healthText, "正在连接…");
    }

    private void refreshConnection() {
        if (config == null) {
            pairing();
        } else if (ready()) {
            catalogsLoaded = false;
            refreshHome();
            refreshPending();
        } else if (link.state() != RemoteLink.State.ONLINE) {
            link.forceReconnect();
        }
    }

    void openNavigation() {
        if (navigation != null || window == null) return;
        previousFocus = getCurrentFocus();
        dismissKeyboard();
        navigationQuery = "";
        navigationOverlay = new FrameLayout(this);
        View scrim = new View(this);
        scrim.setBackgroundColor(0x75171822);
        scrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        scrim.setOnClickListener(click -> closeNavigation());
        navigationOverlay.addView(scrim, new FrameLayout.LayoutParams(-1, -1));
        navigation = new ProjectNavigation(this, this::closeNavigation, () -> {
            closeNavigation();
            if (chat == null) createThread();
            else startChatFromProject(chat.projectId());
        }, () -> {
            closeNavigation();
            pairing();
        }, this::refreshConnection, term -> {
            navigationQuery = term.trim().toLowerCase(Locale.ROOT);
            updateNavigation();
        });
        int available = window.getWidth() - window.getPaddingStart() - window.getPaddingEnd();
        int width = Math.min(ui.dp(348), Math.max(ui.dp(220), available - ui.dp(36)));
        navigationOverlay.addView(navigation.view, new FrameLayout.LayoutParams(width, -1, Gravity.START));
        previousFocusability = root.getDescendantFocusability();
        root.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        window.addView(navigationOverlay, new FrameLayout.LayoutParams(-1, -1));
        navigation.view.requestFocus();
        updateNavigation();
    }

    private void closeNavigation() {
        if (navigation == null) return;
        dismissKeyboard();
        window.removeView(navigationOverlay);
        navigationOverlay = null;
        navigation = null;
        root.setDescendantFocusability(previousFocusability);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        if (previousFocus != null && previousFocus.isAttachedToWindow() && !(previousFocus instanceof EditText)) {
            previousFocus.requestFocus();
        }
        previousFocus = null;
    }

    private void navigate(HomeView destination, String project) {
        closeNavigation();
        if (homeView != destination || !selectedProject.equals(project) || !query.isEmpty()) {
            firstRow = firstTop = 0;
            query = "";
        }
        homeView = destination;
        selectedProject = project;
        if (!project.isEmpty()) lastProject = project;
        dismissKeyboard();
        if (destination == HomeView.ARCHIVE && !archivedLoaded && !loadingArchive) refreshArchive();
        showHome();
    }

    private void updateNavigation() {
        if (navigation == null) return;
        List<ProjectNavigation.Entry> rows = new ArrayList<>();
        boolean search = !navigationQuery.isEmpty();
        if (!search) {
            rows.add(new ProjectNavigation.Entry("recent", "最近会话", "", HomeIcon.Kind.CLOCK,
                chat == null && homeView == HomeView.RECENT, () -> navigate(HomeView.RECENT, "")));
            rows.add(new ProjectNavigation.Entry("directory", "桌面目录", "", HomeIcon.Kind.STACK,
                chat == null && homeView == HomeView.DESKTOP, () -> navigate(HomeView.DESKTOP, "")));
            if (config != null) {
                rows.add(new ProjectNavigation.Entry("archive", "已归档会话", "", HomeIcon.Kind.ARCHIVE,
                    chat == null && homeView == HomeView.ARCHIVE, () -> navigate(HomeView.ARCHIVE, "")));
            }
            rows.add(ProjectNavigation.Entry.heading("projects", "电脑项目"));
            if (canCreateProject()) {
                rows.add(new ProjectNavigation.Entry("new-project", "新增项目", "", HomeIcon.Kind.PLUS, false, () -> {
                    closeNavigation();
                    createProject();
                }));
            }
        }
        List<JSONObject> catalog = projectChoices();
        int matching = 0;
        for (JSONObject project : catalog) {
            String id = Json.string(project, "id");
            String label = Json.first(Json.string(project, "name"), "未命名项目");
            if (!matches(navigationQuery, label, ProjectNavigation.firstRoot(project))) continue;
            rows.add(new ProjectNavigation.Entry("project:" + id, label, "", HomeIcon.Kind.FOLDER,
                id.equals(chat == null ? selectedProject : chat.projectId()),
                () -> navigate(HomeView.PROJECT, id)));
            matching++;
        }
        if (!search && matching == 0 && !canCreateProject()) {
            rows.add(ProjectNavigation.Entry.heading("no-projects", ready() ? "暂无可用的电脑项目" : "连接电脑后显示项目"));
        }
        List<HomeRow> recent = flatRows(navigationQuery, "", search ? 45 : 6, false, pendingCounts());
        if (!recent.isEmpty()) {
            rows.add(ProjectNavigation.Entry.heading("recent-shortcuts", search ? "匹配的会话" : "继续会话"));
            for (HomeRow row : recent) {
                String id = Json.string(row.thread, "id");
                String detail = Json.first(conversationState(row), row.subtitle);
                rows.add(new ProjectNavigation.Entry("continue:" + id, row.title, detail, HomeIcon.Kind.CHAT,
                    chat != null && chat.threadId.equals(id), () -> { closeNavigation(); select(row); }));
            }
        }
        if (rows.isEmpty()) rows.add(ProjectNavigation.Entry.heading("no-matches", "没有匹配的项目或会话"));
        String action = (chat == null ? homeView == HomeView.PROJECT : !chat.projectId().isEmpty())
            ? "在项目中新建会话" : "新建会话";
        String connection = config == null ? "连接电脑" : requestingProject ? "等待电脑选择文件夹" : connectionLabel();
        navigation.update(rows, connection, ready(), action);
    }

    private void pairing() {
        LinearLayout fields = ui.vertical();
        fields.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        ui.inset(fields, 22, 10, 22, 12);
        TextView intro = ui.text("扫描电脑上的配对码，或手动填写连接资料。", 14, MUTED);
        fields.addView(intro, ui.whole());
        ui.gap(fields, 12);
        TextView scan = ui.button("扫码连接", true, () -> {});
        fields.addView(scan, ui.whole());
        ui.gap(fields, 12);
        EditText address = ui.input("中转地址（HTTPS / WSS / 局域网 WS）", 1);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        TextView mode = ui.text("", 12, ACCENT);
        ConnectionConfig[] importedConfig = {config};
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
            child.setImeOptions(child.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            fields.addView(child, ui.whole());
            if (child == address) fields.addView(mode, ui.whole());
            ui.gap(fields, 8);
        }
        Runnable updateMode = () -> {
            String value = address.getText().toString().trim();
            try {
                RelayEndpoint endpoint = RelayEndpoint.parse(value, BuildConfig.DEBUG, usesImportedLanMode(value, importedConfig[0]));
                mode.setText(switch (endpoint.mode()) {
                    case LAN -> "局域网 · 端到端加密";
                    case TLS -> "TLS · 端到端加密";
                    case DEBUG_PREVIEW -> "设备调试预览";
                });
            } catch (IllegalArgumentException invalid) {
                mode.setText("公网使用 WSS，局域网支持私网 WS。");
            }
        };
        watch(address, ignored -> updateMode.run());
        updateMode.run();
        LinearLayout importActions = ui.horizontal();
        importActions.addView(ui.button("粘贴配对信息", false, () -> {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            try {
                var clip = clipboard == null ? null : clipboard.getPrimaryClip();
                if (clip == null || clip.getItemCount() == 0) throw new IllegalArgumentException("剪贴板没有配对信息。");
                ConnectionConfig imported = ConnectionConfig.fromPairingText(clip.getItemAt(0).coerceToText(this));
                importedConfig[0] = imported;
                address.setText(imported.endpoint);
                token.setText(imported.token);
                secret.setText(imported.encodedKey());
            } catch (IllegalArgumentException invalid) { toast(invalid.getMessage()); }
        }), ui.weight());
        ui.hgap(importActions, 8);
        TextView importFile = ui.button("从文件导入", false, () -> {});
        importActions.addView(importFile, ui.weight());
        fields.addView(importActions, ui.whole());
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(fields);
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle("连接电脑").setView(scroll)
            .setNegativeButton("取消", null).setPositiveButton("保存并连接", null);
        if (config != null) builder.setNeutralButton("解除本机配对", (dialog, which) -> clearPairing());
        AlertDialog dialog = builder.create();
        dialog.show();
        importFile.setOnClickListener(button -> {
            try {
                Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json");
                startActivityForResult(picker, IMPORT_PAIRING);
                dialog.dismiss();
            } catch (RuntimeException unavailable) {
                toast("暂时无法打开文件选择器，可扫描配对码。");
            }
        });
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
                String value = address.getText().toString().trim();
                ConnectionConfig newConfig = new ConnectionConfig(value, token.getText().toString(), secret.getText().toString(),
                    usesImportedLanMode(value, importedConfig[0]));
                applyPairing(newConfig);
                dialog.dismiss();
            } catch (IllegalArgumentException invalid) {
                toast(invalid.getMessage());
            } catch (Exception error) {
                toast("配对信息无法写入本机安全存储。");
            }
        });
    }

    private static boolean usesImportedLanMode(String address, ConnectionConfig imported) {
        return imported != null && imported.isLanEndpoint() && imported.endpoint.equals(address);
    }

    private void importPairing(Uri uri) {
        ConnectionConfig previous = config;
        Thread reader = new Thread(() -> {
            try (var input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IllegalArgumentException();
                byte[] content = new byte[4097];
                int size = 0;
                while (size < content.length) {
                    int count = input.read(content, size, content.length - size);
                    if (count <= 0) break;
                    size += count;
                }
                if (size >= content.length) throw new IllegalArgumentException();
                String text = new String(content, 0, size, StandardCharsets.UTF_8);
                if (text.startsWith("\uFEFF")) text = text.substring(1);
                ConnectionConfig imported = ConnectionConfig.fromPairingText(text);
                main.post(() -> {
                    if (destroyed || config != previous) return;
                    try { applyPairing(imported); }
                    catch (Exception unavailable) { toast("配对信息无法写入本机安全存储。"); }
                });
            } catch (Exception invalid) {
                main.post(() -> {
                    if (!destroyed && config == previous) toast("无法读取配对文件。请选择电脑生成的 pairing-phone.json。");
                });
            }
        }, "codex-pairing-import");
        reader.start();
    }

    private void applyPairing(ConnectionConfig newConfig) throws Exception {
        newConfig.save(this);
        EncryptedCache next = EncryptedCache.forPairing(this, newConfig);
        if (encryptedCache == null || !encryptedCache.samePairing(next)) {
            if (encryptedCache != null) encryptedCache.clear();
            encryptedCache = next;
            setDraftCache(next);
            clearCachedState();
            loadSidebarCache();
        }
        config = newConfig;
        repository.connect(config);
        if (link.state() == RemoteLink.State.REJECTED || link.state() == RemoteLink.State.RETRYING) link.forceReconnect();
    }

    private void clearPairing() {
        new AlertDialog.Builder(this).setTitle("解除此手机配对？")
            .setMessage("再次登录需要手机端配对信息。")
            .setNegativeButton("取消", null).setPositiveButton("解除", (dialog, button) -> {
                ConnectionConfig.forget(this);
                config = null;
                if (encryptedCache != null) encryptedCache.clear();
                encryptedCache = null;
                setDraftCache(null);
                clearCachedState();
                repository.connect(null);
            }).show();
    }

    private void clearCachedState() {
        threads.clear();
        cachedThreads.clear();
        projects.clear();
        sections.clear();
        archive.clear();
        openedThreads.clear();
        selectedProject = lastProject = startingProject = pendingProjectRequest = "";
        requestingProject = false;
        earlyProjectResults.clear();
        projectRequestScreen = null;
        main.removeCallbacks(projectTimeout);
        homeView = HomeView.RECENT;
        query = "";
        firstTop = firstRow = 0;
        statuses.clear();
        prompts.clear();
        methods.clear();
        readFeatures(null);
        catalogsLoaded = false;
        ready = false;
        syncing = false;
        connectGeneration++;
        homeError = "";
        archiveError = "";
        sidebarError = "";
        epoch = "";
        lastSequence = 0;
        archivedLoaded = false;
        loadingArchive = false;
        loadingThreads = false;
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
        archiveGeneration++;
        catalogGeneration++;
        sidebarGeneration++;
        main.removeCallbacks(delayedRefresh);
        main.removeCallbacks(delayedSidebar);
        main.removeCallbacks(saveSidebar);
        if (chat != null) {
            chat.close();
            chat = null;
        }
        showHome();
        queueHome();
    }

    private void loadSidebarCache() {
        if (encryptedCache == null && config != null) {
            encryptedCache = EncryptedCache.forPairing(this, config);
            setDraftCache(encryptedCache);
        }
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

    private void setDraftCache(EncryptedCache cache) {
        drafts.setCache(cache, () -> {
            if (!destroyed && chat != null) chat.restoreDraft(drafts.get(chat.threadId));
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
        if (!nativeMetadata || !catalogsLoaded) {
            int generation = ++catalogGeneration;
            catalogsLoaded = true;
            if (supports("project/list")) listCatalog("project/list", projects, "", generation, 0);
            if (supports("threadSection/list")) listCatalog("threadSection/list", sections, "", generation, 0);
            else if (supports("thread/section/list")) listCatalog("thread/section/list", sections, "", generation, 0);
        }
        if (homeView == HomeView.ARCHIVE) refreshArchive();
        if (!nativeMetadata && supports("thread/list")) {
            loadingThreads = true;
            listThreads("", false, ++listGeneration, connectGeneration, 0, new LinkedHashMap<>());
        }
        queueHome();
    }

    private void refreshArchive() {
        if (!ready() || !supports("thread/list")) return;
        loadingArchive = true;
        archiveError = "";
        listThreads("", true, ++archiveGeneration, connectGeneration, 0, new LinkedHashMap<>());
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
            if (error != null || response == null) {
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

    private void listThreads(String cursor, boolean archived, int generation, int connection, int page,
                             Map<String, JSONObject> collected) {
        JSONObject args = cursor.isEmpty()
            ? Json.of("limit", 80, "archived", archived)
            : Json.of("limit", 80, "archived", archived, "cursor", cursor);
        call("thread/list", args, (response, error) -> {
            if (generation != (archived ? archiveGeneration : listGeneration) || connection != connectGeneration) return;
            JSONArray data = response == null ? null : response.optJSONArray("data");
            if (error != null || data == null) {
                String failure = Json.first(error, "电脑返回的会话列表格式无效。");
                if (archived) {
                    loadingArchive = false;
                    archiveError = failure;
                } else {
                    loadingThreads = false;
                    homeError = failure;
                }
                queueHome();
                return;
            }
            boolean cacheChanged = false;
            for (JSONObject entry : Json.rows(data)) {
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
            String next = Json.string(response, "nextCursor");
            boolean more = !next.isEmpty() && !next.equals(cursor) && page + 1 < MAX_PAGES && collected.size() < MAX_THREADS;
            if (!archived || !more) target.clear();
            target.putAll(collected);
            if (archived) {
                archiveError = "";
                archivedLoaded = !more;
                loadingArchive = more;
            } else {
                homeError = "";
                loadingThreads = more;
            }
            queueHome();
            if (more) listThreads(next, archived, generation, connection, page + 1, collected);
        });
    }

    void refreshPending() {
        if (!ready() || !supports("remote/pending/list")) return;
        int connection = connectGeneration;
        call("remote/pending/list", Json.of(), (response, error) -> {
            if (error != null || response == null || connection != connectGeneration) return;
            JSONArray data = response.optJSONArray("data");
            if (data == null) return;
            prompts.clear();
            for (JSONObject entry : Json.rows(data)) {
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

    private String projectTitle(String id) {
        return Json.first(Json.string(projects.get(id), "name"),
            desktopSidebar == null ? "项目" : Json.first(desktopSidebar.projectLabel(id), "项目"));
    }

    List<JSONObject> projectChoices() {
        if (desktopSidebar == null) return new ArrayList<>(projects.values());
        List<JSONObject> choices = new ArrayList<>(projects.values());
        desktopSidebar.projects().forEach((id, label) -> {
            if (!projects.containsKey(id)) choices.add(Json.of("id", id, "name", label));
        });
        return choices;
    }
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
            if (row.folder.startsWith("open-project:")) {
                navigate(HomeView.PROJECT, row.folder.substring(13));
                return;
            }
            if (row.folder.startsWith("project:") && !query.trim().isEmpty()) {
                navigate(HomeView.PROJECT, row.folder.substring(8));
                return;
            }
            if (!query.trim().isEmpty()) return;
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
            if (chat.threadId.equals(id)) return;
            chat.close();
        }
        String project = Json.string(thread, "projectId");
        if (!project.isEmpty()) lastProject = project;
        openedThreads.remove(id);
        openedThreads.add(id);
        while (openedThreads.size() > 40) openedThreads.remove(openedThreads.iterator().next());
        closeNavigation();
        dismissKeyboard();
        sidebarThreadSeed = null;
        root.removeAllViews();
        chat = new ChatScreen(this, thread, name, drafts.get(id));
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

    private boolean ensureOnline(String message) {
        if (!ready()) {
            if (config == null) pairing();
            else toast(message);
            return false;
        }
        return true;
    }

    private void createThread() { startChatFromProject(selectedProject); }

    void startChatFrom(JSONObject thread) { startChatFromProject(Json.string(thread, "projectId")); }

    private void startChatFromProject(String id) {
        if (!ensureOnline("电脑上线后即可新建会话。")) return;
        if (!id.isEmpty()) {
            startThread(id);
            return;
        }
        List<JSONObject> options = projectChoices();
        if (!catalogsLoaded && options.isEmpty()) refreshHome();
        ProjectNavigation.pick(this, options, lastProject, this::startThread,
            canCreateProject() ? this::createProject : null);
    }

    private void startThread(String projectId) {
        if (!ensureOnline("电脑上线后即可新建会话。")) return;
        if (!supports("thread/start")) {
            toast("这台电脑的桥接暂不支持新建会话。");
            return;
        }
        if (!startingProject.isEmpty()) {
            toast("正在电脑上创建会话…");
            return;
        }
        startingProject = projectId;
        ChatScreen sourceChat = chat;
        LinearLayout sourceScreen = screen;
        call("thread/start", Json.of("projectId", projectId), (response, error) -> {
            startingProject = "";
            if (error != null) { toast(error); return; }
            JSONObject nativeThread = response == null ? null : response.optJSONObject("thread");
            if (nativeThread == null || Json.string(nativeThread, "id").isEmpty()) {
                toast("未收到新会话，请刷新电脑目录。");
                return;
            }
            if (chat == sourceChat && screen == sourceScreen) {
                if (chat == null && homeView != HomeView.PROJECT) {
                    homeView = HomeView.RECENT;
                    selectedProject = query = "";
                    firstTop = firstRow = 0;
                }
                newThread(response);
            } else {
                appendThread(nativeThread);
                queueHome();
                toast("会话已创建，可在项目中打开。");
            }
        });
    }

    private final Runnable projectTimeout = () -> {
        if (!requestingProject) return;
        pendingProjectRequest = "";
        requestingProject = false;
        projectRequestScreen = null;
        toast("尚未收到项目结果。请在电脑选文件夹，或刷新项目列表。");
        queueHome();
    };

    private boolean canCreateProject() {
        return supports(CREATE_PROJECT) || supports(RemoteProjectPicker.LIST) && supports(RemoteProjectPicker.CREATE);
    }

    private void createProject() {
        if (!ensureOnline("电脑上线后即可新增项目。")) return;
        if (requestingProject) {
            toast("请在电脑弹出的窗口中选择文件夹。");
            return;
        }
        if (supports(RemoteProjectPicker.LIST) && supports(RemoteProjectPicker.CREATE)) {
            LinearLayout source = screen;
            new RemoteProjectPicker(this, supports(CREATE_PROJECT) ? this::createProjectOnDesktop : null, project -> {
                String id = rememberNewProject(project);
                if (!id.isEmpty() && chat == null && source == screen) navigate(HomeView.PROJECT, id);
                toast("项目已添加到电脑。");
                queueHome();
            }).show();
        } else if (supports(CREATE_PROJECT)) createProjectOnDesktop();
        else toast("请更新电脑桥接后新增项目。");
    }

    private void createProjectOnDesktop() {
        if (!ensureOnline("电脑上线后即可新增项目。")) return;
        ProjectNavigation.projectName(this, true, "", name -> {
            requestingProject = true;
            projectRequestScreen = screen;
            call(CREATE_PROJECT, Json.of("name", name), (result, error) -> {
                if (!requestingProject) return;
                String id = Json.string(result, "requestId");
                if (error != null || result == null || !result.optBoolean("pending") || id.isEmpty()) {
                    requestingProject = false;
                    projectRequestScreen = null;
                    releaseProjectResults();
                    toast(Json.first(error, "未能在电脑打开文件夹选择器。"));
                    queueHome();
                    return;
                }
                pendingProjectRequest = id;
                releaseProjectResults();
                if (!requestingProject) return;
                main.removeCallbacks(projectTimeout);
                main.postDelayed(projectTimeout, 150_000);
                queueHome();
                toast("请在电脑弹出的窗口选文件夹。");
            });
        });
    }

    private void projectCreated(JSONObject result) {
        String request = Json.string(result, "requestId");
        if (request.isEmpty()) return;
        if (requestingProject && pendingProjectRequest.isEmpty()) {
            earlyProjectResults.put(request, result);
            if (earlyProjectResults.size() > 8) earlyProjectResults.remove(earlyProjectResults.keySet().iterator().next());
            return;
        }
        boolean ownRequest = requestingProject && pendingProjectRequest.equals(request);
        boolean openProject = ownRequest && chat == null && projectRequestScreen == screen;
        if (ownRequest) {
            requestingProject = false;
            pendingProjectRequest = "";
            projectRequestScreen = null;
            main.removeCallbacks(projectTimeout);
        }
        if (result.optBoolean("ok")) {
            String id = rememberNewProject(result.optJSONObject("project"));
            if (ownRequest) {
                if (!id.isEmpty() && openProject) navigate(HomeView.PROJECT, id);
                toast("项目已添加到电脑。");
            }
        } else if (ownRequest) {
            toast(result.optBoolean("cancelled") ? "已取消新增项目。" :
                Json.first(Json.string(result, "error"), "未能添加项目。"));
        }
        queueHome();
    }

    private String rememberNewProject(JSONObject project) {
        String id = Json.string(project, "id");
        if (!id.isEmpty()) projects.put(id, project);
        catalogsLoaded = false;
        scheduleHomeRefresh();
        return id;
    }

    private void releaseProjectResults() {
        List<JSONObject> received = new ArrayList<>(earlyProjectResults.values());
        earlyProjectResults.clear();
        for (JSONObject result : received) projectCreated(result);
    }

    private void projectActions() {
        String id = selectedProject;
        if (id.isEmpty()) return;
        String name = projectTitle(id);
        String path = ProjectNavigation.firstRoot(projects.get(id));
        AlertDialog.Builder actions = new AlertDialog.Builder(this).setTitle(name)
            .setNegativeButton("关闭", null);
        if (!path.isEmpty()) actions.setMessage(path);
        if (supports("project/update")) {
            actions.setPositiveButton("重命名", (dialog, which) -> {
                if (!ensureOnline("电脑上线后即可重命名项目。")) return;
                ProjectNavigation.projectName(this, false, name, newName -> renameProject(id, newName));
            });
        }
        actions.show();
    }

    private void renameProject(String id, String name) {
        call("project/update", Json.of("projectId", id, "name", name), (response, error) -> {
            if (error != null) { toast(error); return; }
            JSONObject project = response == null ? null : response.optJSONObject("project");
            if (project == null || !id.equals(Json.string(project, "id"))) {
                project = Json.of("id", id, "name", name);
                JSONArray roots = projects.get(id) == null ? null : projects.get(id).optJSONArray("roots");
                if (roots != null) project = Json.of("id", id, "name", name, "roots", roots);
            }
            projects.put(id, project);
            catalogsLoaded = false;
            scheduleHomeRefresh();
            queueHome();
        });
    }

    void newThread(JSONObject response) {
        JSONObject nativeThread = response == null ? null : response.optJSONObject("thread");
        if (nativeThread == null || Json.string(nativeThread, "id").isEmpty()) {
            toast("电脑未返回会话，请刷新会话列表。");
            return;
        }
        appendThread(nativeThread);
        openChat(nativeThread);
    }

    private void renderHome() {
        if (chat != null || homeAdapter == null) return;
        homeTitle.setText(switch (homeView) {
            case RECENT -> "最近会话";
            case DESKTOP -> "桌面目录";
            case PROJECT -> projectTitle(selectedProject);
            case ARCHIVE -> "已归档会话";
        });
        boolean archived = homeView == HomeView.ARCHIVE;
        boolean desktop = !archived && showDesktopSidebar();
        searchContents.setVisibility(!archived && ready() && supports("thread/search") ? View.VISIBLE : View.GONE);
        clearSearch.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE);
        List<HomeRow> visible = buildRows();
        String note;
        if (archived && !visible.isEmpty()) {
            if (!ready()) note = "电脑离线，显示此手机上次读取的记录。";
            else if (!archiveError.isEmpty()) note = "暂时无法更新归档记录。";
            else if (supports("thread/unarchive")) note = "可打开会话，在右上角菜单选择「恢复会话」。";
            else note = "";
        } else if (requestingProject) {
            note = "等待电脑选择项目文件夹…";
        } else if (desktop && desktopSidebar != null && (!sidebarVerified || !sidebarError.isEmpty())) {
            note = "暂未同步 · 显示上次读取的桌面目录";
        } else if (desktop && desktopSidebar != null) note = Timeline.truncate(desktopSidebar.warning(), 140);
        else if (homeView == HomeView.DESKTOP && !desktop && ready()) note = "通过旧版桌面桥接读取目录";
        else note = "";
        homeSubtitle.setText(note);
        homeSubtitle.setVisibility(note.isEmpty() ? View.GONE : View.VISIBLE);
        if (!homeAdapter.rows.equals(visible)) {
            homeAdapter.rows = visible;
            homeAdapter.notifyDataSetChanged();
        }
        emptyPanel.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
        if (visible.isEmpty()) {
            if (config == null) showEmpty("连接电脑开始", "配对后可查看电脑上的 Codex 项目和会话。",
                "连接电脑", this::pairing);
            else if (archived) showArchiveEmpty();
            else if (!ready() && desktopSidebar == null) showEmpty("等待电脑上线", "连接恢复后会自动同步。",
                "管理连接", this::pairing);
            else if (!sidebarError.isEmpty() && desktopSidebar == null && desktop) showEmpty("暂时读不到目录",
                Timeline.truncate(sidebarError, 180), "重试", this::refreshConnection);
            else if (!homeError.isEmpty() && !desktop) showEmpty("未能读取会话", homeError, "重试", this::refreshConnection);
            else if (loadingThreads || desktop && desktopSidebar == null && (loadingSidebar || loadingSidebarCache)) {
                showEmpty("正在同步会话", "", "", null);
            } else if (!query.trim().isEmpty()) showEmpty("没有匹配的结果", "试试更短的关键词，或按项目名称搜索。", "", null);
            else showEmpty("还没有会话", "", "新建会话", this::createThread);
        }
    }

    private void showArchiveEmpty() {
        if (!ready() && archive.isEmpty()) {
            showEmpty("等待电脑上线", "归档记录会在连接后从电脑读取。", "管理连接", this::pairing);
        } else if (ready() && !supports("thread/list")) {
            showEmpty("当前连接暂不支持归档历史", "更新电脑桥接后即可查看。", "", null);
        } else if (!archiveError.isEmpty() && archive.isEmpty()) {
            showEmpty("未能读取已归档会话", Timeline.truncate(archiveError, 180), "重试", this::refreshArchive);
        } else if (loadingArchive && archive.isEmpty()) {
            showEmpty("正在读取已归档会话", "", "", null);
        } else if (!query.trim().isEmpty()) {
            showEmpty("没有匹配的已归档会话", "试试会话标题里的关键词。", "", null);
        } else {
            showEmpty("还没有已归档会话", "在会话菜单中选择归档后，可在这里找到它并恢复。", "", null);
        }
    }

    private void showEmpty(String title, String detail, String action, Runnable handleAction) {
        emptyTitle.setText(title);
        emptyDetail.setText(detail);
        emptyDetail.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        emptyAction.setText(action);
        emptyAction.setVisibility(action.isEmpty() ? View.GONE : View.VISIBLE);
        emptyAction.setOnClickListener(handleAction == null ? null : click -> handleAction.run());
    }

    private List<HomeRow> buildRows() {
        String term = query.trim().toLowerCase(Locale.ROOT);
        if (homeView == HomeView.ARCHIVE) return buildArchiveRows(term);
        Map<String, Integer> waiting = pendingCounts();
        if (homeView != HomeView.DESKTOP) {
            int limit = homeView == HomeView.PROJECT || !term.isEmpty() ? MAX_THREADS : RECENT_ROW_LIMIT;
            return flatRows(term, selectedProject, limit, homeView == HomeView.RECENT, waiting);
        }
        if (showDesktopSidebar()) return buildDesktopRows(term, waiting);
        ArrayList<HomeRow> rows = new ArrayList<>();
        Map<String, List<JSONObject>> children = new LinkedHashMap<>();
        Map<String, String> headings = new LinkedHashMap<>();
        for (JSONObject section : sections.values()) headings.put("section:" + Json.string(section, "id"), Json.string(section, "name"));
        for (JSONObject project : projects.values()) headings.put("project:" + Json.string(project, "id"), Json.string(project, "name"));
        headings.put("standalone", "未归入项目");
        for (JSONObject thread : threads.values()) {
            String id = Json.string(thread, "id");
            if (archive.containsKey(id)) continue;
            String folder = folderFor(thread, headings);
            String folderName = headings.getOrDefault(folder, "");
            if (!term.isEmpty() && !matches(term, threadName(thread), folderName, projectName(thread), Json.string(thread, "cwd"))) continue;
            children.computeIfAbsent(folder, key -> new ArrayList<>()).add(thread);
        }
        for (String key : children.keySet()) {
            if (!headings.containsKey(key)) headings.put(key, key.startsWith("cwd:") ? key.substring(4) : "目录");
        }
        for (var heading : headings.entrySet()) {
            String key = heading.getKey();
            String label = Json.first(heading.getValue(), "未命名目录");
            List<JSONObject> list = children.getOrDefault(key, Collections.emptyList());
            if (list.isEmpty() && (!key.startsWith("project:") || !matches(term, label))) continue;
            boolean hide = folded.contains(key) && term.isEmpty();
            rows.add(new HomeRow("legacy-folder:" + key, key, label, list.size() + " 条会话", null,
                0, "", 0, false, !hide, true));
            if (!hide) for (JSONObject thread : list) {
                String id = Json.string(thread, "id");
                rows.add(legacyThreadRow(thread, waiting.getOrDefault(id, 0), desktopThreadStatus(id), 1));
            }
        }
        return rows;
    }

    private List<HomeRow> buildArchiveRows(String term) {
        List<HomeRow> rows = new ArrayList<>();
        for (JSONObject thread : archive.values()) {
            if (!matches(term, threadName(thread), projectName(thread))) continue;
            rows.add(legacyThreadRow(thread, 0, "", 0));
        }
        return rows;
    }

    private Map<String, Integer> pendingCounts() {
        if (!ready()) return Collections.emptyMap();
        Map<String, Integer> waiting = new LinkedHashMap<>();
        for (JSONObject prompt : prompts.values()) {
            String thread = Json.string(prompt.optJSONObject("params"), "threadId");
            if (!thread.isEmpty()) waiting.merge(thread, 1, Integer::sum);
        }
        return waiting;
    }

    private List<HomeRow> flatRows(String term, String inProject, int limit, boolean showProjects,
                                   Map<String, Integer> waiting) {
        List<HomeRow> rows = new ArrayList<>();
        if (showProjects && !term.isEmpty()) {
            for (JSONObject project : projectChoices()) {
                String id = Json.string(project, "id");
                String label = Json.string(project, "name");
                String path = ProjectNavigation.firstRoot(project);
                if (!matches(term, label, path)) continue;
                rows.add(new HomeRow("matched-project:" + id, "open-project:" + id, label, path,
                    null, 0, "", 0, false, false, false));
            }
        }
        Set<String> seen = new LinkedHashSet<>();
        if (term.isEmpty()) {
            for (String id : waiting.keySet()) {
                DesktopSidebar.Thread leaf = desktopSidebar == null ? null : desktopSidebar.thread(id);
                JSONObject metadata = threads.get(id);
                if (leaf == null && metadata == null) metadata = Json.of("id", id, "name", "电脑上的会话");
                appendFlatRow(rows, seen, metadata, leaf, term, inProject, waiting);
                if (rows.size() >= limit) return rows;
            }
            List<String> opened = new ArrayList<>(openedThreads);
            Collections.reverse(opened);
            for (String id : opened) {
                DesktopSidebar.Thread leaf = desktopSidebar == null ? null : desktopSidebar.thread(id);
                if (leaf != null || threads.containsKey(id)) {
                    appendFlatRow(rows, seen, threads.get(id), leaf, term, inProject, waiting);
                    if (rows.size() >= limit) return rows;
                }
            }
        }
        if (desktopSidebar != null) {
            List<JSONObject> beforeSync = new ArrayList<>();
            for (JSONObject item : threads.values()) {
                if (desktopSidebar.thread(Json.string(item, "id")) == null) beforeSync.add(item);
            }
            beforeSync.sort(Comparator.comparingLong(MainActivity::threadUpdatedAt).reversed());
            for (JSONObject item : beforeSync) {
                appendFlatRow(rows, seen, item, null, term, inProject, waiting);
                if (rows.size() >= limit) return rows;
            }
            for (DesktopSidebar.Thread leaf : desktopSidebar.recent()) {
                if (!inProject.isEmpty() && !leaf.projectId().isEmpty() && !inProject.equals(leaf.projectId())) continue;
                appendFlatRow(rows, seen, threads.get(leaf.threadId()), leaf, term, inProject, waiting);
                if (rows.size() >= limit) return rows;
            }
        } else {
            List<JSONObject> latest = new ArrayList<>(threads.values());
            latest.sort(Comparator.comparingLong(MainActivity::threadUpdatedAt).reversed());
            for (JSONObject item : latest) {
                appendFlatRow(rows, seen, item, null, term, inProject, waiting);
                if (rows.size() >= limit) break;
            }
        }
        return rows;
    }

    private static long threadUpdatedAt(JSONObject item) {
        return item.optLong("recencyAt", item.optLong("updatedAt", item.optLong("createdAt")));
    }

    private void appendFlatRow(List<HomeRow> rows, Set<String> seen, JSONObject metadata, DesktopSidebar.Thread leaf,
                               String term, String inProject, Map<String, Integer> waiting) {
        String id = leaf != null ? leaf.threadId() : Json.string(metadata, "id");
        if (id.isEmpty() || seen.contains(id) || archive.containsKey(id)) return;
        CachedThread cached = cachedThreads.get(id);
        String project = leaf != null ? Json.first(leaf.projectId(), Json.string(metadata, "projectId")) :
            Json.string(metadata, "projectId");
        if (project.isEmpty() && metadata == null && cached != null) project = cached.projectId();
        if (!inProject.isEmpty() && !inProject.equals(project)) return;
        String status = desktopThreadStatus(id);
        int pending = waiting.getOrDefault(id, 0);
        String label = leaf != null ? leaf.label() : threadName(metadata);
        String projectName = project.isEmpty() ? "" : projectTitle(project);
        String cwd = Json.first(Json.string(metadata, "cwd"), cached == null ? "" : cached.cwd());
        if (!term.isEmpty() && !matches(term, label, projectName, cwd)) return;
        JSONObject thread = metadata;
        if (thread == null || !project.equals(Json.string(thread, "projectId"))) {
            thread = Json.of("id", id, "name", label, "projectId", project, "cwd", cwd);
        }
        seen.add(id);
        rows.add(new HomeRow("thread:" + id, null, label.replace('\n', ' '), inProject.isEmpty() ? projectName : "",
            thread, pending, status, 0, leaf != null, false, false));
    }

    private List<HomeRow> buildDesktopRows(String term, Map<String, Integer> waiting) {
        if (desktopSidebar == null) return Collections.emptyList();
        List<DesktopSidebar.Row> visible = desktopSidebar.rows(term, folderExpansion, true,
            thread -> !archive.containsKey(thread.threadId()),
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

    private static String conversationState(HomeRow row) {
        if (row.pending == 1) return "待你确认";
        if (row.pending > 1) return row.pending + " 项待确认";
        return isRunning(row.status) ? "Codex 执行中" : "";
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
            boolean projectShortcut = folder && row.folder.startsWith("open-project:");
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
            String accessibility = folder && !projectShortcut ? row.title + (row.expanded ? "，已展开" : "，已折叠") : row.title;
            views.title.setContentDescription(accessibility);
            views.details.setText(row.subtitle);
            views.details.setVisibility(row.subtitle.isEmpty() ? View.GONE : View.VISIBLE);
            String state = conversationState(row);
            views.state.setText(state);
            views.state.setTextColor(row.pending > 0 ? ALERT : ACCENT);
            views.state.setVisibility(state.isEmpty() ? View.GONE : View.VISIBLE);
            if (Build.VERSION.SDK_INT >= 28) layout.setAccessibilityHeading(folder && !projectShortcut);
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
