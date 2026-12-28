package com.conatus.launcher;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Full-screen translucent recording sheet shown while the floating dock's voice
 * button is held. It is added below the dock window so the dock stays readable
 * on top, and it never accepts touches itself (the dock keeps the gesture).
 *
 * <p>Release zones match the old home mic: near the press sends the voice
 * recording, dragging inside the arc beyond {@link #TEXT_ZONE_DP} opens text
 * input, and leaving the arc cancels.</p>
 */
final class AgentVoiceHoldOverlay {

    interface Host {
        void onVoiceTextRequested();

        void onVoiceTranscript(String text);

        void onVoiceError(String message);
    }

    static final int START_OK = 0;
    static final int START_NEED_PERMISSION = 1;
    static final int START_OTHER = 2;

    static final int ZONE_VOICE = 0;
    static final int ZONE_TEXT = 1;
    static final int ZONE_CANCEL = 2;

    private static final String TAG = "ConatusVoiceHold";
    private static final float TEXT_ZONE_DP = 72f;

    private static ConatusAccessibilityService service;
    private static WindowManager wm;
    private static Host host;
    private static FrameLayout layer;
    private static VoiceArcView arc;
    private static TextView hint;
    private static boolean layerAdded;
    private static VoiceInput voiceInput;
    private static boolean active;

    private AgentVoiceHoldOverlay() {
    }

    private static final VoiceInput.Listener voiceListener = new VoiceInput.Listener() {
        @Override
        public void onState(int state) {
        }

        @Override
        public void onTranscript(String text) {
            if (host == null || text == null) return;
            String spoken = text.trim();
            if (!spoken.isEmpty()) host.onVoiceTranscript(spoken);
        }

        @Override
        public void onError(String message) {
            if (host == null) return;
            String shown = message == null || message.trim().isEmpty()
                    ? "语音输入失败" : message.trim();
            host.onVoiceError(shown);
        }
    };

    static void attach(ConatusAccessibilityService svc, Host callback) {
        service = svc;
        host = callback;
        wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
        active = false;
        ensureLayer();
        voiceInput = new VoiceInput(svc, voiceListener);
    }

    static void detach() {
        cancelHold();
        if (layer != null) {
            try {
                layer.animate().cancel();
            } catch (Exception ignored) {
            }
        }
        if (layerAdded && wm != null && layer != null) {
            try {
                wm.removeView(layer);
            } catch (Exception ignored) {
            }
        }
        layerAdded = false;
        layer = null;
        arc = null;
        hint = null;
        voiceInput = null;
        service = null;
        wm = null;
        host = null;
    }

    static void ensureLayer() {
        if (layerAdded || service == null || wm == null) return;
        try {
            FrameLayout root = (FrameLayout) LayoutInflater.from(service)
                    .inflate(R.layout.agent_voice_hold, null);
            root.setVisibility(View.INVISIBLE);
            root.setAlpha(0f);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.START;
            params.x = 0;
            params.y = 0;
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                    .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            params.setFitInsetsTypes(0);
            params.setFitInsetsSides(0);
            wm.addView(root, params);
            layer = root;
            arc = root.findViewById(R.id.agent_voice_hold_arc);
            hint = root.findViewById(R.id.agent_voice_hold_hint);
            layerAdded = true;
        } catch (Exception error) {
            Log.w(TAG, "Unable to create voice sheet layer", error);
            layer = null;
            arc = null;
            hint = null;
            layerAdded = false;
        }
    }

    /**
     * Starts recording and shows the arc sheet. Returns {@link #START_OK},
     * {@link #START_NEED_PERMISSION} (host should fall back to the voice
     * conversation card so the system permission dialog can appear), or
     * {@link #START_OTHER}.
     */
    static int startHold() {
        if (service == null || voiceInput == null || active) return START_OTHER;
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            return START_NEED_PERMISSION;
        }
        ProviderStore.Config voiceProvider = ProviderStore.active(service, ProviderStore.MODE_AR);
        if (voiceProvider == null || !voiceProvider.usable()) {
            toast("未配置 AR Provider，请先在 设置 → AR Provider 中配置");
            return START_OTHER;
        }
        if (voiceInput.getState() != VoiceInput.STATE_IDLE) {
            toast("正在转写上一条，请稍候");
            return START_OTHER;
        }
        ensureLayer();
        if (layer == null) {
            toast("录音浮层不可用");
            return START_OTHER;
        }
        if (!voiceInput.start()) {
            toast("麦克风不可用");
            return START_OTHER;
        }
        active = true;
        showLayer();
        return START_OK;
    }

    static void updateZone(float downRawX, float downRawY, float rawX, float rawY) {
        if (!active) return;
        setHint(zoneLabel(downRawX, downRawY, rawX, rawY));
    }

    static void finishFromTouch(float downRawX, float downRawY, float rawX, float rawY,
                                boolean canceled) {
        if (!active) return;
        int zone = canceled ? ZONE_CANCEL : zoneFor(downRawX, downRawY, rawX, rawY);
        finishHold(zone);
    }

    static void cancelHold() {
        active = false;
        if (voiceInput != null) voiceInput.cancel();
        hideLayer();
    }

    private static int zoneFor(float downRawX, float downRawY, float rawX, float rawY) {
        // The dock can sit anywhere on the physical long edge, often outside
        // the bottom sheet. Releasing near the press always sends voice; only
        // a real drag selects the two arc stops: inside the arc = text, outside
        // the arc = cancel.
        float dist = (float) Math.hypot(rawX - downRawX, rawY - downRawY);
        if (dist <= dp(TEXT_ZONE_DP)) return ZONE_VOICE;
        return isInsideSheet(rawX, rawY) ? ZONE_TEXT : ZONE_CANCEL;
    }

    private static String zoneLabel(float downRawX, float downRawY, float rawX, float rawY) {
        int zone = zoneFor(downRawX, downRawY, rawX, rawY);
        if (zone == ZONE_CANCEL) return "取消";
        if (zone == ZONE_TEXT) return "发文字";
        return "发送语音";
    }

    private static void finishHold(int zone) {
        active = false;
        hideLayer();
        if (zone == ZONE_TEXT) {
            if (voiceInput != null) voiceInput.cancel();
            if (host != null) host.onVoiceTextRequested();
        } else if (zone == ZONE_CANCEL) {
            if (voiceInput != null) voiceInput.cancel();
        } else {
            if (voiceInput != null) voiceInput.stopAndTranscribe();
        }
    }

    private static boolean isInsideSheet(float rawX, float rawY) {
        if (arc == null || layer == null || layer.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        arc.getLocationOnScreen(loc);
        return arc.containsSheetPoint(rawX - loc[0], rawY - loc[1]);
    }

    private static void setHint(String text) {
        if (hint == null || text == null) return;
        CharSequence current = hint.getText();
        if (current == null || !current.toString().contentEquals(text)) {
            hint.setText(text);
        }
    }

    private static void showLayer() {
        if (layer == null) return;
        layer.animate().cancel();
        layer.setVisibility(View.VISIBLE);
        layer.setAlpha(0f);
        layer.animate().alpha(1f).setDuration(200L).start();

        setHint("发送语音");
        if (hint != null) {
            hint.animate().cancel();
            hint.setAlpha(0f);
            hint.setTranslationY(dp(8f));
            hint.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(220L)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        }
        if (arc != null) {
            arc.animate().cancel();
            arc.stopPulse();
            arc.setAlpha(0f);
            arc.setScaleX(0.55f);
            arc.setScaleY(0.35f);
            arc.post(() -> {
                if (arc == null || !active) return;
                arc.setPivotX(arc.getWidth() / 2f);
                arc.setPivotY(arc.getHeight());
                arc.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(250L)
                        .setInterpolator(new OvershootInterpolator(1.1f))
                        .start();
            });
            arc.startPulse();
        }
    }

    private static void hideLayer() {
        if (layer == null || layer.getVisibility() != View.VISIBLE) return;
        if (arc != null) {
            arc.stopPulse();
            arc.animate().cancel();
            arc.animate()
                    .alpha(0f)
                    .scaleX(0.65f)
                    .scaleY(0.4f)
                    .setDuration(170L)
                    .setInterpolator(new AccelerateInterpolator())
                    .start();
        }
        if (hint != null) {
            hint.animate().cancel();
            hint.animate()
                    .alpha(0f)
                    .translationY(dp(6f))
                    .setDuration(150L)
                    .start();
        }
        layer.animate().cancel();
        layer.animate()
                .alpha(0f)
                .setDuration(170L)
                .withEndAction(() -> {
                    if (layer != null && layer.getAlpha() <= 0.01f) {
                        layer.setVisibility(View.INVISIBLE);
                    }
                })
                .start();
    }

    private static void toast(String message) {
        if (service != null) {
            Toast.makeText(service, message, Toast.LENGTH_SHORT).show();
        }
    }

    private static float dp(float value) {
        if (service == null) return value * 2.625f;
        return value * service.getResources().getDisplayMetrics().density;
    }
}
