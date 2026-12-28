package com.conatus.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

/**
 * Floating two-button dock replacing the old round star bubble and the home
 * drawer mic.
 *
 * <p>Top: a text-free tech voice icon. Long-press starts hold-to-talk and shows
 * the old translucent arc sheet; release near the press sends voice, drag inside
 * the arc opens text input, and drag outside cancels. Bottom: a text-free hide
 * icon; tap temporarily hides the dock for the current app/window only and it
 * returns after switching apps/windows.</p>
 *
 * <p>The dock can be dragged anywhere on screen. On release it snaps to the
 * nearest physical long edge, remembers its physical edge and along-edge
 * fraction across rotation, and keeps that physical position when the display
 * rotates (only the internal layout/icons turn). Its background is a flat 50%
 * opacity neutral color (light: pure white, dark: near-black), 8dp corners, with
 * no elevation/shadow and no screen/content sampling.</p>
 */
final class AgentLauncherOverlay {
    private static final String TAG = "ConatusAgentBubble";
    private static final String PREFS = "conatus_launcher";
    private static final String PREF_ANCHORED = "agent_dock_snapped";
    private static final String PREF_EDGE = "agent_dock_edge";
    private static final String PREF_ALONG = "agent_dock_along";
    private static final int DOCK_SHORT_DP = 68;
    private static final int DOCK_LONG_DP = 128;
    private static final int DOCK_CORNER_DP = 8;
    private static final int DOCK_BG_LIGHT = 0x80FFFFFF; // flat pure white, 50% opacity
    private static final int DOCK_BG_DARK = 0x80141414;  // flat neutral near-black, 50% opacity
    private static final int DOCK_FG_LIGHT = 0xFF262626;
    private static final int DOCK_FG_DARK = 0xFFF5F5F5;
    private static final int DOCK_DIVIDER_LIGHT = 0x26000000;
    private static final int DOCK_DIVIDER_DARK = 0x33FFFFFF;
    private static final int DOCK_ACCENT = 0xFFD95F3D;
    private static final long VOICE_HOLD_DELAY_MS = 260L;
    private static final long SNAP_DURATION_MS = 180L;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static ConatusAccessibilityService service;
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
    private static int touchSlop;
    private static float downRawX;
    private static float downRawY;
    private static int startX;
    private static int startY;
    private static boolean dragging;
    private static boolean touchMoved;
    private static boolean voiceHoldPending;
    private static boolean voiceHoldLatched;
    private static boolean voiceHolding;
    private static View pressedView;
    private static String dismissedPackage = "";
    private static boolean homeDrawerOpen;
    private static ValueAnimator snapAnimator;
    private static int snapTargetX;
    private static int snapTargetY;

