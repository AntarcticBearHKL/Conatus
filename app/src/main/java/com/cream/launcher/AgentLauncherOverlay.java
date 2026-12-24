package com.cream.launcher;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ImageView;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Function-oriented floating entry replacing the old round star bubble.
 *
 * <p>An edge-docked vertical tool strip with two explicit actions: the top
 * segment is "语音" (opens the floating conversation and starts one-shot voice
 * capture) and the bottom segment is "文字" (opens the same conversation with
 * the text keyboard). It drags freely, then snaps to the nearest left/right
 * screen edge and remembers its position. The Skydive live takeover entry is
 * intentionally paused: this strip never starts a Live session.</p>
 */
final class AgentLauncherOverlay {
    private static final String TAG = "CreamAgentBubble";
    private static final String PREFS = "cream_launcher";
    private static final String PREF_X = "agent_dock_x";
    private static final String PREF_Y = "agent_dock_y";
    private static final int DOCK_WIDTH_DP = 68;
    private static final int DOCK_HEIGHT_DP = 128;
    private static final int DOCK_CORNER_DP = 8;
    private static final int DOCK_FALLBACK_LIGHT = 0xF2FFFFFF; // opaque neutral fallback before sample arrives
    private static final int DOCK_FALLBACK_DARK = 0xF2141414;
    private static final int DOCK_TINT_LIGHT = 0x8CFFFFFF; // flat 55% neutral tint over Gaussian-blurred sample
    private static final int DOCK_TINT_DARK = 0x8C141414;
    private static final int DOCK_FG_LIGHT = 0xFF262626;
    private static final int DOCK_FG_DARK = 0xFFF5F5F5;
    private static final int DOCK_DIVIDER_LIGHT = 0x26000000;
    private static final int DOCK_DIVIDER_DARK = 0x33FFFFFF;
    private static final int DOCK_ACCENT = 0xFFD95F3D;
    private static final long BLUR_SAMPLE_INTERVAL_MS = 360L;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static CreamAccessibilityService service;
    private static WindowManager wm;
    private static View dock;
    private static WindowManager.LayoutParams lp;
    private static boolean added;
    private static boolean receiverRegistered;
    private static String lastForeignPackage = "";
    private static int widthPx;
    private static int heightPx;
    private static int touchSlop;
    private static int screenW;
    private static int screenH;
    private static float downRawX;
    private static float downRawY;
    private static int startX;
    private static int startY;
    private static boolean dragging;

