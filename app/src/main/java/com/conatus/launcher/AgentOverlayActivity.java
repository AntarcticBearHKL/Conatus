package com.conatus.launcher;

import android.Manifest;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.annotation.Nullable;

import java.util.UUID;

/**
 * Compact, flat floating quick-dialog summoned from the floating dock.
 * It is a floating paper slip over the current app: small radius, hairline
 * border, no shadow, flat scrim, content-sized height (capped by a scroll
 * area), and a short rise + fade entrance with an accent tick that draws in.
 */
public final class AgentOverlayActivity extends Activity {
    private static final String TAG = "ConatusAgentOverlay";
    private static final String EXTRA_OPEN_VOICE = "open_voice";
    private static final String EXTRA_INITIAL_TEXT = "initial_text";
    private static final int REQ_RECORD_AUDIO = 7311;
    private static volatile boolean showing;

    static boolean isShowing() {
        return showing;
    }

    private String taskId = "";
    @Nullable
    private AgentRun run;
    @Nullable
    private AgentChatController controller;
    @Nullable
    private View scrim;
    @Nullable
    private FrameLayout stage;
    @Nullable
    private FrameLayout card;
    @Nullable
    private View panelRoot;
    @Nullable
    private View tick;
    @Nullable
    private MaxHeightScrollView overlayScroll;
    @Nullable
    private EditText inputField;
    @Nullable
    private ImageView micButton;
    @Nullable
    private VoiceInput voiceInput;
    private int statusBarInsetPx;
    private boolean voiceMode;
    private boolean autoVoicePending;
    private boolean pendingVoiceStart;
    private boolean dismissing;
    private boolean entrancePlayed;
    @Nullable
    private String initialText;
    private boolean initialTextSent;

    @Override
    protected void onResume() {
        super.onResume();
        showing = true;
        playEntrance();
        if (autoVoicePending) {
            autoVoicePending = false;
            if (card != null) {
                card.postDelayed(() -> {
                    if (!isFinishing() && !isDestroyed()) startVoiceCapture();
                }, 260L);
            }
        }
        if (!initialTextSent && initialText != null && !initialText.isEmpty()) {
            initialTextSent = true;
            final String prompt = initialText;
            if (card != null) {
                card.postDelayed(() -> {
                    if (isFinishing() || isDestroyed() || controller == null) return;
                    controller.submitText(prompt);
                }, 200L);
            }
        }
    }

    @Override
    protected void onPause() {
        showing = false;
        super.onPause();
    }

    /** Opens a fresh floating conversation over the current app (text keyboard mode). */
    static void open(Context context) {
        openInternal(context, false, null);
    }

    /** Opens the same conversation and starts a one-shot voice capture. */
    static void openVoice(Context context) {
        openInternal(context, true, null);
    }

    /** Opens the conversation and submits a spoken transcript as its first message. */
    static void openWithText(Context context, String text) {
        String prompt = text == null ? "" : text.trim();
        if (prompt.isEmpty()) {
            open(context);
            return;
        }
        openInternal(context, false, prompt);
    }

