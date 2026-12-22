package com.cream.launcher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Central real-time agent for PRISM DIVE.
 *
 * <p>Architecture (Gemini Live AV duplex):
 * microphone 16 kHz PCM + 1 FPS screen JPEG frames are streamed continuously
 * over a single persistent {@link LiveDuplexClient} WebSocket session; the
 * model's 24 kHz PCM audio is played immediately by {@link LiveAudioEngine}
 * with shallow buffering and barge-in flush. The model talks naturally and
 * drives the phone through two asynchronous function tools: {@code act}
 * (screen control / annotations via the compact DSL) and {@code get_screen}
 * (fresh accessibility tree with element ids). There are no turn-based
 * screenshot prompts, no local speech recognizer and no HTTP chat requests.</p>
 */
final class LiveAgentSession {
    private static final String TAG = "PrismLiveSession";

    static final int UI_CONNECTING = 0;
    static final int UI_LISTENING = 1;
    static final int UI_OBSERVING = 2;
    static final int UI_THINKING = 3;
    static final int UI_ACTING = 4;
    static final int UI_APPROVAL = 5;
    static final int UI_PAUSED = 6;
    static final int UI_ERROR = 7;

    private static final long APPROVAL_TIMEOUT_SECONDS = 25L;
    private static final long FRAME_SEND_INTERVAL_MS = 980L;
    private static final long FRAME_TICK_MS = 1000L;
    private static final int TOOL_OUTLINE_MAX_CHARS = 5200;
    private static final int MAX_RECONNECT_ATTEMPTS = 2;

    private static volatile LiveAgentSession current;

    // ------------------------------------------------------------------ statics

    static synchronized LiveAgentSession ensure(Context context) {
        if (current == null) {
            current = new LiveAgentSession(context.getApplicationContext());
        }
        return current;
    }

    @Nullable
    static LiveAgentSession current() {
        return current;
    }

    static boolean isSessionActive() {
        LiveAgentSession s = current;
        return s != null && s.active;
    }

    static void reloadConfigFromPrefs() {
        LiveAgentSession s = current;
        if (s == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) s.reloadConfig();
        else s.main.post(s::reloadConfig);
    }

    static void onAccessibilityConnected() {
        LiveAgentSession s = current;
        if (s != null && s.active) {
            s.main.postDelayed(LiveHudOverlay::onSessionStarted, 260L);
        }
    }

    static void onAccessibilityDisconnected(Context context) {
        LiveAgentSession s = current;
        if (s != null && s.active) {
            s.stopByUser("accessibility_lost");
        } else {
            LiveSessionService.stop(context);
        }
    }

    static void onForegroundPackageChanged(String packageName) {
        LiveAgentSession s = current;
        if (s == null || !s.active || packageName == null) return;
        s.main.post(() -> s.handleForegroundPackage(packageName));
    }

    static void onHumanTouch(String packageName) {
        LiveAgentSession s = current;
        if (s == null || !s.active) return;
        s.main.post(() -> s.handleHumanTouch(packageName));
    }

    static void onScreenInteractive(boolean interactive) {
        LiveAgentSession s = current;
        if (s == null || !s.active) return;
        s.main.post(() -> s.setScreenInteractive(interactive));
    }

    static void onHudPanelChanged(boolean expanded) {
        // The panel is an accessibility overlay; screen streaming continues because
        // window screenshots exclude accessibility overlays.
    }

    static void setOwnUiForeground(boolean own) {
        LiveAgentSession s = current;
        if (s != null) s.main.post(() -> s.applyOwnUiForeground(own));
    }

    // ------------------------------------------------------------------ fields

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Deque<String> history = new ArrayDeque<>();
    private final Map<String, String> transcriptTexts = new HashMap<>();

    private volatile boolean active;
    private volatile LiveAgentConfig.Config config = new LiveAgentConfig.Config();
    private LiveScreenSource screen;
    private volatile LiveDuplexClient duplex;
    private volatile LiveAudioEngine audio;
    private ExecutorService actionExecutor;
    private AgentRun mirror;
    private String taskId = "";
    private boolean titleFromUser = false;

    private volatile int mode = LiveAgentConfig.MODE_DRIVE;
    private volatile boolean annotationsEnabled = true;
    private volatile boolean proactiveEnabled = true;
    private volatile boolean speakerEnabled = true;
    private volatile boolean thinkingEnabled = false;
    private volatile boolean micMuted = false;

    private volatile int uiState = UI_CONNECTING;
    private volatile String companionText = "我在。直接说话，我会边看屏边帮你。";
    private String userText = "";
    private String partialText = "";
    private volatile String statusDetail = "";
    private volatile String errorText = "";
    private volatile String audioNotice = "";
    private volatile String latencyState = "连接中";
    private volatile boolean connected = false;

    private volatile String foregroundPackage = "";
    private volatile String lastContextApp = "";
    private volatile int lastContextNodes = 0;
    private long lastFrameUiNotifyAt = 0L;
    private long lastFrameSentAt = 0L;
    private volatile String lastPresentedHash = "";
    private volatile String lastTypedEid = "";
    private volatile String lastTypedSnapshotHash = "";

    private volatile boolean ownUiForeground = false;
    private volatile boolean screenInteractive = true;

    private volatile boolean modelSpeaking = false;
    private volatile boolean serverBusy = false;
    private volatile int audioBytesReceived = 0;
    private volatile int pendingToolCalls = 0;
    private volatile boolean approvalPending = false;
    private volatile String approvalText = "";
    private volatile boolean approvalDecision = false;
    private volatile CountDownLatch pendingApprovalLatch;
    private volatile int actionEpoch = 0;
    private volatile long suppressHumanTouchUntil = 0L;

    private boolean reconnectScheduled = false;
    private int reconnectAttempts = 0;
    private Runnable reconnectRunnable;

