package com.cream.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.method.LinkMovementMethod;
import android.text.method.PasswordTransformationMethod;
import android.text.style.ClickableSpan;
import android.util.Base64;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Space;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground viewer for a background AgentRun. It only renders events and
 * forwards user input; execution, retries and persistence live in AgentRun.
 */
public final class AgentChatController {
    private static final String TAG = "CreamAgentView";
    private static final String PREFS = "cream_launcher";
    private static final String PREF_API_KEY = "agent_api_key";
    private static final int UI_TEXT_LIMIT = 12_000;
    private static final String MODEL = "deepseek-v4.1-flash";

    private final Activity activity;
    private final AgentHost host;
    private final AgentSurfaceStore surfaceStore;
    private final AgentRun engine;
    private final ConversationDb conversationDb;
    private final String conversationId;
    private int lastRenderedSeq = -1;
    private final Map<String, View> surfaceViews = new HashMap<>();
    private final Runnable onClear;
    private final Runnable onClose;
    private final java.util.function.Consumer<String> onReply;
    private final Runnable onChanged;
    @Nullable
    private Runnable onWorkStateChanged;

    private final ScrollView scrollView;
    private final LinearLayout trace;
    private final TextView footer;
    private final TextView stopButton;
    private final TextView savedPill;
    private final EditText input;
    private boolean attached = true;
    private boolean visible = false;
    private boolean dirty = true;

