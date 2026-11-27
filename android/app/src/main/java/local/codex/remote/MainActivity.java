package local.codex.remote;

import static local.codex.remote.Ui.*;

import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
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
    private static final String SIDEBAR_CACHE = "sidebar-v1";
    private static final String CREATE_PROJECT = "remote/project/create";
    private static final String CREATE_PROJECT_RESULT = "remote/project/create/result";
    private static final String LIST_FOLDERS = "remote/fs/list";
    private static final String CREATE_PROJECT_FROM_PATH = "remote/project/createFromPath";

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
    private DashboardHost dashboard;
    private Object screen = new Object();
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
    private final DraftStore drafts = new DraftStore();
    private final List<JSONObject> duringSync = new ArrayList<>();
    private String healthText = "";
    private String homeError = "";
    private String sidebarError = "";
    private String epoch = "";
    private String startingProject = "";
    private String pendingProjectRequest = "";
    private boolean requestingProject;
    private Object projectRequestScreen;
    private long lastSequence;
    private int listGeneration;
    private int catalogGeneration;
    private int connectGeneration;
    private int sidebarGeneration;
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
    private boolean loadingSidebar;
    private boolean loadingSidebarCache;
    private boolean sidebarRefreshAgain;
    private boolean sidebarVerified;
    private boolean sidebarCacheDirty;
    private boolean sidebarHasThreadMetadata;
    private boolean catalogsLoaded;
    private boolean destroyed;
    private boolean renderQueued;
    private DesktopSidebar desktopSidebar;
    private JSONObject sidebarThreadSeed;
    ChatScreen chat;


    @Override public void onCreate(Bundle restored) {
        super.onCreate(restored);
        EdgeToEdge.enable(this);
        ui = new Ui(this);
        camera = new CameraCapture(this);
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
        repository = RemoteRepository.get(this);
        link = repository.getLink();
        config = repository.loadSavedPairing();
        if (restored != null && config != null) {
            pendingProjectRequest = restored.getString("pending-project-request", "");
            requestingProject = !pendingProjectRequest.isEmpty();
            if (requestingProject) main.postDelayed(projectTimeout, 150_000);
        }
        dashboard = new DashboardHost(this, repository, window, restored);
        setContentView(dashboard.getView());
        showHome();
        if (requestingProject) projectRequestScreen = screen;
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

    void backFromChat() {
        if (chat != null && !chat.backToConversation()) backToHome(false);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        dashboard.save(state);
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
        if (archived) {
            JSONObject known = threads.remove(id);
            if (known == null) known = metadata;
            if (known == null && desktopSidebar != null) {
                DesktopSidebar.Thread leaf = desktopSidebar.thread(id);
                if (leaf != null) known = Json.of("id", id, "name", leaf.label(), "projectId", leaf.projectId());
            }
            archive.putIfAbsent(id, known == null ? Json.of("id", id) : known);
        } else {
            JSONObject restored = archive.remove(id);
            if (metadata != null) restored = metadata;
            if (restored != null && id.equals(Json.string(restored, "id"))) appendThread(restored);
        }
        if (!sidebarHasThreadMetadata) scheduleHomeRefresh();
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
                sidebarVerified, loadingSidebar || loadingThreads, Json.first(sidebarError, homeError));
            repository.publishPending(prompts.values());
        }, 90);
    }

    private void closeChat() {
        if (chat != null) {
            chat.close();
            chat = null;
        }
        sidebarThreadSeed = null;
        root.removeAllViews();
        screen = new Object();
    }

    private void showHome() {
        closeChat();
        dashboard.showHome();
    }

    private void updateHealth() {
        if (chat != null) chat.statusChanged();
    }

    void refreshConnection() {
        if (config == null) pairing();
        else if (ready()) refreshDashboard();
        else if (link.state() != RemoteLink.State.ONLINE) repository.reconnect();
    }

    void refreshDashboard() {
        catalogsLoaded = false;
        refreshHome();
        refreshPending();
    }

    void openNavigation() { dashboard.openDrawer(); }

    void dashboardDestinationChanged() { screen = new Object(); }

    void showProject(String id) {
        dashboard.selectProject(id);
        backToHome(false);
    }

    private void pairing() { dashboard.showPairing(); }

    ConnectionConfig savedPairing() { return config; }

    ConnectionConfig pastePairing() {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        try {
            var clip = clipboard == null ? null : clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) throw new IllegalArgumentException("剪贴板没有配对信息。");
            return ConnectionConfig.fromPairingText(clip.getItemAt(0).coerceToText(this));
        } catch (IllegalArgumentException invalid) {
            toast(invalid.getMessage());
            return null;
        }
    }

    String savePairing(String address, String token, String key, boolean lanMode) {
        try {
            applyPairing(new ConnectionConfig(address, token, key, lanMode));
            return "";
        } catch (IllegalArgumentException invalid) {
            return invalid.getMessage();
        } catch (Exception unavailable) {
            return "配对信息无法写入本机安全存储。";
        }
    }

    void pickPairing() {
        try {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json");
            startActivityForResult(picker, IMPORT_PAIRING);
        } catch (RuntimeException unavailable) {
            toast("暂时无法打开文件选择器，可粘贴配对信息连接。");
        }
    }

    void scanPairing() {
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
        } catch (RuntimeException unavailable) {
            toast("暂时无法打开扫码页，可粘贴配对信息连接。");
        }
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
        dashboard.updatePairing(config);
        repository.connect(config);
        if (link.state() == RemoteLink.State.REJECTED || link.state() == RemoteLink.State.RETRYING) link.forceReconnect();
    }

    void clearPairing() {
        ConnectionConfig.forget(this);
        config = null;
        if (encryptedCache != null) encryptedCache.clear();
        encryptedCache = null;
        setDraftCache(null);
        clearCachedState();
        dashboard.updatePairing(null);
        repository.connect(null);
    }

    private void clearCachedState() {
        threads.clear();
        cachedThreads.clear();
        projects.clear();
        sections.clear();
        archive.clear();
        startingProject = pendingProjectRequest = "";
        requestingProject = false;
        earlyProjectResults.clear();
        projectRequestScreen = null;
        main.removeCallbacks(projectTimeout);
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
        loadingThreads = false;
        desktopSidebar = null;
        loadingSidebar = false;
        loadingSidebarCache = false;
        sidebarVerified = false;
        sidebarRefreshAgain = false;
        sidebarCacheDirty = false;
        sidebarThreadSeed = null;
        listGeneration++;
        catalogGeneration++;
        sidebarGeneration++;
        main.removeCallbacks(delayedRefresh);
        main.removeCallbacks(delayedSidebar);
        main.removeCallbacks(saveSidebar);
        closeChat();
        dashboard.resetPairingContext();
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
        if (!nativeMetadata && supports("thread/list")) {
            loadingThreads = true;
            listThreads("", ++listGeneration, connectGeneration, 0, new LinkedHashMap<>());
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

    private void listThreads(String cursor, int generation, int connection, int page, Map<String, JSONObject> collected) {
        JSONObject args = cursor.isEmpty()
            ? Json.of("limit", 80, "archived", false)
            : Json.of("limit", 80, "archived", false, "cursor", cursor);
        call("thread/list", args, (response, error) -> {
            if (generation != listGeneration || connection != connectGeneration) return;
            JSONArray data = response == null ? null : response.optJSONArray("data");
            if (error != null || data == null) {
                loadingThreads = false;
                homeError = Json.first(error, "电脑返回的会话列表格式无效。");
                queueHome();
                return;
            }
            boolean cacheChanged = false;
            for (JSONObject entry : Json.rows(data)) {
                String id = Json.string(entry, "id");
                if (!id.isEmpty()) {
                    collected.put(id, entry);
                    statuses.putIfAbsent(id, Json.string(entry.optJSONObject("status"), "type"));
                    cacheChanged |= rememberThread(entry);
                }
            }
            if (cacheChanged) persistSidebarSoon();
            String next = Json.string(response, "nextCursor");
            boolean more = !next.isEmpty() && !next.equals(cursor) && page + 1 < MAX_PAGES && collected.size() < MAX_THREADS;
            threads.clear();
            threads.putAll(collected);
            homeError = "";
            loadingThreads = more;
            queueHome();
            if (more) listThreads(next, generation, connection, page + 1, collected);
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

    void openDashboardThread(JSONObject seed, boolean archived, boolean pending) {
        String id = Json.string(seed, "id");
        if (id.isEmpty()) return;
        JSONObject metadata = archived ? archive.get(id) : threads.get(id);
        JSONObject selected = metadata == null ? seed : metadata;
        if (archived) archive.put(id, selected);
        openChat(selected, Json.first(Json.string(seed, "name"), threadName(selected)));
        if (chat == null || !chat.threadId.equals(id)) return;
        dashboard.showChat();
        if (metadata == null && desktopSidebar != null && desktopSidebar.thread(id) != null) {
            sidebarThreadSeed = selected;
            readSidebarThread();
        }
        if (pending) chat.showPendingRequest();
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
        if (chat != null) {
            if (chat.threadId.equals(id)) return;
            chat.close();
        }
        screen = new Object();
        dismissKeyboard();
        sidebarThreadSeed = null;
        root.removeAllViews();
        chat = new ChatScreen(this, thread, name, drafts.get(id));
        root.addView(chat.view, new LinearLayout.LayoutParams(-1, -1));
        chat.reload(false);
        dashboard.showChat();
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

    void createThread() {
        startChatFromProject(chat == null ? dashboard.activeProject() : chat.projectId());
    }

    void startChatFrom(JSONObject thread) { startChatFromProject(Json.string(thread, "projectId")); }

    private void startChatFromProject(String id) {
        if (!ensureOnline("电脑上线后即可新建会话。")) return;
        if (!id.isEmpty()) {
            startThread(id);
            return;
        }
        if (!catalogsLoaded && projectChoices().isEmpty()) refreshHome();
        dashboard.showProjectSelection();
    }

    void startThread(String projectId) {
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
        Object sourceScreen = screen;
        call("thread/start", Json.of("projectId", projectId), (response, error) -> {
            if (destroyed) return;
            startingProject = "";
            if (error != null) { toast(error); return; }
            JSONObject nativeThread = response == null ? null : response.optJSONObject("thread");
            if (nativeThread == null || Json.string(nativeThread, "id").isEmpty()) {
                toast("未收到新会话，请刷新电脑目录。");
                return;
            }
            if (chat == sourceChat && screen == sourceScreen) {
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

    void createProject() {
        if (!ensureOnline("电脑上线后即可新增项目。")) return;
        if (requestingProject) {
            toast("请在电脑弹出的窗口中选择文件夹。");
            return;
        }
        boolean phone = supports(LIST_FOLDERS) && supports(CREATE_PROJECT_FROM_PATH);
        boolean desktop = supports(CREATE_PROJECT);
        if (phone || desktop) dashboard.showFolderSelection(phone, desktop);
        else toast("请更新电脑桥接后新增项目。");
    }

    void acceptDashboardProject(JSONObject project) {
        String id = rememberNewProject(project);
        if (!id.isEmpty() && chat == null) showProject(id);
        toast("项目已添加到电脑。");
        queueHome();
    }

    void createProjectOnDesktop(String name) {
        if (!ensureOnline("电脑上线后即可新增项目。") || requestingProject) return;
        requestingProject = true;
        projectRequestScreen = screen;
        call(CREATE_PROJECT, Json.of("name", name), (result, error) -> {
            if (destroyed || !requestingProject) return;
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
                if (!id.isEmpty() && openProject) showProject(id);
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

    JSONObject dashboardProject(String id) {
        JSONObject project = projects.get(id);
        String path = "";
        for (JSONObject root : Json.rows(project == null ? null : project.optJSONArray("roots"))) {
            path = Json.string(root, "path");
            if (!path.isEmpty()) break;
        }
        return Json.of("name", projectTitle(id), "path", path);
    }

    void renameProject(String id, String name) {
        if (!ensureOnline("电脑上线后即可重命名项目。")) return;
        call("project/update", Json.of("projectId", id, "name", name), (response, error) -> {
            if (destroyed) return;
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
