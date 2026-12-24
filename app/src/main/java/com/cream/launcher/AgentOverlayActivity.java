package com.cream.launcher;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import java.util.UUID;

/**
 * Floating agent conversation summoned from any app through the accessibility
 * bubble. It uses a translucent host window and renders the conversation inside
 * a rounded card with visible margins, so the app underneath stays visible
 * around it and closing returns straight to that app.
 *
 * <p>Every launch owns a fresh backend conversation displayed by the same
 * database-driven viewer used by the launcher page. An untouched conversation
 * is discarded on close.</p>
 */
public final class AgentOverlayActivity extends Activity {
    private static final String TAG = "CreamAgentOverlay";
    private static final String EXTRA_OPEN_VOICE = "open_voice";
    private static final String EXTRA_INITIAL_TEXT = "initial_text";
    private static final int REQ_RECORD_AUDIO = 7311;
    private static volatile boolean showing;

    static boolean isShowing() {
        return showing;
    }

    @Override
    protected void onResume() {
        super.onResume();
        showing = true;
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
                }, 280L);
            }
        }
    }

    @Override
    protected void onPause() {
        showing = false;
        super.onPause();
    }

    private String taskId = "";
    @Nullable
    private AgentRun run;
    @Nullable
    private AgentChatController controller;
    private FrameLayout stage;
    private FrameLayout card;
    private int statusBarInsetPx;
    @Nullable
    private EditText inputField;
    @Nullable
    private ImageView micButton;
    @Nullable
    private VoiceInput voiceInput;
    private boolean voiceMode;
    private boolean autoVoicePending;
    private boolean pendingVoiceStart;
    @Nullable
    private String initialText;
    private boolean initialTextSent;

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
            // Always replace any previous overlay conversation with a fresh one;
            // the overlay lives in its own task so this never touches the
            // launcher or the app underneath.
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
        final View scrim = findViewById(R.id.agent_overlay_scrim);
        stage = findViewById(R.id.agent_overlay_stage);
        card = findViewById(R.id.agent_overlay_card);

        View pageRoot = getLayoutInflater().inflate(R.layout.agent_page, card, false);
        card.addView(pageRoot);

        scrim.setOnClickListener(v -> finish());

        stage.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop,
                                          oldRight, oldBottom) -> updateCardBounds());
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

        final TextView headerTitle = pageRoot.findViewById(R.id.agent_header_title);
        headerTitle.setText("快捷对话");

        controller = new AgentChatController(this, pageRoot, runtime.host(), taskId, "",
                () -> {
                    // CLEAR: end this conversation and drop the run.
                    if (activeRun != null) activeRun.stopByUser("clear");
                    run = null;
                    runtime.removeRun(taskId);
                    finish();
                },
                this::finish,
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

        View back = pageRoot.findViewById(R.id.agent_back);
        if (back != null) back.setOnClickListener(v -> finish());

        final EditText input = pageRoot.findViewById(R.id.agent_input);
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
                    String labeled = HistoryLabels.self(text);
                    activeRun.ensureTitle(labeled);
                    headerTitle.setText(labeled);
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
            mic.setColorFilter(getColor(R.color.accent));
            mic.setContentDescription("语音输入");
            mic.setClickable(true);
            mic.setFocusable(true);
            mic.setPadding(dp(10), dp(10), dp(10), dp(10));
            GradientDrawable micBg = new GradientDrawable();
            micBg.setShape(GradientDrawable.OVAL);
            micBg.setColor(0xFFFBEFE4);
            micBg.setStroke(Math.max(1, dp(1)), 0xFFF4DAC8);
            mic.setBackground(micBg);
            mic.setOnClickListener(v -> onMicTapped());
            int size = dp(38);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(size, size);
            mlp.leftMargin = dp(6);
            mlp.rightMargin = dp(5);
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
            tint = getColor(R.color.accent);
            description = "结束语音输入";
        } else if (state == VoiceInput.STATE_TRANSCRIBING) {
            tint = getColor(R.color.muted);
            description = "正在转写";
        } else {
            tint = getColor(R.color.accent);
            description = "语音输入";
        }
        micButton.setColorFilter(tint);
        micButton.setAlpha(state == VoiceInput.STATE_TRANSCRIBING ? 0.6f : 1f);
        micButton.setContentDescription(description);
        micButton.animate().cancel();
        micButton.animate()
                .scaleX(state == VoiceInput.STATE_RECORDING ? 1.06f : 1f)
                .scaleY(state == VoiceInput.STATE_RECORDING ? 1.06f : 1f)
                .setDuration(120L)
                .start();
        if (inputField != null) {
            if (state == VoiceInput.STATE_RECORDING) {
                inputField.setHint("正在收音，再点麦克风结束");
            } else if (state == VoiceInput.STATE_TRANSCRIBING) {
                inputField.setHint("正在转写…");
            } else {
                inputField.setHint(R.string.agent_input_hint);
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

    /** Sizes the floating card with clear margins around the app underneath. */
    private void updateCardBounds() {
        if (stage == null || card == null) return;
        int availW = stage.getWidth() - stage.getPaddingLeft() - stage.getPaddingRight();
        int availH = stage.getHeight() - stage.getPaddingTop() - stage.getPaddingBottom();
        if (availW <= 0 || availH <= 0) return;

        int side = dp(14);
        int bottom = dp(14);
        int top = Math.max(statusBarInsetPx + dp(18), Math.round(availH * 0.17f));
        if (availH - top - bottom < dp(240)) {
            top = Math.max(statusBarInsetPx + dp(8), Math.round(availH * 0.06f));
        }
        int width = Math.max(dp(240), availW - side * 2);
        int height = Math.max(1, availH - top - bottom);

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) card.getLayoutParams();
        if (lp.width == width && lp.height == height
                && lp.bottomMargin == bottom && lp.gravity == (Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL)) {
            return;
        }
        lp.width = width;
        lp.height = height;
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.leftMargin = 0;
        lp.rightMargin = 0;
        lp.bottomMargin = bottom;
        card.setLayoutParams(lp);
    }

    @Override
    protected void onStop() {
        if (voiceInput != null) voiceInput.cancel();
        // Leaving an untouched conversation (e.g. pressing Home) discards the
        // empty run instead of leaving a blank entry in the chat list.
        if (!isFinishing() && run != null && !run.isWorking() && !run.hasMessages()) {
            finish();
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
