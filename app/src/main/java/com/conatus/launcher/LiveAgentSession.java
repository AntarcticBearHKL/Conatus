package com.conatus.launcher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Central real-time agent for Conatus Live (text-only Gemini architecture).
 *
 * <p>Audio never streams continuously to the cloud. {@link LiveVadRecorder}
 * listens locally, emits one WAV clip per spoken utterance; screen frames stay
 * local until a request needs one. Each request sends the utterance/text plus
 * one current screen frame to a Gemini text model (default
 * {@code gemini-helium}) via {@link LiveTextClient}; the model returns plain
 * text and function calls ({@code act}, {@code get_screen}) — no audio output.
 * New user utterances arriving while a request or tool is running are queued
 * and merged into the next model request together with the real tool result,
 * so in-flight actions are never canceled or falsely remembered.</p>
 */
final class LiveAgentSession {
    private static final String TAG = "ConatusLiveSession";

    static final int UI_CONNECTING = 0;
    static final int UI_LISTENING = 1;
    static final int UI_OBSERVING = 2;
    static final int UI_THINKING = 3;
    static final int UI_ACTING = 4;
    static final int UI_APPROVAL = 5;
    static final int UI_PAUSED = 6;
    static final int UI_ERROR = 7;

    static final int VAD_STATE_STOPPED = 0;
    static final int VAD_STATE_PAUSED = 1;
    static final int VAD_STATE_LISTENING = 2;
    static final int VAD_STATE_SPEAKING = 3;
    static final int VAD_STATE_ERROR = 4;

    static final int TL_USER = 1;
    static final int TL_ASSISTANT = 2;
    static final int TL_THOUGHT = 3;
    static final int TL_TOOL = 4;
    static final int TL_SYSTEM = 5;

    static final int TL_STATE_DONE = 0;
    static final int TL_STATE_RUNNING = 1;
    static final int TL_STATE_ERROR = 2;
    static final int TL_STATE_PENDING = 3;

