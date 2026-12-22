package com.cream.launcher;

import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * Persistent Gemini Live client for PRISM DIVE.
 *
 * <p>Uses the Live Interactions WebSocket
 * ({@code wss://generativelanguage.googleapis.com/v1beta/interactions/live}):
 * one long-lived session streams 16 kHz PCM microphone audio and 1 FPS JPEG
 * screen frames up, and receives 24 kHz PCM model audio, rolling user/model
 * transcripts, asynchronous function calls and lifecycle events down. The same
 * transport powers {@code gemini-live-1} (turn-based, multilingual) and
 * {@code gemini-live-duplex-1} (continuous full-duplex audio-visual).</p>
 */
final class LiveDuplexClient {
    private static final String TAG = "PrismLiveDuplex";
    private static final String DEFAULT_WS_URL =
            "wss://generativelanguage.googleapis.com/v1beta/interactions/live";
    private static final long CONNECT_TIMEOUT_MS = 15_000L;
    private static final long RECONNECT_DELAY_MS = 320L;

    interface Callback {
        /** Session created (resumed=false) or reattached (resumed=true); ready for audio/video. */
        void onReady(boolean resumed);

        /** Server is draining the stream leg; the client will reconnect to the same interaction id. */
        void onReconnectNeeded();

        void onStatus(String status);

        void onAudioStart(String streamId);

        /** Decoded 24 kHz PCM16 mono audio. Called on the network thread for low latency. */
        void onAudioPcm(byte[] pcm);

        void onAudioStop(String streamId);

        /** Server VAD interrupted model output; flush buffered playback immediately. */
        void onInterrupted();

        void onTranscriptStart(String transcriptId, String source);

        /** Final incremental transcript delta (interim deltas are skipped). */
        void onTranscriptDelta(String transcriptId, String source, String text);

        void onTranscriptStop(String transcriptId, String source);

        void onFunctionCall(String callId, String name, JSONObject arguments);

        void onError(String message);

        void onClosed(String reason);
    }

    private final LiveAgentConfig.Config config;
    private final String systemInstruction;
    private final JSONArray tools;
    private final boolean duplex;
    private final boolean thinking;
    private final Callback callback;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient wsClient;
    private final ExecutorService videoSender;
    private final Map<String, String> transcriptSources = new HashMap<>();
    private final AtomicBoolean errorSent = new AtomicBoolean(false);

    private WebSocket socket;
    private int socketGen;
    private volatile boolean ready;
    private volatile boolean closed;
    private boolean closedNotified;
    private boolean reconnectScheduled;
    private String interactionId = "";
    private Runnable connectTimeout;

    LiveDuplexClient(LiveAgentConfig.Config config, String systemInstruction, JSONArray tools,
                     boolean thinking, Callback callback) {
        this.config = config;
        this.systemInstruction = systemInstruction == null ? "" : systemInstruction;
        this.tools = tools == null ? new JSONArray() : tools;
        this.duplex = config != null && config.isDuplex();
        this.thinking = thinking;
        this.callback = callback;
        this.wsClient = new OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
        this.videoSender = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "prism-live-video");
            t.setDaemon(true);
            return t;
        });
    }

    void connect() {
        main.post(() -> openSocket(false));
    }

    boolean isReady() {
        return ready && !closed;
    }

    boolean isDuplex() {
        return duplex;
    }

    boolean supportsText() {
        return !duplex;
    }

    // ------------------------------------------------------------------ connection

    private void openSocket(boolean reuseInteraction) {
        if (closed) return;
        ready = false;
        cancelConnectTimeout();
        final int gen = ++socketGen;
        WebSocket old = socket;
        socket = null;
        if (old != null) {
            try {
                old.close(1000, "reconnecting");
            } catch (Throwable ignored) {
            }
        }
        if (config == null || config.apiKey == null || config.apiKey.trim().isEmpty()
                || config.modelId == null || config.modelId.trim().isEmpty()) {
            notifyError("Live Provider 未配置完整（需要 API Key 与模型）");
            return;
        }
        String url = buildWsUrl(config.baseURL);
        Request request;
        try {
            request = new Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", config.apiKey.trim())
                    .header("User-Agent", "PRISM-DIVE/2.0 (Android; Gemini Live Interactions)")
                    .build();
        } catch (Throwable error) {
            notifyError("Live 地址无效：" + shortMessage(error));
            return;
        }
        final boolean reuse = reuseInteraction && !interactionId.isEmpty();
        WebSocket pending;
        try {
            pending = wsClient.newWebSocket(request, new WebSocketListener() {
                @Override
                public void onOpen(WebSocket webSocket, Response response) {
                    main.post(() -> {
                        if (closed || gen != socketGen) {
                            try {
                                webSocket.close(1000, null);
                            } catch (Throwable ignored) {
                            }
                            return;
                        }
                        sendInitialFrame(webSocket, gen, reuse);
                    });
                }

                @Override
                public void onMessage(WebSocket webSocket, String text) {
                    if (closed || gen != socketGen) return;
                    handleEvent(text, gen);
                }

                @Override
                public void onMessage(WebSocket webSocket, ByteString bytes) {
                    if (closed || gen != socketGen || bytes == null) return;
                    handleEvent(bytes.utf8(), gen);
                }

                @Override
                public void onClosing(WebSocket webSocket, int code, String reason) {
                    try {
                        webSocket.close(1000, null);
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                public void onClosed(WebSocket webSocket, int code, String reason) {
                    String text = "connection_closed:" + code
                            + (reason == null || reason.isEmpty() ? "" : " " + reason);
                    main.post(() -> handleSocketClosed(gen, text));
                }

                @Override
                public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                    String detail = t == null ? "network error" : String.valueOf(t.getMessage());
                    int status = response == null ? 0 : response.code();
                    if (status > 0) detail = "HTTP " + status + " " + detail;
                    final String finalDetail = detail;
                    main.post(() -> handleSocketFailure(gen, finalDetail));
                }
            });
        } catch (Throwable error) {
            notifyError("无法连接 Live 服务：" + shortMessage(error));
            return;
        }
        socket = pending;
        final int timeoutGen = gen;
        connectTimeout = () -> {
            if (!closed && timeoutGen == socketGen && !ready) {
                notifyError("连接超时，请检查网络或 Live Provider 配置");
                closeSocketInternal("timeout");
            }
        };
        main.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS);
    }

    private void sendInitialFrame(WebSocket ws, int gen, boolean reuse) {
        if (closed || gen != socketGen) return;
        try {
            JSONObject ev = new JSONObject();
            if (reuse) {
                ev.put("event_type", "interaction.connect");
                ev.put("id", interactionId);
            } else {
                ev.put("event_type", "interaction.create");
                ev.put("model", config.modelId);
                ev.put("store", false);
                ev.put("system_instruction", systemInstruction);
                if (tools.length() > 0) ev.put("tools", tools);
                JSONObject genCfg = new JSONObject();
                String level;
                if (duplex) {
                    level = thinking ? "medium" : "low";
                } else {
                    level = thinking ? "medium" : "minimal";
                }
                genCfg.put("thinking_level", level);
                JSONArray speech = new JSONArray();
                speech.put(new JSONObject()
                        .put("voice", duplex ? "Fola" : "Kore")
                        .put("language", duplex ? "en-US" : "zh-CN"));
                genCfg.put("speech_config", speech);
                genCfg.put("audio_config", new JSONObject()
                        .put("input_stream", "audio/pcm;rate=16000"));
                ev.put("generation_config", genCfg);
            }
            if (!ws.send(ev.toString())) {
                notifyError("Live 会话请求发送失败");
                closeSocketInternal("send_failed");
            } else {
                Log.i(TAG, (reuse ? "interaction.connect sent id=" + interactionId
                        : "interaction.create sent model=" + config.modelId)
                        + " duplex=" + duplex + " thinking=" + thinking);
            }
        } catch (Throwable error) {
            notifyError("构建 Live 会话失败：" + shortMessage(error));
            closeSocketInternal("build_failed");
        }
    }

    private void scheduleReconnect() {
        if (closed || reconnectScheduled) return;
        reconnectScheduled = true;
        main.postDelayed(() -> {
            reconnectScheduled = false;
            if (closed) return;
            openSocket(true);
        }, RECONNECT_DELAY_MS);
    }

    private void handleSocketClosed(int gen, String reason) {
        if (closed || gen != socketGen) return;
        ready = false;
        cancelConnectTimeout();
        notifyClosed(reason);
    }

    private void handleSocketFailure(int gen, String detail) {
        if (closed || gen != socketGen) return;
        ready = false;
        cancelConnectTimeout();
        notifyError("Live 连接失败：" + shortMessage(detail));
    }

    private void notifyError(String message) {
        main.post(() -> {
            if (closed || closedNotified || !errorSent.compareAndSet(false, true)) return;
            ready = false;
            cancelConnectTimeout();
            try {
                callback.onError(message);
            } catch (Throwable error) {
                Log.w(TAG, "Error callback failed", error);
            }
        });
    }

    private void notifyClosed(String reason) {
        main.post(() -> {
            if (closed || closedNotified || errorSent.get()) return;
            closedNotified = true;
            ready = false;
            cancelConnectTimeout();
            try {
                callback.onClosed(reason);
            } catch (Throwable error) {
                Log.w(TAG, "Closed callback failed", error);
            }
        });
    }

    private void closeSocketInternal(String reason) {
        ready = false;
        cancelConnectTimeout();
        socketGen++;
        WebSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close(1000, reason);
            } catch (Throwable ignored) {
            }
        }
    }

    private void cancelConnectTimeout() {
        if (connectTimeout != null) {
            main.removeCallbacks(connectTimeout);
            connectTimeout = null;
        }
    }

    // ------------------------------------------------------------------ server events

    private void handleEvent(String text, int gen) {
        if (text == null || text.isEmpty()) return;
        JSONObject ev;
        try {
            ev = new JSONObject(text);
        } catch (Throwable ignored) {
            return;
        }
        String type = ev.optString("event_type", "");
        if (type.isEmpty()) return;
        switch (type) {
            case "interaction.created": {
                interactionId = ev.optString("interaction_id", "");
                ready = true;
                cancelConnectTimeout();
                Log.i(TAG, "interaction.created id=" + interactionId + " model=" + config.modelId);
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onReady(false);
                });
                break;
            }
            case "interaction.connected": {
                ready = true;
                cancelConnectTimeout();
                Log.i(TAG, "interaction.connected id=" + interactionId);
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onReady(true);
                });
                break;
            }
            case "interaction.status_update": {
                String status = ev.optString("status", "");
                if (status.isEmpty()) break;
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onStatus(status);
                });
                break;
            }
            case "output.audio.start": {
                String streamId = ev.optString("stream_id", "");
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onAudioStart(streamId);
                });
                break;
            }
            case "output.audio.append": {
                if (closed) return;
                String data = ev.optString("data", "");
                if (data.isEmpty()) break;
                try {
                    byte[] pcm = Base64.decode(data, Base64.DEFAULT);
                    if (pcm.length > 0) callback.onAudioPcm(pcm);
                } catch (Throwable ignored) {
                }
                break;
            }
            case "output.audio.stop": {
                String streamId = ev.optString("stream_id", "");
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onAudioStop(streamId);
                });
                break;
            }
            case "output.interrupted": {
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onInterrupted();
                });
                break;
            }
            case "output.transcript.start": {
                String id = ev.optString("transcript_id", "");
                String source = ev.optString("source", "");
                if (source.isEmpty()) source = "model";
                if (!id.isEmpty()) transcriptSources.put(id, source);
                final String resolvedSource = source;
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onTranscriptStart(id, resolvedSource);
                });
                break;
            }
            case "output.transcript.delta": {
                if ("interim".equals(ev.optString("transcription_type", "final"))) break;
                String id = ev.optString("transcript_id", "");
                String delta = ev.optString("text", "");
                if (delta.isEmpty()) break;
                String source = transcriptSources.get(id);
                if (source == null || source.isEmpty()) {
                    source = ev.optString("source", "");
                    if (source.isEmpty()) source = "model";
                }
                final String resolvedSource = source;
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onTranscriptDelta(id, resolvedSource, delta);
                });
                break;
            }
            case "output.transcript.stop": {
                String id = ev.optString("transcript_id", "");
                String source = transcriptSources.remove(id);
                if (source == null || source.isEmpty()) {
                    source = ev.optString("source", "");
                    if (source.isEmpty()) source = "model";
                }
                final String resolvedSource = source;
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onTranscriptStop(id, resolvedSource);
                });
                break;
            }
            case "function_call": {
                String callId = ev.optString("call_id", "");
                String name = ev.optString("name", "");
                if (name.isEmpty()) break;
                JSONObject args = ev.optJSONObject("arguments");
                if (args == null) {
                    String rawArgs = ev.optString("arguments", "");
                    try {
                        args = rawArgs.trim().startsWith("{") ? new JSONObject(rawArgs) : new JSONObject();
                    } catch (Throwable ignored) {
                        args = new JSONObject();
                    }
                }
                final String finalCallId = callId;
                final String finalName = name;
                final JSONObject finalArgs = args;
                main.post(() -> {
                    if (!closed && gen == socketGen) callback.onFunctionCall(finalCallId, finalName, finalArgs);
                });
                break;
            }
            case "interaction.requires_reconnection": {
                if (closed || gen != socketGen) break;
                ready = false;
                Log.i(TAG, "interaction.requires_reconnection id=" + interactionId);
                main.post(() -> {
                    if (closed) return;
                    callback.onReconnectNeeded();
                    scheduleReconnect();
                });
                break;
            }
            case "interaction.completed":
            case "interaction.cancelled": {
                ready = false;
                cancelConnectTimeout();
                notifyClosed(type);
                break;
            }
            case "error": {
                JSONObject err = ev.optJSONObject("error");
                String message = err == null ? ev.optString("message", "Live 服务返回错误")
                        : err.optString("message", err.optString("code", "Live 服务返回错误"));
                Log.w(TAG, "server error: " + message);
                notifyError(message);
                closeSocketInternal("server_error");
                break;
            }
            default:
                // step.*, usage_update and other informational events are ignored.
                break;
        }
    }

    // ------------------------------------------------------------------ client actions

    /** Sends one 100 ms 16 kHz PCM16 mono chunk. Safe to call from the audio thread. */
    void sendAudioChunk(byte[] pcm) {
        if (closed || !ready || pcm == null || pcm.length == 0) return;
        WebSocket s = socket;
        if (s == null) return;
        try {
            JSONObject ev = new JSONObject();
            ev.put("event_type", "input.audio.append");
            ev.put("data", Base64.encodeToString(pcm, Base64.NO_WRAP));
            s.send(ev.toString());
        } catch (Throwable ignored) {
        }
    }

    /** Queues one JPEG screen frame for upload (base64 encoding happens off the main thread). */
    void sendVideoFrame(byte[] jpeg) {
        if (closed || jpeg == null || jpeg.length == 0) return;
        try {
            videoSender.execute(() -> {
                if (closed || !ready) return;
                WebSocket s = socket;
                if (s == null) return;
                try {
                    JSONObject ev = new JSONObject();
                    ev.put("event_type", "input.video.append");
                    ev.put("mime_type", "image/jpeg");
                    ev.put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP));
                    s.send(ev.toString());
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** Sends a discrete text turn (gemini-live-1 only; Duplex 1 rejects mid-session text). */
    boolean sendText(String text) {
        if (closed || !ready || duplex || text == null || text.trim().isEmpty()) return false;
        WebSocket s = socket;
        if (s == null) return false;
        try {
            JSONArray content = new JSONArray();
            content.put(new JSONObject().put("type", "text").put("text", text.trim()));
            JSONObject ev = new JSONObject();
            ev.put("event_type", "input");
            ev.put("content", content);
            return s.send(ev.toString());
        } catch (Throwable ignored) {
            return false;
        }
    }

    void sendFunctionResult(String callId, String name, JSONObject result, boolean isError) {
        if (closed || !ready || callId == null || name == null) return;
        WebSocket s = socket;
        if (s == null) return;
        try {
            JSONObject ev = new JSONObject();
            ev.put("event_type", "function_result");
            ev.put("call_id", callId);
            ev.put("name", name);
            ev.put("is_error", isError);
            ev.put("result", result == null ? new JSONObject() : result);
            s.send(ev.toString());
        } catch (Throwable error) {
            Log.w(TAG, "Unable to send function_result", error);
        }
    }

    void close() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            closeOnMain();
        } else {
            main.post(this::closeOnMain);
        }
    }

    private void closeOnMain() {
        if (closed) return;
        closed = true;
        closedNotified = true;
        ready = false;
        cancelConnectTimeout();
        socketGen++;
        WebSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                JSONObject ev = new JSONObject();
                ev.put("event_type", "interaction.cancel");
                s.send(ev.toString());
            } catch (Throwable ignored) {
            }
            try {
                s.close(1000, "session ended");
            } catch (Throwable ignored) {
            }
        }
        try {
            videoSender.shutdownNow();
        } catch (Throwable ignored) {
        }
        try {
            wsClient.dispatcher().executorService().shutdown();
            wsClient.connectionPool().evictAll();
        } catch (Throwable ignored) {
        }
    }

    static String buildWsUrl(String base) {
        String value = base == null ? "" : base.trim();
        if (value.isEmpty()) return DEFAULT_WS_URL;
        value = value.replaceAll("/+$", "");
        if (value.startsWith("https://")) value = "wss://" + value.substring("https://".length());
        else if (value.startsWith("http://")) value = "ws://" + value.substring("http://".length());
        if (value.endsWith("/interactions/live")) return value;
        if (value.endsWith("/v1beta")) return value + "/interactions/live";
        if (value.endsWith("/v1beta/interactions")) return value + "/live";
        return value + "/interactions/live";
    }

    private static String shortMessage(Throwable error) {
        if (error == null) return "unknown";
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) message = error.getClass().getSimpleName();
        return message.length() > 120 ? message.substring(0, 120) : message;
    }

    private static String shortMessage(String value) {
        if (value == null) return "";
        String clean = value.replace('\n', ' ').trim();
        return clean.length() > 120 ? clean.substring(0, 120) : clean;
    }
}
