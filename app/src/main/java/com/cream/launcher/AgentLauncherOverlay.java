package com.cream.launcher;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Floating dual-action dock replacing the old round star bubble.
 *
 * <p>Top "语音": tap opens the floating voice conversation; on the launcher home
 * an upward vertical drag takes over the old mic gesture and pulls the chat-list
 * drawer open. Bottom "隐藏": tap temporarily hides the dock in the current
 * app/window only; it returns when the user switches to another app/window.
 * The whole dock can also be dragged directly anywhere within the screen and
 * remembers its normalized center across rotation.</p>
 *
 * <p>Background is a flat neutral solid color at 50% opacity (light: pure white,
 * dark: near-black), 8dp corners, with no elevation/shadow and no screen/content
 * sampling.</p>
 */
final class AgentLauncherOverlay {
    private static final String TAG = "CreamAgentBubble";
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
    private static int touchSlop;
    private static float downRawX;
    private static float downRawY;
    private static boolean touchMoved;
    private static boolean drawerDragActive;
    private static String dismissedPackage = "";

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
        refreshScreenMetrics(svc);
        int[] frame = computeDockFrame(svc);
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
            lastForeignPackage = "";
            dismissedPackage = "";
            drawerDragActive = false;
            touchMoved = false;
        });
    }

    static void onConfigurationChanged() {
        main.post(() -> {
            if (service == null || wm == null) return;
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
     * Forced anchor: midpoint of the physical long edge (natural right side).
     * Rotation never moves the widget physically: ROTATION_90 keeps it on the
     * same physical edge, now the logical top edge; ROTATION_270 logical bottom;
     * ROTATION_180 logical left. Only the internal layout/icons/text adapt.
     */
    private static int[] computeDockFrame(Context context) {
        int rotation = currentRotation(context);
        boolean landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        int shortSide = dp(context, DOCK_SHORT_DP);
        int longSide = dp(context, DOCK_LONG_DP);
        int w = landscape ? longSide : shortSide;
        int h = landscape ? shortSide : longSide;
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

    private static void applyDockLayoutOrientation(View root) {
        if (root == null || service == null) return;
        int rotation = currentRotation(service);
        boolean landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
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
        ImageView mic = root.findViewById(R.id.agent_dock_mic_icon);
        if (mic != null) mic.setColorFilter(DOCK_ACCENT);
        ImageView hide = root.findViewById(R.id.agent_dock_text_icon);
        if (hide != null) hide.setColorFilter(fgColor);
        TextView voiceLabel = root.findViewById(R.id.agent_dock_voice_label);
        if (voiceLabel != null) voiceLabel.setTextColor(fgColor);
        TextView hideLabel = root.findViewById(R.id.agent_dock_text_label);
        if (hideLabel != null) hideLabel.setTextColor(fgColor);
        View divider = root.findViewById(R.id.agent_dock_divider);
        if (divider != null) divider.setBackgroundColor(dividerColor);
    }

    private static void show() {
        if (service == null || wm == null || added || isLocked(service)) return;
        if (LiveAgentSession.isSessionActive()) return;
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
            View hide = root.findViewById(R.id.agent_dock_text);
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
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    touchMoved = false;
                    drawerDragActive = false;
                    v.setAlpha(0.82f);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = event.getRawX() - downRawX;
                    float dy = event.getRawY() - downRawY;
                    if (drawerDragActive) {
                        MainActivity.dragFloatingDockDrawer(event);
                        return true;
                    }
                    if (!touchMoved && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                        touchMoved = true;
                        if (action == 1 && dy < -touchSlop && Math.abs(dy) > Math.abs(dx) * 1.15f
                                && MainActivity.startFloatingDockDrawerDrag(downRawX, downRawY)) {
                            drawerDragActive = true;
                            v.setAlpha(1f);
                            MainActivity.dragFloatingDockDrawer(event);
                            return true;
                        }
                    }
                    // The dock is forced onto the physical long edge; it cannot be moved by dragging.
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    v.setAlpha(1f);
                    if (drawerDragActive) {
                        drawerDragActive = false;
                        MainActivity.endFloatingDockDrawerDrag(event);
                        return true;
                    }
                    if (!touchMoved) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        if (action == 1) openVoiceConversation();
                        else if (action == 2) dismissForCurrentApp();
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.setAlpha(1f);
                    if (drawerDragActive) {
                        drawerDragActive = false;
                        MainActivity.endFloatingDockDrawerDrag(event);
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

    private static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics()));
    }
}