    // Live Gaussian sample-blur backdrop
    private static final ExecutorService blurExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-dock-blur");
        t.setDaemon(true);
        return t;
    });
    private static ImageView blurView;
    private static View tintView;
    private static Bitmap latestShot;
    private static Bitmap currentBlur;
    private static boolean samplingActive;
    private static boolean sampleInFlight;
    private static long sampleGeneration;
    private static long blurGeneration;

    private static final Runnable sampleRunnable = () -> {
        if (samplingActive && added && !sampleInFlight) startSample();
    };

    private static final Runnable moveBlurRunnable = () -> {
        if (samplingActive && added) submitCropFromLatest();
    };

    private static final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                hide();
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                main.postDelayed(AgentLauncherOverlay::refresh, 350L);
            }
        }
    };

    private AgentLauncherOverlay() {
    }

    static void attach(CreamAccessibilityService svc) {
        service = svc;
        wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
        touchSlop = ViewConfiguration.get(svc).getScaledTouchSlop();
        screenW = svc.getResources().getDisplayMetrics().widthPixels;
        screenH = svc.getResources().getDisplayMetrics().heightPixels;
        widthPx = dp(svc, DOCK_WIDTH_DP);
        heightPx = dp(svc, DOCK_HEIGHT_DP);
        if (!receiverRegistered) {
            try {
                IntentFilter filter = new IntentFilter();
                filter.addAction(Intent.ACTION_SCREEN_OFF);
                filter.addAction(Intent.ACTION_USER_PRESENT);
                svc.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                receiverRegistered = true;
            } catch (Exception error) {
                Log.w(TAG, "Unable to register dock receiver", error);
            }
        }
        main.postDelayed(() -> {
            if (service == null) return;
            try {
                AccessibilityNodeInfo root = service.getRootInActiveWindow();
                if (root != null && root.getPackageName() != null) {
                    onForegroundPackage(root.getPackageName().toString());
                }
            } catch (Throwable ignored) {
            }
        }, 650L);
    }

    static void detach() {
        if (service != null && receiverRegistered) {
            try {
                service.unregisterReceiver(screenReceiver);
            } catch (Exception ignored) {
            }
        }
        receiverRegistered = false;
        main.removeCallbacks(ownRecheckRunnable);
        main.post(() -> {
            hide();
            service = null;
            wm = null;
            dock = null;
            lp = null;
            blurView = null;
            tintView = null;
            lastForeignPackage = "";
            dragging = false;
        });
    }

    static void onConfigurationChanged() {
        main.post(() -> {
            if (service == null || wm == null) return;
            screenW = service.getResources().getDisplayMetrics().widthPixels;
            screenH = service.getResources().getDisplayMetrics().heightPixels;
            widthPx = dp(service, DOCK_WIDTH_DP);
            heightPx = dp(service, DOCK_HEIGHT_DP);
            if (dock != null) applyDockTheme(dock, service);
            if (added && dock != null && lp != null) {
                clampDockPosition(false);
                try {
                    wm.updateViewLayout(dock, lp);
                } catch (Exception ignored) {
                }
                startDockSampling();
            }
        });
    }

    private static final Runnable ownRecheckRunnable = AgentLauncherOverlay::refresh;

    /** Fed with every window-state-change package from the accessibility service. */
    static void onForegroundPackage(String packageName) {
        if (packageName == null) return;
        String pkg = packageName.trim();
        if (pkg.isEmpty()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            handleForeground(pkg);
        } else {
            main.post(() -> handleForeground(pkg));
        }
    }

    private static boolean isOwnHomeForeground() {
        if (service == null) return false;
        return MainActivity.isHomeVisible()
                && !AgentOverlayActivity.isShowing()
                && !LiveStartActivity.isShowing()
                && !ProviderSettingsActivity.isShowing();
    }

    private static void handleForeground(String pkg) {
        if (service == null || wm == null) return;
        if (pkg.equals(service.getPackageName())) {
            if (isOwnHomeForeground()) {
                lastForeignPackage = pkg;
                if (isLocked(service)) {
                    hide();
                    return;
                }
                show();
                return;
            }
            // Our own overlay conversation or full-screen page: hide; during
            // transitions re-check shortly instead of guessing.
            String active = activeRootPackage();
            if (active.equals(service.getPackageName())) {
                hide();
                return;
            }
            main.removeCallbacks(ownRecheckRunnable);
            main.postDelayed(ownRecheckRunnable, 240L);
            return;
        }
        if ("com.android.systemui".equals(pkg) || "android".equals(pkg)) {
            return;
        }
        lastForeignPackage = pkg;
        if (isLocked(service)) {
            hide();
            return;
        }
        show();
    }

    /** Called when our own overlay conversation closes: bring the dock back. */
    static void onOwnUiHidden() {
        main.postDelayed(AgentLauncherOverlay::refresh, 280L);
    }

    private static void refresh() {
        if (service == null || wm == null) return;
        if (LiveAgentSession.isSessionActive()) {
            hide();
            return;
        }
        if (isLocked(service)) {
            hide();
            return;
        }
        String pkg = lastForeignPackage;
        try {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                pkg = root.getPackageName().toString();
            }
        } catch (Throwable ignored) {
        }
        if (pkg == null || pkg.isEmpty()
                || "com.android.systemui".equals(pkg) || "android".equals(pkg)) {
            hide();
            return;
        }
        if (pkg.equals(service.getPackageName()) && !isOwnHomeForeground()) {
            hide();
            return;
        }
        lastForeignPackage = pkg;
        show();
    }

    private static boolean isLocked(Context context) {
        try {
            KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Exception error) {
            return false;
        }
    }

    private static String activeRootPackage() {
        if (service == null) return "";
        try {
            AccessibilityNodeInfo root = service.getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                return root.getPackageName().toString();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    /** Live mode (when resumed later) replaces the dock with the live surface. */
    static void onLiveSessionStarted() {
        main.post(AgentLauncherOverlay::hide);
    }

    private static void show() {
        if (service == null || wm == null || added || isLocked(service)) return;
        if (LiveAgentSession.isSessionActive()) return;
        if (dock == null) dock = buildDock(service);
        if (dock == null) return;
        applyDockTheme(dock, service);
        screenW = service.getResources().getDisplayMetrics().widthPixels;
        screenH = service.getResources().getDisplayMetrics().heightPixels;
        widthPx = dp(service, DOCK_WIDTH_DP);
        heightPx = dp(service, DOCK_HEIGHT_DP);
        SharedPreferences prefs = service.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int defaultX = Math.max(0, screenW - widthPx);
        int defaultY = Math.max(dp(service, 24), Math.round(screenH * 0.55f) - heightPx / 2);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                widthPx,
                heightPx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = clamp(prefs.getInt(PREF_X, defaultX), 0, Math.max(0, screenW - widthPx));
        params.y = clamp(prefs.getInt(PREF_Y, defaultY), 0, Math.max(0, screenH - heightPx));
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        params.setFitInsetsTypes(0);
        params.setFitInsetsSides(0);
        lp = params;
        try {
            wm.addView(dock, params);
            added = true;
            startDockSampling();
            dock.post(() -> {
                if (!added || dock == null || lp == null) return;
                clampDockPosition(false);
                try {
                    wm.updateViewLayout(dock, lp);
                } catch (Exception ignored) {
                }
                submitCropFromLatest();
            });
        } catch (Exception error) {
            Log.w(TAG, "Unable to show agent dock", error);
            added = false;
        }
    }

    /**
     * Neutral light/dark solid style (pure white or near-black, no warm yellow)
     * with a flat translucent tint layer over the live Gaussian-blurred sample.
     */
    private static void applyDockTheme(View root, Context context) {
        if (root == null || context == null) return;
        boolean night = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int fallback = night ? DOCK_FALLBACK_DARK : DOCK_FALLBACK_LIGHT;
        int tint = night ? DOCK_TINT_DARK : DOCK_TINT_LIGHT;
        int fgColor = night ? DOCK_FG_DARK : DOCK_FG_LIGHT;
        int dividerColor = night ? DOCK_DIVIDER_DARK : DOCK_DIVIDER_LIGHT;
        try {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setColor(fallback);
            bg.setCornerRadius(dp(context, DOCK_CORNER_DP));
            root.setBackground(bg);
        } catch (Throwable ignored) {
        }
        tintView = root.findViewById(R.id.agent_dock_tint);
        if (tintView != null) tintView.setBackgroundColor(tint);
        blurView = root.findViewById(R.id.agent_dock_blur);
        ImageView mic = root.findViewById(R.id.agent_dock_mic_icon);
        if (mic != null) mic.setColorFilter(DOCK_ACCENT);
        ImageView chat = root.findViewById(R.id.agent_dock_text_icon);
        if (chat != null) chat.setColorFilter(fgColor);
        TextView voiceLabel = root.findViewById(R.id.agent_dock_voice_label);
        if (voiceLabel != null) voiceLabel.setTextColor(fgColor);
        TextView textLabel = root.findViewById(R.id.agent_dock_text_label);
        if (textLabel != null) textLabel.setTextColor(fgColor);
        View divider = root.findViewById(R.id.agent_dock_divider);
        if (divider != null) divider.setBackgroundColor(dividerColor);
    }

    // ------------------------------------------------------------------ live sample + Gaussian blur

    private static void startDockSampling() {
        if (!added || service == null) return;
        sampleGeneration++;
        samplingActive = true;
        sampleInFlight = false;
        main.removeCallbacks(sampleRunnable);
        main.postDelayed(sampleRunnable, 0L);
    }

    private static void stopDockSampling() {
        samplingActive = false;
        sampleInFlight = false;
        sampleGeneration++;
        blurGeneration++;
        main.removeCallbacks(sampleRunnable);
        main.removeCallbacks(moveBlurRunnable);
        if (latestShot != null) {
            try {
                latestShot.recycle();
            } catch (Throwable ignored) {
            }
            latestShot = null;
        }
        if (blurView != null) blurView.setImageDrawable(null);
        if (currentBlur != null) {
            try {
                currentBlur.recycle();
            } catch (Throwable ignored) {
            }
            currentBlur = null;
        }
    }

    private static void startSample() {
        if (!samplingActive || !added || sampleInFlight) return;
        final CreamAccessibilityService svc = CreamAccessibilityService.get();
        if (svc == null) {
            main.removeCallbacks(sampleRunnable);
            if (samplingActive && added) main.postDelayed(sampleRunnable, 600L);
            return;
        }
        sampleInFlight = true;
        final long generation = sampleGeneration;
        try {
            blurExecutor.execute(() -> {
                Bitmap shot = null;
                try {
                    shot = svc.screenshotTarget(2400);
                } catch (Throwable error) {
                    Log.w(TAG, "Dock backdrop sample failed", error);
                }
                final Bitmap result = shot;
                main.post(() -> {
                    if (!samplingActive || !added || generation != sampleGeneration) {
                        if (result != null) {
                            try {
                                result.recycle();
                            } catch (Throwable ignored) {
                            }
                        }
                        return;
                    }
                    sampleInFlight = false;
                    if (result != null) {
                        if (latestShot != null) {
                            try {
                                latestShot.recycle();
                            } catch (Throwable ignored) {
                            }
                        }
                        latestShot = result;
                        submitCropFromLatest();
                    }
                    if (samplingActive && added) {
                        main.removeCallbacks(sampleRunnable);
                        main.postDelayed(sampleRunnable, BLUR_SAMPLE_INTERVAL_MS);
                    }
                });
            });
        } catch (Throwable error) {
            sampleInFlight = false;
            Log.w(TAG, "Unable to schedule dock backdrop sample", error);
            if (samplingActive && added) main.postDelayed(sampleRunnable, 700L);
        }
    }

    /** Crops the region behind the dock from the latest sample and queues a Gaussian blur. */
    private static void submitCropFromLatest() {
        if (!samplingActive || !added || latestShot == null || lp == null) return;
        final Bitmap shot = latestShot;
        if (shot == null || shot.isRecycled()) return;
        int sw = shot.getWidth();
        int sh = shot.getHeight();
        if (sw <= 0 || sh <= 0 || screenW <= 0 || screenH <= 0) return;
        float scaleX = sw / (float) screenW;
        float scaleY = sh / (float) screenH;
        int cropW = Math.max(1, Math.round(dockWidthPx() * scaleX));
        int cropH = Math.max(1, Math.round(dockHeightPx() * scaleY));
        int left = clamp(Math.round(lp.x * scaleX), 0, Math.max(0, sw - cropW));
        int top = clamp(Math.round(lp.y * scaleY), 0, Math.max(0, sh - cropH));
        cropW = Math.min(cropW, sw - left);
        cropH = Math.min(cropH, sh - top);
        if (cropW < 1 || cropH < 1) return;
        final Bitmap crop;
        try {
            crop = Bitmap.createBitmap(shot, left, top, cropW, cropH);
        } catch (Throwable error) {
            return;
        }
        final int targetW = dockWidthPx();
        final int targetH = dockHeightPx();
        final long generation = ++blurGeneration;
        try {
            blurExecutor.execute(() -> {
                Bitmap blurred = null;
                try {
                    blurred = gaussianBlur(crop, targetW, targetH);
                } catch (Throwable error) {
                    Log.w(TAG, "Dock Gaussian blur failed", error);
                } finally {
                    try {
                        crop.recycle();
                    } catch (Throwable ignored) {
                    }
                }
                final Bitmap result = blurred;
                main.post(() -> {
                    if (!samplingActive || !added || generation != blurGeneration) {
                        if (result != null) {
                            try {
                                result.recycle();
                            } catch (Throwable ignored) {
                            }
                        }
                        return;
                    }
                    applyBlurredSample(result);
                });
            });
        } catch (Throwable error) {
            try {
                crop.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void applyBlurredSample(Bitmap blurred) {
        if (blurred == null) return;
        if (blurView == null) {
            try {
                blurred.recycle();
            } catch (Throwable ignored) {
            }
            return;
        }
        Bitmap previous = currentBlur;
        currentBlur = blurred;
        blurView.setImageBitmap(blurred);
        if (previous != null && previous != blurred) {
            try {
                previous.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Real separable Gaussian blur. The crop is downscaled to ≤96px wide,
     * blurred with a true Gaussian kernel, then bilinearly scaled back to the
     * dock's pixel size.
     */
    private static Bitmap gaussianBlur(Bitmap crop, int targetW, int targetH) {
        int sw = crop.getWidth();
        int sh = crop.getHeight();
        int maxW = 96;
        float scale = Math.min(1f, maxW / (float) Math.max(1, sw));
        int w = Math.max(4, Math.round(sw * scale));
        int h = Math.max(4, Math.round(sh * scale));
        Bitmap small = (w == sw && h == sh) ? crop : Bitmap.createScaledBitmap(crop, w, h, true);
        int[] src = new int[w * h];
        small.getPixels(src, 0, w, 0, 0, w, h);
        if (small != crop) {
            try {
                small.recycle();
            } catch (Throwable ignored) {
            }
        }
        int radius = Math.max(5, Math.min(18, Math.round(Math.min(w, h) * 0.16f)));
        float sigma = Math.max(2f, radius / 2f);
        int klen = radius * 2 + 1;
        float[] kernel = new float[klen];
        float sum = 0f;
        for (int i = -radius; i <= radius; i++) {
            float v = (float) Math.exp(-(i * i) / (2f * sigma * sigma));
            kernel[i + radius] = v;
            sum += v;
        }
        for (int i = 0; i < klen; i++) kernel[i] /= sum;

        int[] tmp = new int[w * h];
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float r = 0f, g = 0f, b = 0f;
                for (int k = -radius; k <= radius; k++) {
                    int sx = x + k;
                    if (sx < 0) sx = 0;
                    else if (sx >= w) sx = w - 1;
                    float weight = kernel[k + radius];
                    int color = src[row + sx];
                    r += ((color >> 16) & 0xff) * weight;
                    g += ((color >> 8) & 0xff) * weight;
                    b += (color & 0xff) * weight;
                }
                tmp[row + x] = 0xff000000 | (clampByte(r) << 16) | (clampByte(g) << 8) | clampByte(b);
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float r = 0f, g = 0f, b = 0f;
                for (int k = -radius; k <= radius; k++) {
                    int sy = y + k;
                    if (sy < 0) sy = 0;
                    else if (sy >= h) sy = h - 1;
                    float weight = kernel[k + radius];
                    int color = tmp[sy * w + x];
                    r += ((color >> 16) & 0xff) * weight;
                    g += ((color >> 8) & 0xff) * weight;
                    b += (color & 0xff) * weight;
                }
                out[y * w + x] = 0xff000000 | (clampByte(r) << 16) | (clampByte(g) << 8) | clampByte(b);
            }
        }
        Bitmap blurred = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        blurred.setPixels(out, 0, w, 0, 0, w, h);
        if (w == targetW && h == targetH) return blurred;
        Bitmap scaled = Bitmap.createScaledBitmap(blurred, targetW, targetH, true);
        try {
            blurred.recycle();
        } catch (Throwable ignored) {
        }
        return scaled;
    }

    private static int clampByte(float value) {
        int v = Math.round(value);
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private static void hide() {
        stopDockSampling();
        if (!added) return;
        try {
            if (wm != null && dock != null) wm.removeView(dock);
        } catch (Exception ignored) {
        }
        added = false;
    }

    private static View buildDock(Context context) {
        try {
            View root = LayoutInflater.from(context).inflate(R.layout.agent_launcher_dock, null);
            blurView = root.findViewById(R.id.agent_dock_blur);
            tintView = root.findViewById(R.id.agent_dock_tint);
            attachDockTouch(root, 0);
            View voice = root.findViewById(R.id.agent_dock_voice);
            if (voice != null) attachDockTouch(voice, 1);
            View text = root.findViewById(R.id.agent_dock_text);
            if (text != null) attachDockTouch(text, 2);
            return root;
        } catch (Exception error) {
            Log.w(TAG, "Unable to inflate agent dock", error);
            return null;
        }
    }

    private static void attachDockTouch(View view, final int action) {
        if (view == null) return;
        view.setOnTouchListener((v, event) -> {
            if (lp == null || wm == null) return false;
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    dragging = false;
                    v.setAlpha(0.72f);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (!dragging && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                        dragging = true;
                    }
                    if (dragging) {
                        int w = dockWidthPx();
                        int h = dockHeightPx();
                        lp.x = clamp(startX + Math.round(dx), 0, Math.max(0, screenW - w));
                        lp.y = clamp(startY + Math.round(dy), 0, Math.max(0, screenH - h));
                        try {
                            wm.updateViewLayout(dock, lp);
                        } catch (Exception ignored) {
                        }
                        main.removeCallbacks(moveBlurRunnable);
                        main.postDelayed(moveBlurRunnable, 24L);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    v.setAlpha(1f);
                    if (dragging) {
                        dragging = false;
                        snapToEdge();
                    } else {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        if (action == 1) openVoiceConversation();
                        else if (action == 2) openTextConversation();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.setAlpha(1f);
                    if (dragging) {
                        dragging = false;
                        snapToEdge();
                    }
                    return true;
                default:
                    return true;
            }
        });
    }

    private static void openVoiceConversation() {
        if (service == null) return;
        hide();
        AgentOverlayActivity.openVoice(service);
    }

    private static void openTextConversation() {
        if (service == null) return;
        hide();
        AgentOverlayActivity.open(service);
    }

    private static void snapToEdge() {
        if (lp == null || wm == null || dock == null) return;
        int w = dockWidthPx();
        int h = dockHeightPx();
        lp.x = lp.x + w / 2 < screenW / 2 ? 0 : Math.max(0, screenW - w);
        lp.y = clamp(lp.y, dp(service, 24), Math.max(dp(service, 24), screenH - h - dp(service, 24)));
        try {
            wm.updateViewLayout(dock, lp);
        } catch (Exception ignored) {
        }
        saveDockPosition();
        main.removeCallbacks(moveBlurRunnable);
        main.post(moveBlurRunnable);
    }

    private static void clampDockPosition(boolean persist) {
        if (lp == null) return;
        int w = dockWidthPx();
        int h = dockHeightPx();
        int minY = service == null ? 0 : dp(service, 24);
        lp.x = clamp(lp.x, 0, Math.max(0, screenW - w));
        lp.y = clamp(lp.y, minY, Math.max(minY, screenH - h - minY));
        if (persist) saveDockPosition();
    }

    private static void saveDockPosition() {
        if (service == null || lp == null) return;
        service.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(PREF_X, lp.x)
                .putInt(PREF_Y, lp.y)
                .apply();
    }

    private static int dockWidthPx() {
        if (dock != null && dock.getWidth() > 0) return dock.getWidth();
        return widthPx;
    }

    private static int dockHeightPx() {
        if (dock != null && dock.getHeight() > 0) return dock.getHeight();
        return heightPx;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics()));
    }
}