    private static final long APPROVAL_TIMEOUT_SECONDS = 25L;
    private static final int MAX_TIMELINE_ENTRIES = 80;
    private static final long FRAME_TICK_MS = 1000L;
    private static final long FRESH_FRAME_WAIT_MS = 150L;
    private static final int TOOL_OUTLINE_MAX_CHARS = 5200;
    private static final int MAX_HISTORY_ENTRIES = 26;
    private static final int MAX_OUTLINE_GET_SCREEN = 5200;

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
        // No continuous screen upload; panel state does not pause the local frame cache.
    }

    static void setOwnUiForeground(boolean own) {
        LiveAgentSession s = current;
        if (s != null) s.main.post(() -> s.applyOwnUiForeground(own));
    }

    // ------------------------------------------------------------------ input model

    private static final class UserInput {
        byte[] wav;
        long durationMs;
        String text;
        long createdAt;
    }

    private static final class ToolTask {
        String name;
        JSONObject args;
        int epoch;
    }

    private static final class ToolBatchTask {
        JSONArray calls;
        int epoch;
        long[] entryIds;
    }

    /** One row in the compact live conversation panel (UI only, main thread). */
    static final class TimelineEntry {
        final long id;
        final int kind;
        String title;
        String body;
        String meta;
        int state;

        TimelineEntry(long id, int kind, String title, String body, String meta, int state) {
            this.id = id;
            this.kind = kind;
            this.title = title == null ? "" : title;
            this.body = body == null ? "" : body;
            this.meta = meta == null ? "" : meta;
            this.state = state;
        }
    }

    private static final class ApprovalDecision {
        boolean allowed;
        boolean timeout;
    }

    // ------------------------------------------------------------------ fields

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Deque<String> history = new ArrayDeque<>();
    private final ArrayDeque<UserInput> pendingInputs = new ArrayDeque<>();
    private final JSONArray modelHistory = new JSONArray();
    private final List<TimelineEntry> timeline = new ArrayList<>();
    private long nextTimelineId = 1L;
    private TimelineEntry activeThoughtEntry;
    private TimelineEntry activeAssistantEntry;
    private TimelineEntry approvalTimelineEntry;

    private volatile boolean active;
    private volatile LiveAgentConfig.Config config = new LiveAgentConfig.Config();
    private LiveScreenSource screen;
    private LiveTextClient modelClient;
    private LiveVadRecorder recorder;
    private ExecutorService actionExecutor;
    private AgentRun mirror;
    private String taskId = "";
    private boolean titleFromUser = false;

    private volatile int mode = LiveAgentConfig.MODE_DRIVE;
    private volatile boolean annotationsEnabled = true;
    private volatile boolean proactiveEnabled = true;
    private volatile boolean thinkingEnabled = false;
    private volatile boolean micMuted = false;
    private volatile boolean pausedByUser = false;
    private volatile boolean vadSpeaking = false;
    private long vadSpeechStartedAt = 0L;

    private volatile int uiState = UI_CONNECTING;
    private volatile String companionText = "我在。直接说话，我会看着屏幕帮你操作。";
    private String userText = "";
    private String partialText = "";
    private volatile String statusDetail = "在听你说";
    private volatile String errorText = "";
    private volatile String audioNotice = "";
    private volatile String latencyState = "本地 VAD · 待命";

    private volatile String foregroundPackage = "";
    private volatile String lastContextApp = "";
    private volatile int lastContextNodes = 0;
    private long lastFrameUiNotifyAt = 0L;
    private volatile String lastPresentedHash = "";
    private volatile String lastTypedEid = "";
    private volatile String lastTypedSnapshotHash = "";

    private volatile boolean ownUiForeground = false;
    private volatile boolean screenInteractive = true;

    private boolean requestActive;
    private boolean toolBatchActive;
    private boolean pendingModelContinuation;
    private String currentModelText = "";
    private int consecutiveErrors;
    private long lastTextNotifyAt;
    private long lastRequestStartedAt;
    private long lastRequestLatencyMs = -1L;
    private long lastTurnUiAt = 0L;

    private volatile boolean approvalPending = false;
    private volatile String approvalText = "";
    private volatile boolean approvalDecision = false;
    private volatile CountDownLatch pendingApprovalLatch;
    private volatile int actionEpoch = 0;
    private volatile long suppressHumanTouchUntil = 0L;

    private final Runnable frameTicker = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            try {
                if (screen != null && !isMediaPaused()) screen.requestCaptureNow(true);
            } catch (Throwable error) {
                Log.w(TAG, "Frame tick failed", error);
            }
            if (active) main.postDelayed(this, FRAME_TICK_MS);
        }
    };

    private final Runnable vadTicker = new Runnable() {
        @Override
        public void run() {
            if (!active || !vadSpeaking) return;
            notifyHudOnly();
            main.postDelayed(this, 120L);
        }
    };

    private final LiveVadRecorder.Listener vadListener = new LiveVadRecorder.Listener() {
        @Override
        public void onUtterance(byte[] wav, long durationMs) {
            final byte[] clip = wav;
            final long ms = durationMs;
            main.post(() -> handleVoiceUtterance(clip, ms));
        }

        @Override
        public void onSpeechState(boolean speaking) {
            main.post(() -> {
                if (!active) return;
                if (pausedByUser || ownUiForeground || !screenInteractive) {
                    vadSpeaking = false;
                    main.removeCallbacks(vadTicker);
                    notifyHudOnly();
                    return;
                }
                vadSpeaking = speaking;
                main.removeCallbacks(vadTicker);
                if (speaking) {
                    vadSpeechStartedAt = SystemClock.uptimeMillis();
                    statusDetail = "正在听你说…";
                    if (screen != null) screen.requestCaptureNow(true);
                    main.postDelayed(vadTicker, 120L);
                } else {
                    if (!requestActive && !toolBatchActive && uiState == UI_LISTENING) {
                        statusDetail = "在听你说";
                    }
                }
                notifyHudOnly();
            });
        }

        @Override
        public void onError(String message) {
            if (!active) return;
            String notice = message == null ? "" : message.trim();
            boolean first = notice.isEmpty() || audioNotice == null || audioNotice.isEmpty();
            audioNotice = notice;
            if (!notice.isEmpty() && first) addErrorEntry(notice);
            notifyHudOnly();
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
        timeline.clear();
        nextTimelineId = 1L;
        activeThoughtEntry = null;
        activeAssistantEntry = null;
        approvalTimelineEntry = null;
        pausedByUser = false;
        vadSpeaking = false;
        audioNotice = "";
        errorText = "";
        partialText = "";
        loadPreferences();
        actionExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "conatus-live-tools");
            t.setDaemon(true);
            return t;
        });
        modelClient = new LiveTextClient();
        recorder = new LiveVadRecorder(app, vadListener);
        recorder.start();

        behaviorIfLocked();
        companionText = "我在。直接说话，我会看着屏幕帮你操作。";
        addTimeline(TL_ASSISTANT, "意动桌面", companionText, "", TL_STATE_DONE);
        AgentRuntime runtime = AgentRuntime.get(app);
        mirror = runtime.getOrCreateRun(taskId, "");
        mirror.beginLiveMirror("");
        mirror.appendLiveCompanion(companionText);
        LiveAnnotationOverlay.setVisible(false);
        updateMediaPolicy();
        if (!config.hasKey() || !config.hasModel() || !config.isGoogle() || !isTextModel(config.modelId)) {
            errorText = configErrorText();
            statusDetail = errorText;
            uiState = UI_ERROR;
            latencyState = "未配置";
            addErrorEntry(errorText);
        } else if (isMediaPaused()) {
            uiState = UI_PAUSED;
            statusDetail = "已暂停 · 回到其他应用后继续";
            latencyState = "本地 VAD · 已暂停";
        } else {
            uiState = UI_LISTENING;
            statusDetail = "在听你说";
            latencyState = "本地 VAD · 待命";
        }
        Log.i(TAG, "Live session begin model=" + config.modelId + " provider=" + config.providerLabel
                + " thinking=" + thinkingEnabled);
        main.postDelayed(frameTicker, 260L);
        if (ConatusAccessibilityService.get() != null) {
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
        // The compact panel has no feature toggles: every capability is on by default.
        android.content.SharedPreferences prefs = LiveAgentConfig.prefs(app);
        mode = LiveAgentConfig.MODE_DRIVE;
        annotationsEnabled = true;
        proactiveEnabled = true;
        thinkingEnabled = false;
        micMuted = false;
        prefs.edit()
                .putInt(LiveAgentConfig.PREF_LAST_MODE, mode)
                .putBoolean(LiveAgentConfig.PREF_ANNOTATIONS, true)
                .putBoolean(LiveAgentConfig.PREF_PROACTIVE, true)
                .putBoolean(LiveAgentConfig.PREF_THINKING, false)
                .apply();
    }

    private boolean isTextModel(String modelId) {
        if (modelId == null) return false;
        String id = modelId.trim().toLowerCase(Locale.ROOT);
        if (id.isEmpty()) return false;
        return !(id.contains("live") || id.contains("robotics") || id.contains("transcribe")
                || id.contains("tts") || id.contains("image") || id.contains("embedding")
                || id.contains("decision") || id.contains("lyria") || id.contains("omni"));
    }

    private String configErrorText() {
        if (config == null || !config.hasKey()) {
            return "Live Provider 未配置 API Key。请在 设置 → Live Provider 填写 Google AI Studio (Gemini) API Key，或点「填写 Key」。";
        }
        if (!config.hasModel()) {
            return "未选择 Live 模型。请在 设置 → Live Provider 启用 Gemini 文本模型（如 gemini-helium）。";
        }
        if (!config.isGoogle()) {
            return "Live 模式仅支持 Google Live Provider（Gemini API）。请在 设置 → Live Provider 使用 Google。";
        }
        return "当前模型 " + config.modelId + " 不能用于 Live（需要文本/工具生成模型，如 gemini-helium）。";
    }

    private void reloadConfig() {
        if (!active) return;
        LiveAgentConfig.Config old = config;
        LiveAgentConfig.Config fresh = LiveAgentConfig.resolve(app);
        boolean oldValid = old != null && old.available() && old.isGoogle() && isTextModel(old.modelId);
        boolean newValid = fresh.available() && fresh.isGoogle() && isTextModel(fresh.modelId);
        boolean keyChanged = old == null || !clean(old.apiKey).equals(clean(fresh.apiKey));
        boolean modelChanged = old == null || !clean(old.modelId).equals(clean(fresh.modelId));
        config = fresh;
        if (!newValid) {
            if (requestActive) {
                requestActive = false;
                if (modelClient != null) modelClient.cancel();
            }
            pendingInputs.clear();
            pendingModelContinuation = false;
            errorText = configErrorText();
            statusDetail = errorText;
            uiState = UI_ERROR;
            latencyState = "未配置";
            addErrorEntry(errorText);
            notifyState();
            return;
        }
        if (modelChanged || keyChanged || !oldValid) {
            if (requestActive) {
                requestActive = false;
                if (modelClient != null) modelClient.cancel();
                consecutiveErrors = 0;
                if (modelHistory.length() > 0) {
                    sendModelRequest();
                } else {
                    refreshUiState();
                    notifyState();
                }
            } else {
                if (modelChanged && old != null && old.hasModel()) {
                    companionText = "已切换到 " + fresh.modelLabel + "。";
                    remember("意动桌面: " + companionText);
                    if (mirror != null) mirror.appendLiveCompanion(companionText);
                    Log.i(TAG, "Live model switched to " + fresh.modelId);
                }
                errorText = "";
                refreshUiState();
                notifyState();
                if (!toolBatchActive && !pendingInputs.isEmpty()) schedulePump(0L);
            }
        } else {
            if (uiState == UI_ERROR && newValid) {
                errorText = "";
                refreshUiState();
            }
            notifyHudOnly();
        }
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
        main.removeCallbacks(vadTicker);
        actionEpoch++;
        resolveApprovalInternal(false);
        pendingInputs.clear();
        pendingModelContinuation = false;
        pausedByUser = false;
        vadSpeaking = false;
        activeThoughtEntry = null;
        activeAssistantEntry = null;
        approvalTimelineEntry = null;
        if (modelClient != null) {
            try {
                modelClient.close();
            } catch (Throwable ignored) {
            }
            modelClient = null;
        }
        if (actionExecutor != null) {
            List<Runnable> dropped = actionExecutor.shutdownNow();
            if (!dropped.isEmpty()) Log.d(TAG, "Dropped queued tool batches: " + dropped.size());
            actionExecutor = null;
        }
        LiveVadRecorder rec = recorder;
        recorder = null;
        if (rec != null) {
            try {
                rec.stop();
            } catch (Throwable ignored) {
            }
        }
        if (screen != null) {
            try {
                screen.stop();
            } catch (Throwable ignored) {
            }
        }
        requestActive = false;
        toolBatchActive = false;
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
                return "正在听你说";
            case UI_OBSERVING:
                return "陪伴观察中";
            case UI_THINKING:
                return "正在思考";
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
                return "准备中";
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

    boolean isThinkingEnabled() {
        return thinkingEnabled;
    }

    boolean needsKey() {
        return config == null || !config.hasKey();
    }

    boolean needsConfig() {
        return config == null || !config.available() || !config.isGoogle() || !isTextModel(config.modelId);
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
        return requestActive || toolBatchActive || !pendingInputs.isEmpty() || approvalPending;
    }

    boolean isVoiceActive() {
        return !micMuted && active && !ownUiForeground && screenInteractive;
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
        if (!pendingInputs.isEmpty() && d != null && !d.contains("补充")) {
            d = d + " · 已缓存 " + pendingInputs.size() + " 条新输入";
        }
        return d;
    }

    String latencyLabel() {
        return latencyState == null ? "" : latencyState;
    }

    String contextLine() {
        String pkg = foregroundPackage == null ? "" : foregroundPackage;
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
        if (ownUiForeground || !screenInteractive) sb.append(" · 已暂停");
        else if (micMuted) sb.append(" · 麦克风静音");
        else sb.append(" · 本地 VAD");
        if (frame != null && frame.dark) sb.append(" · 画面不可见");
        if (LiveSafety.isSensitivePackage(pkg)) sb.append(" · 敏感界面仅陪伴");
        return sb.toString();
    }

    private void notifyHudOnly() {
        LiveHudOverlay.notifySessionChanged();
    }

    private void notifyState() {
        LiveHudOverlay.notifySessionChanged();
        LiveSessionService.updateStatus(statusLabel());
    }

    // ------------------------------------------------------------------ compact transcript / VAD

    private TimelineEntry addTimeline(int kind, String title, String body, String meta, int state) {
        TimelineEntry entry = new TimelineEntry(nextTimelineId++, kind, title, body, meta, state);
        timeline.add(entry);
        while (timeline.size() > MAX_TIMELINE_ENTRIES) {
            TimelineEntry removed = timeline.remove(0);
            if (removed == activeThoughtEntry) activeThoughtEntry = null;
            if (removed == activeAssistantEntry) activeAssistantEntry = null;
            if (removed == approvalTimelineEntry) approvalTimelineEntry = null;
        }
        return entry;
    }

    private void addErrorEntry(String message) {
        String text = message == null ? "" : message.trim();
        if (text.isEmpty()) return;
        if (!timeline.isEmpty()) {
            TimelineEntry last = timeline.get(timeline.size() - 1);
            if (last.kind == TL_SYSTEM && last.state == TL_STATE_ERROR && text.equals(last.body)) return;
        }
        addTimeline(TL_SYSTEM, "错误", text, "", TL_STATE_ERROR);
    }

    private TimelineEntry findTimelineEntry(long id) {
        if (id <= 0L) return null;
        for (int i = timeline.size() - 1; i >= 0; i -= 1) {
            TimelineEntry entry = timeline.get(i);
            if (entry.id == id) return entry;
        }
        return null;
    }

    private void updateToolEntry(long entryId, String summary, boolean ok) {
        TimelineEntry entry = findTimelineEntry(entryId);
        if (entry == null) return;
        String text = summary == null ? "" : summary.trim();
        entry.meta = (ok ? "→ " : "✕ ") + text;
        entry.state = ok ? TL_STATE_DONE : TL_STATE_ERROR;
        notifyHudOnly();
    }

    private void finishStreamingEntries(String note) {
        if (activeThoughtEntry != null) {
            if (activeThoughtEntry.body == null || activeThoughtEntry.body.trim().isEmpty()) {
                activeThoughtEntry.body = note == null || note.isEmpty() ? "（无可见思考内容）" : note;
            }
            activeThoughtEntry.state = TL_STATE_DONE;
            activeThoughtEntry = null;
        }
        if (activeAssistantEntry != null) {
            activeAssistantEntry.state = TL_STATE_DONE;
            activeAssistantEntry = null;
        }
    }

    List<TimelineEntry> timelineSnapshot() {
        return new ArrayList<>(timeline);
    }

    int getVadState() {
        if (!active) return VAD_STATE_STOPPED;
        if (pausedByUser || ownUiForeground || !screenInteractive) return VAD_STATE_PAUSED;
        if (audioNotice != null && !audioNotice.trim().isEmpty()) return VAD_STATE_ERROR;
        if (recorder == null || !recorder.isRunning()) return VAD_STATE_STOPPED;
        if (recorder.isMuted()) return VAD_STATE_PAUSED;
        if (vadSpeaking) return VAD_STATE_SPEAKING;
        return VAD_STATE_LISTENING;
    }

    String vadStatusLabel() {
        switch (getVadState()) {
            case VAD_STATE_LISTENING:
                return "VAD · 正在监听";
            case VAD_STATE_SPEAKING: {
                long elapsed = Math.max(0L, SystemClock.uptimeMillis() - vadSpeechStartedAt);
                return "VAD · 收音中 " + String.format(Locale.ROOT, "%.1fs", elapsed / 1000f);
            }
            case VAD_STATE_ERROR:
                return "VAD · 麦克风不可用";
            case VAD_STATE_PAUSED:
                return "VAD · 已暂停";
            case VAD_STATE_STOPPED:
            default:
                return "VAD · 未启动";
        }
    }

    boolean isPausedByUser() {
        return pausedByUser;
    }

    private void refreshUiState() {
        if (!active) return;
        if (approvalPending) {
            uiState = UI_APPROVAL;
            return;
        }
        if (pausedByUser) {
            uiState = UI_PAUSED;
            return;
        }
        if (!screenInteractive || ownUiForeground) {
            uiState = UI_PAUSED;
            return;
        }
        if (needsConfig()) {
            uiState = UI_ERROR;
            return;
        }
        if (toolBatchActive) {
            uiState = UI_ACTING;
            return;
        }
        if (requestActive) {
            uiState = UI_THINKING;
            return;
        }
        if (pendingModelContinuation || !pendingInputs.isEmpty()) {
            uiState = UI_THINKING;
            return;
        }
        if (uiState == UI_ERROR && errorText != null && !errorText.isEmpty()) return;
        uiState = UI_LISTENING;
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
        statusDetail = proactiveEnabled ? "主动陪伴已开启 · 下一轮生效" : "主动陪伴已关闭 · 下一轮生效";
        notifyState();
    }

    void toggleThinking() {
        thinkingEnabled = !thinkingEnabled;
        LiveAgentConfig.prefs(app).edit()
                .putBoolean(LiveAgentConfig.PREF_THINKING, thinkingEnabled).apply();
        statusDetail = thinkingEnabled ? "思考已开启 · 下一轮生效" : "思考已关闭 · 下一轮生效";
        notifyState();
    }

    void onMicButtonPressed() {
        micMuted = !micMuted;
        updateMediaPolicy();
        statusDetail = micMuted ? "麦克风已静音" : "麦克风已开启";
        notifyState();
    }

    /** The panel's single pause/resume control. Pausing stops listening and the current turn. */
    void togglePauseByUser() {
        main.post(() -> {
            if (!active) return;
            if (pausedByUser) {
                pausedByUser = false;
                errorText = "";
                statusDetail = "在听你说";
                if (screen != null) screen.requestCaptureNow(true);
            } else {
                pausedByUser = true;
                actionEpoch++;
                resolveApprovalInternal(false);
                if (approvalPending || approvalTimelineEntry != null) {
                    approvalPending = false;
                    approvalText = "";
                    if (approvalTimelineEntry != null) {
                        approvalTimelineEntry.meta = "→ 已取消";
                        approvalTimelineEntry.state = TL_STATE_ERROR;
                        approvalTimelineEntry = null;
                    }
                }
                pendingInputs.clear();
                pendingModelContinuation = false;
                if (requestActive) {
                    requestActive = false;
                    if (modelClient != null) modelClient.cancel();
                }
                finishStreamingEntries("已暂停，当前生成已停止");
                vadSpeaking = false;
                main.removeCallbacks(vadTicker);
                LiveAnnotationOverlay.clear();
                errorText = "";
                statusDetail = "已暂停";
            }
            updateMediaPolicy();
            refreshUiState();
            notifyState();
        });
    }

    void markHudCollapsedForCleanFrame() {
        // Screen frames are captured lazily; nothing to clean up.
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
        if (needsConfig()) reloadConfig();
        if (needsConfig()) {
            errorText = configErrorText();
            statusDetail = errorText;
            uiState = UI_ERROR;
            addErrorEntry(errorText);
            notifyState();
            return;
        }
        UserInput input = new UserInput();
        input.text = text;
        input.createdAt = System.currentTimeMillis();
        pendingInputs.addLast(input);
        addTimeline(TL_USER, "你", text, "", TL_STATE_DONE);
        userText = text;
        partialText = "";
        errorText = "";
        remember("用户: " + clip(text, 90));
        if (mirror != null) {
            mirror.appendLiveUser(text);
            if (!titleFromUser) {
                titleFromUser = true;
                mirror.retitle(HistoryLabels.prefix("【实时】",
                        clip(text.replace('\n', ' '), 28), "实时接管"));
            }
        }
        statusDetail = requestActive || toolBatchActive ? "已收到文字 · 当前步骤结束后一起处理" : "收到文字 · 处理中…";
        if (screen != null) screen.requestCaptureNow(true);
        notifyHudOnly();
        if (!requestActive && !toolBatchActive) schedulePump(FRESH_FRAME_WAIT_MS);
    }

    private void handleVoiceUtterance(byte[] wav, long durationMs) {
        if (!active || pausedByUser || wav == null || wav.length <= 44) return;
        if (needsConfig()) reloadConfig();
        if (needsConfig()) {
            errorText = configErrorText();
            statusDetail = errorText;
            uiState = UI_ERROR;
            addErrorEntry(errorText);
            notifyState();
            return;
        }
        boolean queued = requestActive || toolBatchActive;
        UserInput input = new UserInput();
        input.wav = wav;
        input.durationMs = durationMs;
        input.createdAt = System.currentTimeMillis();
        pendingInputs.addLast(input);
        String seconds = String.format(Locale.ROOT, "%.1f", durationMs / 1000f);
        addTimeline(TL_USER, "你", "语音输入 · " + seconds + " 秒" + (queued ? " · 已排队" : ""),
                "", TL_STATE_DONE);
        userText = "语音输入 " + seconds + " 秒";
        partialText = "";
        errorText = "";
        remember("用户语音 " + seconds + " 秒");
        if (mirror != null) {
            mirror.appendLiveUser("（语音输入 " + seconds + " 秒）");
            if (!titleFromUser) {
                titleFromUser = true;
                mirror.retitle(HistoryLabels.prefix("【实时】", "语音指令 " + seconds + "s", "实时接管"));
            }
        }
        statusDetail = requestActive || toolBatchActive ? "收到补充语音 · 当前步骤结束后一起处理" : "收到语音 · 处理中…";
        Log.i(TAG, "voice utterance " + seconds + "s bytes=" + wav.length
                + " busy=" + (requestActive || toolBatchActive) + " queued=" + pendingInputs.size());
        if (screen != null) screen.requestCaptureNow(true);
        notifyHudOnly();
        if (!requestActive && !toolBatchActive) schedulePump(FRESH_FRAME_WAIT_MS);
    }

    private void schedulePump(long delayMs) {
        if (!active) return;
        main.postDelayed(() -> {
            if (active) pump();
        }, Math.max(0L, delayMs));
    }

    // ------------------------------------------------------------------ steering/queue loop

    private void pump() {
        if (!active || pausedByUser || requestActive || toolBatchActive || approvalPending) return;
        if (needsConfig()) {
            errorText = configErrorText();
            statusDetail = errorText;
            uiState = UI_ERROR;
            addErrorEntry(errorText);
            notifyState();
            return;
        }
        if (pendingInputs.isEmpty()) {
            if (pendingModelContinuation) {
                sendModelRequest();
            } else {
                refreshUiState();
                notifyHudOnly();
            }
            return;
        }
        List<UserInput> inputs = new ArrayList<>();
        while (!pendingInputs.isEmpty()) inputs.add(pendingInputs.removeFirst());
        try {
            JSONObject userContent = buildUserContent(inputs);
            modelHistory.put(userContent);
            trimHistory();
        } catch (Throwable error) {
            Log.w(TAG, "Unable to build user content", error);
            errorText = "构建请求失败：" + shortMessage(error);
            statusDetail = errorText;
            uiState = UI_ERROR;
            notifyState();
            return;
        }
        pendingModelContinuation = false;
        sendModelRequest();
    }

    private JSONObject buildUserContent(List<UserInput> inputs) throws Exception {
        JSONObject content = new JSONObject();
        content.put("role", "user");
        JSONArray parts = new JSONArray();
        for (UserInput input : inputs) {
            if (input.wav != null && input.wav.length > 0) {
                JSONObject inline = new JSONObject();
                inline.put("mimeType", "audio/wav");
                inline.put("data", Base64.encodeToString(input.wav, Base64.NO_WRAP));
                parts.put(new JSONObject().put("inlineData", inline));
            }
            if (input.text != null && !input.text.trim().isEmpty()) {
                parts.put(new JSONObject().put("text", input.text.trim()));
            }
        }
        LiveScreenSource.Frame frame = screen == null ? null : screen.latest();
        if (frame != null && frame.jpeg != null && frame.jpeg.length > 0 && !frame.dark) {
            JSONObject inline = new JSONObject();
            inline.put("mimeType", "image/jpeg");
            inline.put("data", Base64.encodeToString(frame.jpeg, Base64.NO_WRAP));
            parts.put(new JSONObject().put("inlineData", inline));
        } else {
            parts.put(new JSONObject().put("text",
                    frame != null && frame.dark
                            ? "（当前屏幕画面不可见，请优先调用 get_screen 读取无障碍树。）"
                            : "（暂时没有屏幕画面，请调用 get_screen 读取当前界面。）"));
        }
        content.put("parts", parts);
        return content;
    }

    private void sendModelRequest() {
        if (!active || pausedByUser || requestActive || toolBatchActive) return;
        if (needsConfig()) {
            errorText = configErrorText();
            statusDetail = errorText;
            uiState = UI_ERROR;
            addErrorEntry(errorText);
            notifyState();
            return;
        }
        if (modelHistory.length() == 0) return;
        if (modelClient == null) modelClient = new LiveTextClient();
        requestActive = true;
        errorText = "";
        companionText = "";
        currentModelText = "";
        activeThoughtEntry = null;
        activeAssistantEntry = null;
        lastTextNotifyAt = 0L;
        if (thinkingEnabled) {
            activeThoughtEntry = addTimeline(TL_THOUGHT, "思考", "", "", TL_STATE_RUNNING);
        }
        lastRequestStartedAt = SystemClock.uptimeMillis();
        lastTurnUiAt = 0L;
        statusDetail = "正在理解…";
        latencyState = "本地 VAD · 请求中";
        uiState = UI_THINKING;
        Log.i(TAG, "request start model=" + config.modelId + " history=" + modelHistory.length()
                + " queue=" + pendingInputs.size() + " thinking=" + thinkingEnabled);
        notifyState();
        final LiveTextClient.Callback callback = new LiveTextClient.Callback() {
            @Override
            public void onTextDelta(String delta) {
                if (!active || !requestActive || delta == null || delta.isEmpty()) return;
                currentModelText += delta;
                if (activeAssistantEntry == null) {
                    activeAssistantEntry = addTimeline(TL_ASSISTANT, "意动桌面", "", "", TL_STATE_RUNNING);
                }
                activeAssistantEntry.body = activeAssistantEntry.body + delta;
                companionText = currentModelText.trim();
                statusDetail = "正在回应…";
                long now = SystemClock.uptimeMillis();
                if (now - lastTextNotifyAt >= 70L) {
                    lastTextNotifyAt = now;
                    notifyHudOnly();
                }
            }

            @Override
            public void onThoughtDelta(String delta) {
                if (!active || !requestActive || !thinkingEnabled
                        || delta == null || delta.isEmpty()) return;
                if (activeThoughtEntry == null) {
                    activeThoughtEntry = addTimeline(TL_THOUGHT, "思考", "", "", TL_STATE_RUNNING);
                }
                activeThoughtEntry.body = activeThoughtEntry.body + delta;
                long now = SystemClock.uptimeMillis();
                if (now - lastTextNotifyAt >= 70L) {
                    lastTextNotifyAt = now;
                    notifyHudOnly();
                }
            }

            @Override
            public void onComplete(JSONArray modelParts, String text, JSONArray functionCalls, JSONObject usage) {
                if (!active || !requestActive) return;
                requestActive = false;
                consecutiveErrors = 0;
                long elapsed = Math.max(0L, SystemClock.uptimeMillis() - lastRequestStartedAt);
                lastRequestLatencyMs = elapsed;
                latencyState = "本地 VAD · 上轮 " + String.format(Locale.ROOT, "%.1fs", elapsed / 1000f);
                try {
                    JSONObject modelContent = new JSONObject();
                    modelContent.put("role", "model");
                    modelContent.put("parts", modelParts == null ? new JSONArray() : modelParts);
                    modelHistory.put(modelContent);
                    trimHistory();
                } catch (Throwable error) {
                    Log.w(TAG, "Unable to append model history", error);
                }
                if (activeThoughtEntry != null) {
                    if (activeThoughtEntry.body == null || activeThoughtEntry.body.trim().isEmpty()) {
                        activeThoughtEntry.body = "模型未返回可见思考内容";
                    }
                    activeThoughtEntry.state = TL_STATE_DONE;
                    activeThoughtEntry = null;
                }
                String finalText = text == null ? "" : text.trim();
                if (!finalText.isEmpty()) {
                    if (activeAssistantEntry == null) {
                        activeAssistantEntry = addTimeline(TL_ASSISTANT, "意动桌面", finalText, "", TL_STATE_DONE);
                    } else {
                        activeAssistantEntry.body = finalText;
                        activeAssistantEntry.state = TL_STATE_DONE;
                    }
                    companionText = finalText;
                    remember("意动桌面: " + clip(finalText, 90));
                    if (mirror != null) mirror.appendLiveCompanion(finalText);
                } else if (currentModelText != null && !currentModelText.trim().isEmpty()) {
                    companionText = currentModelText.trim();
                    if (activeAssistantEntry != null) activeAssistantEntry.state = TL_STATE_DONE;
                } else if (activeAssistantEntry != null) {
                    activeAssistantEntry.state = TL_STATE_DONE;
                }
                activeAssistantEntry = null;
                int calls = functionCalls == null ? 0 : functionCalls.length();
                Log.i(TAG, "request complete ms=" + elapsed + " textChars=" + finalText.length()
                        + " functionCalls=" + calls + " history=" + modelHistory.length()
                        + " usage=" + usageSummary(usage));
                if (calls > 0) {
                    startToolBatch(functionCalls);
                } else {
                    statusDetail = "在听你说";
                    refreshUiState();
                    notifyState();
                    if (!pendingInputs.isEmpty()) schedulePump(0L);
                }
            }

            @Override
            public void onError(String message) {
                if (!active || !requestActive) return;
                requestActive = false;
                consecutiveErrors++;
                errorText = message == null ? "模型请求失败" : message;
                statusDetail = errorText;
                latencyState = "本地 VAD · 出错";
                uiState = UI_ERROR;
                if (activeThoughtEntry != null) {
                    if (activeThoughtEntry.body == null || activeThoughtEntry.body.trim().isEmpty()) {
                        activeThoughtEntry.body = "思考已中断";
                    }
                    activeThoughtEntry.state = TL_STATE_ERROR;
                    activeThoughtEntry = null;
                }
                if (activeAssistantEntry != null) {
                    activeAssistantEntry.state = TL_STATE_ERROR;
                    activeAssistantEntry = null;
                }
                addErrorEntry(errorText);
                Log.w(TAG, "request error (" + consecutiveErrors + "): " + errorText);
                notifyState();
                if (!pendingInputs.isEmpty() && consecutiveErrors <= 1) {
                    main.postDelayed(() -> {
                        if (active) pump();
                    }, 1500L);
                }
            }

            @Override
            public void onCanceled() {
                if (!active) return;
                requestActive = false;
                finishStreamingEntries("已取消当前生成");
                refreshUiState();
                notifyHudOnly();
            }
        };
        modelClient.startTurn(config, buildLiveInstructions(), modelHistory, buildTools(),
                thinkingEnabled, callback);
    }

    private static String usageSummary(JSONObject usage) {
        if (usage == null) return "n/a";
        return usage.optInt("promptTokenCount", 0) + "in/"
                + (usage.optInt("candidatesTokenCount", 0) + usage.optInt("thoughtsTokenCount", 0))
                + "out";
    }

    private void startToolBatch(JSONArray functionCalls) {
        if (!active || functionCalls == null || functionCalls.length() == 0) return;
        toolBatchActive = true;
        uiState = UI_ACTING;
        statusDetail = "正在操作…";
        ToolBatchTask task = new ToolBatchTask();
        task.calls = functionCalls;
        task.epoch = actionEpoch;
        task.entryIds = new long[functionCalls.length()];
        for (int i = 0; i < functionCalls.length(); i += 1) {
            JSONObject call = functionCalls.optJSONObject(i);
            if (call == null) continue;
            String name = call.optString("name", "");
            JSONObject args = call.optJSONObject("args");
            String title = "工具 · " + (name.isEmpty() ? "未知" : name);
            String body = describeToolCall(name, args);
            TimelineEntry entry = addTimeline(TL_TOOL, title, body, "", TL_STATE_RUNNING);
            task.entryIds[i] = entry.id;
        }
        // Do not keep the conversation panel covering the app while tools run.
        LiveHudOverlay.collapsePanelForAction();
        notifyState();
        ExecutorService executor = actionExecutor;
        if (executor == null || executor.isShutdown()) {
            toolBatchActive = false;
            refreshUiState();
            notifyHudOnly();
            return;
        }
        try {
            executor.execute(() -> runToolBatch(task));
        } catch (Throwable error) {
            toolBatchActive = false;
            errorText = "无法调度工具调用";
            uiState = UI_ERROR;
            Log.w(TAG, "Unable to schedule tool batch", error);
            notifyState();
        }
    }

    private void runToolBatch(ToolBatchTask task) {
        JSONArray responses = new JSONArray();
        if (task.calls == null) task.calls = new JSONArray();
        for (int i = 0; i < task.calls.length(); i += 1) {
            JSONObject call = task.calls.optJSONObject(i);
            if (call == null) continue;
            String name = call.optString("name", "");
            String callId = call.optString("id", "");
            JSONObject args = call.optJSONObject("args");
            if (args == null) args = new JSONObject();
            JSONObject result;
            try {
                if (!active || task.epoch != actionEpoch) {
                    result = errorJson("canceled", "已取消");
                } else if ("get_screen".equals(name)) {
                    ToolTask t = new ToolTask();
                    t.name = name;
                    t.args = args;
                    t.epoch = task.epoch;
                    result = toolGetScreen(t);
                } else if ("act".equals(name)) {
                    ToolTask t = new ToolTask();
                    t.name = name;
                    t.args = args;
                    t.epoch = task.epoch;
                    result = toolAct(t, args);
                } else {
                    result = errorJson("unknown_tool", "未知工具：" + name);
                }
            } catch (Throwable error) {
                Log.w(TAG, "Tool failed: " + name, error);
                result = errorJson("tool_exception", "工具执行出错：" + shortMessage(error));
            }
            try {
                JSONObject functionResponse = new JSONObject();
                functionResponse.put("name", name);
                if (!callId.isEmpty()) functionResponse.put("id", callId);
                functionResponse.put("response", result == null ? new JSONObject() : result);
                responses.put(new JSONObject().put("functionResponse", functionResponse));
            } catch (Throwable error) {
                Log.w(TAG, "Unable to build functionResponse", error);
            }
            final long entryId = task.entryIds != null && i < task.entryIds.length ? task.entryIds[i] : 0L;
            final boolean toolOk = result != null && result.optBoolean("ok", false);
            final String toolSummary = result == null ? "" : result.optString("summary", "");
            if (entryId > 0L) {
                main.post(() -> updateToolEntry(entryId, toolSummary, toolOk));
            }
            Log.i(TAG, "tool result name=" + name + " ok=" + toolOk
                    + " summary=" + clip(toolSummary, 120));
        }
        final JSONArray finalResponses = responses;
        main.post(() -> onToolBatchFinished(task, finalResponses));
    }

    private void onToolBatchFinished(ToolBatchTask task, JSONArray responses) {
        if (!active) return;
        toolBatchActive = false;
        try {
            JSONArray parts = new JSONArray();
            for (int i = 0; i < responses.length(); i += 1) {
                JSONObject response = responses.optJSONObject(i);
                if (response != null) parts.put(response);
            }
            JSONObject content = new JSONObject();
            content.put("role", "user");
            content.put("parts", parts);
            modelHistory.put(content);
            trimHistory();
        } catch (Throwable error) {
            Log.w(TAG, "Unable to append function responses", error);
        }
        if (task.epoch != actionEpoch) {
            // Explicit cancel / human takeover: keep history protocol-complete with the
            // canceled tool responses, but do not automatically start another model turn.
            pendingModelContinuation = false;
            refreshUiState();
            notifyState();
            return;
        }
        pendingModelContinuation = true;
        if (screen != null) screen.requestCaptureNow(true);
        refreshUiState();
        notifyHudOnly();
        if (!pendingInputs.isEmpty()) schedulePump(FRESH_FRAME_WAIT_MS);
        else pump();
    }

    private static String describeToolCall(String name, JSONObject args) {
        if ("get_screen".equals(name)) return "读取当前屏幕";
        if ("act".equals(name)) {
            String command = args == null ? "" : args.optString("command", "").trim();
            return command.isEmpty() ? "（空命令）" : command;
        }
        if (args == null || args.length() == 0) return "…";
        return args.toString();
    }

    private void trimHistory() {
        while (modelHistory.length() > MAX_HISTORY_ENTRIES) {
            modelHistory.remove(0);
        }
        while (modelHistory.length() > 0) {
            JSONObject first = modelHistory.optJSONObject(0);
            if (first == null) {
                modelHistory.remove(0);
                continue;
            }
            boolean userRole = "user".equals(first.optString("role", ""));
            if (!userRole) {
                modelHistory.remove(0);
                continue;
            }
            JSONArray parts = first.optJSONArray("parts");
            boolean functionResponseOnly = parts != null && parts.length() > 0;
            if (parts != null) {
                for (int i = 0; i < parts.length(); i += 1) {
                    JSONObject part = parts.optJSONObject(i);
                    if (part != null && (part.has("inlineData") || part.has("text")) && !part.has("functionResponse")) {
                        functionResponseOnly = false;
                        break;
                    }
                }
            }
            if (!functionResponseOnly) break;
            modelHistory.remove(0);
        }
    }

    void interruptByUser(String reason) {
        main.post(() -> {
            if (!active) return;
            actionEpoch++;
            resolveApprovalInternal(false);
            pendingInputs.clear();
            pendingModelContinuation = false;
            if (requestActive) {
                requestActive = false;
                if (modelClient != null) modelClient.cancel();
            }
            finishStreamingEntries("已取消当前生成");
            statusDetail = "已取消当前生成 · 在听你说";
            errorText = "";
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
            if (approvalTimelineEntry != null) {
                approvalTimelineEntry.meta = allow ? "→ 已允许" : "→ 已取消";
                approvalTimelineEntry.state = allow ? TL_STATE_DONE : TL_STATE_ERROR;
                approvalTimelineEntry = null;
            }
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
        if (name.isEmpty() || "com.android.systemui".equals(name) || "android".equals(name)) {
            return;
        }
        if (name.equals(app.getPackageName())) {
            if (MainActivity.isHomeVisible() && !name.equals(foregroundPackage)) {
                foregroundPackage = name;
                lastContextApp = "意动桌面";
                lastPresentedHash = "";
                LiveAnnotationOverlay.clear();
                notifyHudOnly();
            }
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
            resolveApprovalInternal(false);
            vadSpeaking = false;
            main.removeCallbacks(vadTicker);
            LiveAnnotationOverlay.setVisible(false);
            uiState = UI_PAUSED;
            statusDetail = "已暂停 · 回到其他应用后继续";
        } else {
            if (pausedByUser) {
                uiState = UI_PAUSED;
                statusDetail = "已暂停";
            } else if (screenInteractive) {
                uiState = needsConfig() ? UI_ERROR : UI_LISTENING;
                if (!needsConfig()) statusDetail = "已恢复 · 在听你说";
            }
            if (screen != null && !pausedByUser) screen.requestCaptureNow(true);
        }
        updateMediaPolicy();
        refreshUiState();
        notifyState();
    }

    private void setScreenInteractive(boolean interactive) {
        if (screenInteractive == interactive) return;
        screenInteractive = interactive;
        if (!active) return;
        if (!interactive) {
            resolveApprovalInternal(false);
            vadSpeaking = false;
            main.removeCallbacks(vadTicker);
            uiState = UI_PAUSED;
            statusDetail = "屏幕已锁定 · 实时会话暂停";
        } else if (pausedByUser) {
            uiState = UI_PAUSED;
            statusDetail = "已暂停";
        } else if (!ownUiForeground) {
            uiState = needsConfig() ? UI_ERROR : UI_LISTENING;
            if (!needsConfig()) statusDetail = "已恢复 · 在听你说";
            if (screen != null) screen.requestCaptureNow(true);
        }
        updateMediaPolicy();
        refreshUiState();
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
        if (toolBatchActive) {
            actionEpoch++;
            statusDetail = "你接管了，我先停下。";
            notifyHudOnly();
        }
    }

    private boolean isMediaPaused() {
        return !active || pausedByUser || ownUiForeground || !screenInteractive;
    }

    private void updateMediaPolicy() {
        boolean paused = isMediaPaused();
        if (screen != null) screen.setCapturePaused(paused);
        LiveVadRecorder rec = recorder;
        if (rec != null) {
            rec.setPaused(paused);
            rec.setMuted(micMuted);
        }
        if (paused) {
            vadSpeaking = false;
            main.removeCallbacks(vadTicker);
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
            if (first || wall - lastFrameUiNotifyAt > 500L) {
                lastFrameUiNotifyAt = wall;
                notifyHudOnly();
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

    private JSONObject toolGetScreen(ToolTask task) throws Exception {
        if (!active) return errorJson("inactive", "实时会话已结束");
        if (ownUiForeground) return errorJson("own_ui", "意动桌面自己的界面在前台，实时接管已暂停");
        ConatusAccessibilityService service = ConatusAccessibilityService.get();
        if (service == null) return errorJson("accessibility_unavailable", "无障碍服务未连接");
        ConatusAccessibilityService.Snapshot snapshot = service.snapshot(120);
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
            return simpleOk("已收到；请直接输出文字回应，不需要 say/done 命令");
        }
        if (LiveDsl.INVALID.equals(action.kind)) {
            return errorJson("invalid_command", action.text == null ? "命令无效" : action.text);
        }
        if (!action.isControl()) {
            return errorJson("unsupported", "不支持的命令：" + action.kind);
        }

        if (!active || task.epoch != actionEpoch) return errorJson("canceled", "已取消");
        if (mode != LiveAgentConfig.MODE_DRIVE) {
            return errorJson("guide_mode", "讲解模式不执行控制操作，请只说话和标注");
        }
        if (ownUiForeground) return errorJson("own_ui", "意动桌面自己的界面在前台，实时接管已暂停");
        if (!screenInteractive) return errorJson("screen_locked", "屏幕已锁定或不可交互");
        ConatusAccessibilityService service = ConatusAccessibilityService.get();
        if (service == null) return errorJson("accessibility_unavailable", "无障碍服务未连接");

        String activePkg = "";
        try {
            activePkg = service.callOnMain(service::activePackage, 1800);
        } catch (Throwable ignored) {
        }
        if (LiveSafety.isSensitivePackage(activePkg)) {
            return errorJson("sensitive", "敏感界面 · 仅陪伴不操作");
        }
        ConatusAccessibilityService.Snapshot snapshot = service.snapshot(120);
        if (snapshot == null || snapshot.hidden) return errorJson("no_window", "当前没有可读取的窗口");
        String pkg = snapshot.packageName == null ? "" : snapshot.packageName;
        boolean ownHome = pkg.equals(app.getPackageName()) && MainActivity.isHomeVisible();
        if (pkg.equals(app.getPackageName()) && !ownHome) {
            return errorJson("own_ui", "当前是意动桌面自己的界面，不能操作");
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
            if (task.epoch != actionEpoch || !active) return errorJson("canceled", "已取消");
            snapshot = service.snapshot(120);
            if (snapshot == null || snapshot.hidden) return errorJson("no_window", "当前没有可读取的窗口");
            pkg = snapshot.packageName == null ? "" : snapshot.packageName;
            ownHome = pkg.equals(app.getPackageName()) && MainActivity.isHomeVisible();
            if (pkg.equals(app.getPackageName()) && !ownHome) return errorJson("own_ui", "当前是意动桌面自己的界面，不能操作");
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
        if (!active || task.epoch != actionEpoch) return errorJson("canceled", "已取消");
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
            // Pass-through is held by ConatusAccessibilityService until the injected
            // gesture completes (or its hard timeout), so taps under the HUD work.
        }
        settleAfterAction(settleMs, task.epoch, openedPackage);
        ConatusAccessibilityService.Snapshot after = null;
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

    private ConatusAccessibilityService.Snapshot quietSnapshot() {
        ConatusAccessibilityService service = ConatusAccessibilityService.get();
        if (service == null) return null;
        try {
            ConatusAccessibilityService.Snapshot snapshot = service.snapshot(120);
            if (snapshot == null || snapshot.hidden) return null;
            lastPresentedHash = String.valueOf(snapshot.outlineHash);
            updateToolSnapshot(snapshot);
            return snapshot;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void updateToolSnapshot(ConatusAccessibilityService.Snapshot snapshot) {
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

    private JSONObject screenJson(ConatusAccessibilityService.Snapshot snapshot) {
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

    private static JSONObject withScreen(JSONObject base, ConatusAccessibilityService.Snapshot snapshot) {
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
        final boolean timedOut = decision.timeout;
        main.post(() -> hideApprovalOnMain(latch, timedOut));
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
        if (approvalTimelineEntry == null) {
            approvalTimelineEntry = addTimeline(TL_SYSTEM, "需要确认", reason, "", TL_STATE_PENDING);
        } else {
            approvalTimelineEntry.title = "需要确认";
            approvalTimelineEntry.body = reason;
            approvalTimelineEntry.meta = "";
            approvalTimelineEntry.state = TL_STATE_PENDING;
        }
        notifyState();
    }

    private void hideApprovalOnMain(CountDownLatch latch, boolean timedOut) {
        if (pendingApprovalLatch != null && pendingApprovalLatch != latch) return;
        approvalPending = false;
        approvalText = "";
        if (approvalTimelineEntry != null) {
            approvalTimelineEntry.meta = timedOut ? "→ 确认超时，已取消" : "→ 已取消";
            approvalTimelineEntry.state = TL_STATE_ERROR;
            approvalTimelineEntry = null;
        }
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
        ConatusAccessibilityService svc = ConatusAccessibilityService.get();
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

    private static String pointHint(ConatusAccessibilityService.Snapshot snapshot, int x, int y) {
        if (snapshot == null || snapshot.width <= 0 || snapshot.height <= 0) return "";
        int px = Math.round(x * snapshot.width / 1000f);
        int py = Math.round(y * snapshot.height / 1000f);
        ConatusAccessibilityService.Node best = null;
        long bestArea = Long.MAX_VALUE;
        for (ConatusAccessibilityService.Node node : snapshot.nodes.values()) {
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

    private static String nodeHint(ConatusAccessibilityService.Snapshot snapshot, String eid) {
        if (snapshot == null || eid == null) return "";
        ConatusAccessibilityService.Node node = snapshot.nodes.get(eid);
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

    // ------------------------------------------------------------------ instructions & tools

    private JSONArray buildTools() {
        JSONArray tools = new JSONArray();
        try {
            JSONObject act = new JSONObject();
            act.put("name", "act");
            act.put("description", "在手机上执行一条动作或标注命令（单行）：tap / longpress / type / enter / scroll / swipe / back / home / recents / notifications / open / wait，或 circle / highlight / arrow / line / label / tapmark / clear，或 mode drive|guide。坐标是 0–1000 归一化坐标；eid 来自最新一次 get_screen 或 act 返回的屏幕树。");
            JSONObject actParams = new JSONObject();
            actParams.put("type", "OBJECT");
            JSONObject actProps = new JSONObject();
            actProps.put("command", new JSONObject()
                    .put("type", "STRING")
                    .put("description", "单行命令，例如：tap e12、type e3 你好 | submit、circle 280 420 70 设置"));
            actParams.put("properties", actProps);
            actParams.put("required", new JSONArray().put("command"));
            act.put("parameters", actParams);

            JSONObject getScreen = new JSONObject();
            getScreen.put("name", "get_screen");
            getScreen.put("description", "读取当前前台应用、屏幕尺寸和最新无障碍树（带 eid 的控件列表）。需要按 eid 精确操作或不确定界面内容时调用。");
            JSONObject gsParams = new JSONObject();
            gsParams.put("type", "OBJECT");
            gsParams.put("properties", new JSONObject());
            getScreen.put("parameters", gsParams);

            JSONArray declarations = new JSONArray();
            declarations.put(act);
            declarations.put(getScreen);
            JSONObject group = new JSONObject();
            group.put("functionDeclarations", declarations);
            tools.put(group);
        } catch (Throwable error) {
            Log.w(TAG, "Unable to build tool declarations", error);
        }
        return tools;
    }

    private String buildLiveInstructions() {
        String provider = config == null || config.providerLabel == null || config.providerLabel.isEmpty()
                ? "Live Provider" : config.providerLabel;
        String model = config == null || !config.hasModel()
                ? "Gemini" : (config.modelLabel + "（" + config.modelId + "）");
        StringBuilder sb = new StringBuilder();
        sb.append("你是「意动桌面」（Conatus），运行在 Android 手机上的实时屏幕伙伴，通过 ")
                .append(provider).append(" 的 ").append(model)
                .append(" 处理用户输入并返回文字与工具调用。\n");
        sb.append("用户只能通过语音与你交流（面板没有文字输入框），每次会发送一段语音（audio/wav）并附带一张当前手机屏幕截图。你能直接听懂语音内容、看懂屏幕画面；你只输出文字和工具调用，不需要生成语音，也不需要输出思考过程。请用自然、简短的中文回应（跟随用户语言），像坐在旁边的搭档；每次回应尽量 1–2 句，不要念坐标、eid、JSON 或内部规则。不要要求用户打字、发文字或点击面板上的其它按钮；需要停下时用户会自己点暂停或结束。屏幕上的悬浮面板/悬浮球对你完全不可见（截图与无障碍树都不包含它们），也不要假设屏幕上有面板内容。\n");
        sb.append("如果用户在你处理期间补充了新的语音，系统不会取消正在执行的工具；它会先把真实工具结果写回历史，再把新语音和最新屏幕画面一起发给你，请把工具结果和新指令一起考虑。你只需要根据最新输入继续。\n");
        sb.append("\n【屏幕与工具】\n");
        sb.append("你看到的截图是当前屏幕，但精确点击需要无障碍元素 id（eid）。你可以调用两个工具：\n");
        sb.append("- get_screen：读取当前前台应用和最新无障碍树（每行形如 e12*|Button|设置|[x,y]，坐标为 0–1000，* 可点击、~ 可输入、% 可滚动）。\n");
        sb.append("- act：执行一条手机动作或标注命令，command 只写一行：\n");
        sb.append("  控制：tap e12 / tap x y；longpress e12 / longpress x y；type e12 文本（加 | submit 可输入后提交）；enter；scroll up|down|left|right [eid]；swipe x1 y1 x2 y2 [毫秒]；back；home；recents；notifications；open 应用名或包名；wait 毫秒\n");
        sb.append("  标注：circle x y r [标签]；highlight x1 y1 x2 y2 [标签]；arrow x1 y1 x2 y2 [标签]；line x1 y1 x2 y2 [标签]；label x y 文本；tapmark x y [标签]；clear\n");
        sb.append("  模式：mode drive|guide\n");
        sb.append("规则：\n");
        sb.append("1. eid 只在最新一次 get_screen / act 返回的屏幕树中有效。要按 eid 操作前，如果不确定当前元素，先调用 get_screen；act 的结果会附带刷新后的屏幕树，可直接接着用。返回 stale_screen 或界面变了，就用新树里的 eid 重试。\n");
        sb.append("2. 需要操作时直接调用 act（不要只在文字里说“我帮你点”却不调用工具）。关键位置先用 circle/highlight/arrow + 标签标出来，再执行动作。一次只做 1–2 个低风险动作，做完看结果再继续；如果用户只是提问/闲聊，就直接用文字回答，不用调用工具。\n");
        sb.append("3. 标注会自动绑定到最近的控件并跟随滚动，控件消失时自动消失；完成后可以 clear 或留着。\n");
        sb.append("4. 优先用 eid；没有合适 eid（游戏/画布/无障碍树太差）才用坐标。不要编造屏幕内容；看不清就 get_screen 或让用户滚动/说明。\n");
        sb.append("5. 当前模式：")
                .append(mode == LiveAgentConfig.MODE_GUIDE ? "讲解模式（只许说话和标注，禁止控制动作）" : "操控模式（可以直接操作，同时用标注陪伴）")
                .append("。讲解模式或敏感界面（银行/支付/密码等）禁止控制动作，只讲解和标注。系统会本地拦截并返回 guide_mode / sensitive，不要硬试。\n");
        sb.append("6. 发送消息、付款、删除、卸载、发布、授权等不可逆动作会由系统自动弹出用户确认；等待工具结果即可，不要绕过或重复刷同一个动作。\n");
        sb.append("7. ").append(proactiveEnabled
                ? "主动陪伴开启：在回应或操作时看到错误、明显捷径或值得提醒的地方，可以主动用一句很短的话提示并标注；不要每句都刷屏。"
                : "主动陪伴关闭：只回应用户明确要求，不要主动插话或额外提示。").append("\n");
        sb.append("8. 当前思考等级：").append(thinkingEnabled ? "较深（low）" : "最低延迟（minimal）").append("。\n");
        return sb.toString();
    }
}
