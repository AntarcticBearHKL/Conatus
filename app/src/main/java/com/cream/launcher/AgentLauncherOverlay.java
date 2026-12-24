package com.cream.launcher;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Function-oriented floating entry replacing the old round star bubble.
 *
 * <p>A fixed dual-action strip anchored to the midpoint of the physical long
 * edge (the natural right side of the phone): "语音" opens the floating
 * conversation and starts one-shot voice capture; "文字" opens the same
 * conversation with the text keyboard. It cannot be dragged. When the device
 * rotates, the physical anchor stays the same; the strip switches between a
 * vertical and horizontal layout and keeps icons/labels upright for the
 * current display orientation, with each action staying in its physical half.</p>
 *
 * <p>The background uses the system compositor's full-frame-rate backdrop blur
 * ({@code FLAG_BLUR_BEHIND} + {@code setBlurBehindRadius}) behind a flat neutral
 * 55% pure-white/pure-dark tint, so it samples the app behind on every frame
 * without the ~3 FPS accessibility-screenshot limit.</p>
 */
final class AgentLauncherOverlay {
    private static final String TAG = "CreamAgentBubble";
    private static final int DOCK_SHORT_DP = 68;
    private static final int DOCK_LONG_DP = 128;
    private static final int DOCK_CORNER_DP = 8;
    private static final int DOCK_BLUR_RADIUS_DP = 24;
    private static final int DOCK_TINT_LIGHT = 0x8CFFFFFF; // neutral 55% white, no warm/yellow
    private static final int DOCK_TINT_DARK = 0x8C141414;  // neutral 55% near-black
    private static final int DOCK_FG_LIGHT = 0xFF262626;
    private static final int DOCK_FG_DARK = 0xFFF5F5F5;
    private static final int DOCK_DIVIDER_LIGHT = 0x26000000;
    private static final int DOCK_DIVIDER_DARK = 0x33FFFFFF;
    private static final int DOCK_ACCENT = 0xFFD95F3D;
    private static final int DOCK_FALLBACK_LIGHT = 0xF2FFFFFF;
    private static final int DOCK_FALLBACK_DARK = 0xF2141414;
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
    private static int screenW;
    private static int screenH;