    private String pendingSubmission;
    private byte[] pendingImage;
    private boolean screenContextEnabled;
    private boolean screenContextBusy;
    private final ExecutorService screenContextExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-screen-context");
        t.setDaemon(true);
        return t;
    });
    @Nullable
    private LinearLayout processBody;
    @Nullable
    private TextView processMeta;
    private int processSteps;
    private boolean processExpanded;
    private String lastMarkdown = "";

    /** Backend changed conversation state (working / stopped / waiting). */
    private final AgentRun.Listener engineListener = new AgentRun.Listener() {
        @Override
        public void onRunEvent(JSONObject event) {
            // Conversation content is rendered from ConversationDb rows only.
            // The database change listener below drives the transcript.
        }

        @Override
        public void onRunStateChanged() {
            if (!attached) return;
            Runnable sync = () -> {
                if (!attached) return;
                syncEngineState();
            };
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) sync.run();
            else activity.runOnUiThread(sync);
        }
    };

    /** Frontend is a pure viewer of the conversation database. */
    private final ConversationDb.Listener conversationDbListener;

    public AgentChatController(Activity activity, View layer, AgentHost host,
                               String taskId, String title,
                               Runnable onClear, Runnable onClose,
                               java.util.function.Consumer<String> onReply,
                               Runnable onChanged) {
        this.activity = activity;
        this.host = host;
        this.onClear = onClear;
        this.onClose = onClose;
        this.onReply = onReply;
        this.onChanged = onChanged;
        this.surfaceStore = AgentSurfaceStore.getInstance(activity);
        this.engine = AgentRuntime.get(activity).getOrCreateRun(taskId, title);
        this.conversationDb = ConversationDb.get(activity);
        this.conversationId = engine.getTaskId();
        this.conversationDbListener = id -> {
            if (!attached || !conversationId.equals(id)) return;
            Runnable render = () -> {
                if (!attached) return;
                if (!visible) {
                    dirty = true;
                    return;
                }
                renderNewEventsFromDb();
            };
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) render.run();
            else activity.runOnUiThread(render);
        };

        scrollView = layer.findViewById(R.id.agent_scroll);
        trace = layer.findViewById(R.id.agent_trace);
        footer = layer.findViewById(R.id.agent_footer);
        stopButton = layer.findViewById(R.id.agent_stop);
        savedPill = layer.findViewById(R.id.agent_saved);
        input = layer.findViewById(R.id.agent_input);
        View send = layer.findViewById(R.id.agent_send);
        View back = layer.findViewById(R.id.agent_back);
        View toolsButton = layer.findViewById(R.id.agent_tools);
        View utilityRow = layer.findViewById(R.id.agent_util_row);

        decorateHeader(layer);
        setupFooter();
        PressMotion.attach(back);
        PressMotion.attach(footer);
        if (toolsButton != null) {
            PressMotion.attach(toolsButton);
            toolsButton.setOnClickListener(v -> host.openToolsDirectory());
        }
        if (utilityRow != null) {
            utilityRow.setOnLongClickListener(v -> {
                showKeyDialog();
                return true;
            });
        }
        if (stopButton != null) {
            stopButton.setOnClickListener(v -> engine.stopByUser("stop_button"));
            PressMotion.attach(stopButton);
        }
        PressMotion.attach(send);
        send.setOnClickListener(v -> submit());
        footer.setOnLongClickListener(v -> {
            showKeyDialog();
            return true;
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                submit();
                return true;
            }
            return false;
        });

        engine.addListener(engineListener);
        conversationDb.addListener(conversationDbListener);
        // Rendering is deferred until the page is actually opened.
        syncEngineState();
    }

    private void decorateHeader(View layer) {
        TextView sub = layer.findViewById(R.id.agent_header_sub);
        TextView ghost = layer.findViewById(R.id.agent_ghost_date);
        Date now = new Date();
        if (sub != null) {
            sub.setText(new SimpleDateFormat("MM.dd EEE · 与棱跃的对话",
                    Locale.SIMPLIFIED_CHINESE).format(now));
        }
        if (ghost != null) {
            ghost.setText(new SimpleDateFormat("dd", Locale.ENGLISH).format(now));
        }
    }

    private void setupFooter() {
        SpannableStringBuilder builder = new SpannableStringBuilder();
        int start = builder.length();
        builder.append("结束对话");
        builder.setSpan(footerSpan(() -> {
                    engine.endByUser();
                    if (onClose != null) onClose.run();
                }, activity.getColor(R.color.ink_soft)), start, builder.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        builder.append("  ·  ");
        start = builder.length();
        builder.append("清空");
        builder.setSpan(footerSpan(() -> {
                    engine.stopByUser("clear");
                    if (onClear != null) onClear.run();
                }, activity.getColor(R.color.accent)), start, builder.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        footer.setText(builder);
        footer.setMovementMethod(LinkMovementMethod.getInstance());
        footer.setHighlightColor(Color.TRANSPARENT);
    }

    private ClickableSpan footerSpan(Runnable action, int color) {
        return new ClickableSpan() {
            @Override
            public void onClick(View widget) {
                action.run();
            }

            @Override
            public void updateDrawState(TextPaint paint) {
                paint.setColor(color);
            }
        };
    }

    /** Detaches this viewer; the background run keeps running. */
    public void destroy() {
        attached = false;
        visible = false;
        engine.removeListener(engineListener);
        conversationDb.removeListener(conversationDbListener);
        screenContextExecutor.shutdownNow();
    }

    /**
     * When enabled (floating conversation), every user message automatically
     * carries the current foreground app screenshot + accessibility UI tree.
     */
    public void setScreenContextEnabled(boolean enabled) {
        screenContextEnabled = enabled;
    }

    /** Called when the page is shown or hidden so hidden traces stay unrendered. */
    public void setVisible(boolean show) {
        if (visible == show) {
            if (show) {
                if (dirty) replayAllEvents();
                else renderNewEventsFromDb();
            }
            return;
        }
        visible = show;
        if (visible) {
            if (dirty) replayAllEvents();
            else renderNewEventsFromDb();
            syncEngineState();
        }
    }

    public void reloadKey() {
        engine.reloadKey();
    }

    public String getSessionId() {
        return engine.getSessionId();
    }

    AgentRun getEngine() {
        return engine;
    }

    public boolean isWorking() {
        return engine.isWorking();
    }

    /** True while the model is working or the foreground screen context is being captured. */
    public boolean isBusy() {
        return engine.isWorking() || screenContextBusy;
    }

    public boolean isWaitingForUser() {
        return engine.isWaitingForUser();
    }

    public JSONArray snapshotMessages() {
        return engine.snapshotMessages();
    }

    public void setOnWorkStateChanged(@Nullable Runnable listener) {
        this.onWorkStateChanged = listener;
        syncEngineState();
    }

    public void restore(JSONArray savedMessages, String savedSession) {
        if (engine.restoreFromHistory(savedMessages, savedSession)) {
            dirty = true;
            if (visible) replayAllEvents();
            syncEngineState();
        }
    }

    private void syncEngineState() {
        updateStopButton();
        if (onWorkStateChanged != null) onWorkStateChanged.run();
        String markdown = engine.getMarkdown();
        if (onReply != null && markdown != null && !markdown.equals(lastMarkdown)) {
            lastMarkdown = markdown;
            onReply.accept(markdown);
        }
        if (onChanged != null) onChanged.run();
    }

    private void updateStopButton() {
        boolean working = engine.isWorking();
        if (stopButton != null) stopButton.setVisibility(working ? View.VISIBLE : View.GONE);
        if (savedPill != null) savedPill.setVisibility(working ? View.GONE : View.VISIBLE);
    }

    /** Full transcript refresh, read from the conversation database. */
    private void replayAllEvents() {
        dirty = false;
        trace.removeAllViews();
        surfaceViews.clear();
        processBody = null;
        processMeta = null;
        processSteps = 0;
        processExpanded = false;
        lastRenderedSeq = -1;
        addDayDivider();
        JSONArray events = conversationDb.events(conversationId, -1);
        if (events.length() == 0) events = eventsFromMessages(conversationDb.messages(conversationId));
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event == null) continue;
            lastRenderedSeq = Math.max(lastRenderedSeq, event.optInt("_seq", lastRenderedSeq + 1));
            renderEvent(event);
        }
        scrollToLatest();
    }

    /** Frontend fallback: derive transcript events when only messages exist. */
    private static JSONArray eventsFromMessages(JSONArray messages) {
        JSONArray events = new JSONArray();
        if (messages == null) return events;
        for (int i = 0; i < messages.length(); i++) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) continue;
            String role = message.optString("role", "");
            try {
                if ("user".equals(role)) {
                    Object content = message.opt("content");
                    if (content instanceof JSONArray) {
                        String text = "";
                        JSONArray parts = (JSONArray) content;
                        for (int j = 0; j < parts.length(); j++) {
                            JSONObject part = parts.optJSONObject(j);
                            if (part != null && "text".equals(part.optString("type"))) {
                                text = part.optString("text", "");
                                break;
                            }
                        }
                        events.put(new JSONObject().put("type", "user").put("text", text));
                    } else {
                        events.put(new JSONObject().put("type", "user")
                                .put("text", message.optString("content", "")));
                    }
                } else if ("assistant".equals(role)) {
                    String text = message.optString("content", "");
                    if (message.optBoolean("ui_hidden", false)) continue;
                    if (!text.trim().isEmpty()) {
                        events.put(new JSONObject().put("type", "assistant").put("text", text));
                    }
                    JSONArray calls = message.optJSONArray("tool_calls");
                    if (calls != null) {
                        for (int j = 0; j < calls.length(); j++) {
                            JSONObject call = calls.optJSONObject(j);
                            if (call == null) continue;
                            JSONObject fn = call.optJSONObject("function");
                            if (fn == null) fn = call;
                            events.put(new JSONObject().put("type", "tool_call")
                                    .put("name", fn.optString("name", "tool"))
                                    .put("arguments", fn.optString("arguments", "{}")));
                        }
                    }
                } else if ("tool".equals(role)) {
                    events.put(new JSONObject().put("type", "tool_result")
                            .put("name", message.optString("name", "tool"))
                            .put("content", message.optString("content", "{}")));
                }
            } catch (Exception ignored) {
            }
        }
        return events;
    }

    /** Incrementally appends database events written by the backend loop. */
    private void renderNewEventsFromDb() {
        JSONArray events = conversationDb.events(conversationId, lastRenderedSeq);
        if (events.length() == 0) return;
        for (int i = 0; i < events.length(); i++) {
            JSONObject event = events.optJSONObject(i);
            if (event == null) continue;
            lastRenderedSeq = Math.max(lastRenderedSeq, event.optInt("_seq", lastRenderedSeq + 1));
            renderEvent(event);
        }
        scrollToLatest();
    }

    private void addDayDivider() {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.topMargin = dp(1);
        rowParams.bottomMargin = dp(9);
        row.setLayoutParams(rowParams);
        View left = new View(activity);
        left.setBackgroundColor(activity.getColor(R.color.agent_paper_line));
        row.addView(left, new LinearLayout.LayoutParams(0, dp(1), 1f));
        TextView label = new TextView(activity);
        label.setText("今天 · " + new SimpleDateFormat("M 月 d 日",
                Locale.SIMPLIFIED_CHINESE).format(new Date()));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        label.setTypeface(Fonts.bold());
        label.setLetterSpacing(0.1f);
        label.setIncludeFontPadding(false);
        label.setTextColor(0xFFA39382);
        label.setPadding(dp(8), 0, dp(8), 0);
        row.addView(label, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View right = new View(activity);
        right.setBackgroundColor(activity.getColor(R.color.agent_paper_line));
        row.addView(right, new LinearLayout.LayoutParams(0, dp(1), 1f));
        trace.addView(row);
    }

    private static String timeLabel(JSONObject event) {
        long time = event == null ? 0L : event.optLong("_time", 0L);
        if (time <= 0L) time = System.currentTimeMillis();
        return new SimpleDateFormat("HH:mm", Locale.ENGLISH).format(new Date(time));
    }

    private void renderEvent(JSONObject event) {
        if (event == null) return;
        String type = event.optString("type", "");
        final String eventTime = timeLabel(event);
        switch (type) {
            case "user":
                addMessageCard(activity.getString(R.string.agent_you),
                        event.optString("text", ""), true, false, eventTime);
                break;
            case "user_image": {
                String dataUrl = engine.imageDataUrl(event.optInt("msgIndex", -1));
                byte[] jpeg = decodeImageUrl(dataUrl);
                String text = event.optString("text", "");
                if (jpeg != null) {
                    addImageMessageCard(jpeg, text.isEmpty() ? "I PERCEIVE." : text, eventTime);
                } else if (!text.trim().isEmpty()) {
                    addMessageCard(activity.getString(R.string.agent_you), text, true, false, eventTime);
                }
                break;
            }
            case "request": {
                int round = event.optInt("round", 0);
                int attempt = event.optInt("attempt", 1);
                String meta = activity.getString(R.string.agent_round, round)
                        + " · ATTEMPT " + attempt + " · " + ProviderStore.modelId(activity);
                String body = event.optString("body", "");
                addFoldCard(activity.getString(R.string.agent_request), meta, body,
                        activity.getColor(R.color.faint), false, true, body, true);
                break;
            }
            case "retry":
                addRetryCard(event.optInt("failed", 1), event.optInt("next", 2),
                        event.optLong("delay", 1200L), event.optString("error", ""));
                break;
            case "thinking":
                addThinkingCard(event.optString("text", ""));
                break;
            case "assistant":
                addMessageCard(activity.getString(R.string.agent_reply),
                        event.optString("text", ""), false, false, eventTime);
                break;
            case "reading":
                addReadingReply(event.optString("text", ""));
                break;
            case "tool_call":
                addToolCallCard(event.optString("name", "tool"),
                        event.optString("arguments", "{}"), event.optString("meta", "CALL"));
                break;
            case "tool_result":
                addToolResultCard(event.optString("name", "tool"),
                        event.optString("content", "{}"), event.optString("summary", ""),
                        event.optBoolean("error", false));
                break;
            case "error":
                addError(event.optString("message", ""), event.optBoolean("resumable", false));
                break;
            case "notice":
                addMessageCard(event.optString("title", "提示"),
                        event.optString("text", ""), false, false, eventTime);
                break;
            case "surface": {
                String action = event.optString("action", "show");
                String id = event.optString("surfaceId", "");
                if (id.isEmpty()) break;
                if ("remove".equals(action)) {
                    removeInlineSurface(id);
                } else if ("refresh".equals(action)) {
                    AgentSurface latest = surfaceStore.get(id);
                    if (latest == null) removeInlineSurface(id);
                    else refreshInlineSurface(latest);
                } else {
                    AgentSurface surface = surfaceStore.get(id);
                    if (surface != null && !surfaceViews.containsKey(id)) {
                        renderSurfaceInline(surface);
                    }
                }
                break;
            }
            default:
                break;
        }
    }

    private void submit() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        submitText(text);
    }

    public void submitText(String rawText) {
        if (engine.isWorking() || screenContextBusy) return;
        String text = rawText == null ? "" : rawText.trim();
        if (text.isEmpty()) return;
        engine.reloadKey();
        if (!engine.hasApiKey()) {
            pendingSubmission = text;
            pendingImage = null;
            showKeyDialog();
            return;
        }
        input.setText("");
        input.clearFocus();
        hideKeyboard(input);
        if (!screenContextEnabled) {
            engine.submitText(text);
            return;
        }
        screenContextBusy = true;
        final String prompt = text;
        try {
            screenContextExecutor.execute(() -> {
                String uiContext = null;
                byte[] jpeg = null;
                CreamAccessibilityService svc = CreamAccessibilityService.get();
                if (svc != null) {
                    try {
                        CreamAccessibilityService.Snapshot snapshot = svc.callOnMain(
                                () -> svc.snapshot(140), 4500);
                        if (snapshot != null && !snapshot.hidden) {
                            uiContext = buildScreenContext(snapshot);
                        }
                    } catch (Throwable error) {
                        Log.w(TAG, "Unable to snapshot foreground window", error);
                    }
                    try {
                        Bitmap bitmap = svc.screenshotTarget(6000);
                        if (bitmap != null) {
                            jpeg = encodeJpeg(bitmap);
                            bitmap.recycle();
                        }
                    } catch (Throwable error) {
                        Log.w(TAG, "Unable to capture foreground screenshot", error);
                    }
                }
                final String finalUi = uiContext;
                final byte[] finalJpeg = jpeg;
                activity.runOnUiThread(() -> {
                    screenContextBusy = false;
                    if (!attached || activity.isFinishing() || activity.isDestroyed()) return;
                    if (engine.isWorking()) return;
                    engine.submitWithScreenContext(prompt, finalUi, finalJpeg);
                });
            });
        } catch (Throwable error) {
            screenContextBusy = false;
            Log.w(TAG, "Unable to schedule screen context capture", error);
            engine.submitWithScreenContext(text, null, null);
        }
    }

    private static String buildScreenContext(CreamAccessibilityService.Snapshot snapshot) {
        StringBuilder sb = new StringBuilder();
        String app = snapshot.appLabel == null || snapshot.appLabel.trim().isEmpty()
                ? "unknown" : snapshot.appLabel.trim();
        String pkg = snapshot.packageName == null ? "" : snapshot.packageName;
        sb.append("【当前前台屏幕（系统自动附带）】\n");
        sb.append("前台应用：").append(app).append("（").append(pkg).append("）\n");
        sb.append("屏幕：").append(snapshot.width).append("x").append(snapshot.height)
                .append("，可见节点：").append(snapshot.nodesUseful).append("\n");
        String outline = snapshot.outline == null ? "" : snapshot.outline;
        if (outline.length() > 7000) outline = outline.substring(0, 7000) + "\n…（已截断）";
        sb.append("UI 树：\n").append(outline).append("\n");
        sb.append("说明：同一条消息已附带当前屏幕截图；上面的 eid 可直接用于 tap_element / long_press_element / type_text / scroll 等屏幕工具，操作前只需在界面变化后重新 observe_screen。");
        return sb.toString();
    }

    private static byte[] encodeJpeg(Bitmap source) {
        if (source == null) return null;
        int width = source.getWidth();
        int height = source.getHeight();
        if (width <= 0 || height <= 0) return null;
        int maxSide = 1280;
        float scale = Math.min(1f, maxSide / (float) Math.max(width, height));
        Bitmap scaled = scale < 1f
                ? Bitmap.createScaledBitmap(source,
                Math.max(1, Math.round(width * scale)),
                Math.max(1, Math.round(height * scale)), true)
                : source;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!scaled.compress(Bitmap.CompressFormat.JPEG, 86, out)) return null;
            return out.toByteArray();
        } catch (Throwable error) {
            Log.w(TAG, "Unable to encode foreground screenshot", error);
            return null;
        } finally {
            if (scaled != source) {
                try {
                    scaled.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public void submitImage(byte[] jpeg) {
        submitTextWithImage(null, jpeg);
    }

    public void submitTextWithImage(String rawText, byte[] jpeg) {
        if (engine.isWorking()) return;
        String text = rawText == null ? "" : rawText.trim();
        if (jpeg == null || jpeg.length == 0) {
            if (!text.isEmpty()) submitText(text);
            return;
        }
        engine.reloadKey();
        if (!engine.hasApiKey()) {
            pendingImage = jpeg;
            pendingSubmission = rawText == null || rawText.trim().isEmpty() ? null : text;
            showKeyDialog();
            return;
        }
        input.setText("");
        input.clearFocus();
        hideKeyboard(input);
        engine.submitTextWithImage(text, jpeg);
    }

    public void resumeSurface(AgentSurface surface, String actionId, String value) {
        engine.resumeSurface(surface, actionId, value);
    }

    public void dismissSurface(AgentSurface surface) {
        engine.dismissSurface(surface);
    }

    public void refreshSurface(AgentSurface surface) {
        if (surface == null) return;
        AgentSurface latest = surfaceStore.get(surface.id);
        if (latest == null) removeInlineSurface(surface.id);
        else refreshInlineSurface(latest);
    }

    public void onAction(AgentSurface surface, String actionId, String value) {
        handleInlineSurfaceAction(surface, actionId, value);
    }

    public void onOpen(AgentSurface surface) {
        AgentSurface latest = surface == null ? null : surfaceStore.get(surface.id);
        if (latest != null) host.openSurfaceFull(latest);
    }

    public void onDismiss(AgentSurface surface) {
        dismissSurface(surface);
    }

    public void onHtml(AgentSurface surface, String html, String title) {
        host.openHtmlFull(title, html);
    }

    public void scrollToLatest() {
        scrollToBottom();
    }

    private void scrollToBottom() {
        scrollView.post(() -> scrollView.post(
                () -> scrollView.fullScroll(View.FOCUS_DOWN)));
    }

    private void hideKeyboard(View view) {
        InputMethodManager manager =
                (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (manager != null) manager.hideSoftInputFromWindow(view.getWindowToken(), 0);
    }

    private void showKeyboard(View view) {
        InputMethodManager manager =
                (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (manager != null) manager.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
    }

    private void renderSurfaceInline(AgentSurface surface) {
        if (surface == null || trace == null) return;
        if (AgentSurface.STATUS_DISMISSED.equals(surface.status)
                || AgentSurface.STATUS_SUPERSEDED.equals(surface.status)
                || AgentSurface.STATUS_EXPIRED.equals(surface.status)) {
            return;
        }
        View view = AgentSurfaceRenderer.render(activity, surface,
                AgentSurfaceRenderer.Mode.INLINE, inlineSurfaceCallbacks());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(10);
        trace.addView(view, params);
        surfaceViews.put(surface.id, view);
        resetProcessGroup();
        scrollToLatest();
    }

    private void refreshInlineSurface(AgentSurface surface) {
        if (surface == null) return;
        View old = surfaceViews.remove(surface.id);
        int index = -1;
        if (old != null && old.getParent() instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) old.getParent();
            index = parent.indexOfChild(old);
            parent.removeView(old);
        }
        if (AgentSurface.STATUS_DISMISSED.equals(surface.status)
                || AgentSurface.STATUS_SUPERSEDED.equals(surface.status)
                || AgentSurface.STATUS_EXPIRED.equals(surface.status)) {
            return;
        }
        View view = AgentSurfaceRenderer.render(activity, surface,
                AgentSurfaceRenderer.Mode.INLINE, inlineSurfaceCallbacks());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(10);
        if (index >= 0 && index <= trace.getChildCount()) {
            trace.addView(view, index, params);
        } else {
            trace.addView(view, params);
        }
        surfaceViews.put(surface.id, view);
    }

    private void removeInlineSurface(String surfaceId) {
        if (surfaceId == null) return;
        View view = surfaceViews.remove(surfaceId);
        if (view != null && view.getParent() instanceof ViewGroup) {
            ((ViewGroup) view.getParent()).removeView(view);
        }
    }

    private AgentSurfaceRenderer.Callbacks inlineSurfaceCallbacks() {
        return new AgentSurfaceRenderer.Callbacks() {
            @Override
            public void onAction(AgentSurface surface, String actionId, String value) {
                handleInlineSurfaceAction(surface, actionId, value);
            }

            @Override
            public void onOpen(AgentSurface surface) {
                AgentSurface latest = surfaceStore.get(surface.id);
                if (latest != null) host.openSurfaceFull(latest);
            }

            @Override
            public void onDismiss(AgentSurface surface) {
                dismissSurface(surface);
            }

            @Override
            public void onHtml(AgentSurface surface, String html, String title) {
                host.openHtmlFull(title, html);
            }
        };
    }

    private void handleInlineSurfaceAction(AgentSurface surface, String actionId, String value) {
        AgentSurface latest = surfaceStore.get(surface.id);
        if (latest == null) return;
        if ("dismiss".equals(actionId)) {
            dismissSurface(latest);
            return;
        }
        if (latest.blocking && latest.isWaiting()) {
            resumeSurface(latest, actionId, value);
            return;
        }
        if ("toggle".equals(actionId)) {
            toggleChecklist(latest, value);
            return;
        }
        if ("open".equals(actionId) || "open_full".equals(actionId)) {
            host.openSurfaceFull(latest);
            return;
        }
        host.openSurfaceFull(latest);
    }

    private void toggleChecklist(AgentSurface surface, String itemId) {
        JSONArray items = surface.payload.optJSONArray("items");
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !itemId.equals(item.optString("id"))) continue;
            try {
                item.put("done", !item.optBoolean("done", false));
            } catch (Exception ignored) {
            }
            break;
        }
        surfaceStore.update(surface);
        refreshInlineSurface(surface);
    }

    private LinearLayout.LayoutParams matchWrap(int bottomMarginDp) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(bottomMarginDp);
        return params;
    }

    private LinearLayout messageLabelRow(String title, @Nullable String time, boolean user) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.leftMargin = dp(4);
        rowParams.rightMargin = dp(4);
        rowParams.bottomMargin = dp(4);
        row.setLayoutParams(rowParams);
        if (!user) {
            TextView mark = new TextView(activity);
            mark.setText("✦");
            mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            mark.setTextColor(activity.getColor(R.color.accent));
            mark.setTypeface(Fonts.bold());
            mark.setIncludeFontPadding(false);
            mark.setPadding(0, 0, dp(5), 0);
            row.addView(mark, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        TextView name = new TextView(activity);
        name.setText(title == null ? "" : title);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        name.setTypeface(Fonts.bold());
        name.setLetterSpacing(0.03f);
        name.setIncludeFontPadding(false);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setMaxWidth(dp(200));
        name.setTextColor(activity.getColor(user ? R.color.agent_label_you : R.color.agent_label));
        row.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (time != null && !time.isEmpty()) {
            TextView timeView = new TextView(activity);
            timeView.setText(time);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            timeView.setTypeface(Fonts.regular());
            timeView.setIncludeFontPadding(false);
            timeView.setTextColor(0xFFA39686);
            LinearLayout.LayoutParams timeLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            timeLp.leftMargin = dp(6);
            timeView.setLayoutParams(timeLp);
            row.addView(timeView);
        }
        return row;
    }

    private void addMessageCard(String title, String body, boolean user, boolean intoProcess,
                                @Nullable String time) {
        if (!user) {
            addAiTextCard(title, time, body, true, intoProcess);
            return;
        }
        LinearLayout wrapper = new LinearLayout(activity);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setGravity(Gravity.END);
        wrapper.setLayoutParams(matchWrap(11));
        wrapper.addView(messageLabelRow(title, time, true));

        TextView bubble = new TextView(activity);
        bubble.setText(body == null ? "" : body);
        bubble.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        bubble.setTextColor(activity.getColor(R.color.ink));
        bubble.setLineSpacing(0f, 1.5f);
        bubble.setTextIsSelectable(true);
        bubble.setPadding(dp(14), dp(11), dp(14), dp(11));
        bubble.setBackgroundResource(R.drawable.agent_bubble_bg);
        int maxWidth = Math.round(activity.getResources().getDisplayMetrics().widthPixels * 0.82f);
        bubble.setMaxWidth(maxWidth);
        wrapper.addView(bubble, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        appendCard(wrapper, intoProcess);
    }

    private void addAiTextCard(String title, @Nullable String time, String body,
                               boolean markdown, boolean intoProcess) {
        LinearLayout wrapper = new LinearLayout(activity);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setLayoutParams(matchWrap(11));
        wrapper.addView(messageLabelRow(title, time, false));

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.agent_paper_card_bg);
        card.setPadding(dp(13), dp(11), dp(13), dp(12));
        TextView bodyView = new TextView(activity);
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.2f);
        bodyView.setTextColor(activity.getColor(R.color.ink));
        bodyView.setLineSpacing(0f, 1.62f);
        bodyView.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD);
        bodyView.setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY);
        bodyView.setTextIsSelectable(true);
        if (markdown) {
            MarkdownRenderer.setMarkdown(bodyView, body == null ? "" : body);
        } else {
            bodyView.setText(body == null ? "" : body);
        }
        card.addView(bodyView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrapper.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        appendCard(wrapper, intoProcess);
    }

    private void addImageMessageCard(byte[] jpeg, String captionText, String time) {
        Bitmap bitmap = null;
        try {
            bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        } catch (Throwable ignored) {
        }
        addImageMessageCard(bitmap, captionText, time);
    }

    private void addImageMessageCard(@Nullable Bitmap bitmap, String captionText, String time) {
        LinearLayout wrapper = new LinearLayout(activity);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setGravity(Gravity.END);
        wrapper.setLayoutParams(matchWrap(11));
        wrapper.addView(messageLabelRow(activity.getString(R.string.agent_you), time, true));

        LinearLayout bubble = new LinearLayout(activity);
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setBackgroundResource(R.drawable.agent_bubble_bg);
        bubble.setPadding(dp(8), dp(8), dp(8), dp(8));
        int contentWidth = dp(236);
        if (bitmap != null) {
            ImageView image = new ImageView(activity);
            image.setImageBitmap(bitmap);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setClipToOutline(true);
            image.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(10));
                }
            });
            bubble.addView(image, new LinearLayout.LayoutParams(contentWidth, dp(184)));
        }
        String captionValue = captionText == null ? "" : captionText.trim();
        if (!captionValue.isEmpty()) {
            TextView caption = new TextView(activity);
            caption.setText(captionValue);
            caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            caption.setTextColor(activity.getColor(R.color.ink));
            caption.setTypeface(Fonts.regular());
            caption.setLineSpacing(0f, 1.35f);
            caption.setMaxWidth(contentWidth);
            caption.setPadding(dp(4), dp(6), dp(4), dp(4));
            bubble.addView(caption, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        wrapper.addView(bubble, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        appendCard(wrapper, false);
    }

    private void addReadingReply(String content) {
        addAiTextCard(activity.getString(R.string.agent_reply), null, content, true, false);
    }

    private void addThinkingCard(String reasoning) {
        if (reasoning == null || reasoning.trim().isEmpty()) return;
        LinearLayout wrapper = new LinearLayout(activity);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setLayoutParams(matchWrap(10));
        wrapper.addView(messageLabelRow(activity.getString(R.string.agent_thinking_label), null, false));

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.agent_paper_card_bg);
        card.setPadding(dp(12), dp(9), dp(12), dp(10));
        TextView body = new TextView(activity);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        body.setTextColor(activity.getColor(R.color.ink_soft));
        body.setLineSpacing(0f, 1.45f);
        body.setJustificationMode(Layout.JUSTIFICATION_MODE_INTER_WORD);
        body.setTextIsSelectable(true);
        MarkdownRenderer.setMarkdown(body, reasoning);
        card.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrapper.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        appendCard(wrapper, true);
    }

    private void addToolCallCard(String name, String arguments, String meta) {
        addFoldCard("工具 · " + name,
                meta == null || meta.isEmpty() ? "调用" : meta,
                clip(prettyJson(arguments), UI_TEXT_LIMIT), activity.getColor(R.color.accent),
                false, true, null, true);
    }

    private void addToolResultCard(String name, String content, String summary, boolean error) {
        String display = clip(prettyJson(content), UI_TEXT_LIMIT);
        addFoldCard("结果 · " + name,
                summary == null || summary.isEmpty() ? (error ? "错误" : "完成") : summary,
                display, activity.getColor(error
                        ? R.color.agent_error_text : R.color.agent_ok),
                false, true, null, true);
    }

    private void addRetryCard(int failedAttempt, int nextAttempt,
                              long delay, String error) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.agent_card_bg);
        card.setPadding(dp(12), dp(10), dp(12), dp(12));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(8);
        card.setLayoutParams(params);

        TextView label = new TextView(activity);
        label.setText("RETRY " + nextAttempt);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        label.setTextColor(activity.getColor(R.color.accent));
        label.setTypeface(Fonts.bold());
        label.setLetterSpacing(0.18f);
        card.addView(label);

        TextView body = new TextView(activity);
        body.setText("Attempt " + failedAttempt + " failed. Retrying in "
                + String.format(java.util.Locale.ENGLISH, "%.1fs", delay / 1000f)
                + ".\n" + error);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        body.setTextColor(activity.getColor(R.color.ink_soft));
        body.setLineSpacing(0f, 1.35f);
        body.setPadding(0, dp(6), 0, 0);
        body.setTextIsSelectable(true);
        card.addView(body);
        appendCard(card, false);
    }

    private void addFoldCard(String title, String meta, String body, int dotColor,
                             boolean expanded, boolean monospace, String raw,
                             boolean intoProcess) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.agent_trace_pill_bg);
        card.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardParams.bottomMargin = dp(7);
        card.setLayoutParams(cardParams);

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setClickable(true);
        PressMotion.attach(header);

        View dot = new View(activity);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(6), dp(6));
        dotParams.rightMargin = dp(7);
        dot.setLayoutParams(dotParams);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(dotColor);
        dot.setBackground(circle);
        header.addView(dot);

        TextView titleView = new TextView(activity);
        titleView.setText(title);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        titleView.setTextColor(activity.getColor(R.color.ink_soft));
        titleView.setTypeface(Fonts.bold());
        titleView.setMaxLines(1);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        titleView.setLayoutParams(titleParams);
        header.addView(titleView);

        TextView metaView = new TextView(activity);
        metaView.setText(meta == null ? "" : meta);
        metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        metaView.setTextColor(activity.getColor(R.color.muted));
        metaView.setMaxLines(1);
        metaView.setGravity(Gravity.END);
        LinearLayout.LayoutParams metaParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaParams.leftMargin = dp(6);
        metaView.setLayoutParams(metaParams);
        header.addView(metaView);

        ImageView chevron = new ImageView(activity);
        LinearLayout.LayoutParams chevronParams = new LinearLayout.LayoutParams(dp(13), dp(13));
        chevronParams.leftMargin = dp(3);
        chevron.setLayoutParams(chevronParams);
        chevron.setImageResource(R.drawable.ic_chevron_down);
        chevron.setColorFilter(activity.getColor(R.color.muted));
        chevron.setRotation(expanded ? 0f : -90f);
        header.addView(chevron);
        card.addView(header);

        LinearLayout bodyContainer = new LinearLayout(activity);
        bodyContainer.setOrientation(LinearLayout.VERTICAL);
        bodyContainer.setPadding(0, dp(6), 0, 0);
        bodyContainer.setVisibility(expanded ? View.VISIBLE : View.GONE);

        TextView bodyView = new TextView(activity);
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        bodyView.setTextColor(activity.getColor(R.color.ink_soft));
        bodyView.setLineSpacing(0f, 1.3f);
        bodyView.setTextIsSelectable(true);
        if (monospace) bodyView.setTypeface(Fonts.regular());
        bodyView.setText(clip(body, UI_TEXT_LIMIT));
        bodyContainer.addView(bodyView);

        if (raw != null && !raw.isEmpty() && !raw.equals(body)) {
            TextView rawToggle = new TextView(activity);
            rawToggle.setText(R.string.agent_original);
            rawToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
            rawToggle.setTextColor(activity.getColor(R.color.accent));
            rawToggle.setPadding(0, dp(6), 0, 0);
            rawToggle.setClickable(true);
            final boolean[] showingRaw = {false};
            rawToggle.setOnClickListener(v -> {
                showingRaw[0] = !showingRaw[0];
                bodyView.setText(clip(showingRaw[0] ? raw : body, UI_TEXT_LIMIT));
                rawToggle.setText(showingRaw[0] ? R.string.agent_formatted : R.string.agent_original);
            });
            bodyContainer.addView(rawToggle);
        }

        card.addView(bodyContainer);
        header.setBackgroundResource(R.drawable.surface_press_ripple);
        header.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            boolean show = bodyContainer.getVisibility() != View.VISIBLE;
            bodyContainer.setVisibility(show ? View.VISIBLE : View.GONE);
            chevron.animate().rotation(show ? 0f : -90f).setDuration(140L).start();
        });
        PressMotion.attach(header);
        appendCard(card, intoProcess);
    }

    private void addError(String message, boolean resumable) {
        TextView view = new TextView(activity);
        String text = message == null ? "" : message;
        if (resumable) text = text + "\n\n点击重新启动";
        view.setText(text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        view.setTextColor(activity.getColor(R.color.agent_error_text));
        view.setBackgroundResource(R.drawable.agent_card_bg);
        view.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                activity.getColor(R.color.agent_error_bg)));
        view.setPadding(dp(12), dp(10), dp(12), dp(10));
        view.setTextIsSelectable(false);
        view.setClickable(resumable);
        if (resumable) {
            view.setOnClickListener(v -> {
                int state = engine.getState();
                if (state == AgentRun.STATE_ERROR || state == AgentRun.STATE_PAUSED
                        || state == AgentRun.STATE_RETRY_WAIT) {
                    engine.retryNow();
                }
            });
            PressMotion.attach(view, 0.98f, 0.8f);
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(8);
        view.setLayoutParams(params);
        appendCard(view, false);
        Log.w(TAG, "Agent error: " + message);
    }

    private void resetProcessGroup() {
        processBody = null;
        processMeta = null;
        processSteps = 0;
        processExpanded = false;
    }

    private void appendCard(View card, boolean intoProcess) {
        if (intoProcess) {
            ensureProcessBlock();
            processBody.addView(card);
            processSteps++;
            processMeta.setText(activity.getString(
                    R.string.agent_process_steps, processSteps));
        } else {
            trace.addView(card);
            resetProcessGroup();
        }
        card.setAlpha(0f);
        card.setTranslationY(dp(8));
        card.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220L)
                .setInterpolator(new DecelerateInterpolator())
                .start();
        scrollToBottom();
    }

    private void ensureProcessBlock() {
        if (processBody != null) return;
        LinearLayout wrapper = new LinearLayout(activity);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams wrapperParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wrapperParams.bottomMargin = dp(7);
        wrapper.setLayoutParams(wrapperParams);

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundResource(R.drawable.agent_trace_pill_bg);
        header.setPadding(dp(10), dp(8), dp(10), dp(8));
        header.setClickable(true);
        header.setFocusable(true);
        PressMotion.attach(header);

        View dot = new View(activity);
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(dp(6), dp(6));
        dotParams.rightMargin = dp(7);
        dot.setLayoutParams(dotParams);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(activity.getColor(R.color.accent));
        dot.setBackground(circle);
        header.addView(dot);

        TextView titleView = new TextView(activity);
        titleView.setText(R.string.agent_process);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        titleView.setTextColor(activity.getColor(R.color.ink_soft));
        titleView.setTypeface(Fonts.bold());
        header.addView(titleView);

        processMeta = new TextView(activity);
        processMeta.setText(activity.getString(R.string.agent_process_steps, 0));
        processMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        processMeta.setTextColor(activity.getColor(R.color.muted));
        LinearLayout.LayoutParams metaParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaParams.leftMargin = dp(8);
        processMeta.setLayoutParams(metaParams);
        header.addView(processMeta);

        Space spacer = new Space(activity);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 0, 1f));

        ImageView chevron = new ImageView(activity);
        LinearLayout.LayoutParams chevronParams = new LinearLayout.LayoutParams(dp(13), dp(13));
        chevron.setLayoutParams(chevronParams);
        chevron.setImageResource(R.drawable.ic_chevron_down);
        chevron.setColorFilter(activity.getColor(R.color.muted));
        chevron.setRotation(-90f);
        header.addView(chevron);
        LinearLayout headerWrap = new LinearLayout(activity);
        headerWrap.setOrientation(LinearLayout.VERTICAL);
        headerWrap.setBackgroundResource(R.drawable.agent_trace_pill_bg);
        headerWrap.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrapper.addView(headerWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(6), 0, 0);
        body.setVisibility(View.GONE);
        wrapper.addView(body);
        processBody = body;

        header.setBackgroundResource(R.drawable.surface_press_ripple);
        header.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            boolean show = body.getVisibility() != View.VISIBLE;
            body.setVisibility(show ? View.VISIBLE : View.GONE);
            processExpanded = show;
            chevron.animate().rotation(show ? 0f : -90f).setDuration(140L).start();
            if (show) scrollToBottom();
        });
        PressMotion.attach(header);
        trace.addView(wrapper);
    }

    private void showKeyDialog() {
        if (ProviderStore.loadState(activity) != null) {
            pendingImage = null;
            pendingSubmission = null;
            Toast.makeText(activity, "请在 Provider 设置中配置可用模型", Toast.LENGTH_SHORT).show();
            ProviderSettingsActivity.open(activity);
            return;
        }
        EditText keyInput = new EditText(activity);
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyInput.setHint(R.string.agent_api_key_hint);
        keyInput.setText(engine.hasApiKey()
                ? activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(PREF_API_KEY, "") : "");
        keyInput.setSingleLine(true);
        keyInput.setTransformationMethod(PasswordTransformationMethod.getInstance());

        FrameLayout holder = new FrameLayout(activity);
        holder.setPadding(dp(20), dp(4), dp(20), 0);
        holder.addView(keyInput, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(activity)
                .setTitle(R.string.agent_settings_title)
                .setView(holder)
                .setPositiveButton(R.string.agent_save, (dialog, which) -> {
                    String key = keyInput.getText().toString().trim();
                    if (key.isEmpty()) return;
                    SharedPreferences preferences = activity.getSharedPreferences(
                            PREFS, Context.MODE_PRIVATE);
                    preferences.edit().putString(PREF_API_KEY, key).apply();
                    engine.reloadKey();
                    Toast.makeText(activity, R.string.agent_saved, Toast.LENGTH_SHORT).show();
                    byte[] image = pendingImage;
                    pendingImage = null;
                    String pending = pendingSubmission;
                    pendingSubmission = null;
                    if (image != null) {
                        if (pending != null && !pending.trim().isEmpty()) {
                            submitTextWithImage(pending, image);
                        } else {
                            submitImage(image);
                        }
                    } else if (pending != null) {
                        submitText(pending);
                    }
                })
                .setNegativeButton(R.string.agent_cancel, (dialog, which) -> {
                    pendingImage = null;
                    pendingSubmission = null;
                })
                .setOnCancelListener(dialog -> {
                    pendingImage = null;
                    pendingSubmission = null;
                })
                .show();
    }

    private int dp(float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                activity.getResources().getDisplayMetrics()));
    }

    private static String prettyJson(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                if (trimmed.startsWith("{")) return new JSONObject(trimmed).toString(2);
                return new JSONArray(trimmed).toString(2);
            } catch (Exception ignored) {
            }
        }
        return raw;
    }

    private static byte[] decodeImageUrl(String url) {
        if (url == null || url.isEmpty()) return null;
        int comma = url.indexOf(',');
        if (comma < 0 || comma >= url.length() - 1) return null;
        try {
            return Base64.decode(url.substring(comma + 1), Base64.DEFAULT);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String clip(String value, int limit) {
        if (value == null) return "";
        return value.length() <= limit ? value : value.substring(0, limit) + "\n…";
    }
}
