package local.codex.remote;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import kotlinx.coroutines.flow.MutableStateFlow;
import kotlinx.coroutines.flow.StateFlow;
import kotlinx.coroutines.flow.StateFlowKt;
import local.codex.remote.data.remote.RemoteRepository;

/** Reconciles remote events and encrypted metadata independently of the Android Activity. */
final class WorkspaceConnection implements RemoteLink.Listener {
    private static final int MAX_THREADS = 800;
    private static final int MAX_EVENTS_DURING_SYNC = 500;
    private static final int MAX_LIVE_SYNC_BYTES = 4 * 1024 * 1024;
    private static final int MAX_PAGES = 16;
    private static final long SESSION_CHECK_INTERVAL_MS = 30_000;
    private static final String SIDEBAR_CACHE = "sidebar-v1";
    private static final String CREATE_PROJECT_RESULT = "remote/project/create/result";
    private static WorkspaceConnection instance;

    private final Context application;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final RemoteLink link;
    private final RemoteRepository repository;
    private final DraftStore drafts = new DraftStore();
    private final MutableStateFlow<Integer> draftsVersion = StateFlowKt.MutableStateFlow(0);
    private final MutableStateFlow<Boolean> activeWork = StateFlowKt.MutableStateFlow(false);
    private final Map<String, JSONObject> projects = new LinkedHashMap<>();
    private final Map<String, JSONObject> threads = new LinkedHashMap<>();
    private final Map<String, CachedThread> cachedThreads = new LinkedHashMap<>();
    private final Map<String, JSONObject> archive = new LinkedHashMap<>();
    private final Map<String, JSONObject> sections = new LinkedHashMap<>();
    private final LiveThreadStatuses statuses = new LiveThreadStatuses(MAX_THREADS);
    private final Map<String, JSONObject> prompts = new LinkedHashMap<>();
    private final Set<String> methods = new LinkedHashSet<>();
    private final List<JSONObject> duringSync = new ArrayList<>();

    private DesktopSidebar desktopSidebar;
    private DesktopSidebar publishedSidebar;
    private JSONObject publishedSidebarJson;
    private Network defaultNetwork;
    private boolean defaultWifi;
    private boolean defaultNetworkChanged;
    private ConnectionConfig config;
    private boolean directoryLimited;
    private int sidebarCacheOwner;
    private EncryptedCache encryptedCache;
    private boolean accountStorageVerified;
    private String accountStorageScope;
    private String contentScope;
    private String homeError = "";
    private String sidebarError = "";
    private String epoch = "";
    private long lastSequence;
    private long promptRevision;
    private int listGeneration;
    private int catalogGeneration;
    private int connectGeneration;
    private int sidebarGeneration;
    private SyncPhase syncPhase = SyncPhase.IDLE;
    private final Runnable checkSession = this::checkDesktopSession;
    private boolean syncOverflow;
    private int syncLiveBytes;
    private boolean loadingThreads;
    private boolean loadingSidebar;
    private boolean loadingSidebarCache;
    private boolean sidebarRefreshAgain;
    private boolean sidebarVerified;
    private boolean sidebarCacheDirty;
    private boolean sidebarHasThreadMetadata;
    private boolean catalogsLoaded;
    private boolean renderQueued;

    static synchronized WorkspaceConnection get(Context context) {
        if (instance == null) instance = new WorkspaceConnection(context.getApplicationContext());
        return instance;
    }

    private WorkspaceConnection(Context context) {
        application = context;
        repository = RemoteRepository.get(application);
        link = repository.getLink();
        vault = ConnectionConfig.readVault(application);
        config = vault.active();

        ConnectivityManager connectivity = application.getSystemService(ConnectivityManager.class);
        if (connectivity != null) {
            defaultNetwork = connectivity.getActiveNetwork();
            NetworkCapabilities current = defaultNetwork == null ? null : connectivity.getNetworkCapabilities(defaultNetwork);
            defaultWifi = current != null && current.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            if (defaultNetwork == null) link.onNetworkUnavailable();
            else link.onNetworkAvailable(defaultWifi, false);
            connectivity.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) {
                    defaultNetworkChanged |= !network.equals(defaultNetwork);
                    defaultNetwork = network;
                }

                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
                    if (!network.equals(defaultNetwork)) return;
                    boolean wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                    boolean changed = defaultNetworkChanged;
                    defaultNetworkChanged = false;
                    if (changed || wifi != defaultWifi) {
                        defaultWifi = wifi;
                        link.onNetworkAvailable(wifi, changed);
                    }
                }