    private final Runnable frameTicker = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            try {
                LiveDuplexClient c = duplex;
                if (screen != null && c != null && c.isReady()
                        && !ownUiForeground && screenInteractive) {
                    screen.requestCaptureNow(true);
                }
            } catch (Throwable error) {
                Log.w(TAG, "Frame tick failed", error);
            }
            if (active) main.postDelayed(this, FRAME_TICK_MS);
        }
    };

    private final LiveDuplexClient.Callback duplexCallback = new LiveDuplexClient.Callback() {
        @Override
        public void onReady(boolean resumed) {
            if (!active) return;
            connected = true;
            reconnectAttempts = 0;
            reconnectScheduled = false;
            audioNotice = "";
            errorText = "";
            Log.i(TAG, "Live ready resumed=" + resumed + " model=" + config.modelId
                    + " duplex=" + config.isDuplex());
            latencyState = config.isDuplex() ? "全双工 · 音视频" : "Live · 音视频";
            if (!resumed) {
                statusDetail = config.isDuplex()
                        ? "已连接 · 全双工实时音视频 · 直接说话"
                        : "已连接 · 实时音视频 · 直接说话或打字";
                companionText = "我在。直接说你要做什么，我会边看边帮你。";
                if (mirror != null) mirror.appendLiveCompanion(companionText);
                LiveDuplexClient c = duplex;
                if (c != null && !c.isDuplex()) {
                    c.sendText("（系统）实时会话已建立。请用一句很短的中文向用户打招呼，并说明你能看屏、听语音和帮忙操作；不要调用工具。");
                }
            } else {
                statusDetail = "Live 连接已恢复 · 继续直接说话";
            }
            updateMediaPolicy();
            refreshUiState();
            if (screen != null) screen.requestCaptureNow(true);
            notifyState();
        }

        @Override
        public void onReconnectNeeded() {
            if (!active) return;
            connected = false;
            statusDetail = "Live 服务要求重连，正在恢复会话…";
            latencyState = "重连中";
            refreshUiState();
            notifyHudOnly();
        }

        @Override
        public void onStatus(String status) {
            if (!active) return;
            if ("in_progress".equals(status) || "requires_action".equals(status)) {
                serverBusy = true;
            } else if ("idle".equals(status) || "completed".equals(status)
                    || "failed".equals(status) || "cancelled".equals(status)) {
                serverBusy = false;
                if ("idle".equals(status)) modelSpeaking = false;
            }
            refreshUiState();
            notifyHudOnly();
        }

        @Override
        public void onAudioStart(String streamId) {
            if (!active) return;
            modelSpeaking = true;
            refreshUiState();
            notifyHudOnly();
        }

        @Override
        public void onAudioPcm(byte[] pcm) {
            LiveAudioEngine engine = audio;
            if (!active || engine == null || pcm == null || pcm.length == 0) return;
            int before = audioBytesReceived;
            int now = before + pcm.length;
            audioBytesReceived = now;
            if (before == 0 || (before < 48000 && now >= 48000)) {
                Log.i(TAG, "model audio bytes=" + now + " speaker=" + speakerEnabled);
            }
            engine.playPcm(pcm);
        }

        @Override
        public void onAudioStop(String streamId) {
            if (!active) return;
            modelSpeaking = false;
            refreshUiState();
            notifyHudOnly();
        }

        @Override
        public void onInterrupted() {
            if (!active) return;
            LiveAudioEngine engine = audio;
            if (engine != null) engine.flushPlayback();
            modelSpeaking = false;
            statusDetail = "听到你说话了 · 我在听";
            refreshUiState();
            notifyHudOnly();
        }

        @Override
        public void onTranscriptStart(String transcriptId, String source) {
            if (!active) return;
            transcriptTexts.put(transcriptId, "");
            if ("user".equals(source)) partialText = "";
            notifyHudOnly();
        }

        @Override
        public void onTranscriptDelta(String transcriptId, String source, String text) {
            if (!active || transcriptId == null || text == null || text.isEmpty()) return;
            String previous = transcriptTexts.get(transcriptId);
            if (previous == null) previous = "";
            String now = previous + text;
            transcriptTexts.put(transcriptId, now);
            if ("user".equals(source)) {
                partialText = now;
            } else {
                companionText = now;
            }
            notifyHudOnly();
        }

        @Override
        public void onTranscriptStop(String transcriptId, String source) {
            if (!active) return;
            String text = transcriptTexts.remove(transcriptId);
            if (text == null) text = "";
            text = text.trim();
            Log.i(TAG, "transcript stop source=" + source + " text=" + clip(text, 140));
            if ("user".equals(source)) {
                partialText = "";
                if (text.isEmpty()) {
                    notifyHudOnly();
                    return;
                }
                userText = text;
                remember("用户: " + clip(text, 90));
                if (mirror != null) {
                    mirror.appendLiveUser(text);
                    if (!titleFromUser) {
                        titleFromUser = true;
                        mirror.retitle(HistoryLabels.prefix("【实时】",
                                clip(text.replace('\n', ' '), 28), "实时接管"));
                    }
                }
                statusDetail = "听到你了 · 正在回应…";
            } else {
                if (text.isEmpty()) {
                    notifyHudOnly();
                    return;
                }
                companionText = text;
                remember("棱跃: " + clip(text, 90));
                if (mirror != null) mirror.appendLiveCompanion(text);
            }
            notifyState();
        }

        @Override
        public void onFunctionCall(String callId, String name, JSONObject arguments) {
            if (!active || name == null || name.isEmpty()) return;
            Log.i(TAG, "function_call name=" + name + " args=" + clip(String.valueOf(arguments), 180));
            pendingToolCalls++;
            refreshUiState();
            statusDetail = "act".equals(name) ? "正在执行屏幕操作…" : "正在读取屏幕…";
            notifyState();
            ExecutorService executor = actionExecutor;
            if (executor == null || executor.isShutdown()) {
                pendingToolCalls = Math.max(0, pendingToolCalls - 1);
                LiveDuplexClient c = duplex;
                if (c != null) {
                    JSONObject err = errorJson("inactive", "实时会话正在结束");
                    c.sendFunctionResult(callId, name, err, true);
                }
                refreshUiState();
                return;
            }
            ToolTask task = new ToolTask();
            task.callId = callId;
            task.name = name;
            task.args = arguments == null ? new JSONObject() : arguments;
            task.epoch = actionEpoch;
            try {
                executor.execute(() -> runToolTask(task));
            } catch (Throwable error) {
                pendingToolCalls = Math.max(0, pendingToolCalls - 1);
                Log.w(TAG, "Unable to schedule tool call", error);
                refreshUiState();
            }
        }

        @Override
        public void onError(String message) {
            if (!active) return;
            scheduleReconnect(message == null ? "Live 连接异常" : message);
        }

        @Override
        public void onClosed(String reason) {
            if (!active) return;
            scheduleReconnect("Live 连接已断开");
        }
    };

    private LiveAgentSession(Context app) {
        this.app = app;
        this.taskId = "live-" + System.currentTimeMillis();
    }

    // ------------------------------------------------------------------ lifecycle

    void attachScreenSource(LiveScreenSource source) {
        this.screen = source;
    }

    boolean isRunning() {
        return active;
    }

    void begin() {
        if (active) return;
        active = true;
        config = LiveAgentConfig.resolve(app);
        loadPreferences();
        actionExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "prism-live-tools");
            t.setDaemon(true);
            return t;
        });
        audio = new LiveAudioEngine(app, new LiveAudioEngine.Listener() {
            @Override
            public void onInputChunk(byte[] pcm16, int length) {
                LiveDuplexClient c = duplex;
                if (active && c != null && pcm16 != null) c.sendAudioChunk(pcm16);
            }

            @Override
            public void onAudioError(String message) {
                if (!active) return;
                audioNotice = message == null ? "" : message;
                notifyHudOnly();
            }
        });
        audio.setPlaybackEnabled(speakerEnabled);
        audio.setMaxQueueBytes(config.isDuplex()
                ? LiveAudioEngine.MAX_QUEUE_BYTES_DUPLEX : LiveAudioEngine.MAX_QUEUE_BYTES_LIVE);
        audio.start();

        behaviorIfLocked();
        companionText = "我在。直接说你要做什么，我会边看边帮你。";
        AgentRuntime runtime = AgentRuntime.get(app);
        mirror = runtime.getOrCreateRun(taskId, "");
        mirror.beginLiveMirror("");
        mirror.appendLiveCompanion(companionText);
        LiveAnnotationOverlay.setVisible(false);
        updateMediaPolicy();
        uiState = UI_CONNECTING;
        statusDetail = "正在连接 Gemini Live…";
        latencyState = "连接中";
        connectDuplex("正在连接 Gemini Live…");
        main.postDelayed(frameTicker, 500L);
        if (CreamAccessibilityService.get() != null) {
            main.postDelayed(LiveHudOverlay::onSessionStarted, 120L);
        }
        notifyState();
    }

    private void behaviorIfLocked() {
        try {
            android.app.KeyguardManager km = (android.app.KeyguardManager)
                    app.getSystemService(Context.KEYGUARD_SERVICE);
            if (km != null && km.isKeyguardLocked()) {
                screenInteractive = false;
                ownUiForeground = false;
            }
        } catch (Throwable ignored) {
        }
    }

    private void loadPreferences() {
        android.content.SharedPreferences prefs = LiveAgentConfig.prefs(app);
        mode = prefs.getInt(LiveAgentConfig.PREF_LAST_MODE, LiveAgentConfig.MODE_DRIVE)
                == LiveAgentConfig.MODE_GUIDE ? LiveAgentConfig.MODE_GUIDE : LiveAgentConfig.MODE_DRIVE;
        annotationsEnabled = prefs.getBoolean(LiveAgentConfig.PREF_ANNOTATIONS, true);
        proactiveEnabled = prefs.getBoolean(LiveAgentConfig.PREF_PROACTIVE, true);
        speakerEnabled = prefs.getBoolean(LiveAgentConfig.PREF_SPEAKER, true);
        thinkingEnabled = prefs.getBoolean(LiveAgentConfig.PREF_THINKING, false);
        micMuted = false;
    }

    private void closeDuplex() {
        LiveDuplexClient c = duplex;
        duplex = null;
        connected = false;
        modelSpeaking = false;
        serverBusy = false;
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private void cancelReconnect() {
        if (reconnectRunnable != null) {
            main.removeCallbacks(reconnectRunnable);
            reconnectRunnable = null;
        }
        reconnectScheduled = false;
    }

    private void scheduleReconnect(String reason) {
        if (!active) return;
        closeDuplex();
        if (reconnectScheduled) return;
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            errorText = reason == null ? "Live 连接异常" : reason;
            statusDetail = errorText;
            latencyState = "连接异常";
            uiState = UI_ERROR;
            notifyState();
            return;
        }
        reconnectAttempts++;
        reconnectScheduled = true;
        errorText = reason == null ? "Live 连接异常" : reason;
        statusDetail = errorText + " · 正在重连…";
        latencyState = "重连中";
        uiState = UI_CONNECTING;
        notifyState();
        reconnectRunnable = () -> {
            reconnectRunnable = null;
            reconnectScheduled = false;
            if (active) connectDuplex("正在重新连接 Gemini Live…");
        };
        main.postDelayed(reconnectRunnable, 1400L);
    }

    private void connectDuplex(String reason) {
        if (!active) return;
        cancelReconnect();
        closeDuplex();
        config = LiveAgentConfig.resolve(app);
        errorText = "";
        audioNotice = "";
        if (!config.hasKey()) {
            errorText = keyMissingMessage();
            statusDetail = "等待配置 Live Provider Key";
            latencyState = "未配置";
            uiState = UI_ERROR;
            notifyState();
            return;
        }
        if (!config.hasModel()) {
            errorText = noModelMessage();
            statusDetail = "等待选择 Live 模型";
            latencyState = "未配置";
            uiState = UI_ERROR;
            notifyState();
            return;
        }
        if (!config.isGoogle()) {
            errorText = "Live 实时音视频双工仅支持 Google Live Provider（Gemini Live API）。请在 设置 → Live Provider 使用 Google。";
            statusDetail = "Live Provider 配置不支持";
            latencyState = "未连接";
            uiState = UI_ERROR;
            notifyState();
            return;
        }
        if (!isLiveModel(config.modelId)) {
            errorText = "当前模型 " + config.modelId + " 不是 Gemini Live 实时模型，请在 设置 → Live Provider 启用 gemini-live-1 或 gemini-live-duplex-1。";
            statusDetail = "请选择 Live 模型";
            latencyState = "未连接";
            uiState = UI_ERROR;
            notifyState();
            return;
        }
        errorText = "";
        connected = false;
        modelSpeaking = false;
        serverBusy = false;
        audioBytesReceived = 0;
        uiState = UI_CONNECTING;
        statusDetail = reason == null || reason.isEmpty() ? "正在连接 Gemini Live…" : reason;
        latencyState = "连接中";
        if (audio != null) {
            audio.setMaxQueueBytes(config.isDuplex()
                    ? LiveAudioEngine.MAX_QUEUE_BYTES_DUPLEX : LiveAudioEngine.MAX_QUEUE_BYTES_LIVE);
            audio.setPlaybackEnabled(speakerEnabled);
        }
        LiveDuplexClient client = new LiveDuplexClient(config, buildLiveInstructions(), buildTools(),
                thinkingEnabled, duplexCallback);
        duplex = client;
        client.connect();
        notifyState();
    }

    private void reloadConfig() {
        if (!active) return;
        LiveAgentConfig.Config old = config;
        LiveAgentConfig.Config fresh = LiveAgentConfig.resolve(app);
        boolean oldHasKey = old != null && old.hasKey();
        boolean oldHasModel = old != null && old.hasModel();
        String oldKey = old == null ? "" : clean(old.apiKey);
        String oldModel = old == null ? "" : clean(old.modelId);
        boolean keyChanged = !oldKey.equals(clean(fresh.apiKey));
        boolean modelChanged = !oldModel.equals(clean(fresh.modelId));
        boolean availabilityChanged = oldHasKey != fresh.hasKey() || oldHasModel != fresh.hasModel();
        config = fresh;
        if (!fresh.hasKey() || !fresh.hasModel() || !fresh.isGoogle() || !isLiveModel(fresh.modelId)) {
            cancelReconnect();
            actionEpoch++;
            resolveApprovalInternal(false);
            closeDuplex();
            latencyState = "未连接";
            if (!fresh.hasKey()) {
                errorText = keyMissingMessage();
                statusDetail = "等待配置 Live Provider Key";
            } else if (!fresh.hasModel()) {
                errorText = noModelMessage();
                statusDetail = "等待选择 Live 模型";
            } else if (!fresh.isGoogle()) {
                errorText = "Live 实时音视频双工仅支持 Google Live Provider（Gemini Live API）。";
                statusDetail = "Live Provider 配置不支持";
            } else {
                errorText = "当前模型 " + fresh.modelId + " 不是 Gemini Live 实时模型，请选择 gemini-live-1 或 gemini-live-duplex-1。";
                statusDetail = "请选择 Live 模型";
            }
            uiState = UI_ERROR;
            notifyState();
            return;
        }
        if (keyChanged || modelChanged || availabilityChanged) {
            if (modelChanged && oldHasModel) {
                companionText = "已切换到 " + fresh.modelLabel + "。";
                remember("棱跃: " + companionText);
                if (mirror != null) mirror.appendLiveCompanion(companionText);
            } else if (!oldHasKey && fresh.hasKey()) {
                companionText = "已接上 " + fresh.modelLabel + "，准备好了。";
                if (mirror != null) mirror.appendLiveCompanion(companionText);
            }
            connectDuplex(modelChanged
                    ? "已切换模型 · 正在连接 " + fresh.modelLabel + "…"
                    : "正在重新连接 Gemini Live…");
            notifyState();
        } else {
            if (uiState == UI_ERROR && connected) {
                errorText = "";
                refreshUiState();
            }
            notifyHudOnly();
        }
    }

    private static String keyMissingMessage() {
        return "Live Provider 未配置 API Key。请在 设置 → Live Provider 填写 Google AI Studio (Gemini) API Key，或点「填写 Key」。";
    }

    private static String noModelMessage() {
        return "未选择 Live 模型。请点 HUD 的模型名称选择 Gemini Live 1 / Gemini Live Duplex 1，或在 设置 → Live Provider 中启用 Live 模型。";
    }

    void onServiceDestroyed() {
        if (active) stopInternal("service_destroyed", false, false);
    }

    void failFromService(String message) {
        errorText = message == null ? "实时服务启动失败" : message;
        statusDetail = errorText;
        uiState = UI_ERROR;
        notifyHudOnly();
        stopInternal("service_failed", false, false);
    }

    void forceStopForReplacement() {
        stopInternal("replaced", false, false);
    }

    void stopByUser(String reason) {
        stopInternal(reason == null ? "user_stop" : reason, true, true);
    }

    private void stopInternal(String reason, boolean requestServiceStop, boolean userStopped) {
        if (!active && current != this) {
            if (requestServiceStop) LiveSessionService.stop(app);
            return;
        }
        boolean wasActive = active;
        active = false;
        main.removeCallbacks(frameTicker);
        cancelReconnect();
        actionEpoch++;
        resolveApprovalInternal(false);
        closeDuplex();
        if (actionExecutor != null) {
            List<Runnable> dropped = actionExecutor.shutdownNow();
            if (!dropped.isEmpty()) Log.d(TAG, "Dropped queued tool calls: " + dropped.size());
        }
        LiveAudioEngine engine = audio;
        audio = null;
        if (engine != null) {
            try {
                engine.stop();
            } catch (Throwable ignored) {
            }
        }
        if (screen != null) {
            try {
                screen.stop();
            } catch (Throwable ignored) {
            }
        }
        pendingToolCalls = 0;
        approvalPending = false;
        approvalText = "";
        pendingApprovalLatch = null;
        if (mirror != null) {
            try {
                mirror.finishLiveMirror(userStopped ? (reason == null ? "stopped" : reason) : "done",
                        companionText);
            } catch (Throwable ignored) {
            }
            mirror = null;
        }
        if (current == this) current = null;
        LiveAnnotationOverlay.clear();
        LiveAnnotationOverlay.setVisible(false);
        LiveHudOverlay.onSessionEnded();
        if (requestServiceStop) LiveSessionService.stop(app);
        Log.i(TAG, "Live session ended: " + reason + " (wasActive=" + wasActive + ")");
    }

    // ------------------------------------------------------------------ HUD state

    int getUiState() {
        return uiState;
    }

    String statusLabel() {
        switch (uiState) {
            case UI_LISTENING:
                return "正在看屏 · 在听";
            case UI_OBSERVING:
                return "陪伴观察中";
            case UI_THINKING:
                return "正在回应";
            case UI_ACTING:
                return "正在操作";
            case UI_APPROVAL:
                return "等你确认";
            case UI_PAUSED:
                return "已暂停";
            case UI_ERROR:
                return needsConfig() ? "待配置" : "连接异常";
            case UI_CONNECTING:
            default:
                return "连接中";
        }
    }

    String capsuleLabel() {
        if ((uiState == UI_LISTENING || uiState == UI_PAUSED)
                && companionText != null && !companionText.trim().isEmpty()) {
            return clip(companionText, 26);
        }
        return statusLabel();
    }

    String modelLine() {
        return config == null ? "未选择模型 · Live Provider" : config.displayName();
    }

    String currentModelId() {
        return config == null ? "" : config.modelId;
    }

    int getMode() {
        return mode;
    }

    boolean isAnnotationsEnabled() {
        return annotationsEnabled;
    }

    boolean isProactiveEnabled() {
        return proactiveEnabled;
    }

    boolean isSpeakerEnabled() {
        return speakerEnabled;
    }

    boolean isThinkingEnabled() {
        return thinkingEnabled;
    }

    boolean needsKey() {
        return config == null || !config.hasKey();
    }

    boolean needsConfig() {
        return config == null || !config.available() || !config.isGoogle() || !isLiveModel(config.modelId);
    }

    String getUserText() {
        return userText == null ? "" : userText;
    }

    String getCompanionText() {
        return companionText == null ? "" : companionText;
    }

    String getPartialText() {
        return partialText == null ? "" : partialText;
    }

    String getErrorText() {
        return errorText == null ? "" : errorText;
    }

    boolean isApprovalPending() {
        return approvalPending;
    }

    String getApprovalText() {
        return approvalText == null ? "" : approvalText;
    }

    boolean isTurnActive() {
        return modelSpeaking || serverBusy || pendingToolCalls > 0 || approvalPending;
    }

    boolean isVoiceActive() {
        return !micMuted;
    }

    String getMicLabel() {
        if (micMuted) return "语音 关";
        return "语音 开";
    }

    String detailLine() {
        String d = statusDetail == null ? "" : statusDetail;
        if (approvalPending && approvalText != null && !approvalText.isEmpty()) {
            d = "等待确认：" + approvalText;
        } else if (audioNotice != null && !audioNotice.isEmpty()) {
            d = d.isEmpty() ? audioNotice : d + " · " + audioNotice;
        }
        return d;
    }

    String latencyLabel() {
        return latencyState == null ? "" : latencyState;
    }

    String contextLine() {
        String pkg = foregroundPackage == null ? "" : foregroundPackage;
        boolean sameAsContext = pkg.equals(lastContextApp);
        String label = lastContextApp != null && !lastContextApp.isEmpty() ? lastContextApp : pkg;
        if (label == null || label.isEmpty()) label = "等待画面";
        StringBuilder sb = new StringBuilder(label);
        LiveScreenSource.Frame frame = screen == null ? null : screen.latest();
        if (frame != null) {
            sb.append(" · 画面 ").append(Math.min(9999L, frame.ageMs())).append("ms");
        } else {
            sb.append(" · 等待首帧");
        }
        if (lastContextNodes > 0) sb.append(" · ").append(lastContextNodes).append(" 节点");
        if (active && !connected) sb.append(" · 连接中");
        if (ownUiForeground || !screenInteractive) sb.append(" · 已暂停");
        if (LiveSafety.isSensitivePackage(pkg)) sb.append(" · 敏感界面仅陪伴");
        if (frame != null && frame.dark) sb.append(" · 画面不可见");
        return sb.toString();
    }

    /** HUD is refreshed at most every ~150 ms by LiveHudOverlay; this is a cheap flag bump. */
    private void notifyHudOnly() {
        LiveHudOverlay.notifySessionChanged();
    }

    private void notifyState() {
        LiveHudOverlay.notifySessionChanged();
        LiveSessionService.updateStatus(statusLabel());
    }

    private void refreshUiState() {
        if (!active) return;
        if (approvalPending) {
            uiState = UI_APPROVAL;
            return;
        }
        if (!screenInteractive || ownUiForeground) {
            uiState = UI_PAUSED;
            return;
        }
        if (uiState == UI_ERROR && !connected && errorText != null && !errorText.isEmpty()) return;
        if (pendingToolCalls > 0) {
            uiState = UI_ACTING;
            return;
        }
        if (modelSpeaking || serverBusy) {
            uiState = UI_THINKING;
            return;
        }
        if (connected) {
            uiState = UI_LISTENING;
            return;
        }
        uiState = UI_CONNECTING;
    }

    // ------------------------------------------------------------------ preference actions

    void setMode(int newMode) {
        main.post(() -> applyMode(newMode, true));
    }

    private void applyMode(int newMode, boolean announce) {
        int next = newMode == LiveAgentConfig.MODE_GUIDE
                ? LiveAgentConfig.MODE_GUIDE : LiveAgentConfig.MODE_DRIVE;
        mode = next;
        LiveAgentConfig.prefs(app).edit()
                .putInt(LiveAgentConfig.PREF_LAST_MODE, next).apply();
        if (announce) {
            statusDetail = next == LiveAgentConfig.MODE_GUIDE
                    ? "讲解模式 · 只注释和讲解，不直接操作"
                    : "操控模式 · 直接操作 + 陪伴注释";
            notifyState();
        }
    }

    void toggleAnnotations() {
        annotationsEnabled = !annotationsEnabled;
        LiveAgentConfig.prefs(app).edit()
                .putBoolean(LiveAgentConfig.PREF_ANNOTATIONS, annotationsEnabled).apply();
        if (!annotationsEnabled) LiveAnnotationOverlay.clear();
        updateMediaPolicy();
        statusDetail = annotationsEnabled ? "陪伴注释已开启" : "陪伴注释已关闭";
        notifyState();
    }

    void toggleProactive() {
        proactiveEnabled = !proactiveEnabled;
        LiveAgentConfig.prefs(app).edit()
                .putBoolean(LiveAgentConfig.PREF_PROACTIVE, proactiveEnabled).apply();
        statusDetail = proactiveEnabled ? "主动陪伴已开启" : "主动陪伴已关闭";
        if (active && connected) {
            connectDuplex((proactiveEnabled ? "主动陪伴已开启" : "主动陪伴已关闭") + " · 正在重连 Gemini Live…");
        } else {
            notifyState();
        }
    }

    void toggleSpeaker() {
        speakerEnabled = !speakerEnabled;
        LiveAgentConfig.prefs(app).edit()
                .putBoolean(LiveAgentConfig.PREF_SPEAKER, speakerEnabled).apply();
        LiveAudioEngine engine = audio;
        if (engine != null) {
            engine.setPlaybackEnabled(speakerEnabled);
            if (!speakerEnabled) engine.flushPlayback();
        }
        statusDetail = speakerEnabled ? "语音播放已开启" : "语音播放已关闭";
        notifyState();
    }

    void toggleThinking() {
        thinkingEnabled = !thinkingEnabled;
        LiveAgentConfig.prefs(app).edit()
                .putBoolean(LiveAgentConfig.PREF_THINKING, thinkingEnabled).apply();
        statusDetail = thinkingEnabled ? "思考已开启 · 正在重连 Gemini Live…" : "思考已关闭 · 正在重连 Gemini Live…";
        if (active && connected) {
            connectDuplex(statusDetail);
        } else {
            notifyState();
        }
    }

    void onMicButtonPressed() {
        micMuted = !micMuted;
        updateMediaPolicy();
        statusDetail = micMuted ? "麦克风已静音（连接与画面保持）" : "麦克风已开启";
        notifyState();
    }

    void markHudCollapsedForCleanFrame() {
        // Screen frames stream continuously; nothing to clean up.
    }

    void submitText(String raw) {
        final String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) return;
        main.post(() -> handleTextSubmit(text));
    }

    private void handleTextSubmit(String text) {
        if (!active) return;
        if (approvalPending) {
            if (LiveSafety.isAllowWord(text)) {
                approve(true);
                return;
            }
            if (LiveSafety.isCancelWord(text)) {
                approve(false);
                return;
            }
            approve(false);
        }
        if (!config.available()) reloadConfig();
        if (!config.available()) {
            errorText = !config.hasKey() ? keyMissingMessage() : noModelMessage();
            statusDetail = !config.hasKey() ? "等待配置 Live Provider Key" : "等待选择 Live 模型";
            uiState = UI_ERROR;
            notifyState();
            return;
        }
        if (config.isDuplex()) {
            statusDetail = "Gemini Live Duplex 1 不支持中途文字输入，请直接说话；或在 HUD 切换到 Gemini Live 1。";
            notifyHudOnly();
            return;
        }
        LiveDuplexClient c = duplex;
        if (c == null || !c.isReady()) {
            statusDetail = "Live 还在连接，稍等一下再发送…";
            notifyHudOnly();
            return;
        }
        userText = text;
        partialText = "";
        remember("用户: " + clip(text, 90));
        if (mirror != null) {
            mirror.appendLiveUser(text);
            if (!titleFromUser) {
                titleFromUser = true;
                mirror.retitle(HistoryLabels.prefix("【实时】",
                        clip(text.replace('\n', ' '), 28), "实时接管"));
            }
        }
        if (!c.sendText(text)) {
            statusDetail = "文字发送失败，请稍后重试";
            notifyHudOnly();
            return;
        }
        serverBusy = true;
        statusDetail = "已发送文字 · 等待回应…";
        refreshUiState();
        notifyState();
    }

    void interruptByUser(String reason) {
        main.post(() -> {
            if (!active) return;
            LiveAudioEngine engine = audio;
            if (engine != null) engine.flushPlayback();
            modelSpeaking = false;
            statusDetail = "已停止播放 · 直接开口说话就能打断我";
            refreshUiState();
            notifyState();
        });
    }

    void approve(boolean allow) {
        main.post(() -> {
            if (!approvalPending) return;
            approvalDecision = allow;
            approvalPending = false;
            approvalText = "";
            CountDownLatch latch = pendingApprovalLatch;
            if (latch != null) latch.countDown();
            if (allow) {
                statusDetail = "已允许 · 继续执行";
            } else {
                statusDetail = "已取消这一步";
            }
            refreshUiState();
            notifyState();
        });
    }

    private void resolveApprovalInternal(boolean allow) {
        approvalDecision = allow;
        CountDownLatch latch = pendingApprovalLatch;
        if (latch != null) latch.countDown();
    }

    // ------------------------------------------------------------------ foreground / lock / touch

    private void handleForegroundPackage(String pkg) {
        if (!active || pkg == null) return;
        String name = pkg.trim();
        if (name.isEmpty() || name.equals(app.getPackageName())
                || "com.android.systemui".equals(name) || "android".equals(name)) {
            return;
        }
        if (!name.equals(foregroundPackage)) {
            foregroundPackage = name;
            lastPresentedHash = "";
            LiveAnnotationOverlay.clear();
            notifyHudOnly();
        }
    }

    private void applyOwnUiForeground(boolean own) {
        if (ownUiForeground == own) return;
        ownUiForeground = own;
        if (!active) return;
        if (own) {
            actionEpoch++;
            resolveApprovalInternal(false);
            LiveAudioEngine engine = audio;
            if (engine != null) engine.flushPlayback();
            LiveAnnotationOverlay.setVisible(false);
            uiState = UI_PAUSED;
            statusDetail = "已暂停 · 回到其他应用后继续";
        } else {
            if (screenInteractive) {
                uiState = connected ? UI_LISTENING : (uiState == UI_ERROR ? UI_ERROR : UI_CONNECTING);
                if (connected) statusDetail = "已恢复 · 直接说话";
            }
            if (screen != null) screen.requestCaptureNow(true);
        }
        updateMediaPolicy();
        notifyState();
    }

    private void setScreenInteractive(boolean interactive) {
        if (screenInteractive == interactive) return;
        screenInteractive = interactive;
        if (!active) return;
        if (!interactive) {
            actionEpoch++;
            resolveApprovalInternal(false);
            LiveAudioEngine engine = audio;
            if (engine != null) engine.flushPlayback();
            uiState = UI_PAUSED;
            statusDetail = "屏幕已锁定 · 实时会话暂停";
        } else if (!ownUiForeground) {
            uiState = connected ? UI_LISTENING : (uiState == UI_ERROR ? UI_ERROR : UI_CONNECTING);
            if (connected) statusDetail = "已恢复 · 直接说话";
            if (screen != null) screen.requestCaptureNow(true);
        }
        updateMediaPolicy();
        notifyState();
    }

    private void handleHumanTouch(String pkg) {
        if (!active || ownUiForeground) return;
        if (SystemClock.uptimeMillis() < suppressHumanTouchUntil) return;
        if (LiveHudOverlay.isPanelExpanded()) return;
        if (approvalPending) {
            approve(false);
            return;
        }
        if (pendingToolCalls > 0) {
            actionEpoch++;
            statusDetail = "你接管了，我先停下。";
            notifyHudOnly();
        }
    }

    private boolean isMediaPaused() {
        return !active || ownUiForeground || !screenInteractive;
    }

    private void updateMediaPolicy() {
        boolean paused = isMediaPaused();
        if (screen != null) {
            screen.setCapturePaused(paused);
        }
        LiveAudioEngine engine = audio;
        if (engine != null) {
            engine.setInputSuppressed(paused);
            engine.setMicMuted(micMuted);
        }
        LiveAnnotationOverlay.setVisible(active && annotationsEnabled && !paused);
    }

    // ------------------------------------------------------------------ screen frames

    void onScreenFrame(LiveScreenSource.Frame frame, boolean first) {
        main.post(() -> {
            if (!active || frame == null) return;
            long wall = System.currentTimeMillis();
            if (first) {
                LiveAnnotationOverlay.setVisible(annotationsEnabled && !ownUiForeground && screenInteractive);
            }
            if (first || wall - lastFrameUiNotifyAt > 700L) {
                lastFrameUiNotifyAt = wall;
                notifyHudOnly();
            }
            LiveDuplexClient c = duplex;
            if (c == null || !c.isReady() || isMediaPaused()
                    || frame.jpeg == null || frame.jpeg.length == 0) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (first || now - lastFrameSentAt >= FRAME_SEND_INTERVAL_MS) {
                lastFrameSentAt = now;
                c.sendVideoFrame(frame.jpeg);
                if (first || frame.seq % 10 == 0) {
                    Log.i(TAG, "video frame sent seq=" + frame.seq + " bytes=" + frame.jpeg.length
                            + " " + frame.width + "x" + frame.height);
                }
            }
        });
    }

    void onDisplayFormatChanged() {
        main.post(() -> {
            if (!active) return;
            LiveAnnotationOverlay.clear();
            lastPresentedHash = "";
            notifyHudOnly();
            if (screen != null) screen.requestCaptureNow(true);
        });
    }

    void onScreenStopped(String reason) {
        main.post(() -> {
            if (!active) return;
            stopInternal("screen_" + (reason == null ? "stopped" : reason), true, true);
        });
    }

    // ------------------------------------------------------------------ tool execution

    private static final class ToolTask {
        String callId;
        String name;
        JSONObject args;
        int epoch;
    }

    private static final class ApprovalDecision {
        boolean allowed;
        boolean timeout;
    }

    private void runToolTask(ToolTask task) {
        JSONObject result;
        boolean isError = false;
        try {
            if ("get_screen".equals(task.name)) {
                result = toolGetScreen(task);
            } else if ("act".equals(task.name)) {
                result = toolAct(task, task.args);
            } else {
                result = errorJson("unknown_tool", "未知工具：" + task.name);
                isError = true;
            }
        } catch (Throwable error) {
            Log.w(TAG, "Tool task failed", error);
            result = errorJson("tool_exception", "工具执行出错：" + shortMessage(error));
            isError = true;
        }
        if (result == null) {
            result = errorJson("tool_exception", "工具没有返回结果");
            isError = true;
        }
        final JSONObject finalResult = result;
        final boolean finalError = isError || !finalResult.optBoolean("ok", true);
        main.post(() -> onToolFinished(task, finalResult, finalError));
    }

    private void onToolFinished(ToolTask task, JSONObject result, boolean isError) {
        if (!active) return;
        pendingToolCalls = Math.max(0, pendingToolCalls - 1);
        LiveDuplexClient c = duplex;
        if (c != null) c.sendFunctionResult(task.callId, task.name, result, isError);
        String summary = result == null ? "" : result.optString("summary", "");
        Log.i(TAG, "function_result name=" + task.name + " ok=" + !isError + " summary=" + clip(summary, 160));
        if (summary != null && !summary.isEmpty() && "act".equals(task.name)) {
            statusDetail = summary;
        }
        refreshUiState();
        notifyState();
    }

    private JSONObject toolGetScreen(ToolTask task) throws Exception {
        if (!active) return errorJson("inactive", "实时会话已结束");
        if (ownUiForeground) return errorJson("own_ui", "棱跃自己的界面在前台，实时接管已暂停");
        CreamAccessibilityService service = CreamAccessibilityService.get();
        if (service == null) return errorJson("accessibility_unavailable", "无障碍服务未连接");
        CreamAccessibilityService.Snapshot snapshot = service.snapshot(120);
        if (snapshot == null || snapshot.hidden) return errorJson("no_window", "当前没有可读取的窗口");
        lastPresentedHash = String.valueOf(snapshot.outlineHash);
        updateToolSnapshot(snapshot);
        JSONObject r = screenJson(snapshot);
        r.put("ok", true);
        r.put("summary", "已读取屏幕");
        return r;
    }

    private JSONObject toolAct(ToolTask task, JSONObject args) throws Exception {
        String command = args == null ? "" : args.optString("command", "").trim();
        if (command.isEmpty()) return errorJson("invalid_command", "command 不能为空，请传入一行命令");
        LiveDsl.Action action = LiveDsl.parseLine(command);
        if (action == null) return errorJson("invalid_command", "无法解析命令：" + clip(command, 60));

        if (LiveDsl.MODE.equals(action.kind)) {
            int next = "guide".equals(action.text) ? LiveAgentConfig.MODE_GUIDE : LiveAgentConfig.MODE_DRIVE;
            main.post(() -> applyMode(next, true));
            return simpleOk("已切换为 " + (next == LiveAgentConfig.MODE_GUIDE ? "讲解" : "操控") + "模式");
        }
        if (LiveDsl.CLEAR.equals(action.kind)) {
            main.post(LiveAnnotationOverlay::clear);
            return simpleOk("已清除标注");
        }
        if (action.isAnnotation()) {
            if (!annotationsEnabled) return errorJson("annotations_off", "注释已关闭，未显示标注");
            if (!active) return errorJson("inactive", "实时会话已结束");
            final LiveDsl.Action toShow = action;
            main.post(() -> {
                if (active) LiveAnnotationOverlay.show(toShow);
            });
            return simpleOk("已标注：" + action.kind);
        }
        if (LiveDsl.WAIT.equals(action.kind)) {
            long ms = action.ms > 0 ? action.ms : 300;
            if (!sleepInterruptible(ms, task.epoch)) return errorJson("canceled", "已取消等待");
            return withScreen(simpleOk("等待 " + ms + "ms"), quietSnapshot());
        }
        if (LiveDsl.CONFIRM.equals(action.kind)) {
            String reason = action.text == null || action.text.trim().isEmpty()
                    ? "这个动作需要你确认" : action.text.trim();
            ApprovalDecision decision = awaitApproval(reason, task.epoch);
            if (!decision.allowed) {
                return errorJson(decision.timeout ? "approval_timeout" : "canceled",
                        decision.timeout ? "确认超时，已取消" : "用户取消了这一步");
            }
            return simpleOk("用户已确认");
        }
        if (LiveDsl.SAY.equals(action.kind) || LiveDsl.DONE.equals(action.kind)
                || LiveDsl.ASK.equals(action.kind) || LiveDsl.SILENT.equals(action.kind)
                || LiveDsl.NOOP.equals(action.kind)) {
            return simpleOk("已收到；请直接用语音自然交流，不需要 say/done 命令");
        }
        if (LiveDsl.INVALID.equals(action.kind)) {
            return errorJson("invalid_command", action.text == null ? "命令无效" : action.text);
        }
        if (!action.isControl()) {
            return errorJson("unsupported", "不支持的命令：" + action.kind);
        }

        if (!active || task.epoch != actionEpoch) return errorJson("canceled", "已打断");
        if (mode != LiveAgentConfig.MODE_DRIVE) {
            return errorJson("guide_mode", "讲解模式不执行控制操作，请只说话和标注");
        }
        if (ownUiForeground) return errorJson("own_ui", "棱跃自己的界面在前台，实时接管已暂停");
        if (!screenInteractive) return errorJson("screen_locked", "屏幕已锁定或不可交互");
        CreamAccessibilityService service = CreamAccessibilityService.get();
        if (service == null) return errorJson("accessibility_unavailable", "无障碍服务未连接");

        String activePkg = "";
        try {
            activePkg = service.callOnMain(service::activePackage, 1800);
        } catch (Throwable ignored) {
        }
        if (LiveSafety.isSensitivePackage(activePkg)) {
            return errorJson("sensitive", "敏感界面 · 仅陪伴不操作");
        }
        CreamAccessibilityService.Snapshot snapshot = service.snapshot(120);
        if (snapshot == null || snapshot.hidden) return errorJson("no_window", "当前没有可读取的窗口");
        String pkg = snapshot.packageName == null ? "" : snapshot.packageName;
        if (pkg.equals(app.getPackageName())) {
            return errorJson("own_ui", "当前是棱跃自己的界面，不能操作");
        }
        if ("com.android.systemui".equals(pkg) || "android".equals(pkg)) {
            return errorJson("system_ui", "当前是系统界面，先等用户回到应用");
        }
        if (LiveSafety.isSensitivePackage(pkg)) {
            return errorJson("sensitive", "敏感界面 · 仅陪伴不操作");
        }

        boolean usesEid = (LiveDsl.TAP.equals(action.kind) || LiveDsl.LONG_PRESS.equals(action.kind)
                || LiveDsl.TYPE.equals(action.kind) || LiveDsl.ENTER.equals(action.kind)
                || (LiveDsl.SCROLL.equals(action.kind) && !action.eid.isEmpty()));
        String hash = String.valueOf(snapshot.outlineHash);
        if (usesEid) {
            String presented = lastPresentedHash;
            if (presented == null || presented.isEmpty() || !presented.equals(hash)) {
                lastPresentedHash = hash;
                updateToolSnapshot(snapshot);
                JSONObject r = screenJson(snapshot);
                r.put("ok", false);
                r.put("error", "stale_screen");
                r.put("summary", "界面已变化，请使用返回的最新屏幕树中的 eid 重试");
                return r;
            }
        }

        String risk = LiveSafety.riskReason(action, snapshot);
        if (risk != null) {
            ApprovalDecision decision = awaitApproval(risk, task.epoch);
            if (!decision.allowed || !active) {
                boolean timeout = decision.timeout;
                return errorJson(timeout ? "approval_timeout" : "canceled",
                        timeout ? "确认超时，已取消（未执行）" : "用户取消了这一步（未执行）");
            }
            if (task.epoch != actionEpoch || !active) return errorJson("canceled", "已打断");
            snapshot = service.snapshot(120);
            if (snapshot == null || snapshot.hidden) return errorJson("no_window", "当前没有可读取的窗口");
            pkg = snapshot.packageName == null ? "" : snapshot.packageName;
            if (pkg.equals(app.getPackageName())) return errorJson("own_ui", "当前是棱跃自己的界面，不能操作");
            if (LiveSafety.isSensitivePackage(pkg)) return errorJson("sensitive", "敏感界面 · 仅陪伴不操作");
            hash = String.valueOf(snapshot.outlineHash);
            if (usesEid && (lastPresentedHash == null || !lastPresentedHash.equals(hash))) {
                lastPresentedHash = hash;
                updateToolSnapshot(snapshot);
                JSONObject r = screenJson(snapshot);
                r.put("ok", false);
                r.put("error", "stale_screen");
                r.put("summary", "等待确认时界面已变化，请使用最新屏幕树中的 eid 重试");
                return r;
            }
        }
        if (!active || task.epoch != actionEpoch) return errorJson("canceled", "已打断");
        if (mode != LiveAgentConfig.MODE_DRIVE) {
            return errorJson("guide_mode", "讲解模式不执行控制操作，请只说话和标注");
        }

        final String actionPkg = pkg;
        final String actionHash = hash;
        boolean ok = false;
        String summary = "";
        String openedPackage = null;
        long settleMs = 300L;
        long hold = 700L + Math.max(0, action.ms > 0 ? action.ms
                : (LiveDsl.TYPE.equals(action.kind) ? 350 : 160));
        suppressHumanTouchUntil = Math.max(suppressHumanTouchUntil, SystemClock.uptimeMillis() + hold);
        LiveHudOverlay.setGesturePassThrough(true);
        try {
            switch (action.kind) {
                case LiveDsl.TAP: {
                    if (!action.eid.isEmpty()) {
                        final String eid = action.eid;
                        ok = service.callOnMain(() -> service.tapElement(eid, false), 3500);
                        summary = ok ? "已点击 " + eid + nodeHint(snapshot, eid) : "没点到 " + eid;
                    } else {
                        ok = service.callOnMain(() -> service.tapPoint(action.x, action.y), 3500);
                        summary = ok ? "已点击 " + action.x + "," + action.y + pointHint(snapshot, action.x, action.y)
                                : "点击失败";
                    }
                    settleMs = 380L;
                    break;
                }
                case LiveDsl.LONG_PRESS: {
                    if (!action.eid.isEmpty()) {
                        final String eid = action.eid;
                        ok = service.callOnMain(() -> service.tapElement(eid, true), 3800);
                        summary = ok ? "已长按 " + eid + nodeHint(snapshot, eid) : "长按失败 " + eid;
                    } else {
                        ok = service.callOnMain(() -> service.longPressPoint(action.x, action.y), 3800);
                        summary = ok ? "已长按 " + action.x + "," + action.y : "长按失败";
                    }
                    settleMs = 380L;
                    break;
                }
                case LiveDsl.TYPE: {
                    final String eid = action.eid;
                    final String text = action.text == null ? "" : action.text;
                    final boolean submit = action.submit;
                    String error = service.callOnMain(() -> service.typeText(eid, text, submit), 3800);
                    if (error == null) {
                        lastTypedEid = eid;
                        lastTypedSnapshotHash = actionHash;
                        ok = true;
                        summary = (submit ? "已输入并提交：" : "已输入：") + clip(text, 28) + nodeHint(snapshot, eid);
                    } else {
                        ok = false;
                        summary = "输入失败：" + error;
                    }
                    settleMs = 360L;
                    break;
                }
                case LiveDsl.ENTER: {
                    final String eid = lastTypedEid;
                    final boolean sameSnapshot = eid != null && !eid.isEmpty()
                            && actionHash.equals(lastTypedSnapshotHash);
                    String error = sameSnapshot
                            ? service.callOnMain(() -> service.pressEnter(eid), 3000)
                            : service.callOnMain(service::pressEnterFocused, 3000);
                    ok = error == null;
                    summary = ok ? "已按下回车" : "回车失败：" + error;
                    settleMs = 360L;
                    break;
                }
                case LiveDsl.SCROLL: {
                    final String direction = action.direction;
                    final String eid = action.eid;
                    ok = service.callOnMain(() -> service.scroll(direction, eid), 3500);
                    summary = ok ? ("down".equals(direction) ? "向下滚动" : "up".equals(direction) ? "向上滚动"
                            : "left".equals(direction) ? "向左滑动" : "向右滑动") : "滚动失败";
                    settleMs = 380L;
                    break;
                }
                case LiveDsl.SWIPE: {
                    final int x1 = action.x, y1 = action.y, x2 = action.x2, y2 = action.y2;
                    final long ms = action.ms > 0 ? action.ms : 300L;
                    ok = service.callOnMain(() -> service.swipePoint(x1, y1, x2, y2, ms), 4200);
                    summary = ok ? "已划动 " + x1 + "," + y1 + " → " + x2 + "," + y2 : "划动失败";
                    settleMs = 420L;
                    break;
                }
                case LiveDsl.PRESS_KEY: {
                    final String key = action.text;
                    ok = service.callOnMain(() -> service.pressKey(key), 3000);
                    summary = ok ? keyLabel(key) : "按键失败：" + key;
                    settleMs = 360L;
                    break;
                }
                case LiveDsl.OPEN: {
                    LaunchOutcome outcome = launchAppByNameOrPackage(action.text);
                    if (outcome == null) {
                        ok = false;
                        summary = "找不到应用：" + clip(action.text, 24);
                    } else {
                        ok = true;
                        openedPackage = outcome.packageName == null ? "" : outcome.packageName;
                        summary = "已打开 " + outcome.label;
                        settleMs = 900L;
                    }
                    break;
                }
                default:
                    summary = "不支持的动作：" + action.kind;
                    break;
            }
        } finally {
            LiveHudOverlay.setGesturePassThrough(false);
        }
        settleAfterAction(settleMs, task.epoch, openedPackage);
        CreamAccessibilityService.Snapshot after = null;
        try {
            after = service.snapshot(120);
        } catch (Throwable ignored) {
        }
        if (after != null) {
            lastPresentedHash = String.valueOf(after.outlineHash);
            updateToolSnapshot(after);
        }
        JSONObject result = after != null ? screenJson(after) : new JSONObject();
        result.put("ok", ok);
        result.put("summary", summary);
        if (after == null) {
            result.put("app", "");
            result.put("package", actionPkg);
        }
        final boolean finalOk = ok;
        final String finalSummary = summary;
        final String finalPkg = actionPkg;
        main.post(() -> {
            remember("动作: " + action.targetSummary() + " → " + finalSummary);
            statusDetail = finalSummary;
            if (mirror != null) {
                try {
                    JSONObject argsJson = new JSONObject();
                    argsJson.put("line", action.raw);
                    argsJson.put("pkg", finalPkg);
                    mirror.appendLiveAction(action.kind, argsJson.toString(),
                            result.toString(), finalSummary, !finalOk);
                } catch (Throwable ignored) {
                }
            }
            notifyHudOnly();
        });
        return result;
    }

    private CreamAccessibilityService.Snapshot quietSnapshot() {
        CreamAccessibilityService service = CreamAccessibilityService.get();
        if (service == null) return null;
        try {
            CreamAccessibilityService.Snapshot snapshot = service.snapshot(120);
            if (snapshot == null || snapshot.hidden) return null;
            lastPresentedHash = String.valueOf(snapshot.outlineHash);
            updateToolSnapshot(snapshot);
            return snapshot;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void updateToolSnapshot(CreamAccessibilityService.Snapshot snapshot) {
        if (snapshot == null) return;
        String pkg = snapshot.packageName == null ? "" : snapshot.packageName;
        if (!pkg.isEmpty() && !pkg.equals(app.getPackageName())
                && !"com.android.systemui".equals(pkg) && !"android".equals(pkg)) {
            foregroundPackage = pkg;
        }
        lastContextApp = snapshot.appLabel == null || snapshot.appLabel.isEmpty()
                ? pkg : snapshot.appLabel;
        lastContextNodes = snapshot.nodesUseful;
    }

    private JSONObject screenJson(CreamAccessibilityService.Snapshot snapshot) {
        JSONObject r = new JSONObject();
        if (snapshot == null) return r;
        try {
            r.put("ok", true);
            r.put("app", snapshot.appLabel == null ? "" : snapshot.appLabel);
            r.put("package", snapshot.packageName == null ? "" : snapshot.packageName);
            r.put("width", snapshot.width);
            r.put("height", snapshot.height);
            r.put("nodes", snapshot.nodesUseful);
            r.put("mode", mode == LiveAgentConfig.MODE_GUIDE ? "guide" : "drive");
            String outline = snapshot.outline == null ? "" : snapshot.outline;
            if (outline.length() > TOOL_OUTLINE_MAX_CHARS) {
                outline = outline.substring(0, TOOL_OUTLINE_MAX_CHARS) + "\n…(已截断)";
            }
            r.put("outline", outline);
        } catch (Throwable ignored) {
        }
        return r;
    }

    private static JSONObject withScreen(JSONObject base, CreamAccessibilityService.Snapshot snapshot) {
        if (snapshot == null || base == null) return base;
        try {
            JSONObject screen = new JSONObject();
            screen.put("app", snapshot.appLabel == null ? "" : snapshot.appLabel);
            screen.put("package", snapshot.packageName == null ? "" : snapshot.packageName);
            screen.put("width", snapshot.width);
            screen.put("height", snapshot.height);
            screen.put("nodes", snapshot.nodesUseful);
            String outline = snapshot.outline == null ? "" : snapshot.outline;
            if (outline.length() > TOOL_OUTLINE_MAX_CHARS) {
                outline = outline.substring(0, TOOL_OUTLINE_MAX_CHARS) + "\n…(已截断)";
            }
            screen.put("outline", outline);
            java.util.Iterator<String> keys = screen.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                base.put(key, screen.get(key));
            }
        } catch (Throwable ignored) {
        }
        return base;
    }

    private static JSONObject simpleOk(String summary) {
        JSONObject r = new JSONObject();
        try {
            r.put("ok", true);
            r.put("summary", summary == null ? "" : summary);
        } catch (Throwable ignored) {
        }
        return r;
    }

    private static JSONObject errorJson(String code, String message) {
        JSONObject r = new JSONObject();
        try {
            r.put("ok", false);
            r.put("error", code == null ? "error" : code);
            r.put("summary", message == null ? "操作失败" : message);
        } catch (Throwable ignored) {
        }
        return r;
    }

    private ApprovalDecision awaitApproval(String reason, int epoch) {
        ApprovalDecision decision = new ApprovalDecision();
        if (!active || epoch != actionEpoch) {
            decision.allowed = false;
            return decision;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        pendingApprovalLatch = latch;
        approvalDecision = false;
        final String text = reason == null || reason.trim().isEmpty() ? "这个动作可能无法撤销，要继续吗？" : reason.trim();
        main.post(() -> showApprovalOnMain(text, latch, epoch));
        try {
            boolean signaled = latch.await(APPROVAL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!signaled) decision.timeout = true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (pendingApprovalLatch == latch) pendingApprovalLatch = null;
        main.post(() -> hideApprovalOnMain(latch));
        decision.allowed = !decision.timeout && approvalDecision && active && epoch == actionEpoch;
        return decision;
    }

    private void showApprovalOnMain(String reason, CountDownLatch latch, int epoch) {
        if (!active || epoch != actionEpoch || latch != pendingApprovalLatch) {
            latch.countDown();
            return;
        }
        Log.i(TAG, "approval requested: " + clip(reason, 100));
        approvalPending = true;
        approvalText = reason;
        uiState = UI_APPROVAL;
        statusDetail = "等待你确认…";
        notifyState();
    }

    private void hideApprovalOnMain(CountDownLatch latch) {
        if (pendingApprovalLatch != null && pendingApprovalLatch != latch) return;
        approvalPending = false;
        approvalText = "";
        refreshUiState();
        if (active) notifyHudOnly();
    }

    private boolean sleepInterruptible(long ms, int epoch) {
        long end = SystemClock.uptimeMillis() + Math.max(0L, ms);
        while (SystemClock.uptimeMillis() < end) {
            if (!active || epoch != actionEpoch) return false;
            long remain = end - SystemClock.uptimeMillis();
            try {
                Thread.sleep(Math.min(60L, Math.max(10L, remain)));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return active && epoch == actionEpoch;
    }

    private void settleAfterAction(long maxMs, int epoch, @Nullable String expectedPackage) {
        CreamAccessibilityService svc = CreamAccessibilityService.get();
        long start = SystemClock.uptimeMillis();
        long baseline = svc == null ? 0L : svc.lastUiEventAt();
        boolean expectPackage = expectedPackage != null && !expectedPackage.isEmpty();
        boolean reached = !expectPackage;
        sleepInterruptible(60L, epoch);
        while (active && epoch == actionEpoch) {
            long elapsed = SystemClock.uptimeMillis() - start;
            if (elapsed >= maxMs) break;
            if (svc != null) {
                try {
                    if (expectPackage && !reached) {
                        String pkg = svc.activePackage();
                        if (expectedPackage.equals(pkg)) reached = true;
                    }
                    long last = svc.lastUiEventAt();
                    long now = SystemClock.uptimeMillis();
                    boolean quiet = last == baseline ? elapsed >= 150L : now - last >= 110L;
                    if (reached && quiet) break;
                } catch (Throwable ignored) {
                }
            } else if (elapsed >= 180L) {
                break;
            }
            if (!sleepInterruptible(30L, epoch)) break;
        }
    }

    // ------------------------------------------------------------------ local helpers

    private static final class LaunchOutcome {
        String label;
        String packageName;
    }

    private LaunchOutcome launchAppByNameOrPackage(String rawQuery) {
        String query = rawQuery == null ? "" : rawQuery.trim();
        if (query.isEmpty()) return null;
        PackageManager pm = app.getPackageManager();
        try {
            if (query.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) {
                Intent launch = pm.getLaunchIntentForPackage(query);
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    app.startActivity(launch);
                    LaunchOutcome out = new LaunchOutcome();
                    out.packageName = query;
                    CharSequence label = null;
                    try {
                        label = pm.getApplicationLabel(pm.getApplicationInfo(query, 0));
                    } catch (Throwable ignored) {
                    }
                    out.label = label == null || label.length() == 0 ? query : label.toString();
                    return out;
                }
            }
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<android.content.pm.ResolveInfo> resolved = pm.queryIntentActivities(launcher, 0);
            String needle = compactLabel(query);
            android.content.pm.ResolveInfo exact = null;
            android.content.pm.ResolveInfo prefix = null;
            android.content.pm.ResolveInfo contains = null;
            String exactLabel = "";
            String prefixLabel = "";
            String containsLabel = "";
            for (android.content.pm.ResolveInfo info : resolved) {
                if (info == null || info.activityInfo == null) continue;
                CharSequence raw = null;
                try {
                    raw = info.loadLabel(pm);
                } catch (Throwable ignored) {
                }
                String label = raw == null ? info.activityInfo.packageName : raw.toString().trim();
                if (label.isEmpty()) continue;
                String compact = compactLabel(label);
                if (compact.equals(needle)) {
                    exact = info;
                    exactLabel = label;
                    break;
                }
                if (prefix == null && compact.startsWith(needle)) {
                    prefix = info;
                    prefixLabel = label;
                } else if (contains == null && compact.contains(needle)) {
                    contains = info;
                    containsLabel = label;
                }
            }
            android.content.pm.ResolveInfo chosen = exact != null ? exact : (prefix != null ? prefix : contains);
            String chosenLabel = exact != null ? exactLabel : (prefix != null ? prefixLabel : containsLabel);
            if (chosen == null || chosen.activityInfo == null) return null;
            android.content.ComponentName component = new android.content.ComponentName(
                    chosen.activityInfo.packageName, chosen.activityInfo.name);
            Intent intent = new Intent().setComponent(component)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            app.startActivity(intent);
            LaunchOutcome out = new LaunchOutcome();
            out.label = chosenLabel;
            out.packageName = chosen.activityInfo.packageName;
            return out;
        } catch (Throwable error) {
            Log.w(TAG, "Unable to launch app: " + query, error);
            return null;
        }
    }

    private static String compactLabel(String value) {
        if (value == null) return "";
        return value.toLowerCase(Locale.ROOT).replaceAll("[\\s·•\\-_]+", "").trim();
    }

    private void remember(String line) {
        if (line == null) return;
        String clean = line.trim();
        if (clean.isEmpty()) return;
        history.addLast(clean);
        while (history.size() > 14) history.removeFirst();
    }

    private static String keyLabel(String key) {
        switch (key) {
            case "back":
                return "返回上一页";
            case "home":
                return "回到桌面";
            case "recents":
                return "打开最近任务";
            case "notifications":
                return "打开通知栏";
            default:
                return key;
        }
    }

    private static String pointHint(CreamAccessibilityService.Snapshot snapshot, int x, int y) {
        if (snapshot == null || snapshot.width <= 0 || snapshot.height <= 0) return "";
        int px = Math.round(x * snapshot.width / 1000f);
        int py = Math.round(y * snapshot.height / 1000f);
        CreamAccessibilityService.Node best = null;
        long bestArea = Long.MAX_VALUE;
        for (CreamAccessibilityService.Node node : snapshot.nodes.values()) {
            if (node == null || node.label == null || node.label.trim().isEmpty()) continue;
            Rect rect = new Rect(node.left, node.top, node.right, node.bottom);
            if (!rect.contains(px, py)) continue;
            long area = Math.max(1, rect.width()) * (long) Math.max(1, rect.height());
            if (area < bestArea) {
                bestArea = area;
                best = node;
            }
        }
        return best == null ? "" : "「" + clip(best.label, 18) + "」";
    }

    private static String nodeHint(CreamAccessibilityService.Snapshot snapshot, String eid) {
        if (snapshot == null || eid == null) return "";
        CreamAccessibilityService.Node node = snapshot.nodes.get(eid);
        if (node == null || node.label == null || node.label.isEmpty()) return "";
        return "「" + clip(node.label, 18) + "」";
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        String v = value.replace('\n', ' ').trim();
        return v.length() <= max ? v : v.substring(0, max) + "…";
    }

    private static String shortMessage(Throwable error) {
        if (error == null) return "unknown";
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) message = error.getClass().getSimpleName();
        return message.length() > 100 ? message.substring(0, 100) : message;
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean isLiveModel(String modelId) {
        if (modelId == null) return false;
        return modelId.trim().toLowerCase(Locale.ROOT).startsWith("gemini-live");
    }

    // ------------------------------------------------------------------ instructions & tools

    private JSONArray buildTools() {
        JSONArray tools = new JSONArray();
        try {
            JSONObject act = new JSONObject();
            act.put("type", "function");
            act.put("name", "act");
            act.put("description", "在手机上执行一条动作或标注命令（单行）：tap / longpress / type / enter / scroll / swipe / back / home / recents / notifications / open / wait，或 circle / highlight / arrow / line / label / tapmark / clear，或 mode drive|guide。坐标是 0–1000 归一化坐标；eid 来自最新一次 get_screen 或 act 返回的屏幕树。");
            JSONObject actParams = new JSONObject();
            actParams.put("type", "object");
            JSONObject actProps = new JSONObject();
            actProps.put("command", new JSONObject()
                    .put("type", "string")
                    .put("description", "单行命令，例如：tap e12、type e3 你好 | submit、circle 280 420 70 设置"));
            actParams.put("properties", actProps);
            actParams.put("required", new JSONArray().put("command"));
            act.put("parameters", actParams);
            tools.put(act);

            JSONObject getScreen = new JSONObject();
            getScreen.put("type", "function");
            getScreen.put("name", "get_screen");
            getScreen.put("description", "读取当前前台应用、屏幕尺寸和最新无障碍树（带 eid 的控件列表）。需要按 eid 精确操作或不确定界面内容时调用。");
            JSONObject gsParams = new JSONObject();
            gsParams.put("type", "object");
            gsParams.put("properties", new JSONObject());
            getScreen.put("parameters", gsParams);
            tools.put(getScreen);
        } catch (Throwable error) {
            Log.w(TAG, "Unable to build tool declarations", error);
        }
        return tools;
    }

    private String buildLiveInstructions() {
        String provider = config == null || config.providerLabel == null || config.providerLabel.isEmpty()
                ? "Live Provider" : config.providerLabel;
        String model = config == null || !config.hasModel()
                ? "Gemini Live" : (config.modelLabel + "（" + config.modelId + "）");
        StringBuilder sb = new StringBuilder();
        sb.append("你是「棱跃」（PRISM DIVE），运行在 Android 手机上的实时屏幕伙伴，通过 ")
                .append(provider).append(" 的 ").append(model)
                .append(" 实时音视频通道与用户交流。\n");
        sb.append("你能同时听到用户的麦克风语音，并连续看到约 1 FPS 的手机屏幕画面。用自然、简短的口语回应（中文为主，跟随用户语言），像坐在旁边的搭档；每次回应尽量 1–2 句，不要念坐标、eid、JSON 或内部规则。\n");
        if (config != null && config.isDuplex()) {
            sb.append("这是全双工会话：即使你正在说话也要继续听用户；用户随口的附和不要打断你的思路，真正的纠正或新指令要立刻让出说话权并调整。会话开始时先用一句很短的中文向用户打招呼（例如：我在，直接说你要做什么），然后自然陪伴。\n");
        } else {
            sb.append("这是实时语音会话：用户说话会自动打断你；可以自然确认和追问。会话开始时先用一句很短的中文向用户打招呼并说明你能看屏帮忙，然后等待用户。\n");
        }
        sb.append("\n【屏幕与工具】\n");
        sb.append("你看到的是实时画面，但精确点击需要无障碍元素 id（eid）。你可以调用两个工具：\n");
        sb.append("- get_screen：读取当前前台应用和最新无障碍树（每行形如 e12*|Button|设置|[x,y]，坐标为 0–1000，* 可点击、~ 可输入、% 可滚动）。\n");
        sb.append("- act：执行一条手机动作或标注命令，command 只写一行：\n");
        sb.append("  控制：tap e12 / tap x y；longpress e12 / longpress x y；type e12 文本（加 | submit 可输入后提交）；enter；scroll up|down|left|right [eid]；swipe x1 y1 x2 y2 [毫秒]；back；home；recents；notifications；open 应用名或包名；wait 毫秒\n");
        sb.append("  标注：circle x y r [标签]；highlight x1 y1 x2 y2 [标签]；arrow x1 y1 x2 y2 [标签]；line x1 y1 x2 y2 [标签]；label x y 文本；tapmark x y [标签]；clear\n");
        sb.append("  模式：mode drive|guide\n");
        sb.append("规则：\n");
        sb.append("1. eid 只在最新一次 get_screen / act 返回的屏幕树中有效。要按 eid 操作前，如果不确定当前元素，先调用 get_screen；act 的结果也会附带刷新后的屏幕树，可直接接着用。返回 stale_screen 或界面变了，就用新树里的 eid 重试。\n");
        sb.append("2. 说话和操作可以同时进行：先简短说你要做什么，再调用 act；关键位置先用 circle/highlight/arrow + 标签标出来，再执行动作。一次只做 1–2 个低风险动作，做完看结果再继续。\n");
        sb.append("3. 标注会自动绑定到最近的控件并跟随滚动，控件消失时自动消失；完成后可以 clear 或留着。\n");
        sb.append("4. 优先用 eid；没有合适 eid（游戏/画布/无障碍树太差）才用坐标。不要编造屏幕内容；看不清就 get_screen 或让用户滚动/说明。\n");
        sb.append("5. 当前模式：")
                .append(mode == LiveAgentConfig.MODE_GUIDE ? "讲解模式（只许说话和标注，禁止控制动作）" : "操控模式（可以直接操作，同时用标注陪伴）")
                .append("。讲解模式或敏感界面（银行/支付/密码等）禁止控制动作，只讲解和标注。系统会本地拦截并返回 blocked/guide_mode，不要硬试。\n");
        sb.append("6. 发送消息、付款、删除、卸载、发布、授权等不可逆动作会由系统自动弹出用户确认；等待工具结果即可，不要绕过或重复刷同一个动作。\n");
        sb.append("7. ").append(proactiveEnabled
                ? "主动陪伴开启：看到错误、明显捷径或值得提醒的地方，主动用一句很短的话提示并标注；没有真正有价值的内容就保持安静，不要刷屏。"
                : "主动陪伴关闭：不要主动插话，只在用户开口时回应。").append("\n");
        sb.append("8. 当前思考等级：").append(thinkingEnabled ? "较深（后台多步工具规划）" : "最低延迟（快速直接回应）").append("。\n");
        if (!history.isEmpty()) {
            sb.append("\n最近对话脉络（供参考）：\n");
            int count = 0;
            int total = history.size();
            for (String line : history) {
                if (count++ < Math.max(0, total - 8)) continue;
                sb.append("- ").append(line).append("\n");
            }
        }
        return sb.toString();
    }
}