    private static void openInternal(Context context, boolean voice, @Nullable String initialPrompt) {
        if (context == null) return;
        try {
            Intent intent = new Intent(context, AgentOverlayActivity.class);
            if (voice) intent.putExtra(EXTRA_OPEN_VOICE, true);
            if (initialPrompt != null && !initialPrompt.trim().isEmpty()) {
                intent.putExtra(EXTRA_INITIAL_TEXT, initialPrompt.trim());
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            context.startActivity(intent);
        } catch (Throwable error) {
            Log.w(TAG, "Unable to open agent overlay", error);
        }
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        voiceMode = getIntent() != null && getIntent().getBooleanExtra(EXTRA_OPEN_VOICE, false);
        String prompted = getIntent() == null ? null
                : getIntent().getStringExtra(EXTRA_INITIAL_TEXT);
        initialText = prompted == null || prompted.trim().isEmpty() ? null : prompted.trim();
        final boolean autoSend = initialText != null;

        Window window = getWindow();
        window.setBackgroundDrawableResource(android.R.color.transparent);
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        window.setDecorFitsSystemWindows(false);
        try {
            window.setWindowAnimations(0);
            window.setNavigationBarContrastEnforced(false);
        } catch (Throwable ignored) {
        }
        try {
            WindowInsetsController bars = window.getInsetsController();
            if (bars != null) {
                int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                bars.setSystemBarsAppearance(light, light);
            }
        } catch (Throwable ignored) {
        }

        setContentView(R.layout.agent_overlay_page);
        final View root = findViewById(R.id.agent_overlay_root);
        scrim = findViewById(R.id.agent_overlay_scrim);
        stage = findViewById(R.id.agent_overlay_stage);
        card = findViewById(R.id.agent_overlay_card);

        panelRoot = getLayoutInflater().inflate(R.layout.agent_overlay_panel, card, false);
        card.addView(panelRoot);
        tick = panelRoot.findViewById(R.id.agent_overlay_tick);
        View scroll = panelRoot.findViewById(R.id.agent_scroll);
        if (scroll instanceof MaxHeightScrollView) {
            overlayScroll = (MaxHeightScrollView) scroll;
        }

        if (scrim != null) scrim.setOnClickListener(v -> dismissAnimated());

        stage.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop,
                                          oldRight, oldBottom) -> updateCardBounds());
        card.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop,
                                        oldRight, oldBottom) -> {
            if ((bottom - top) != (oldBottom - oldTop)) updateCardBounds();
        });
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
            statusBarInsetPx = bars.top;
            if (stage != null) stage.setPadding(0, 0, 0, bars.bottom);
            updateCardBounds();
            return WindowInsets.CONSUMED;
        });
        root.requestApplyInsets();

        final AgentRuntime runtime = AgentRuntime.get(this);
        taskId = UUID.randomUUID().toString();
        run = runtime.getOrCreateRun(taskId, "");
        final AgentRun activeRun = run;

        controller = new AgentChatController(this, panelRoot, runtime.host(), taskId, "",
                () -> {
                    if (activeRun != null) activeRun.stopByUser("clear");
                    run = null;
                    runtime.removeRun(taskId);
                    dismissAnimated();
                },
                this::dismissAnimated,
                reply -> {
                },
                () -> {
                });
        controller.setScreenContextEnabled(true);
        controller.setOnWorkStateChanged(() -> {
            if (isFinishing() || isDestroyed()) return;
            boolean working = activeRun != null && activeRun.isWorking();
            if (working) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        });

        View back = panelRoot.findViewById(R.id.agent_back);
        if (back != null) back.setOnClickListener(v -> dismissAnimated());

        final EditText input = panelRoot.findViewById(R.id.agent_input);
        if (input != null) {
            input.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(Editable s) {
                    if (activeRun == null || !activeRun.getTitle().isEmpty()) return;
                    String text = s == null ? "" : s.toString().replaceAll("\\s+", " ").trim();
                    if (text.isEmpty()) return;
                    if (text.length() > 80) text = text.substring(0, 80) + "…";
                    activeRun.ensureTitle(HistoryLabels.self(text));
                }
            });
            if (!voiceMode && !autoSend) {
                input.requestFocus();
                input.postDelayed(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    try {
                        InputMethodManager imm =
                                (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                        if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
                    } catch (Throwable ignored) {
                    }
                }, 220L);
            } else {
                input.clearFocus();
            }
        }

        controller.setVisible(true);
        inputField = input;
        setupVoiceInput(input);
        if (voiceMode) autoVoicePending = true;
        overridePendingTransition(0, 0);
    }

    // ------------------------------------------------------------------ entrance / exit motion

    private void playEntrance() {
        if (entrancePlayed || card == null) return;
        entrancePlayed = true;
        final FrameLayout cardView = card;
        final View scrimView = scrim;
        final View tickView = tick;
        final float rise = dp(10);
        cardView.setAlpha(0f);
        cardView.setTranslationY(rise);
        if (scrimView != null) scrimView.setAlpha(0f);
        if (tickView != null) {
            ViewGroup.LayoutParams lp = tickView.getLayoutParams();
            lp.width = 0;
            tickView.setLayoutParams(lp);
        }
        cardView.post(() -> {
            if (isFinishing() || isDestroyed() || dismissing) return;
            if (scrimView != null) {
                scrimView.animate().alpha(1f).setDuration(180L)
                        .setInterpolator(new DecelerateInterpolator()).start();
            }
            cardView.animate().alpha(1f).translationY(0f).setDuration(260L)
                    .setInterpolator(new DecelerateInterpolator()).start();
            if (tickView != null) {
                tickView.postDelayed(() -> {
                    if (isFinishing() || isDestroyed() || dismissing) return;
                    ValueAnimator anim = ValueAnimator.ofInt(0, dp(20));
                    anim.setDuration(220L);
                    anim.setInterpolator(new DecelerateInterpolator());
                    anim.addUpdateListener(a -> {
                        if (dismissing) return;
                        ViewGroup.LayoutParams lp = tickView.getLayoutParams();
                        lp.width = (Integer) a.getAnimatedValue();
                        tickView.setLayoutParams(lp);
                    });
                    anim.start();
                }, 40L);
            }
        });
    }

    private void dismissAnimated() {
        if (dismissing || isFinishing()) return;
        dismissing = true;
        if (voiceInput != null) voiceInput.cancel();
        if (card != null) {
            card.animate().cancel();
            card.animate().alpha(0f).translationY(dp(4)).setDuration(120L)
                    .withEndAction(this::finishNow).start();
            if (scrim != null) {
                scrim.animate().cancel();
                scrim.animate().alpha(0f).setDuration(120L).start();
            }
        } else {
            finishNow();
        }
    }

    private void finishNow() {
        if (!isFinishing()) {
            super.finish();
            overridePendingTransition(0, 0);
        }
    }

    @Override
    public void finish() {
        dismissAnimated();
    }

    @Override
    public void onBackPressed() {
        dismissAnimated();
    }

    // ------------------------------------------------------------------ voice input

    private void setupVoiceInput(EditText input) {
        voiceInput = new VoiceInput(this, new VoiceInput.Listener() {
            @Override
            public void onState(int state) {
                if (isFinishing() || isDestroyed()) return;
                updateVoiceUi(state);
            }

            @Override
            public void onTranscript(String text) {
                if (isFinishing() || isDestroyed()) return;
                updateVoiceUi(VoiceInput.STATE_IDLE);
                String spoken = text == null ? "" : text.trim();
                if (spoken.isEmpty() || controller == null) return;
                if (inputField != null) inputField.setText("");
                controller.submitText(spoken);
            }

            @Override
            public void onError(String message) {
                if (isFinishing() || isDestroyed()) return;
                updateVoiceUi(VoiceInput.STATE_IDLE);
                Toast.makeText(AgentOverlayActivity.this,
                        message == null || message.trim().isEmpty() ? "语音输入失败" : message,
                        Toast.LENGTH_SHORT).show();
            }
        });
        if (input == null) return;
        View parent = (View) input.getParent();
        if (parent instanceof LinearLayout) {
            LinearLayout row = (LinearLayout) parent;
            ImageView mic = new ImageView(this);
            mic.setImageResource(R.drawable.ic_mic);
            mic.setColorFilter(getColor(R.color.agent_flat_text));
            mic.setContentDescription("语音输入");
            mic.setClickable(true);
            mic.setFocusable(true);
            mic.setPadding(dp(12), dp(12), dp(12), dp(12));
            mic.setOnClickListener(v -> onMicTapped());
            int size = dp(40);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(size, size);
            mlp.leftMargin = dp(1);
            mlp.rightMargin = dp(1);
            int index = row.indexOfChild(input);
            row.addView(mic, index + 1, mlp);
            micButton = mic;
        }
        updateVoiceUi(VoiceInput.STATE_IDLE);
    }

    private void onMicTapped() {
        if (voiceInput == null) return;
        int state = voiceInput.getState();
        if (state == VoiceInput.STATE_RECORDING) {
            voiceInput.stopAndTranscribe();
            return;
        }
        if (state == VoiceInput.STATE_TRANSCRIBING) {
            voiceInput.cancel();
            return;
        }
        startVoiceCapture();
    }

    private void startVoiceCapture() {
        if (controller == null || controller.isBusy()) {
            Toast.makeText(this, "正在处理上一条，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        ProviderStore.Config voiceProvider = ProviderStore.active(this, ProviderStore.MODE_AR);
        if (voiceProvider == null || !voiceProvider.usable()) {
            Toast.makeText(this, "未配置 AR Provider，请先在 设置 → AR Provider 中配置",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            pendingVoiceStart = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
            return;
        }
        if (inputField != null) {
            inputField.clearFocus();
            InputMethodManager imm =
                    (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(inputField.getWindowToken(), 0);
        }
        if (voiceInput == null || !voiceInput.start()) {
            Toast.makeText(this, "麦克风不可用", Toast.LENGTH_SHORT).show();
            updateVoiceUi(VoiceInput.STATE_IDLE);
        }
    }

    private void updateVoiceUi(int state) {
        if (micButton == null) return;
        int tint;
        String description;
        if (state == VoiceInput.STATE_RECORDING) {
            tint = getColor(R.color.agent_flat_accent);
            description = "结束语音输入";
        } else if (state == VoiceInput.STATE_TRANSCRIBING) {
            tint = getColor(R.color.agent_flat_muted);
            description = "正在转写";
        } else {
            tint = getColor(R.color.agent_flat_text);
            description = "语音输入";
        }
        micButton.setColorFilter(tint);
        micButton.setAlpha(state == VoiceInput.STATE_TRANSCRIBING ? 0.55f : 1f);
        micButton.setContentDescription(description);
        micButton.animate().cancel();
        micButton.animate()
                .scaleX(state == VoiceInput.STATE_RECORDING ? 1.06f : 1f)
                .scaleY(state == VoiceInput.STATE_RECORDING ? 1.06f : 1f)
                .setDuration(120L)
                .start();
        if (inputField != null) {
            if (state == VoiceInput.STATE_RECORDING) {
                inputField.setHint("正在收音…");
            } else if (state == VoiceInput.STATE_TRANSCRIBING) {
                inputField.setHint("正在转写…");
            } else {
                inputField.setHint(R.string.agent_reply_hint);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_RECORD_AUDIO) return;
        boolean shouldStart = pendingVoiceStart;
        pendingVoiceStart = false;
        boolean granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        if (!granted) {
            Toast.makeText(this, "未授权麦克风，无法语音输入", Toast.LENGTH_SHORT).show();
            updateVoiceUi(VoiceInput.STATE_IDLE);
            return;
        }
        if (shouldStart && card != null) {
            card.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) startVoiceCapture();
            }, 80L);
        }
    }

    /**
     * Finds the bounds of a small floating window (e.g. a system PiP video)
     * that sits above normal app windows. Our dialog is hosted by a regular
     * Activity, so it must be laid out clear of that rectangle or its buttons
     * would be covered by the floating player.
     */
    @Nullable
    private Rect floatingObstructionBounds(int screenW, int screenH) {
        ConatusAccessibilityService svc = ConatusAccessibilityService.get();
        if (svc == null) return null;
        try {
            java.util.List<AccessibilityWindowInfo> windows = svc.getWindows();
            if (windows == null) return null;
            Rect best = null;
            for (AccessibilityWindowInfo w : windows) {
                if (w == null) continue;
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                Rect r = new Rect();
                w.getBoundsInScreen(r);
                if (r.width() <= 0 || r.height() <= 0) continue;
                boolean fullWidth = r.width() >= Math.round(screenW * 0.9f);
                boolean fullHeight = r.height() >= Math.round(screenH * 0.9f);
                if (fullWidth && fullHeight) continue;
                if (r.width() < Math.round(screenW * 0.18f)) continue;
                if (r.height() < Math.round(screenH * 0.08f)) continue;
                if (best == null
                        || (long) r.width() * r.height() > (long) best.width() * best.height()) {
                    best = r;
                }
            }
            return best;
        } catch (Throwable error) {
            return null;
        }
    }

    private static long overlapArea(int top, int bottom, @Nullable Rect obstruction) {
        if (obstruction == null) return 0L;
        int overlapTop = Math.max(top, obstruction.top);
        int overlapBottom = Math.min(bottom, obstruction.bottom);
        return overlapBottom > overlapTop ? (long) (overlapBottom - overlapTop) : 0L;
    }

    /** Sizes the compact, content-height floating dialog and caps its scroll area. */
    private void updateCardBounds() {
        if (stage == null || card == null) return;
        int availW = stage.getWidth() - stage.getPaddingLeft() - stage.getPaddingRight();
        int availH = stage.getHeight() - stage.getPaddingTop() - stage.getPaddingBottom();
        if (availW <= 0 || availH <= 0) return;

        int side = dp(18);
        int width = Math.max(dp(220), availW - side * 2);
        int safeTop = statusBarInsetPx + dp(10);
        int safeBottom = availH - dp(6);
        int defaultTop = Math.max(statusBarInsetPx + dp(18), Math.round(availH * 0.20f));
        if (defaultTop + dp(220) > availH) {
            defaultTop = Math.max(statusBarInsetPx + dp(8), Math.round(availH * 0.06f));
        }
        if (overlayScroll != null) {
            int room = Math.max(dp(96), availH - defaultTop - dp(140));
            int maxScroll = Math.min(Math.round(availH * 0.34f), room);
            overlayScroll.setMaxHeight(Math.max(dp(96), maxScroll));
        }

        Rect obstruction = floatingObstructionBounds(
                getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels);
        int estimatedHeight = card.getHeight() > 0 && card.getHeight() <= availH
                ? card.getHeight()
                : Math.min(availH - safeTop, dp(85) + Math.round(availH * 0.34f));
        int top = defaultTop;
        if (obstruction != null) {
            int below = obstruction.bottom + dp(12);
            int above = obstruction.top - dp(12) - estimatedHeight;
            int centered = Math.max(safeTop, (availH - estimatedHeight) / 2);
            int[] candidates = {defaultTop, below, above, centered};
            long bestOverlap = Long.MAX_VALUE;
            int bestTop = defaultTop;
            for (int candidate : candidates) {
                int clamped = Math.max(safeTop, Math.min(Math.max(safeTop, safeBottom - estimatedHeight), candidate));
                boolean fits = clamped + estimatedHeight <= safeBottom;
                long overlap = overlapArea(clamped, clamped + estimatedHeight, obstruction);
                if (!fits) overlap += dp(4000);
                if (overlap < bestOverlap) {
                    bestOverlap = overlap;
                    bestTop = clamped;
                }
            }
            top = bestTop;
            Log.d(TAG, "dialog top=" + top + " obstruction=" + obstruction.toShortString()
                    + " h=" + estimatedHeight);
        }

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        int gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        if (lp.width == width && lp.height == ViewGroup.LayoutParams.WRAP_CONTENT
                && lp.gravity == gravity && lp.topMargin == top) {
            return;
        }
        lp.width = width;
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        lp.gravity = gravity;
        lp.leftMargin = 0;
        lp.rightMargin = 0;
        lp.topMargin = top;
        lp.bottomMargin = 0;
        card.setLayoutParams(lp);
    }

    @Override
    protected void onStop() {
        if (voiceInput != null) voiceInput.cancel();
        if (!isFinishing() && run != null && !run.isWorking() && !run.hasMessages()) {
            dismissAnimated();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        pendingVoiceStart = false;
        if (voiceInput != null) {
            try {
                voiceInput.cancel();
            } catch (Throwable ignored) {
            }
            voiceInput = null;
        }
        if (controller != null) controller.destroy();
        controller = null;
        if (run != null && !run.isWorking() && !run.hasMessages()) {
            AgentRuntime.get(this).removeRun(taskId);
        }
        run = null;
        AgentLauncherOverlay.onOwnUiHidden();
        LiveHudOverlay.onOwnActivityClosed();
        super.onDestroy();
    }

    private int dp(float value) {
        return Math.round(android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }
}