    private static final AgentVoiceHoldOverlay.Host voiceHost = new AgentVoiceHoldOverlay.Host() {
        @Override
        public void onVoiceTextRequested() {
            openTextConversation();
        }

        @Override
        public void onVoiceTranscript(String text) {
            openConversationWithText(text);
        }

        @Override
        public void onVoiceError(String message) {
            if (service != null && message != null && !message.isEmpty()) {
                Toast.makeText(service, message, Toast.LENGTH_SHORT).show();
            }
        }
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

    private static final Runnable voiceHoldRunnable = AgentLauncherOverlay::onVoiceHoldTimeout;

    private AgentLauncherOverlay() {
    }

    static void attach(ConatusAccessibilityService svc) {
        service = svc;
        wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
        touchSlop = ViewConfiguration.get(svc).getScaledTouchSlop();
        refreshScreenMetrics(svc);
        int[] frame = computeDockFrame(svc);
        widthPx = frame[0];
        heightPx = frame[1];
        // The translucent recording sheet must go in before the dock so the
        // dock always stays above it in z-order.
        AgentVoiceHoldOverlay.attach(svc, voiceHost);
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
            AgentVoiceHoldOverlay.detach();
            service = null;
            wm = null;
            dock = null;
            lp = null;
            lastForeignPackage = "";
            dismissedPackage = "";
            homeDrawerOpen = false;
            voiceHoldPending = false;
            voiceHoldLatched = false;
            voiceHolding = false;
            dragging = false;
            touchMoved = false;
            pressedView = null;
        });
    }

    static void onConfigurationChanged() {
        main.post(() -> {
            if (service == null || wm == null) return;
            cancelSnapAnimation();
            main.removeCallbacks(voiceHoldRunnable);
            voiceHoldPending = false;
            voiceHoldLatched = false;
            voiceHolding = false;
            dragging = false;
            touchMoved = false;
            if (pressedView != null) pressedView.setAlpha(1f);
            pressedView = null;
            AgentVoiceHoldOverlay.cancelHold();
            refreshScreenMetrics(service);
            int[] frame = computeDockFrame(service);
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
                try {
                    wm.updateViewLayout(dock, lp);
                } catch (Exception ignored) {
                }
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
                if (!dismissedPackage.isEmpty()) {
                    if (pkg.equals(dismissedPackage)) {
                        hide();
                        return;
                    }
                    dismissedPackage = "";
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
        if (!dismissedPackage.isEmpty()) {
            if (pkg.equals(dismissedPackage)) {
                hide();
                return;
            }
            dismissedPackage = "";
        }
        show();
    }

    static void onOwnUiHidden() {
        main.postDelayed(AgentLauncherOverlay::refresh, 280L);
    }

    /** The open chat-list drawer covers the home; keep the floating dock out of its way. */
    static void setHomeDrawerOpen(boolean open) {
        Runnable apply = () -> {
            homeDrawerOpen = open;
            if (open) {
                hide();
            } else {
                refresh();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run();
        else main.post(apply);
    }

    private static void refresh() {
        if (service == null || wm == null) return;
        if (LiveAgentSession.isSessionActive()) {
            hide();
            return;
        }
        if (homeDrawerOpen) {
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
        if (!dismissedPackage.isEmpty()) {
            if (pkg.equals(dismissedPackage)) {
                hide();
                return;
            }
            dismissedPackage = "";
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
     * Computes the dock frame. If never dragged, it uses the physical right
     * long-edge midpoint. After a drag, the snapped physical edge (0 = natural
     * left long edge, 1 = natural right long edge) and along-edge center
     * fraction are mapped into the current logical rotation so the widget keeps
     * the same physical position when the screen rotates.
     */
    private static int[] computeDockFrame(Context context) {
        int rotation = currentRotation(context);
        boolean landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        int shortSide = dp(context, DOCK_SHORT_DP);
        int longSide = dp(context, DOCK_LONG_DP);
        int w = landscape ? longSide : shortSide;
        int h = landscape ? shortSide : longSide;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!prefs.getBoolean(PREF_ANCHORED, false)) {
            int x;
            int y;
            if (rotation == Surface.ROTATION_90) {
                x = Math.max(0, (screenW - w) / 2);
                y = 0;
            } else if (rotation == Surface.ROTATION_180) {
                x = 0;
                y = Math.max(0, (screenH - h) / 2);
            } else if (rotation == Surface.ROTATION_270) {
                x = Math.max(0, (screenW - w) / 2);
                y = Math.max(0, screenH - h);
            } else {
                x = Math.max(0, screenW - w);
                y = Math.max(0, (screenH - h) / 2);
            }
            return new int[]{w, h, x, y};
        }
        int edge = clamp(prefs.getInt(PREF_EDGE, 1), 0, 1);
        float along = clampFloat(prefs.getFloat(PREF_ALONG, 0.5f), 0f, 1f);
        int x;
        int y;
        if (rotation == Surface.ROTATION_90) {
            y = edge == 1 ? 0 : Math.max(0, screenH - h);
            x = Math.round(along * screenW - w / 2f);
        } else if (rotation == Surface.ROTATION_270) {
            y = edge == 1 ? Math.max(0, screenH - h) : 0;
            x = Math.round((1f - along) * screenW - w / 2f);
        } else if (rotation == Surface.ROTATION_180) {
            x = edge == 1 ? 0 : Math.max(0, screenW - w);
            y = Math.round((1f - along) * screenH - h / 2f);
        } else {
            x = edge == 1 ? Math.max(0, screenW - w) : 0;
            y = Math.round(along * screenH - h / 2f);
        }
        x = clamp(x, 0, Math.max(0, screenW - w));
        y = clamp(y, 0, Math.max(0, screenH - h));
        return new int[]{w, h, x, y};
    }

    private static void saveSnappedAnchor(int x, int y, int rotation, int w, int h) {
        if (service == null) return;
        float cx = x + w / 2f;
        float cy = y + h / 2f;
        int edge;
        float along;
        if (rotation == Surface.ROTATION_90) {
            edge = cy <= screenH / 2f ? 1 : 0;
            along = cx / Math.max(1, screenW);
        } else if (rotation == Surface.ROTATION_270) {
            edge = cy >= screenH / 2f ? 1 : 0;
            along = 1f - cx / Math.max(1, screenW);
        } else if (rotation == Surface.ROTATION_180) {
            edge = cx <= screenW / 2f ? 1 : 0;
            along = 1f - cy / Math.max(1, screenH);
        } else {
            edge = cx <= screenW / 2f ? 0 : 1;
            along = cy / Math.max(1, screenH);
        }
        service.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_ANCHORED, true)
                .putInt(PREF_EDGE, edge)
                .putFloat(PREF_ALONG, clampFloat(along, 0f, 1f))
                .apply();
    }

    private static void cancelSnapAnimation() {
        ValueAnimator animator = snapAnimator;
        snapAnimator = null;
        if (animator != null) {
            try {
                animator.cancel();
            } catch (Exception ignored) {
            }
        }
    }

    private static void finishSnapIfRunning() {
        if (snapAnimator == null) return;
        cancelSnapAnimation();
        if (lp != null && wm != null && dock != null) {
            lp.x = snapTargetX;
            lp.y = snapTargetY;
            try {
                wm.updateViewLayout(dock, lp);
            } catch (Exception ignored) {
            }
        }
    }

    private static void snapDockToNearestLongEdge() {
        if (service == null || wm == null || dock == null || lp == null) return;
        cancelSnapAnimation();
        int rotation = currentRotation(service);
        boolean landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        float cx = lp.x + widthPx / 2f;
        float cy = lp.y + heightPx / 2f;
        int targetX = lp.x;
        int targetY = lp.y;
        if (landscape) {
            boolean top = cy <= screenH / 2f;
            targetY = top ? 0 : Math.max(0, screenH - heightPx);
            targetX = clamp(lp.x, 0, Math.max(0, screenW - widthPx));
        } else {
            boolean left = cx <= screenW / 2f;
            targetX = left ? 0 : Math.max(0, screenW - widthPx);
            targetY = clamp(lp.y, 0, Math.max(0, screenH - heightPx));
        }
        saveSnappedAnchor(targetX, targetY, rotation, widthPx, heightPx);
        final int fromX = lp.x;
        final int fromY = lp.y;
        final int toX = targetX;
        final int toY = targetY;
        if (fromX == toX && fromY == toY) {
            lp.x = toX;
            lp.y = toY;
            try {
                wm.updateViewLayout(dock, lp);
            } catch (Exception ignored) {
            }
            return;
        }
        snapTargetX = toX;
        snapTargetY = toY;
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(SNAP_DURATION_MS);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(a -> {
            if (wm == null || dock == null || lp == null) return;
            float t = a.getAnimatedFraction();
            lp.x = Math.round(fromX + (toX - fromX) * t);
            lp.y = Math.round(fromY + (toY - fromY) * t);
            try {
                wm.updateViewLayout(dock, lp);
            } catch (Exception ignored) {
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (snapAnimator != animation) return;
                snapAnimator = null;
                if (wm != null && dock != null && lp != null) {
                    lp.x = toX;
                    lp.y = toY;
                    try {
                        wm.updateViewLayout(dock, lp);
                    } catch (Exception ignored) {
                    }
                }
            }
        });
        snapAnimator = animator;
        animator.start();
    }

    private static void applyDockLayoutOrientation(View root) {
        if (root == null || service == null) return;
        int rotation = currentRotation(service);
        boolean landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        boolean voiceFirst = rotation != Surface.ROTATION_180 && rotation != Surface.ROTATION_270;
        LinearLayout content = root.findViewById(R.id.agent_dock_content);
        View voice = root.findViewById(R.id.agent_dock_voice);
        View divider = root.findViewById(R.id.agent_dock_divider);
        View hide = root.findViewById(R.id.agent_dock_hide);
        if (content == null || voice == null || divider == null || hide == null) return;
        content.setOrientation(landscape
                ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout.LayoutParams voiceLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        LinearLayout.LayoutParams hideLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        LinearLayout.LayoutParams divLp;
        if (landscape) {
            voiceLp.width = 0;
            voiceLp.height = LinearLayout.LayoutParams.MATCH_PARENT;
            hideLp.width = 0;
            hideLp.height = LinearLayout.LayoutParams.MATCH_PARENT;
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
            content.addView(hide, hideLp);
        } else {
            content.addView(hide, hideLp);
            content.addView(divider, divLp);
            content.addView(voice, voiceLp);
        }
    }

    /** Flat 50%-opacity pure color background (pure white / near-black), no gradient, no shadow. */
    private static void applyDockTheme(View root, Context context) {
        if (root == null || context == null) return;
        boolean night = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int bgColor = night ? DOCK_BG_DARK : DOCK_BG_LIGHT;
        int fgColor = night ? DOCK_FG_DARK : DOCK_FG_LIGHT;
        int dividerColor = night ? DOCK_DIVIDER_DARK : DOCK_DIVIDER_LIGHT;
        try {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setColor(bgColor);
            bg.setCornerRadius(dp(context, DOCK_CORNER_DP));
            root.setBackground(bg);
        } catch (Throwable ignored) {
        }
        ImageView voiceIcon = root.findViewById(R.id.agent_dock_voice_icon);
        if (voiceIcon != null) voiceIcon.setColorFilter(DOCK_ACCENT);
        ImageView hideIcon = root.findViewById(R.id.agent_dock_hide_icon);
        if (hideIcon != null) hideIcon.setColorFilter(fgColor);
        View divider = root.findViewById(R.id.agent_dock_divider);
        if (divider != null) divider.setBackgroundColor(dividerColor);
    }

    private static void show() {
        if (service == null || wm == null || added || isLocked(service) || homeDrawerOpen) return;
        if (LiveAgentSession.isSessionActive()) return;
        AgentVoiceHoldOverlay.ensureLayer();
        if (dock == null) dock = buildDock(service);
        if (dock == null) return;
        refreshScreenMetrics(service);
        int[] frame = computeDockFrame(service);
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
        } catch (Exception error) {
            Log.w(TAG, "Unable to show agent dock", error);
            added = false;
        }
    }

    private static void hide() {
        cancelSnapAnimation();
        main.removeCallbacks(voiceHoldRunnable);
        voiceHoldPending = false;
        voiceHoldLatched = false;
        voiceHolding = false;
        dragging = false;
        touchMoved = false;
        if (pressedView != null) pressedView.setAlpha(1f);
        pressedView = null;
        AgentVoiceHoldOverlay.cancelHold();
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
            root.setClickable(true);
            attachDockTouch(root, 0);
            View voice = root.findViewById(R.id.agent_dock_voice);
            if (voice != null) attachDockTouch(voice, 1);
            View hide = root.findViewById(R.id.agent_dock_hide);
            if (hide != null) attachDockTouch(hide, 2);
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
                    finishSnapIfRunning();
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    dragging = false;
                    touchMoved = false;
                    voiceHolding = false;
                    voiceHoldLatched = false;
                    voiceHoldPending = false;
                    main.removeCallbacks(voiceHoldRunnable);
                    pressedView = v;
                    v.animate().cancel();
                    v.setAlpha(0.82f);
                    if (action == 1) {
                        voiceHoldPending = true;
                        main.postDelayed(voiceHoldRunnable, VOICE_HOLD_DELAY_MS);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float rawX = event.getRawX();
                    float rawY = event.getRawY();
                    float dx = rawX - downRawX;
                    float dy = rawY - downRawY;
                    if (voiceHolding) {
                        AgentVoiceHoldOverlay.updateZone(downRawX, downRawY, rawX, rawY);
                        return true;
                    }
                    if (voiceHoldPending) {
                        if (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
                            voiceHoldPending = false;
                            main.removeCallbacks(voiceHoldRunnable);
                        } else {
                            return true;
                        }
                    }
                    if (voiceHoldLatched) return true;
                    if (!touchMoved && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                        touchMoved = true;
                        dragging = true;
                        if (pressedView != null) pressedView.setAlpha(1f);
                    }
                    if (dragging) {
                        lp.x = clamp(startX + Math.round(dx), 0, Math.max(0, screenW - widthPx));
                        lp.y = clamp(startY + Math.round(dy), 0, Math.max(0, screenH - heightPx));
                        try {
                            wm.updateViewLayout(dock, lp);
                        } catch (Exception ignored) {
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    if (pressedView != null) pressedView.setAlpha(1f);
                    if (voiceHoldPending) {
                        voiceHoldPending = false;
                        main.removeCallbacks(voiceHoldRunnable);
                    }
                    if (voiceHolding) {
                        voiceHolding = false;
                        AgentVoiceHoldOverlay.finishFromTouch(downRawX, downRawY,
                                event.getRawX(), event.getRawY(), false);
                        return true;
                    }
                    if (voiceHoldLatched) {
                        voiceHoldLatched = false;
                        return true;
                    }
                    if (dragging) {
                        dragging = false;
                        snapDockToNearestLongEdge();
                        return true;
                    }
                    if (!touchMoved && action == 2) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        dismissForCurrentApp();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (pressedView != null) pressedView.setAlpha(1f);
                    main.removeCallbacks(voiceHoldRunnable);
                    voiceHoldPending = false;
                    boolean wasHolding = voiceHolding;
                    voiceHolding = false;
                    voiceHoldLatched = false;
                    if (wasHolding) AgentVoiceHoldOverlay.cancelHold();
                    if (dragging) {
                        dragging = false;
                        snapDockToNearestLongEdge();
                    }
                    return true;
                default:
                    return true;
            }
        });
    }

    private static void onVoiceHoldTimeout() {
        if (!voiceHoldPending || dragging || touchMoved || voiceHolding) return;
        voiceHoldPending = false;
        voiceHoldLatched = true;
        int result = AgentVoiceHoldOverlay.startHold();
        if (result == AgentVoiceHoldOverlay.START_OK) {
            voiceHolding = true;
            if (pressedView != null) {
                pressedView.setAlpha(1f);
                pressedView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            }
        } else if (result == AgentVoiceHoldOverlay.START_NEED_PERMISSION) {
            if (pressedView != null) pressedView.setAlpha(1f);
            openVoiceConversation();
        } else if (pressedView != null) {
            pressedView.setAlpha(1f);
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

    private static void openConversationWithText(String text) {
        if (service == null) return;
        String prompt = text == null ? "" : text.trim();
        if (prompt.isEmpty()) return;
        hide();
        AgentOverlayActivity.openWithText(service, prompt);
    }

    private static void dismissForCurrentApp() {
        if (service == null) return;
        String current = activeRootPackage();
        if (current == null || current.isEmpty()
                || "com.android.systemui".equals(current) || "android".equals(current)) {
            current = lastForeignPackage;
        }
        if (current == null || current.isEmpty()) return;
        if (current.equals(service.getPackageName()) && !isOwnHomeForeground()) return;
        dismissedPackage = current;
        hide();
    }

    private static float clampFloat(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics()));
    }
}