                @Override public void onLost(Network network) {
                    if (network.equals(defaultNetwork)) {
                        defaultNetwork = null;
                        defaultWifi = false;
                        defaultNetworkChanged = false;
                        link.onNetworkUnavailable();
                    }
                }
            }, main);
        }
        repository.connect(config);
        repository.attachSessionCoordinator(this);
    }

    RemoteRepository repository() { return repository; }
    ConnectionConfig pairing() { return config; }
    String attachmentScope() {
        return config == null || !accountStorageVerified || accountStorageScope == null
            ? "" : config.id() + "/" + accountStorageScope;
    }
    StateFlow<Integer> getDraftsVersion() { return draftsVersion; }
    StateFlow<Boolean> getActiveWork() { return activeWork; }
    String draft(String id) { return drafts.get(id); }
    void rememberDraft(String id, String text) { drafts.remember(id, text); }
    void resume() { link.onForegroundResume(); }
    void setForeground(boolean active) {
        link.setForeground(active);
        main.removeCallbacks(checkSession);
        if (active) main.post(checkSession);
    }

    private void checkDesktopSession() {
        main.postDelayed(checkSession, SESSION_CHECK_INTERVAL_MS);
        if (!ready() || !methods.contains("remote/account/switch")) return;
        int connection = connectGeneration;
        // A live relay socket can outlast the desktop peer it was originally paired with.
        link.call("remote/status", Json.of(), (result, failure) -> {
            if (connection != connectGeneration || !ready() || failure != null || result == null) return;
            if (sessionChanged(epoch, accountStorageScope, result)) onSessionInvalidated();
        });
    }

    void flush() {
        drafts.flush();
        saveSidebarCache();
    }

    enum RefreshAction { RECONNECT, SYNCHRONIZE, RELOAD, WAIT }

    enum SyncPhase {
        IDLE, RUNNING, RETRY_WAIT, READY;

        boolean buffersEvents() { return this == RUNNING || this == RETRY_WAIT; }

        RefreshAction refreshAction(RemoteLink.State state) {
            if (state == RemoteLink.State.CONNECTING) return RefreshAction.WAIT;
            if (state != RemoteLink.State.ONLINE) return RefreshAction.RECONNECT;
            return switch (this) {
                case RUNNING -> RefreshAction.WAIT;
                case IDLE, RETRY_WAIT -> RefreshAction.SYNCHRONIZE;
                case READY -> RefreshAction.RELOAD;
            };
        }
    }

    boolean refresh() {
        switch (syncPhase.refreshAction(link.state())) {
            case WAIT -> { return false; }
            case RECONNECT -> repository.reconnect();
            case SYNCHRONIZE -> establish();
            case RELOAD -> {
                catalogsLoaded = false;
                refreshHome();
                refreshPending();
            }
        }
        return true;
    }

    private ConnectionConfig.VaultReading vault;
    List<ConnectionConfig> pairings() { return vault.entries(); }
    String pairingProblem() {
        return switch (vault.state()) {
            case MIGRATION_PENDING -> "旧配对仍可使用，但档案迁移尚未写入手机。";
            case KEY_UNAVAILABLE -> "手机安全存储暂时不可用，原配对档案已保留。";
            case CORRUPT -> "手机无法读取保存的配对档案。原加密记录已保留。";
            default -> "";
        };
    }

    void applyPairing(ConnectionConfig next) throws Exception {
        activatePairing(ConnectionConfig.upsert(application, next), false);
    }

    void activatePairing(String id) throws Exception {
        activatePairing(ConnectionConfig.select(application, id), false);
    }

    void forgetPairing() throws Exception {
        if (config == null) return;
        activatePairing(ConnectionConfig.forget(application, config.id()), true);
    }

    private void activatePairing(ConnectionConfig next, boolean removePrevious) {
        vault = ConnectionConfig.readVault(application);
        ConnectionConfig previous = config;
        boolean changed = previous == null || next == null || !previous.samePairing(next);
        if (changed) {
            flush();
            EncryptedCache replacement = EncryptedCache.forPairing(application, next);
            EncryptedCache previousPair = EncryptedCache.forPairing(application, previous);
            if (previousPair != null && (removePrevious || replacement != null
                && previous.id().equals(next.id()) && !previousPair.samePairing(replacement))) {
                previousPair.clear();
                if (encryptedCache != null) encryptedCache.clear();
            }
            config = next;
            encryptedCache = null;
            accountStorageVerified = false;
            accountStorageScope = null;
            contentScope = null;
            setDraftCache(null);
            clearCachedState();
        } else config = next;
        repository.connect(next);
        if (link.state() == RemoteLink.State.REJECTED || link.state() == RemoteLink.State.RETRYING) repository.reconnect();
    }

    private void clearCachedState() {
        sidebarCacheOwner++;
        threads.clear();
        cachedThreads.clear();
        projects.clear();
        sections.clear();
        archive.clear();
        statuses.clear();
        prompts.clear();
        methods.clear();
        readFeatures(null);
        catalogsLoaded = false;
        syncPhase = SyncPhase.IDLE;
        connectGeneration++;
        homeError = "";
        sidebarError = "";
        epoch = "";
        lastSequence = 0;
        loadingThreads = false;
        directoryLimited = false;
        desktopSidebar = null;
        loadingSidebar = false;
        loadingSidebarCache = false;
        sidebarVerified = false;
        sidebarRefreshAgain = false;
        sidebarCacheDirty = false;
        listGeneration++;
        catalogGeneration++;
        sidebarGeneration++;
        main.removeCallbacks(delayedRefresh);
        main.removeCallbacks(delayedSidebar);
        main.removeCallbacks(saveSidebar);
        queueHome();
    }

    String rememberProject(JSONObject project) {
        String id = Json.string(project, "id");
        if (!id.isEmpty()) {
            projects.put(id, project);
            catalogsLoaded = false;
            scheduleHomeRefresh();
            queueHome();
        }
        return id;
    }

    JSONObject threadRecord(JSONObject seed, boolean archived) {
        String id = Json.string(seed, "id");
        JSONObject detail = archived ? archive.get(id) : threads.get(id);
        JSONObject record = Json.of();
        if (detail != null) mergeMissing(record, detail);
        CachedThread cached = cachedThreads.get(id);
        if (cached != null) mergeMissing(record, cached.toJson());
        mergeMissing(record, seed);
        if (archived) archive.putIfAbsent(id, record);
        return record;
    }

    private static void mergeMissing(JSONObject target, JSONObject source) {
        source.keys().forEachRemaining(key -> {
            if (!Json.string(target, key).isEmpty()) return;
            try { target.put(key, source.opt(key)); }
            catch (org.json.JSONException invalid) { throw new IllegalStateException(invalid); }
        });
    }

    @Override public void onState(RemoteLink.State state, String detail) {
        if (state != RemoteLink.State.ONLINE) {
            connectGeneration++;
            syncPhase = SyncPhase.IDLE;
            repository.publishSynchronization(epoch, lastSequence, false);
            duringSync.clear();
            loadingThreads = false;
            loadingSidebar = false;
            sidebarRefreshAgain = false;
            sidebarVerified = false;
            main.removeCallbacks(delayedSidebar);
            if (state == RemoteLink.State.REJECTED) homeError = detail;
            queueHome();
            return;
        }
        establish();
    }

    private void establish() {
        int connection = ++connectGeneration;
        syncPhase = SyncPhase.RUNNING;
        repository.publishSynchronization(epoch, lastSequence, false);
        sidebarVerified = false;
        loadingSidebar = false;
        sidebarRefreshAgain = false;
        syncOverflow = false;
        syncLiveBytes = 0;
        duringSync.clear();
        link.call("remote/status", Json.of(), (result, failure) -> {
            if (connection != connectGeneration) return;
            if (failure != null) {
                retrySynchronization(connection, failure);
                return;
            }
            finishEstablish(connection, result);
        });
    }

    @Override public void onSessionInvalidated() {
        if (!syncPhase.buffersEvents() && link.state() == RemoteLink.State.ONLINE) establish();
    }

    private void finishEstablish(int connection, JSONObject result) {
        if (connection != connectGeneration) return;
        String current = Json.string(result, "epoch");
        if (current.isEmpty()) {
            retrySynchronization(connection, "电脑未返回有效的同步版本。");
            return;
        }
        JSONObject features = result.optJSONObject("features");
        String nextScope = scopeFromStatus(result);
        String nextContent = contentScopeFromStatus(result);
        boolean legacyChange = "".equals(nextScope) && !epoch.equals(current) && result.optBoolean("accountChanged");
        boolean accountChanged = accountStorageVerified && (!java.util.Objects.equals(accountStorageScope, nextScope)
            || !java.util.Objects.equals(contentScope, nextContent)) || legacyChange;
        if (!accountStorageVerified || accountChanged) {
            if (accountChanged) {
                flush();
                clearAccountCatalog();
                if (legacyChange && encryptedCache != null) encryptedCache.remove(SIDEBAR_CACHE);
            }
            accountStorageVerified = true;
            accountStorageScope = nextScope;
            // Keep the actual identity for outbound receipts even when the
            // paired computer shares its workspace across verified accounts.
            EncryptedCache ownerCache = EncryptedCache.forAccount(application, config, nextScope);
            if (!java.util.Objects.equals(contentScope, nextContent) || encryptedCache == null) {
                encryptedCache = java.util.Objects.equals(nextScope, nextContent) ? ownerCache
                    : EncryptedCache.forAccount(application, config, nextContent);
                contentScope = nextContent;
                setDraftCache(encryptedCache);
            }
            repository.publishAccountStorage(nextScope, encryptedCache, accountChanged, ownerCache, nextContent);
            loadSidebarCache();
        }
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
        readFeatures(features);
        replay(connection, new ReplayWindow(epoch, lastSequence, MAX_EVENTS_DURING_SYNC), 0);
    }

    private void clearAccountCatalog() {
        sidebarCacheOwner++;
        loadingSidebarCache = false;
        threads.clear();
        cachedThreads.clear();
        projects.clear();
        sections.clear();
        archive.clear();
        desktopSidebar = null;
        sidebarVerified = false;
        sidebarCacheDirty = false;
        sidebarGeneration++;
        catalogGeneration++;
        listGeneration++;
        statuses.clear();
        prompts.clear();
        catalogsLoaded = false;
        directoryLimited = false;
        homeError = "";
        sidebarError = "";
        queueHome();
    }

    private void readFeatures(JSONObject features) {
        JSONObject sidebar = features == null ? null : features.optJSONObject("sidebar");
        sidebarHasThreadMetadata = sidebar != null && sidebar.optBoolean("threadMetadata");
        link.setPagedSidebar(sidebar != null && sidebar.optBoolean("paged"));
    }

    private void replay(int connection, ReplayWindow window, int page) {
        link.call("remote/sync", window.request(), (synced, syncError) -> {
            if (connection != connectGeneration) return;
            try {
                if (syncError != null || syncOverflow) throw new IllegalArgumentException();
                if (window.append(synced)) completeSynchronization(window.finish(duringSync));
                else if (page + 1 < MAX_PAGES) replay(connection, window, page + 1);
                else rebuildSynchronization(connection);
            } catch (IllegalArgumentException invalid) {
                rebuildSynchronization(connection);
            }
        });
    }

    private void rebuildSynchronization(int connection) {
        homeError = "正在重新同步电脑目录、会话与待处理请求。";
        duringSync.clear();
        syncLiveBytes = 0;
        syncOverflow = false;
        queueHome();
        // Both protocol revisions return an empty page and the current watermark for a future cursor.
        link.call("remote/sync", Json.of("after", 9_007_199_254_740_991L, "epoch", epoch), (checkpoint, error) -> {
            if (connection != connectGeneration) return;
            long sequence = checkpoint == null ? -1 : checkpoint.optLong("latest", -1);
            if (error != null || sequence < lastSequence || !epoch.equals(Json.string(checkpoint, "epoch"))) {
                retrySynchronization(connection, "无法建立同步位置，正在等待重试。");
                return;
            }
            readRecoveryCatalog(connection, sequence);
        });
    }

    private void readRecoveryCatalog(int connection, long sequence) {
        String method = supports(DesktopSidebar.GET) && sidebarHasThreadMetadata ? DesktopSidebar.GET
            : supports("thread/list") ? "thread/list" : "";
        if (method.isEmpty()) { readRecoveryPending(connection, sequence); return; }
        JSONObject options = method.equals(DesktopSidebar.GET) ? Json.of() : Json.of("limit", 80);
        link.call(method, options, (response, error) -> {
            if (connection != connectGeneration) return;
            try {
                if (error != null || response == null || syncOverflow) throw new IllegalArgumentException();
                if (method.equals(DesktopSidebar.GET)) {
                    desktopSidebar = DesktopSidebar.apply(null, response);
                    sidebarVerified = true;
                    persistSidebarSoon();
                } else {
                    JSONArray entries = response.optJSONArray("data");
                    if (entries == null) throw new IllegalArgumentException();
                    threads.clear();
                    for (JSONObject thread : Json.rows(entries)) appendThread(thread);
                }
                readRecoveryPending(connection, sequence);
            } catch (IllegalArgumentException invalid) {
                retrySynchronization(connection, "目录尚未同步，正在等待重试。");
            }
        });
    }

    private void readRecoveryPending(int connection, long sequence) {
        if (!supports("remote/pending/list")) {
            finishRecovery(connection, sequence, new JSONArray());
            return;
        }
        link.call("remote/pending/list", Json.of(), (response, error) -> {
            if (connection != connectGeneration) return;
            JSONArray pending = response == null ? null : response.optJSONArray("data");
            if (error != null || pending == null) retrySynchronization(connection, "待处理请求尚未同步，正在等待重试。");
            else finishRecovery(connection, sequence, pending);
        });
    }

    private void finishRecovery(int connection, long sequence, JSONArray pending) {
        try {
            if (syncOverflow) throw new IllegalArgumentException();
            List<JSONObject> merged = new ReplayWindow(epoch, sequence, 0).finish(duringSync);
            lastSequence = sequence;
            statuses.clear();
            prompts.clear();
            for (JSONObject entry : Json.rows(pending)) {
                String id = Json.string(entry, "requestId");
                if (!id.isEmpty()) prompts.put(id, entry);
            }
            completeSynchronization(merged);
        } catch (IllegalArgumentException invalid) {
            retrySynchronization(connection, "收到不连续的同步数据，正在等待重试。");
        }
    }

    private void retrySynchronization(int connection, String detail) {
        // Keep live events out of the confirmed cursor until replay succeeds. A manual retry
        // starts a fresh generation, so the delayed callback below becomes a no-op.
        syncPhase = SyncPhase.RETRY_WAIT;
        homeError = detail;
        queueHome();
        main.postDelayed(() -> {
            if (connection == connectGeneration && link.state() == RemoteLink.State.ONLINE) establish();
        }, 3_000);
    }

    private void completeSynchronization(List<JSONObject> batch) {
        duringSync.clear();
        syncLiveBytes = 0;
        for (JSONObject event : batch) handleEvent(event);
        syncPhase = SyncPhase.READY;
        repository.publishSynchronization(epoch, lastSequence, true);
        homeError = "";
        refreshHome();
        refreshPending();
    }

    @Override public void onEvent(JSONObject event) {
        if (syncPhase.buffersEvents()) {
            if (!syncOverflow && duringSync.size() < MAX_EVENTS_DURING_SYNC) {
                int bytes = event.toString().length() * 2;
                if (bytes <= MAX_LIVE_SYNC_BYTES - syncLiveBytes) {
                    syncLiveBytes += bytes;
                    duringSync.add(event);
                    return;
                }
            }
            syncOverflow = true;
            return;
        }
        String incoming = Json.string(event, "epoch");
        long seq = event.optLong("seq");
        boolean changedEpoch = !incoming.isEmpty() && !epoch.isEmpty() && !incoming.equals(epoch);
        boolean gap = ready() && seq > lastSequence + 1;
        if (changedEpoch || gap) {
            establish();
            onEvent(event);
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
            if (params.optBoolean("ok")) rememberProject(params.optJSONObject("project"));
            return;
        }
        String thread = Json.string(params, "threadId");
        if (statuses.accept(method, thread, params)) {
            if (Timeline.isRunningStatus(statuses.get(thread)) && !threads.containsKey(thread) &&
                (desktopSidebar == null || desktopSidebar.thread(thread) == null)) requestSidebarRefresh();
            queueHome();
        }
        if (method.equals("thread/started")) {
            JSONObject nativeThread = params.optJSONObject("thread");
            if (nativeThread != null) appendThread(nativeThread);
            requestSidebarRefresh();
            queueHome();
        } else if (method.endsWith("requestApproval") || method.endsWith("requestUserInput")) {
            String id = Json.string(params, "requestId");
            if (!id.isEmpty()) {
                promptRevision++;
                prompts.put(id, Json.of("requestId", id, "params", params, "method", method));
                queueHome();
            }
        } else if (method.equals("serverRequest/resolved")) {
            promptRevision++;
            JSONObject resolved = prompts.remove(Json.string(params, "requestId"));
            if (resolved != null) {
                JSONObject request = resolved.optJSONObject("params");
                statuses.resolved(Json.string(request, "threadId"), Json.string(request, "turnId"),
                    Json.string(resolved, "method").endsWith("requestUserInput"));
            }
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

    private static String scopeFromStatus(JSONObject result) {
        String claimed = Json.string(result, "accountScope");
        JSONObject features = result.optJSONObject("features");
        boolean aware = (features != null && features.optBoolean("accountSwitch")) || result.has("accountScope");
        return claimed.matches("[A-Za-z0-9._:-]{8,128}") ? claimed : aware ? null : "";
    }

    static String contentScopeFromStatus(JSONObject status) {
        String owner = scopeFromStatus(status);
        JSONObject flags = status.optJSONObject("features");
        if (owner != null && !owner.isEmpty() && flags != null && Boolean.TRUE.equals(flags.opt("accountSwitch"))
            && Boolean.TRUE.equals(flags.opt("localThreadHistory")) && Boolean.TRUE.equals(flags.opt("localThreadControl"))) {
            // This partition is also keyed by the local desktop pairing.
            return "paired-local-control-v2";
        }
        return owner;
    }

    static boolean sessionChanged(String epoch, String scope, JSONObject status) {
        String current = Json.string(status, "epoch");
        return !current.isEmpty() && (!epoch.equals(current) || !java.util.Objects.equals(scope, scopeFromStatus(status)));
    }

    boolean ready() { return syncPhase == SyncPhase.READY && link.state() == RemoteLink.State.ONLINE; }
    boolean supports(String method) { return methods.contains(method); }
    EncryptedCache cache() { return encryptedCache; }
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
    String status(String thread) {
        String latest = statuses.get(thread);
        if (!latest.isEmpty()) return latest;
        DesktopSidebar.Thread leaf = desktopSidebar == null ? null : desktopSidebar.thread(thread);
        return sidebarVerified && leaf != null ? leaf.status() : snapshotStatus(threads.get(thread));
    }

    private static String snapshotStatus(JSONObject thread) {
        return thread == null ? "" : Json.string(thread.optJSONObject("status"), "type");
    }

    void call(String method, JSONObject options, RemoteLink.Result reply) {
        if (!ready()) {
            reply.done(null, "电脑尚未连接。");
            return;
        }
        link.call(method, options, reply);
    }

    void queueHome() {
        boolean hasWork = config != null && (!prompts.isEmpty() || statuses.hasRunning()
            || desktopSidebar != null && desktopSidebar.recent().stream().anyMatch(thread ->
                Timeline.isRunningStatus(Json.first(statuses.get(thread.threadId()), thread.status())))
            || threads.entrySet().stream().anyMatch(entry ->
                Timeline.isRunningStatus(Json.first(statuses.get(entry.getKey()), snapshotStatus(entry.getValue())))));
        activeWork.setValue(hasWork);
        if (renderQueued) return;
        renderQueued = true;
        main.postDelayed(() -> {
            renderQueued = false;
            if (publishedSidebar != desktopSidebar) {
                publishedSidebar = desktopSidebar;
                publishedSidebarJson = desktopSidebar == null ? null : desktopSidebar.snapshot();
            }
            repository.publishCatalog(publishedSidebarJson, projects.values(), threads.values(), archive.values(), statuses.snapshot(), statuses.attentionSnapshot(),
                sidebarVerified, loadingSidebar || loadingThreads, Json.first(sidebarError, homeError), directoryLimited);
            repository.publishPending(prompts.values());
        }, 90);
    }

    private void loadSidebarCache() {
        EncryptedCache cache = encryptedCache;
        if (cache == null) return;
        int owner = sidebarCacheOwner;
        loadingSidebarCache = true;
        cache.read(SIDEBAR_CACHE, data -> {
            if (encryptedCache != cache || owner != sidebarCacheOwner) return;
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
        drafts.setCache(cache, () -> draftsVersion.setValue(draftsVersion.getValue() + 1));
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
            listThreads("", ++listGeneration, connectGeneration, 0, new LinkedHashMap<>(), new java.util.HashSet<>());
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
                    if (changed || !sidebarVerified || !sidebarError.isEmpty()) queueHome();
                    sidebarVerified = true;
                    sidebarError = "";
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

    private void listThreads(String cursor, int generation, int connection, int page, Map<String, JSONObject> collected,
                             java.util.Set<String> seenCursors) {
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
                    cacheChanged |= rememberThread(entry);
                }
            }
            if (cacheChanged) persistSidebarSoon();
            String next = Json.string(response, "nextCursor");
            boolean more = !next.isEmpty() && seenCursors.add(next) && page + 1 < MAX_PAGES && collected.size() < MAX_THREADS;
            directoryLimited = !next.isEmpty() && !more;
            threads.clear();
            threads.putAll(collected);
            homeError = "";
            loadingThreads = more;
            queueHome();
            if (more) listThreads(next, generation, connection, page + 1, collected, seenCursors);
        });
    }

    void refreshPending() {
        if (!ready() || !supports("remote/pending/list")) return;
        int connection = connectGeneration;
        // A response captured before a live approval/answer must not replace the newer event.
        long revision = ++promptRevision;
        call("remote/pending/list", Json.of(), (response, error) -> {
            if (error != null || response == null || connection != connectGeneration || revision != promptRevision) return;
            JSONArray data = response.optJSONArray("data");
            if (data == null) return;
            prompts.clear();
            for (JSONObject entry : Json.rows(data)) {
                String id = Json.string(entry, "requestId");
                if (!id.isEmpty()) prompts.put(id, entry);
            }
            queueHome();
        });
    }

    static String threadName(JSONObject value) {
        return Json.first(Json.string(value, "name"), Json.first(Json.string(value, "preview"), "未命名会话"));
    }

    String notificationThreadTitle(String thread) {
        JSONObject record = threadRecord(Json.of("id", thread), isArchived(thread));
        DesktopSidebar.Thread leaf = desktopSidebar == null ? null : desktopSidebar.thread(thread);
        return Json.first(Json.string(record, "name"),
            Json.first(leaf == null ? "" : leaf.label(), threadName(record)));
    }

    DesktopSidebar.Thread verifiedSidebarThread(String id) {
        return sidebarVerified && desktopSidebar != null ? desktopSidebar.thread(id) : null;
    }

    String projectName(JSONObject thread) {
        String id = Json.string(thread, "projectId");
        JSONObject project = projects.get(id);
        if (project != null) return Json.first(Json.string(project, "name"), "项目");
        if (desktopSidebar != null) {
            String label = desktopSidebar.projectLabel(id);
            if (!label.isEmpty()) return label;
        }
        return "";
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

    void appendThread(JSONObject thread) {
        String id = Json.string(thread, "id");
        if (!id.isEmpty()) {
            threads.put(id, thread);
            if (rememberThread(thread)) persistSidebarSoon();
            queueHome();
        }
    }

    JSONObject projectDetails(String id) {
        JSONObject project = projects.get(id);
        String path = "";
        for (JSONObject root : Json.rows(project == null ? null : project.optJSONArray("roots"))) {
            path = Json.string(root, "path");
            if (!path.isEmpty()) break;
        }
        return Json.of("name", projectTitle(id), "path", path);
    }

}
