package local.codex.remote;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONObject;

import java.io.IOException;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.ConnectionSpec;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public final class RemoteLink {
    public enum State {
        UNPAIRED, CONNECTING, PEER_OFFLINE, ONLINE, RETRYING, NO_NETWORK, REJECTED
    }

    public interface Listener {
        void onState(State state, String detail);
        void onEvent(JSONObject event);
        default void onSessionInvalidated() {}
        default void onRoundTrip(long milliseconds) {}
        default void onRoute(String endpoint, boolean lan, boolean fallback) {}
    }

    public interface Result {
        void done(JSONObject result, String error);
    }

    public interface DetailedResult {
        void done(JSONObject result, String error, String code);
    }

    private record Pending(DetailedResult callback, Runnable expiry, String method, AtomicBoolean cancelled) {}

    private static final int LIMIT = ((WirePayload.MAX_PLAIN_BYTES + 28 + 2) / 3) * 4 + 4_096;
    private static final int INBOUND_COUNT = 128;
    private static final int INBOUND_CHARS = 4 * 1024 * 1024;
    static final long FAST_LAN_TIMEOUT_MS = 1_800;
    private static final long FOREGROUND_STALE_MS = 30_000;
    private static final long LAN_PROBE_MS = 1_500;
    private static final long PUBLIC_PROBE_MS = 8_000;
    private static final long PROBE_INTERVAL_MS = 20_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final ThreadLocal<Cipher> CIPHERS = ThreadLocal.withInitial(() -> {
        try { return Cipher.getInstance(ALGORITHM); }
        catch (GeneralSecurityException unavailable) { throw new IllegalStateException(unavailable); }
    });
    private final OkHttpClient http = new OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .pingInterval(25, TimeUnit.SECONDS).retryOnConnectionFailure(true).build();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService encryption = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "codex-wire-encryption");
        worker.setDaemon(true);
        return worker;
    });
    private final Map<String, Pending> pending = new HashMap<>();
    private final Listener listener;
    private final Runnable retry = this::open;
    private ConnectionConfig config;
    private WebSocket socket;
    private String fileTicket = "";
    private boolean duplex;
    private FileLanes fileLanes;
    private java.util.function.Consumer<byte[]> fileReceiver;
    private Call primaryProbe;
    private int primaryHealthySamples;
    private final Runnable verifyPrimaryRoute = this::probePrimary;
    private boolean fallbackActive;
    private boolean wifi;
    private boolean networkAvailable = true;
    private RelayEndpoint activeTarget;
    private final Runnable handshake = () -> lose(socket, "配对验证超时。", true);
    private final Runnable probeTimeout = this::probeTimedOut;
    private final Runnable heartbeat = this::heartbeat;
    private State state = State.UNPAIRED;
    private boolean ready;
    private boolean foreground = true;
    private boolean lanProofSent;
    private boolean relayHeartbeat;
    private boolean gzip;
    private boolean compactUpload;
    private long probeStarted = -1;
    private int consecutiveMissedProbes;
    private boolean handoverProbe;
    private long roundTrip = -1;
    private long lastFrameAt;
    private int failures;
    private String epoch;
    private boolean pagedSidebar;

    void setPagedSidebar(boolean supported) { pagedSidebar = supported; }

    public RemoteLink(Listener listener) {
        this.listener = listener;
    }

    public State state() {
        return state;
    }

    public void connect(ConnectionConfig config) {
        detach("连接已切换，待确认操作请到原会话核对。");
        this.config = config;
        this.failures = 0;
        this.fallbackActive = false;
        this.epoch = null;
        if (config == null) listener.onRoute(null, false, false);
        if (config == null) setState(State.UNPAIRED, "");
        else open();
    }

    public void forceReconnect() {
        if (config != null) {
            detach("连接已重置，待确认操作请到原会话核对。");
            failures = 0;
            open();
        }
    }

    void onNetworkUnavailable() {
        if (!networkAvailable) return;
        networkAvailable = false;
        wifi = false;
        if (config == null || state == State.REJECTED) return;
        detach("手机网络已断开，请在原会话核对待确认的操作。");
        setState(State.NO_NETWORK, "手机网络已断开，恢复后自动连接。");
    }

    void onNetworkAvailable(boolean isWifi, boolean defaultChanged) {
        boolean changed = defaultChanged || !networkAvailable;
        networkAvailable = true;
        wifi = isWifi;
        if (changed) resetPrimaryProbe();
        switch (networkAction(state, changed, relayHeartbeat)) {
            case RECONNECT -> forceReconnect();
            case PROBE -> probe(true);
            case NONE -> {}
        }
        if (fallbackActive && wifi && ready) probePrimary();
    }

    enum NetworkAction { NONE, PROBE, RECONNECT }

    static NetworkAction networkAction(State state, boolean defaultChanged, boolean heartbeat) {
        if (!defaultChanged) return NetworkAction.NONE;
        return switch (state) {
            case NO_NETWORK, RETRYING, CONNECTING -> NetworkAction.RECONNECT;
            case ONLINE, PEER_OFFLINE -> heartbeat ? NetworkAction.PROBE : NetworkAction.RECONNECT;
            default -> NetworkAction.NONE;
        };
    }

    void onForegroundResume() {
        if (fallbackActive && wifi && ready) probePrimary();
        if (state == State.RETRYING) {
            forceReconnect();
            return;
        }
        if (!ready || socket == null || SystemClock.elapsedRealtime() - lastFrameAt < FOREGROUND_STALE_MS) return;
        if (relayHeartbeat) {
            probe(false);
        } else if (state == State.ONLINE) {
            call("remote/status", Json.of(), (ignored, error) -> {});
        }
    }

    public void setForeground(boolean active) {
        if (foreground == active) return;
        foreground = active;
        if (!active) {
            main.removeCallbacks(heartbeat);
            if (!handoverProbe) {
                main.removeCallbacks(probeTimeout);
                probeStarted = -1;
                consecutiveMissedProbes = 0;
            }
        } else if (ready && relayHeartbeat) {
            main.removeCallbacks(heartbeat);
            main.postDelayed(heartbeat, PROBE_INTERVAL_MS);
        }
    }

    private void heartbeat() {
        if (!ready || !relayHeartbeat || !foreground) return;
        if (fallbackActive && wifi) probePrimary();
        probe(false);
        if (ready && relayHeartbeat && foreground) main.postDelayed(heartbeat, PROBE_INTERVAL_MS);
    }

    private void probe(boolean handover) {
        if (!ready || !relayHeartbeat || socket == null) return;
        handoverProbe |= handover;
        if (probeStarted >= 0) return;
        probeStarted = SystemClock.elapsedRealtime();
        if (!socket.send("{\"type\":\"ping\"}")) forceReconnect();
        else main.postDelayed(probeTimeout, lanProbe() ? LAN_PROBE_MS : PUBLIC_PROBE_MS);
    }

    private boolean lanProbe() {
        return activeTarget != null && activeTarget.mode() == RelayEndpoint.Mode.LAN;
    }

    private void probeTimedOut() {
        if (probeStarted < 0 || !ready) return;
        boolean trafficAfterProbe = lastFrameAt > probeStarted;
        probeStarted = -1;
        boolean handover = handoverProbe;
        handoverProbe = false;
        if (trafficAfterProbe) {
            consecutiveMissedProbes = 0;
        } else if (reconnectAfterMissedProbes(lanProbe(), handover, ++consecutiveMissedProbes)) {
            forceReconnect();
        } else {
            probe(false);
        }
    }

    static boolean reconnectAfterMissedProbes(boolean lan, boolean handover, int misses) {
        return misses >= (lan || handover ? 1 : 2);
    }

    private void receivePong() {
        if (probeStarted < 0) return;
        long sample = Math.max(0, SystemClock.elapsedRealtime() - probeStarted);
        probeStarted = -1;
        handoverProbe = false;
        consecutiveMissedProbes = 0;
        main.removeCallbacks(probeTimeout);
        roundTrip = roundTrip < 0 ? sample : (roundTrip * 3 + sample + 2) / 4;
        listener.onRoundTrip(roundTrip);
    }

    static boolean useBackupOnFailure(boolean hasFallback, boolean onBackup, boolean retryable) {
        return hasFallback && !onBackup && retryable;
    }

    static boolean canReturnToPrimary(boolean onBackup, boolean wifi, boolean healthy, int pendingRequests) {
        return onBackup && wifi && healthy && pendingRequests == 0;
    }

    private boolean dualPrimary() { return config != null && config.fallback != null && !fallbackActive; }

    private void probePrimary() {
        if (!fallbackActive || !wifi || !ready || primaryProbe != null || config == null || !pending.isEmpty()) return;
        RelayEndpoint candidate = config.target;
        String url = candidate.socketUrl().replaceFirst("^ws:", "http:").replaceFirst("/v1/phone$", "/healthz");
        var request = new Request.Builder().url(url).header("Host", candidate.uri().getRawAuthority()).build();
        var call = socketClient(candidate).newBuilder().callTimeout(FAST_LAN_TIMEOUT_MS, TimeUnit.MILLISECONDS).build().newCall(request);
        primaryProbe = call;
        call.enqueue(new Callback() {
            @Override public void onFailure(Call current, IOException error) {
                main.post(() -> finishPrimaryProbe(current, false));
            }
            @Override public void onResponse(Call current, Response response) {
                boolean healthy;
                try (response) { healthy = response.isSuccessful(); }
                main.post(() -> finishPrimaryProbe(current, healthy));
            }
        });
    }

    private void finishPrimaryProbe(Call call, boolean healthy) {
        if (primaryProbe != call) return;
        primaryProbe = null;
        if (!canReturnToPrimary(fallbackActive, wifi, healthy, pending.size())) {
            primaryHealthySamples = 0;
            return;
        }
        if (++primaryHealthySamples < 2) {
            main.removeCallbacks(verifyPrimaryRoute);
            main.postDelayed(verifyPrimaryRoute, 2_500);
        } else {
            detach("正在切回局域网中转。");
            fallbackActive = false;
            failures = 0;
            open();
        }
    }

    private void resetPrimaryProbe() {
        main.removeCallbacks(verifyPrimaryRoute);
        primaryHealthySamples = 0;
        if (primaryProbe != null) {
            primaryProbe.cancel();
            primaryProbe = null;
        }
    }

    private OkHttpClient socketClient(RelayEndpoint endpoint) {
        if (endpoint.mode() == RelayEndpoint.Mode.TLS) return http;
        return http.newBuilder()
            .connectionSpecs(java.util.Collections.singletonList(ConnectionSpec.CLEARTEXT))
            .followRedirects(false).proxy(Proxy.NO_PROXY)
            .dns(host -> {
                if (!host.equals(RelayEndpoint.CLEARTEXT_ROUTE)) throw new UnknownHostException("不允许的局域网路由。");
                return endpoint.approvedAddresses(Dns.SYSTEM.lookup(endpoint.uri().getHost()));
            })
            .build();
    }

    private void open() {
        if (config == null || socket != null) return;
        if (!networkAvailable) {
            setState(State.NO_NETWORK, "手机网络已断开，恢复后自动连接。");
            return;
        }
        ConnectionConfig candidate = config;
        RelayEndpoint target = fallbackActive && candidate.fallback != null ? candidate.fallback : candidate.target;
        activeTarget = target;
        listener.onRoute(target.uri().toString(), target.mode() == RelayEndpoint.Mode.LAN, fallbackActive);
        setState(State.CONNECTING, fallbackActive ? "正在连接公网备用中转" : "正在连接服务器");
        if (candidate != config || socket != null) return;
        Request.Builder request = new Request.Builder().url(target.socketUrl() +
            (target.mode() == RelayEndpoint.Mode.LAN ? "" : "?files=1&duplex=1"));
        if (target.mode() != RelayEndpoint.Mode.TLS) request.header("Host", target.uri().getRawAuthority());
        socket = socketClient(target).newWebSocket(request.build(), new WebSocketListener() {
            private record Packet(JSONObject frame, boolean encrypted, int chars) {}
            private final ArrayDeque<Packet> inbound = new ArrayDeque<>();
            private int queuedChars;
            private boolean posted;
            private boolean overrun;

            private void enqueue(WebSocket ws, Packet packet) {
                synchronized (inbound) {
                    if (overrun) return;
                    if (inbound.size() >= INBOUND_COUNT || packet.chars() > INBOUND_CHARS - queuedChars) {
                        overrun = true;
                        inbound.clear();
                        queuedChars = 0;
                    } else {
                        inbound.addLast(packet);
                        queuedChars += packet.chars();
                    }
                    if (posted) return;
                    posted = true;
                }
                main.post(() -> drain(ws));
            }

            private void drain(WebSocket ws) {
                long until = SystemClock.elapsedRealtime() + 4;
                for (int count = 0; count < 24; count++) {
                    Packet packet;
                    boolean missed;
                    synchronized (inbound) {
                        if (ws != socket) {
                            inbound.clear();
                            queuedChars = 0;
                            posted = false;
                            return;
                        }
                        missed = overrun;
                        packet = inbound.pollFirst();
                        if (packet == null) posted = false;
                        else queuedChars -= packet.chars();
                    }
                    if (missed) {
                        lose(ws, "消息积压，正在重新同步。", true);
                        return;
                    }
                    if (packet == null) return;
                    lastFrameAt = SystemClock.elapsedRealtime();
                    receive(ws, packet.frame(), packet.encrypted());
                    if (SystemClock.elapsedRealtime() >= until) break;
                }
                main.post(() -> drain(ws));
            }

            @Override public void onOpen(WebSocket ws, Response response) {
                main.post(() -> {
                    if (ws != socket) {
                        ws.cancel();
                        return;
                    }
                    fileReceiver = envelope -> {
                        try {
                            WirePayload.Decoded decoded = unsealBytes(envelope, candidate.wireKey);
                            JSONObject result = decoded.frame().optJSONObject("result");
                            if (result == null || !(result.opt("rawBlock") instanceof byte[])) return;
                            result.put("binaryDownload", true);
                            enqueue(ws, new Packet(decoded.frame(), true, decoded.chars()));
                        } catch (Exception ignored) {
                            // Never act on malformed data. Only the missing read may be retried.
                        }
                    };
                    JSONObject hello = target.mode() == RelayEndpoint.Mode.LAN
                        ? Json.of("type", "hello") : Json.of("token", candidate.token);
                    if (!ws.send(hello.toString())) lose(ws, "连接已中断。", true);
                });
            }

            @Override public void onMessage(WebSocket ws, String text) {
                if (text.length() > LIMIT) {
                    main.post(() -> lose(ws, "收到的数据超出限制。", true));
                    return;
                }
                try {
                    JSONObject frame = new JSONObject(text);
                    boolean encrypted = frame.has("sealed");
                    if (encrypted) {
                        WirePayload.Decoded decoded = unseal(frame, candidate.wireKey);
                        enqueue(ws, new Packet(decoded.frame(), true, decoded.chars()));
                    } else enqueue(ws, new Packet(frame, false, text.length()));
                } catch (Exception malformed) {
                    main.post(() -> {
                        if (ws == socket) lose(ws, "端到端解密失败。请检查配对密钥。", false);
                    });
                }
            }

            @Override public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(1000, null);
                boolean replaced = code == 1001 && "connection replaced".equals(reason);
                boolean retryable = !replaced && code != 1008 && code != 4001 && code != 4003 && code != 4401 && code != 4403;
                String detail = replaced ? "另一台手机已建立连接。" :
                    retryable ? "连接已中断。" : "连接被服务器拒绝。请检查配对令牌。";
                main.post(() -> lose(ws, detail, retryable));
            }

            @Override public void onFailure(WebSocket ws, Throwable failure, Response response) {
                boolean denied = response != null && (response.code() == 401 || response.code() == 403);
                main.post(() -> lose(ws, denied ? "服务器拒绝了配对令牌。" : "无法连接中转服务器。", !denied));
            }
        });
        main.postDelayed(handshake, dualPrimary() ? FAST_LAN_TIMEOUT_MS : 12_000);
    }

    private void receive(WebSocket ws, JSONObject frame, boolean encrypted) {
        String type = Json.string(frame, "type");
        if (!encrypted) {
            switch (type) {
                case "challenge" -> {
                    if (!ready && activeTarget != null && activeTarget.mode() == RelayEndpoint.Mode.LAN) answerLanChallenge(ws, Json.string(frame, "nonce"));
                }
                case "ready" -> {
                    if (activeTarget != null && activeTarget.mode() == RelayEndpoint.Mode.LAN && !lanProofSent) {
                        lose(ws, "中转未启用局域网质询验证。", false);
                        return;
                    }
                    if (ready) return;
                    ready = true;
                    String ticket = frame.optString("fileTicket", "");
                    if (activeTarget.mode() != RelayEndpoint.Mode.LAN && ticket.matches("[a-f0-9]{64}")) fileTicket = ticket;
                    duplex = !fileTicket.isEmpty() && frame.optInt("duplex") == 8;
                    relayHeartbeat = frame.optBoolean("heartbeat");
                    failures = 0;
                    if (!dualPrimary()) main.removeCallbacks(handshake);
                    setState(State.PEER_OFFLINE, "等待电脑上线");
                    if (relayHeartbeat) heartbeat();
                }
                case "pong" -> { if (relayHeartbeat) receivePong(); }
                case "peer" -> {
                    if (!ready) return;
                    if (frame.optBoolean("online")) {
                        main.removeCallbacks(handshake);
                        setState(State.ONLINE, "电脑在线");
                    } else {
                        failPending("电脑连接中断。请在原会话核对待确认的操作。");
                        setState(State.PEER_OFFLINE, "电脑暂未连接");
                        if (dualPrimary()) {
                            main.removeCallbacks(handshake);
                            main.postDelayed(handshake, FAST_LAN_TIMEOUT_MS);
                        }
                    }
                }
                case "error" -> {
                    String code = Json.string(frame, "code");
                    if (!ready) lose(ws, "服务器拒绝了配对令牌。", false);
                    else if ("peer_offline".equals(code)) {
                        failPending("电脑暂未连接。");
                        setState(State.PEER_OFFLINE, "电脑暂未连接");
                    } else if ("peer_busy".equals(code)) failPending("电脑接收繁忙，请先核对操作状态。");
                }
                default -> {}
            }
            return;
        }
        if (!ready) return;
        if ("event".equals(type)) {
            listener.onEvent(frame);
        } else if ("result".equals(type)) {
            Pending item = pending.remove(Json.string(frame, "id"));
            if (item == null) return;
            main.removeCallbacks(item.expiry);
            main.removeCallbacksAndMessages(item);
            if (frame.optBoolean("ok")) {
                Object result = frame.opt("result");
                JSONObject value = result instanceof JSONObject object ? object : Json.of("value", result);
                if (value.opt("rawBlock") instanceof byte[] && !"remote/file/chunk".equals(item.method)) {
                    item.callback.done(null, "文件请求不匹配。", "INVALID_RESULT");
                    return;
                }
                if ("remote/file/chunk".equals(item.method) && fileLanes != null) {
                    fileLanes.received(value.optString("id"));
                }
                if ("remote/attachment/chunk".equals(item.method) && fileLanes != null) fileLanes.acknowledged();
                boolean upload = "remote/attachment/start".equals(item.method) && duplex &&
                    value.optInt("uploadLanes") >= 4;
                if (upload || ("remote/file/open".equals(item.method) && !fileTicket.isEmpty()
                    && value.optInt("fileLanes") == 1 && value.optLong("size") >= 2 * 1024 * 1024)) {
                    if (fileLanes == null) fileLanes = new FileLanes(main, socketClient(activeTarget), activeTarget,
                        fileTicket, config.token, fileReceiver);
                    fileLanes.start(value.optString(upload ? "uploadId" : "id"),
                        value.optInt(upload ? "uploadLanes" : "downloadWidth", 4), upload);
                }
                if ("remote/status".equals(item.method)) {
                    JSONObject features = value.optJSONObject("features");
                    var formats = features == null ? null : features.optJSONArray("compression");
                    compactUpload = features != null && "raw-v1".equals(features.optString("compactUpload"));
                    gzip = formats != null && "gzip".equals(formats.optString(0));
                }
                item.callback.done(value, null, null);
            } else {
                String code = frame.has("code") ? frame.optString("code", "RPC_REJECTED") : "RPC_REJECTED";
                if ("OPERATION_SCOPE_CHANGED".equals(code)) listener.onSessionInvalidated();
                item.callback.done(null, Json.first(Json.string(frame, "error"), "电脑拒绝了这项操作。"),
                    code);
            }
        }
    }

    private void answerLanChallenge(WebSocket ws, String nonce) {
        if (lanProofSent) return;
        try {
            String proof = LanChallenge.phoneProof(config.token, nonce);
            lanProofSent = true;
            if (!ws.send(Json.of("type", "authenticate", "proof", proof).toString())) {
                lose(ws, "连接已中断。", true);
            }
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            lose(ws, "无法完成局域网质询验证。", false);
        }
    }

    void setEpoch(String value) {
        if (epoch != null && !value.equals(epoch)) failPending("桌面桥接已重启，请在原会话核对待确认的操作。");
        epoch = value;
    }

    public void call(String method, JSONObject params, Result complete) {
        request(method, params, null, false, (value, error, code) -> complete.done(value, error));
    }

    public Runnable request(String method, JSONObject params, String operationId, boolean cancellable, DetailedResult complete) {
        if (!pagedSidebar || !DesktopSidebar.GET.equals(method) || operationId != null) {
            return requestFrame(method, params, operationId, cancellable, complete);
        }
        JSONObject options = Json.of("paged", true, "revision", Json.string(params, "revision"));
        SidebarRead read = new SidebarRead(complete);
        read.fetch(options);
        return read::cancel;
    }

    private static final ExecutorService DIRECTORY = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "codex-sidebar-pages");
        worker.setDaemon(true);
        return worker;
    });

    private final class SidebarRead {
        private final SidebarPages pages = new SidebarPages();
        private final DetailedResult callback;
        private final WebSocket owner = socket;
        private final String version = epoch;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private Runnable current;

        SidebarRead(DetailedResult callback) { this.callback = callback; }

        void cancel() {
            cancelled.set(true);
            main.post(() -> { if (current != null) current.run(); });
        }

        void fetch(JSONObject options) {
            if (cancelled.get()) return;
            current = requestFrame(DesktopSidebar.GET, options, null, true, (value, error, code) -> {
                if (cancelled.get()) return;
                if (error != null || value == null || !value.has("sidebarPage")) {
                    if (error == null && options.has("pageRevision")) fail();
                    else callback.done(value, error, code);
                    return;
                }
                DIRECTORY.execute(() -> {
                    if (cancelled.get()) return;
                    try {
                        JSONObject result = pages.append(value);
                        main.post(() -> {
                            if (cancelled.get()) return;
                            if (owner != socket || !java.util.Objects.equals(version, epoch)) fail();
                            else if (result == null) fetch(pages.next());
                            else callback.done(result, null, null);
                        });
                    } catch (Exception invalid) {
                        main.post(this::fail);
                    }
                });
            });
        }

        void fail() {
            if (!cancelled.get()) callback.done(null, "目录分块失效，请刷新重试。", "SIDEBAR_CHANGED");
        }
    }

    private Runnable requestFrame(String method, JSONObject params, String operationId, boolean cancellable, DetailedResult complete) {
        Runnable noCancellation = () -> {};
        if (socket == null || state != State.ONLINE || !ready || config == null) {
            complete.done(null, "连接尚未就绪。", "NOT_SENT");
            return noCancellation;
        }
        if (pending.size() >= (cancellable ? 56 : 64)) {
            complete.done(null, "等待电脑返回上一批操作后再试。", "LOCAL_BUSY");
            return noCancellation;
        }
        String clientId = Json.string(params, "clientUserMessageId");
        String id = operationId != null ? operationId :
            (method.equals("turn/start") || method.equals("turn/steer")) && !clientId.isEmpty()
                ? clientId : UUID.randomUUID().toString();
        if (pending.containsKey(id)) {
            complete.done(null, "这条消息正在等待电脑确认。", "IN_FLIGHT");
            return noCancellation;
        }
        WebSocket target = socket;
        Runnable expiry = () -> {
            Pending expired = pending.remove(id);
            if (expired == null) return;
            expired.cancelled.set(true);
            expired.callback.done(null, "电脑回复超时。请先核对是否已执行。", "TIMEOUT");
            // A receipt or idempotent reservation timing out indicates that the upload link has stalled.
            if (target == socket && ("remote/attachment/status".equals(method) ||
                ("remote/attachment/start".equals(method) && params.has("uploadId")))) forceReconnect();
        };
        // File chunks already carry Base64. Repacking compressed binaries as gzip
        // plus another Base64 envelope wastes CPU on the desktop event loop.
        JSONObject plain = Json.of("id", id, "method", method, "params", params);
        boolean parallel = "remote/file/chunk".equals(method) && fileLanes != null &&
            fileLanes.active(params.optString("id"));
        try {
            if (duplex && "remote/file/open".equals(method)) plain.put("wideDownload", true);
            if (duplex && compactUpload && "remote/attachment/start".equals(method) && params.has("uploadId"))
                plain.put("uploadLanes", true);
            if (parallel || ("remote/file/open".equals(method) && !fileTicket.isEmpty())) plain.put("acceptLanes", 1);
            if ("remote/file/chunk".equals(method)) plain.put("acceptFile", "raw-v1");
            else plain.put("acceptCompression", "gzip");
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        if (epoch != null) {
            try { plain.put("epoch", epoch); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        SecretKeySpec key = config.wireKey;
        boolean raw = compactUpload && "remote/attachment/chunk".equals(method);
        boolean outgoing = raw && duplex && fileLanes != null && fileLanes.uploading(params.optString("uploadId"));
        boolean compress = gzip && !"remote/attachment/chunk".equals(method);
        Pending operation = new Pending(complete, expiry, method, new AtomicBoolean());
        pending.put(id, operation);
        // The bridge grants bulk reads 25 seconds. Leave time for the encrypted round trip as well.
        long timeout = switch (method) {
            case "thread/list", "thread/items/list", "thread/turns/list", "thread/timeline/list", "remote/history/conversation", "remote/sidebar/get" -> 32_000;
            case "remote/file/chunk" -> 45_000;
            case "remote/attachment/chunk" -> 32_000;
            case "remote/attachment/status" -> 8_000;
            default -> 18_000;
        };
        main.postDelayed(expiry, timeout);
        encryption.execute(() -> {
            if (operation.cancelled.get()) return;
            try {
                if (!raw && "remote/attachment/chunk".equals(method) && params.opt("uploadBytes") instanceof byte[] bytes) {
                    plain.put("params", Json.of("uploadId", params.getString("uploadId"), "offset", params.getInt("offset"),
                        "data", Base64.encodeToString(bytes, Base64.NO_WRAP)));
                }
                byte[] block = outgoing ? encryptBytes(WirePayload.encodeUpload(plain), key) : null;
                okio.ByteString binary = outgoing ? okio.ByteString.of(block) : null;
                String encrypted = outgoing ? null : raw ? sealBytes(WirePayload.encodeUpload(plain), key) : seal(plain, key, compress);
                // File reads and idempotent attachment blocks only. Never replay a turn or an approval.
                String rescue = parallel ? seal(Json.of("id", id, "method", method, "params", params,
                    "epoch", plain.optString("epoch", ""), "acceptFile", "raw-v1"), key, false) : null;
                Runnable send = () -> {
                    if (pending.get(id) != operation || operation.cancelled.get() || target != socket) return;
                    if (binary != null) {
                        Runnable fallback = () -> {
                            if (pending.get(id) != operation || operation.cancelled.get() || target != socket) return;
                            encryption.execute(() -> {
                                String wrapped = wrapEnvelope(block);
                                main.post(() -> {
                                    if (pending.get(id) == operation && !operation.cancelled.get() && target == socket &&
                                        !target.send(wrapped)) failUnsent(id, operation, "消息未能发送。");
                                });
                            });
                        };
                        if (fileLanes != null && fileLanes.send(binary)) fileLanes.rescue(operation, true, fallback);
                        else fallback.run();
                        return;
                    }
                    if (rescue != null && fileLanes != null) fileLanes.rescue(operation, false, () -> {
                        if (pending.get(id) == operation && !operation.cancelled.get() && target == socket) target.send(rescue);
                    });
                    if (!target.send(encrypted)) {
                        failUnsent(id, operation, "消息未能发送。");
                    } else if (BuildConfig.DEBUG) {
                        android.util.Log.d("CodexRemotePreview", "发送 " + method);
                    }
                };
                main.post(() -> {
                    if ((parallel || outgoing) && target == socket && fileLanes != null) fileLanes.whenReady(send);
                    else send.run();
                });
            } catch (WirePayload.TooLarge problem) {
                main.post(() -> failUnsent(id, operation, "文字与附件合计超过单次发送上限，请减少内容后重试。"));
            } catch (Exception problem) {
                main.post(() -> failUnsent(id, operation, "无法加密或发送这项操作。"));
            }
        });
        if (!cancellable) return noCancellation;
        return () -> {
            operation.cancelled.set(true);
            main.post(() -> {
                if (!pending.remove(id, operation)) return;
                main.removeCallbacksAndMessages(operation);
                main.removeCallbacks(expiry);
            });
        };
    }

    private void failUnsent(String id, Pending operation, String error) {
        if (pending.get(id) != operation) return;
        pending.remove(id);
        operation.cancelled.set(true);
        main.removeCallbacks(operation.expiry);
        operation.callback.done(null, error, "NOT_SENT");
    }

    private void lose(WebSocket ws, String detail, boolean retryable) {
        if (socket != ws || ws == null) return;
        detach("连接已断开。请在原会话核对待确认操作。");
        if (useBackupOnFailure(config != null && config.fallback != null, fallbackActive, retryable)) {
            fallbackActive = true;
            open();
            return;
        }
        if (!retryable) {
            setState(State.REJECTED, detail);
            return;
        }
        fallbackActive = false;
        setState(State.RETRYING, detail);
        long interval = Math.min(25_000L, 650L << Math.min(failures++, 6));
        main.postDelayed(retry, interval + RANDOM.nextInt(260));
    }

    private void detach(String error) {
        main.removeCallbacks(retry);
        main.removeCallbacks(handshake);
        main.removeCallbacks(probeTimeout);
        main.removeCallbacks(heartbeat);
        resetPrimaryProbe();
        WebSocket previous = socket;
        if (fileLanes != null) fileLanes.close();
        fileTicket = "";
        duplex = false;
        fileLanes = null;
        fileReceiver = null;
        socket = null;
        activeTarget = null;
        ready = false;
        lanProofSent = false;
        relayHeartbeat = false;
        gzip = false;
        probeStarted = -1;
        handoverProbe = false;
        consecutiveMissedProbes = 0;
        if (roundTrip >= 0) listener.onRoundTrip(-1);
        roundTrip = -1;
        lastFrameAt = 0;
        if (previous != null) {
            try { previous.close(1000, "client_reconnect"); } catch (Exception ignored) {}
            previous.cancel();
        }
        failPending(error);
    }

    private void failPending(String error) {
        var unsettled = new ArrayList<>(pending.values());
        pending.clear();
        for (Pending item : unsettled) {
            item.cancelled.set(true);
            main.removeCallbacks(item.expiry);
            main.removeCallbacksAndMessages(item);
            item.callback.done(null, error, "CONNECTION_LOST");
        }
    }

    void close() {
        detach("连接已关闭。");
        encryption.shutdownNow();
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    private void setState(State state, String detail) {
        if (this.state == state && state == State.ONLINE) return;
        if (state != State.ONLINE) compactUpload = false;
        this.state = state;
        listener.onState(state, detail);
    }

    static String seal(JSONObject frame, SecretKeySpec key, boolean gzip) throws Exception {
        return sealBytes(WirePayload.encode(frame, gzip), key);
    }

    private static String sealBytes(byte[] plain, SecretKeySpec key) throws Exception {
        return wrapEnvelope(encryptBytes(plain, key));
    }

    private static byte[] encryptBytes(byte[] plain, SecretKeySpec key) throws Exception {
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = CIPHERS.get();
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        byte[] encrypted = cipher.doFinal(plain);
        byte[] envelope = new byte[12 + encrypted.length];
        System.arraycopy(iv, 0, envelope, 0, 12);
        System.arraycopy(encrypted, 0, envelope, 12, encrypted.length);
        return envelope;
    }

    private static String wrapEnvelope(byte[] envelope) {
        return "{\"sealed\":\"" + Base64.encodeToString(envelope, Base64.NO_WRAP) + "\"}";
    }

    private static WirePayload.Decoded unseal(JSONObject frame, SecretKeySpec key) throws Exception {
        return unsealBytes(Base64.decode(frame.getString("sealed"), Base64.NO_WRAP), key);
    }

    private static WirePayload.Decoded unsealBytes(byte[] envelope, SecretKeySpec key) throws Exception {
        if (envelope.length < 29 || envelope.length > WirePayload.MAX_PLAIN_BYTES + 28) throw new IllegalArgumentException("Invalid envelope size");
        Cipher cipher = CIPHERS.get();
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, envelope, 0, 12));
        byte[] body = cipher.doFinal(envelope, 12, envelope.length - 12);
        return WirePayload.decodeSized(body);
    }
}
