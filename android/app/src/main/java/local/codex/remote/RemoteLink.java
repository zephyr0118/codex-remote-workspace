package local.codex.remote;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONObject;

import java.net.Proxy;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import okhttp3.ConnectionSpec;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public final class RemoteLink {
    public enum State {
        UNPAIRED, CONNECTING, PEER_OFFLINE, ONLINE, RETRYING, REJECTED
    }

    public interface Listener {
        void onState(State state, String detail);
        void onEvent(JSONObject event);
    }

    public interface Result {
        void done(JSONObject result, String error);
    }

    private record Pending(Result callback, Runnable expiry) {}

    private static final int LIMIT = 16 * 1024 * 1024;
    private static final long FOREGROUND_STALE_MS = 30_000;
    private static final long FOREGROUND_PROBE_MS = 1_500;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private final OkHttpClient http = new OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .pingInterval(20, TimeUnit.SECONDS).retryOnConnectionFailure(true).build();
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
    private final Runnable handshake = () -> lose(socket, "配对验证超时。", true);
    private final Runnable foregroundProbe = this::forceReconnect;
    private State state = State.UNPAIRED;
    private boolean ready;
    private boolean lanProofSent;
    private boolean relayHeartbeat;
    private boolean awaitingProbe;
    private long lastFrameAt;
    private int failures;
    private String epoch;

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
        this.epoch = null;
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

    void onNetworkAvailable() {
        if (state != State.UNPAIRED && state != State.REJECTED) forceReconnect();
    }

    void onForegroundResume() {
        if (state == State.RETRYING) {
            forceReconnect();
            return;
        }
        if (!ready || socket == null || awaitingProbe || SystemClock.elapsedRealtime() - lastFrameAt < FOREGROUND_STALE_MS) return;
        if (relayHeartbeat) {
            if (!socket.send(Json.of("type", "ping").toString())) {
                forceReconnect();
                return;
            }
        } else if (state == State.ONLINE) {
            call("remote/status", Json.of(), (ignored, error) -> {});
        } else {
            forceReconnect();
            return;
        }
        awaitingProbe = true;
        main.postDelayed(foregroundProbe, FOREGROUND_PROBE_MS);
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
        setState(State.CONNECTING, "正在连接服务器");
        if (config == null || socket != null) return;
        ConnectionConfig candidate = config;
        RelayEndpoint target = candidate.target;
        Request.Builder request = new Request.Builder().url(target.socketUrl());
        if (target.mode() != RelayEndpoint.Mode.TLS) request.header("Host", target.uri().getRawAuthority());
        socket = socketClient(target).newWebSocket(request.build(), new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                main.post(() -> {
                    if (ws != socket) {
                        ws.cancel();
                        return;
                    }
                    JSONObject hello = candidate.isLanEndpoint()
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
                    JSONObject decoded = encrypted ? unseal(frame, candidate.key) : frame;
                    main.post(() -> {
                        if (ws != socket) return;
                        lastFrameAt = SystemClock.elapsedRealtime();
                        if (awaitingProbe) {
                            awaitingProbe = false;
                            main.removeCallbacks(foregroundProbe);
                        }
                        receive(ws, decoded, encrypted);
                    });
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
        main.postDelayed(handshake, 12_000);
    }

    private void receive(WebSocket ws, JSONObject frame, boolean encrypted) {
        String type = Json.string(frame, "type");
        if (!encrypted) {
            switch (type) {
                case "challenge" -> {
                    if (!ready && config.isLanEndpoint()) answerLanChallenge(ws, Json.string(frame, "nonce"));
                }
                case "ready" -> {
                    if (config.isLanEndpoint() && !lanProofSent) {
                        lose(ws, "中转未启用局域网质询验证。", false);
                        return;
                    }
                    ready = true;
                    relayHeartbeat = frame.optBoolean("heartbeat");
                    failures = 0;
                    main.removeCallbacks(handshake);
                    setState(State.PEER_OFFLINE, "等待电脑上线");
                }
                case "peer" -> {
                    if (!ready) return;
                    if (frame.optBoolean("online")) setState(State.ONLINE, "电脑在线");
                    else {
                        failPending("电脑连接中断。请在原会话核对待确认的操作。");
                        setState(State.PEER_OFFLINE, "电脑暂未连接");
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
            if (frame.optBoolean("ok")) {
                Object result = frame.opt("result");
                item.callback.done(result instanceof JSONObject object ? object : Json.of("value", result), null);
            } else {
                item.callback.done(null, Json.first(Json.string(frame, "error"), "电脑拒绝了这项操作。"));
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
        if (socket == null || state != State.ONLINE || !ready || config == null) {
            complete.done(null, "连接尚未就绪。");
            return;
        }
        if (pending.size() >= 64) {
            complete.done(null, "等待电脑返回上一批操作后再试。");
            return;
        }
        String clientId = Json.string(params, "clientUserMessageId");
        String id = (method.equals("turn/start") || method.equals("turn/steer")) && !clientId.isEmpty()
            ? clientId : UUID.randomUUID().toString();
        if (pending.containsKey(id)) {
            complete.done(null, "这条消息正在等待电脑确认。");
            return;
        }
        Runnable expiry = () -> {
            Pending expired = pending.remove(id);
            if (expired != null) expired.callback.done(null, "电脑回复超时。请先核对是否已执行。");
        };
        JSONObject plain = Json.of("id", id, "method", method, "params", params);
        if (epoch != null) {
            try { plain.put("epoch", epoch); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        WebSocket target = socket;
        byte[] key = config.key;
        Pending operation = new Pending(complete, expiry);
        pending.put(id, operation);
        // The bridge grants bulk reads 25 seconds. Leave time for the encrypted round trip as well.
        long timeout = switch (method) {
            case "thread/list", "thread/items/list", "thread/turns/list", "thread/timeline/list", "remote/sidebar/get" -> 32_000;
            default -> 18_000;
        };
        main.postDelayed(expiry, timeout);
        encryption.execute(() -> {
            try {
                String encrypted = seal(plain, key);
                main.post(() -> {
                    if (pending.get(id) != operation || target != socket) return;
                    if (!target.send(encrypted)) {
                        failUnsent(id, operation, "消息未能发送。");
                    } else if (BuildConfig.DEBUG) {
                        android.util.Log.d("CodexRemotePreview", "发送 " + method);
                    }
                });
            } catch (PayloadTooLarge problem) {
                main.post(() -> failUnsent(id, operation, "文字与附件合计超过单次发送上限，请减少内容后重试。"));
            } catch (Exception problem) {
                main.post(() -> failUnsent(id, operation, "无法加密或发送这项操作。"));
            }
        });
    }

    private void failUnsent(String id, Pending operation, String error) {
        if (pending.get(id) != operation) return;
        pending.remove(id);
        main.removeCallbacks(operation.expiry);
        operation.callback.done(null, error);
    }

    private void lose(WebSocket ws, String detail, boolean retryable) {
        if (socket != ws || ws == null) return;
        detach("连接已断开。请在原会话核对待确认操作。");
        if (!retryable) {
            setState(State.REJECTED, detail);
            return;
        }
        setState(State.RETRYING, detail);
        long interval = Math.min(25_000L, 650L << Math.min(failures++, 6));
        main.postDelayed(retry, interval + RANDOM.nextInt(260));
    }

    private void detach(String error) {
        main.removeCallbacks(retry);
        main.removeCallbacks(handshake);
        main.removeCallbacks(foregroundProbe);
        WebSocket previous = socket;
        socket = null;
        ready = false;
        lanProofSent = false;
        relayHeartbeat = false;
        awaitingProbe = false;
        lastFrameAt = 0;
        if (previous != null) previous.cancel();
        failPending(error);
    }

    private void failPending(String error) {
        var unsettled = new ArrayList<>(pending.values());
        pending.clear();
        for (Pending item : unsettled) {
            main.removeCallbacks(item.expiry);
            item.callback.done(null, error);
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
        this.state = state;
        listener.onState(state, detail);
    }

    static String seal(JSONObject frame, byte[] key) throws Exception {
        byte[] plain = frame.toString().replace("\\/", "/").getBytes(StandardCharsets.UTF_8);
        if (plain.length > 680_000) throw new PayloadTooLarge();
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] encrypted = cipher.doFinal(plain);
        byte[] envelope = new byte[12 + encrypted.length];
        System.arraycopy(iv, 0, envelope, 0, 12);
        System.arraycopy(encrypted, 0, envelope, 12, encrypted.length);
        return "{\"sealed\":\"" + Base64.encodeToString(envelope, Base64.NO_WRAP) + "\"}";
    }

    private static final class PayloadTooLarge extends Exception {}

    static JSONObject unseal(JSONObject frame, byte[] key) throws Exception {
        byte[] envelope = Base64.decode(frame.getString("sealed"), Base64.NO_WRAP);
        if (envelope.length < 29) throw new IllegalArgumentException("Truncated envelope");
        Cipher cipher = Cipher.getInstance(ALGORITHM);
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, envelope, 0, 12));
        byte[] body = cipher.doFinal(envelope, 12, envelope.length - 12);
        return new JSONObject(new String(body, StandardCharsets.UTF_8));
    }
}