    // Fallback for devices without system backdrop blur (e.g. ro.surface_flinger.supports_background_blur=0):
    // sample the underlying app window via accessibility screenshots (~3 FPS API cap) and run a true Gaussian blur.
    private static final ExecutorService blurExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-dock-blur");
        t.setDaemon(true);
        return t;
    });
    private static ImageView blurView;
    private static View tintView;
    private static Bitmap latestShot;
    private static Bitmap currentBlur;
    private static boolean manualBlurMode;
    private static boolean samplingActive;
    private static boolean sampleInFlight;
    private static long sampleGeneration;
    private static long blurGeneration;

    private static final Runnable sampleRunnable = () -> {
        if (samplingActive && added && !sampleInFlight) startSample();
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
        refreshScreenMetrics(svc);
        int[] frame = computeFixedFrame(svc);
        widthPx = frame[0];
        heightPx = frame[1];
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
        });
    }

    static void onConfigurationChanged() {
        main.post(() -> {
            if (service == null || wm == null) return;
            refreshScreenMetrics(service);
            int[] frame = computeFixedFrame(service);
            widthPx = frame[0];
            heightPx = frame[1];
            if (dock != null) {
                applyDockLayoutOrientation(dock);
                applyDockTheme(dock, service);
            }
            if (added && dock != null && lp != null) {
                lp.width = widthPx;
                lp.height = heightPx;
                lp.x = frame[2];
                lp.y = frame[3];
                applyDockWindowEffects(lp);
                try {
                    wm.updateViewLayout(dock, lp);
                } catch (Exception ignored) {
                }
                if (manualBlurMode) startDockSampling();
            }
        });
    }

    private static final Runnable ownRecheckRunnable = AgentLauncherOverlay::refresh;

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

    static void onLiveSessionStarted() {
        main.post(AgentLauncherOverlay::hide);
    }

    private static void refreshScreenMetrics(Context context) {
        if (context == null) return;
        screenW = context.getResources().getDisplayMetrics().widthPixels;
        screenH = context.getResources().getDisplayMetrics().heightPixels;
    }

    private static int currentRotation(Context context) {
        if (context == null) return Surface.ROTATION_0;
        try {
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display != null) return display.getRotation();
        } catch (Throwable ignored) {
        }
        return Surface.ROTATION_0;
    }

    /**
     * Fixed anchor: midpoint of the physical long edge that is the natural
     * right side of the phone. Rotating the device keeps the strip on that same
     * physical edge; only the logical window frame/layout adapts.
     *
     * @return {width, height, x, y}
     */
    private static int[] computeFixedFrame(Context context) {
        int rotation = currentRotation(context);
        boolean landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        int shortSide = dp(context, DOCK_SHORT_DP);
        int longSide = dp(context, DOCK_LONG_DP);
        int w = landscape ? longSide : shortSide;
        int h = landscape ? shortSide : longSide;
        int x;
        int y;
        if (rotation == Surface.ROTATION_90) {
            // Device rotated 90° CCW: natural right long edge is the logical top edge.
            x = Math.max(0, (screenW - w) / 2);
            y = 0;
        } else if (rotation == Surface.ROTATION_180) {
            // Natural right long edge is the logical left edge.
            x = 0;
            y = Math.max(0, (screenH - h) / 2);
        } else if (rotation == Surface.ROTATION_270) {
            // Device rotated 270° CCW: natural right long edge is the logical bottom edge.
            x = Math.max(0, (screenW - w) / 2);
            y = Math.max(0, screenH - h);
        } else {
            x = Math.max(0, screenW - w);
            y = Math.max(0, (screenH - h) / 2);
        }
        return new int[]{w, h, x, y};
    }

    /**
     * Lay out the two actions vertically on portrait side edges or horizontally
     * on landscape long edges. Icons/labels stay upright for the current
     * display orientation; each action remains in its original physical half.
     */
    private static void applyDockLayoutOrientation(View root) {
        if (root == null || service == null) return;
        int rotation = currentRotation(service);
        boolean landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        // ROTATION_90: natural top is logical left. ROTATION_270: natural top is
        // logical right. ROTATION_180: natural top is logical bottom.
        boolean voiceFirst = rotation != Surface.ROTATION_180 && rotation != Surface.ROTATION_270;
        LinearLayout content = root.findViewById(R.id.agent_dock_content);
        View voice = root.findViewById(R.id.agent_dock_voice);
        View divider = root.findViewById(R.id.agent_dock_divider);
        View text = root.findViewById(R.id.agent_dock_text);
        if (content == null || voice == null || divider == null || text == null) return;
        content.setOrientation(landscape
                ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout.LayoutParams voiceLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        LinearLayout.LayoutParams divLp;
        if (landscape) {
            voiceLp.width = 0;
            voiceLp.height = LinearLayout.LayoutParams.MATCH_PARENT;
            textLp.width = 0;
            textLp.height = LinearLayout.LayoutParams.MATCH_PARENT;
            divLp = new LinearLayout.LayoutParams(dp(service, 1), dp(service, 32));
            divLp.gravity = Gravity.CENTER_VERTICAL;
        } else {
            divLp = new LinearLayout.LayoutParams(dp(service, 32), dp(service, 1));
            divLp.gravity = Gravity.CENTER_HORIZONTAL;
        }
        content.removeAllViews();
        if (voiceFirst) {
            content.addView(voice, voiceLp);
            content.addView(divider, divLp);
            content.addView(text, textLp);
        } else {
            content.addView(text, textLp);
            content.addView(divider, divLp);
            content.addView(voice, voiceLp);
        }
    }

    /**
     * Neutral light/dark pure-color tint (no warm yellow). The flat semi-
     * transparent tint sits over the system's per-frame blurred backdrop.
     */
    private static boolean nativeBlurSupported(Context context) {
        if (context == null || Build.VERSION.SDK_INT < 31) return false;
        try {
            WindowManager manager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            return manager != null && manager.isCrossWindowBlurEnabled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void applyDockTheme(View root, Context context) {
        if (root == null || context == null) return;
        manualBlurMode = !nativeBlurSupported(context);
        boolean night = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int tint = night ? DOCK_TINT_DARK : DOCK_TINT_LIGHT;
        int fallback = night ? DOCK_FALLBACK_DARK : DOCK_FALLBACK_LIGHT;
        int fgColor = night ? DOCK_FG_DARK : DOCK_FG_LIGHT;
        int dividerColor = night ? DOCK_DIVIDER_DARK : DOCK_DIVIDER_LIGHT;
        blurView = root.findViewById(R.id.agent_dock_blur);
        tintView = root.findViewById(R.id.agent_dock_tint);
        if (manualBlurMode) {
            // App-side Gaussian sample background: fallback color under blur image + flat 55% tint on top.
            try {
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.RECTANGLE);
                bg.setColor(fallback);
                bg.setCornerRadius(dp(context, DOCK_CORNER_DP));
                root.setBackground(bg);
            } catch (Throwable ignored) {
            }
            if (blurView != null) blurView.setVisibility(View.VISIBLE);
            if (tintView != null) {
                tintView.setVisibility(View.VISIBLE);
                tintView.setBackgroundColor(tint);
            }
        } else {
            // System backdrop blur: flat translucent tint is enough; native blur shows through.
            if (blurView != null) blurView.setVisibility(View.GONE);
            if (tintView != null) tintView.setVisibility(View.GONE);
            try {
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.RECTANGLE);
                bg.setColor(tint);
                bg.setCornerRadius(dp(context, DOCK_CORNER_DP));
                root.setBackground(bg);
            } catch (Throwable ignored) {
            }
        }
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

    /**
     * Full-frame-rate GPU backdrop blur behind the dock window when the device
     * supports cross-window blur. On devices like this Nothing phone
     * (ro.surface_flinger.supports_background_blur=0) it is unavailable, so the
     * manual Gaussian sampler runs instead.
     */
    private static void applyDockWindowEffects(WindowManager.LayoutParams params) {
        if (params == null || service == null || Build.VERSION.SDK_INT < 31) return;
        try {
            if (manualBlurMode) {
                params.flags &= ~WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
                params.setBlurBehindRadius(0);
            } else {
                params.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
                params.setBlurBehindRadius(dp(service, DOCK_BLUR_RADIUS_DP));
            }
        } catch (Throwable error) {
            Log.w(TAG, "Unable to configure dock backdrop blur", error);
        }
    }

    private static void show() {
        if (service == null || wm == null || added || isLocked(service)) return;
        if (LiveAgentSession.isSessionActive()) return;
        if (dock == null) dock = buildDock(service);
        if (dock == null) return;
        refreshScreenMetrics(service);
        int[] frame = computeFixedFrame(service);
        widthPx = frame[0];
        heightPx = frame[1];
        applyDockLayoutOrientation(dock);
        applyDockTheme(dock, service);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                widthPx,
                heightPx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        applyDockWindowEffects(params);
        params.gravity = Gravity.TOP | Gravity.START;
        params.x = frame[2];
        params.y = frame[3];
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        params.setFitInsetsTypes(0);
        params.setFitInsetsSides(0);
        lp = params;
        try {
            wm.addView(dock, params);
            added = true;
            if (manualBlurMode) startDockSampling();
        } catch (Exception error) {
            Log.w(TAG, "Unable to show agent dock", error);
            added = false;
        }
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
            root.setClickable(true);
            root.setOnClickListener(v -> {
            });
            View voice = root.findViewById(R.id.agent_dock_voice);
            if (voice != null) {
                voice.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    openVoiceConversation();
                });
            }
            View text = root.findViewById(R.id.agent_dock_text);
            if (text != null) {
                text.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    openTextConversation();
                });
            }
            return root;
        } catch (Exception error) {
            Log.w(TAG, "Unable to inflate agent dock", error);
            return null;
        }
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

    // ------------------------------------------------------------------ manual Gaussian fallback

    private static void startDockSampling() {
        if (!manualBlurMode || !added || service == null) return;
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
        if (!manualBlurMode || !samplingActive || !added || sampleInFlight) return;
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
                    if (!manualBlurMode || !samplingActive || !added
                            || generation != sampleGeneration) {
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
                    if (manualBlurMode && samplingActive && added) {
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

    private static void submitCropFromLatest() {
        if (!manualBlurMode || !samplingActive || !added || latestShot == null || lp == null) return;
        final Bitmap shot = latestShot;
        if (shot == null || shot.isRecycled()) return;
        int sw = shot.getWidth();
        int sh = shot.getHeight();
        if (sw <= 0 || sh <= 0 || screenW <= 0 || screenH <= 0) return;
        float scaleX = sw / (float) screenW;
        float scaleY = sh / (float) screenH;
        final int targetW = widthPx > 0 ? widthPx : dp(service, DOCK_SHORT_DP);
        final int targetH = heightPx > 0 ? heightPx : dp(service, DOCK_LONG_DP);
        int cropW = Math.max(1, Math.round(targetW * scaleX));
        int cropH = Math.max(1, Math.round(targetH * scaleY));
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
                    if (!manualBlurMode || !samplingActive || !added
                            || generation != blurGeneration) {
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

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics()));
    }
}
