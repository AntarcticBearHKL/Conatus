package com.conatus.launcher;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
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
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Floating live surface hosted by the accessibility service. The draggable
 * round ball stays visible above everything for the whole live session; the
 * compact conversation panel can be opened or hidden independently (tap the
 * ball to toggle, tap/swipe its handle or tap outside to hide the panel only).
 * The panel shows the live transcript (user input, assistant text and tool
 * calls), the VAD state, and only two controls: pause/resume and end. Ending
 * returns to the regular launcher bubble.
 *
 * <p>All windows are TYPE_ACCESSIBILITY_OVERLAY and are ignored by the agent's
 * own screen snapshots/screenshots. During agent-injected gestures they are
 * temporarily FLAG_NOT_TOUCHABLE so touches pass through to the app underneath;
 * the human user can still tap the ball/panel normally.</p>
 */
final class LiveHudOverlay {
    private static final String TAG = "ConatusLiveHud";
    private static final int PANEL_MARGIN_DP = 6;
    private static final int PANEL_TOP_GAP_DP = 6;
    private static final long REFRESH_COALESCE_MS = 70L;
    private static final int WARNING_COLOR = 0xFFC07A14;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static boolean refreshPending;

    private static ConatusAccessibilityService service;
    private static WindowManager wm;
    private static int touchSlop;
    private static int screenW;
    private static int screenH;
    private static boolean attached;
    private static boolean receiverRegistered;
    private static boolean overlayVisible;
    private static boolean panelOpen = true;
    private static boolean lockedHidden;
    private static String lastForeignPackage = "";
    private static boolean ownUiNotified;
    private static boolean gesturePassThrough;

    private static View ball;
    private static WindowManager.LayoutParams ballLp;
    private static boolean ballAdded;
    private static View scrim;
    private static WindowManager.LayoutParams scrimLp;
    private static boolean scrimAdded;
    private static View panel;
    private static WindowManager.LayoutParams panelLp;
    private static boolean panelAdded;

    private static float downRawX;
    private static float downRawY;
    private static int startX;
    private static int startY;
    private static boolean dragging;
    private static float handleDownY;
    private static boolean handleDragged;

    private static final Map<Long, EntryHolder> entryViews = new LinkedHashMap<>();
    private static final List<Long> renderedIds = new ArrayList<>();
    private static boolean userScrolledUp;
    private static String lastTailStamp = "";
    private static int lastEntryCount = -1;

    private static final class EntryHolder {
        View root;
        TextView title;
        TextView body;
        TextView meta;
    }

    private static final Runnable ownRecheckRunnable = () -> refreshFromActiveWindow();

    private static final Runnable coalescedRefreshRunnable = () -> {
        refreshPending = false;
        if (!attached || !LiveAgentSession.isSessionActive()) return;
        refreshState();
    };

    private static final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                hideForLock();
                LiveAgentSession.onScreenInteractive(false);
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                main.postDelayed(() -> {
                    lockedHidden = false;
                    LiveAgentSession.onScreenInteractive(true);
                    refresh();
                }, 350L);
            }
        }
    };

    private LiveHudOverlay() {
    }

    static void attach(ConatusAccessibilityService svc) {
        service = svc;
        wm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
        touchSlop = ViewConfiguration.get(svc).getScaledTouchSlop();
        screenW = svc.getResources().getDisplayMetrics().widthPixels;
        screenH = svc.getResources().getDisplayMetrics().heightPixels;
        Fonts.init(svc);
        attached = true;
        if (!receiverRegistered) {
            try {
                IntentFilter filter = new IntentFilter();
                filter.addAction(Intent.ACTION_SCREEN_OFF);
                filter.addAction(Intent.ACTION_USER_PRESENT);
                svc.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                receiverRegistered = true;
            } catch (Exception error) {
                Log.w(TAG, "Unable to register HUD screen receiver", error);
            }
        }
        if (LiveAgentSession.isSessionActive()) {
            main.postDelayed(LiveHudOverlay::onSessionStarted, 120L);
        }
    }

    static void detach() {
        if (service != null && receiverRegistered) {
            try {
                service.unregisterReceiver(screenReceiver);
            } catch (Exception ignored) {
            }
        }
        receiverRegistered = false;
        attached = false;
        main.removeCallbacks(ownRecheckRunnable);
        main.removeCallbacks(coalescedRefreshRunnable);
        refreshPending = false;
        main.post(() -> {
            removeAllWindows();
            overlayVisible = false;
            panelOpen = true;
            service = null;
            wm = null;
            lastForeignPackage = "";
            ownUiNotified = false;
            gesturePassThrough = false;
            resetTimelineViews();
        });
    }

    static boolean isPanelExpanded() {
        return panelOpen && panelAdded;
    }

    /** Keeps geometry in sync after rotation or window-metric changes. */
    static void onConfigurationChanged() {
        main.post(() -> {
            if (service == null || wm == null) return;
            refreshMetrics();
            if (ballAdded && ball != null && ballLp != null) {
                clampBallPosition(false);
                try {
                    wm.updateViewLayout(ball, ballLp);
                } catch (Exception ignored) {
                }
            }
            if (panelAdded && panel != null && panelLp != null) {
                panelLp.width = panelWidthPx();
                panelLp.y = panelTopPx();
                try {
                    wm.updateViewLayout(panel, panelLp);
                } catch (Exception ignored) {
                }
                panel.post(LiveHudOverlay::applyPanelHeightCap);
            }
            if (scrimAdded && scrim != null && scrimLp != null) {
                try {
                    wm.updateViewLayout(scrim, scrimLp);
                } catch (Exception ignored) {
                }
            }
            refreshState();
        });
    }

    /**
     * Makes every HUD window touch-through while the agent injects a gesture,
     * so touches on coordinates under the ball/panel/scrim reach the app.
     * Applied synchronously on the main thread (bounded wait) from the action
     * worker.
     */
    static void setGesturePassThrough(boolean passThrough) {
        if (service == null || wm == null) return;
        Runnable apply = () -> applyGesturePassThrough(passThrough);
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply.run();
            return;
        }
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        main.post(() -> {
            try {
                apply.run();
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(450L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void applyGesturePassThrough(boolean passThrough) {
        if (service == null || wm == null) return;
        gesturePassThrough = passThrough;
        applyTouchFlag(ballLp, ball, ballAdded);
        applyTouchFlag(scrimLp, scrim, scrimAdded);
        applyTouchFlag(panelLp, panel, panelAdded);
    }

    private static void applyTouchFlag(WindowManager.LayoutParams lp, View view, boolean added) {
        if (lp == null || view == null || !added) return;
        int flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        if (gesturePassThrough) lp.flags |= flag;
        else lp.flags &= ~flag;
        try {
            wm.updateViewLayout(view, lp);
        } catch (Exception ignored) {
        }
    }

    /** Tapping the ongoing notification opens the full live panel. */
    static void expandFromNotification() {
        main.post(() -> {
            if (service == null || !attached || !LiveAgentSession.isSessionActive()) return;
            if (isLocked(service) || isOwnRealUiForeground()) return;
            refreshMetrics();
            lockedHidden = false;
            overlayVisible = true;
            notifyOwnUi(false);
            LiveAnnotationOverlay.setVisible(true);
            openPanel();
        });
    }

    static void onForegroundPackage(String packageName) {
        if (packageName == null) return;
        String pkg = packageName.trim();
        if (pkg.isEmpty()) return;
        if (Looper.myLooper() == Looper.getMainLooper()) handleForeground(pkg);
        else main.post(() -> handleForeground(pkg));
    }

    /** True only for own full-screen UI that should hide/pause the HUD (home is allowed). */
    private static boolean isOwnRealUiForeground() {
        if (AgentOverlayActivity.isShowing() || LiveStartActivity.isShowing()
                || ProviderSettingsActivity.isShowing()) return true;
        return MainActivity.isShowing() && !MainActivity.isHomeVisible();
    }

    private static boolean isOwnHomeForeground() {
        return MainActivity.isHomeVisible() && !AgentOverlayActivity.isShowing()
                && !LiveStartActivity.isShowing() && !ProviderSettingsActivity.isShowing();
    }

    private static void refreshMetrics() {
        if (service == null) return;
        screenW = service.getResources().getDisplayMetrics().widthPixels;
        screenH = service.getResources().getDisplayMetrics().heightPixels;
    }

    private static void handleForeground(String pkg) {
        if (service == null || wm == null) return;
        refreshMetrics();
        if (pkg.equals(service.getPackageName())) {
            if (isOwnRealUiForeground()) {
                onOwnUiForeground();
            } else if (isOwnHomeForeground()) {
                lastForeignPackage = pkg;
                if (!LiveAgentSession.isSessionActive()) return;
                if (isLocked(service)) {
                    hideForLock();
                    return;
                }
                if (!attached) return;
                lockedHidden = false;
                overlayVisible = true;
                notifyOwnUi(false);
                showCurrentOverlay();
            } else if (LiveAgentSession.isSessionActive()) {
                main.removeCallbacks(ownRecheckRunnable);
                main.postDelayed(ownRecheckRunnable, 280L);
            }
            return;
        }
        if ("com.android.systemui".equals(pkg) || "android".equals(pkg)) {
            return;
        }
        lastForeignPackage = pkg;
        if (!LiveAgentSession.isSessionActive()) return;
        if (isLocked(service)) {
            hideForLock();
            return;
        }
        if (!attached) return;
        lockedHidden = false;
        overlayVisible = true;
        notifyOwnUi(false);
        showCurrentOverlay();
    }

    private static void onOwnUiForeground() {
        if (!LiveAgentSession.isSessionActive()) return;
        hideAllOverlays();
        notifyOwnUi(true);
    }

    private static void refreshFromActiveWindow() {
        if (service == null || wm == null) return;
        refreshMetrics();
        if (!LiveAgentSession.isSessionActive()) {
            removeAllWindows();
            return;
        }
        if (isLocked(service)) {
            hideForLock();
            return;
        }
        if (isOwnRealUiForeground()) {
            onOwnUiForeground();
            return;
        }
        String active = activeRootPackage();
        if (active.equals(service.getPackageName())) {
            if (isOwnHomeForeground()) {
                lastForeignPackage = active;
                if (!attached) return;
                lockedHidden = false;
                overlayVisible = true;
                notifyOwnUi(false);
                showCurrentOverlay();
                return;
            }
            // Our non-focusable live windows should not become the active root; if
            // the platform still reports our package, fall back to the last app.
            if (overlayVisible) return;
            active = lastForeignPackage;
        }
        if (active.isEmpty() || "com.android.systemui".equals(active) || "android".equals(active)) {
            active = lastForeignPackage;
        }
        if (active == null || active.isEmpty() || active.equals(service.getPackageName())) return;
        lastForeignPackage = active;
        if (!attached) return;
        lockedHidden = false;
        overlayVisible = true;
        notifyOwnUi(false);
        showCurrentOverlay();
    }

    /** Called when the launcher home/internal page/home-task state changes. */
    static void onOwnHomeStateChanged() {
        main.post(() -> {
            if (service == null || wm == null) return;
            if (!LiveAgentSession.isSessionActive()) return;
            if (isLocked(service)) {
                hideForLock();
                return;
            }
            if (isOwnRealUiForeground()) {
                onOwnUiForeground();
                return;
            }
            if (isOwnHomeForeground()) {
                lockedHidden = false;
                overlayVisible = true;
                notifyOwnUi(false);
                showCurrentOverlay();
            } else {
                refreshFromActiveWindow();
            }
        });
    }

    private static void refresh() {
        refreshFromActiveWindow();
    }

    private static void notifyOwnUi(boolean ownUi) {
        if (ownUiNotified == ownUi) return;
        ownUiNotified = ownUi;
        try {
            LiveAgentSession.setOwnUiForeground(ownUi);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ session callbacks

    /** Called when one of Conatus's own activities closes; restores the live surface. */
    static void onOwnActivityClosed() {
        main.postDelayed(() -> {
            if (service == null || !attached || !LiveAgentSession.isSessionActive()) return;
            if (isLocked(service) || isOwnRealUiForeground()) return;
            lockedHidden = false;
            overlayVisible = true;
            notifyOwnUi(false);
            LiveAnnotationOverlay.setVisible(true);
            showCurrentOverlay();
        }, 220L);
    }

    static void onSessionStarted() {
        main.post(() -> {
            if (service == null || !LiveAgentSession.isSessionActive()) return;
            if (overlayVisible && (panelAdded || ballAdded)) {
                refreshState();
                return;
            }
            resetTimelineViews();
            panelOpen = true;
            removeAllWindows();
            ballLp = null;
            overlayVisible = false;
            lockedHidden = isLocked(service);
            if (lockedHidden) {
                LiveAnnotationOverlay.setVisible(false);
                return;
            }
            // The invisible launch activity just closed; prefer the remembered app if the
            // active window is still settling on our own package.
            String active = activeRootPackage();
            if (!active.isEmpty() && !active.equals(service.getPackageName())
                    && !"com.android.systemui".equals(active) && !"android".equals(active)) {
                lastForeignPackage = active;
            }
            ownUiNotified = false;
            overlayVisible = true;
            try {
                LiveAgentSession.setOwnUiForeground(false);
            } catch (Throwable ignored) {
            }
            LiveAnnotationOverlay.setVisible(true);
            showCurrentOverlay();
            main.removeCallbacks(ownRecheckRunnable);
            main.postDelayed(ownRecheckRunnable, 520L);
        });
    }

    static void onSessionEnded() {
        main.post(() -> {
            main.removeCallbacks(coalescedRefreshRunnable);
            refreshPending = false;
            panelOpen = true;
            hideAllOverlays();
            LiveAnnotationOverlay.clear();
            LiveAnnotationOverlay.setVisible(false);
            ownUiNotified = false;
            resetTimelineViews();
            AgentLauncherOverlay.onOwnUiHidden();
        });
    }

    static void notifySessionChanged() {
        main.post(() -> {
            if (!attached || !LiveAgentSession.isSessionActive()) return;
            LiveAgentSession session = LiveAgentSession.current();
            if (session == null) return;
            if (session.isApprovalPending() && overlayVisible && !lockedHidden && !panelOpen) {
                openPanel();
            }
            if (!refreshPending) {
                refreshPending = true;
                main.postDelayed(coalescedRefreshRunnable, REFRESH_COALESCE_MS);
            }
        });
    }

    private static void hideForLock() {
        lockedHidden = true;
        hideAllOverlays();
        LiveAnnotationOverlay.setVisible(false);
    }

    private static void hideAllOverlays() {
        removePanelWindow();
        removeBallWindow();
        overlayVisible = false;
        LiveAnnotationOverlay.setVisible(false);
    }

    private static void showCurrentOverlay() {
        if (!overlayVisible || lockedHidden || !LiveAgentSession.isSessionActive()) return;
        if (panelOpen) showPanel();
        else showBall();
    }

    private static void openPanel() {
        if (!attached || service == null || wm == null) return;
        panelOpen = true;
        if (!overlayVisible) return;
        if (panelAdded) {
            refreshStateNow();
            return;
        }
        showPanel();
        LiveAgentSession.onHudPanelChanged(true);
    }

    private static void closePanelToBall() {
        if (!attached || service == null || wm == null) {
            panelOpen = false;
            return;
        }
        panelOpen = false;
        removePanelWindow();
        if (overlayVisible && LiveAgentSession.isSessionActive()) showBall();
        LiveAgentSession.onHudPanelChanged(false);
    }

    /**
     * Tucks the conversation panel into the floating ball while the agent is
     * operating the screen, so the panel does not keep covering the app.
     */
    static void collapsePanelForAction() {
        if (!attached || service == null || wm == null) return;
        if (!LiveAgentSession.isSessionActive() || !overlayVisible || lockedHidden) return;
        if (panelOpen && panelAdded) closePanelToBall();
    }

    private static void refreshStateNow() {
        main.removeCallbacks(coalescedRefreshRunnable);
        refreshPending = false;
        refreshState();
    }

    // ------------------------------------------------------------------ ball (closed state)

    private static void showBall() {
        if (!attached || service == null || wm == null) return;
        removePanelWindow();
        showBallWindow(true);
    }

    /**
     * Adds (or re-adds) the floating ball. Called after the panel/scrim layers
     * so the ball stays visible and clickable above an open panel.
     */
    private static void showBallWindow(boolean animate) {
        if (!attached || service == null || wm == null) return;
        if (!ballAdded) {
            if (ball == null) ball = buildBall();
            if (ball == null) return;
            SharedPreferences prefs = LiveAgentConfig.prefs(service);
            final boolean hasSavedPosition = prefs.contains("hud_x");
            final boolean hadPosition = ballLp != null;
            int size = ballSizePx();
            int defaultX = Math.max(dp(4), screenW - size - dp(4));
            int defaultY = Math.max(dp(6), Math.round(screenH * 0.55f));
            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            if (gesturePassThrough) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    flags,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            int startX = hadPosition
                    ? ballLp.x
                    : (hasSavedPosition ? prefs.getInt("hud_x", defaultX) : defaultX);
            int startY = hadPosition
                    ? ballLp.y
                    : (hasSavedPosition ? prefs.getInt("hud_y", defaultY) : defaultY);
            lp.x = clamp(startX, 0, Math.max(0, screenW - size));
            lp.y = clamp(startY, 0, Math.max(0, screenH - size));
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                    .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setFitInsetsTypes(0);
            lp.setFitInsetsSides(0);
            ballLp = lp;
            try {
                wm.addView(ball, lp);
                ballAdded = true;
                if (animate) animateBallIn();
                ball.post(() -> {
                    if (!ballAdded || ball == null || ballLp == null) return;
                    if (!hasSavedPosition && !hadPosition) {
                        ballLp.x = Math.max(dp(4), screenW - ballWidthPx() - dp(4));
                        try {
                            wm.updateViewLayout(ball, ballLp);
                        } catch (Exception ignored) {
                        }
                    }
                    clampBallPosition(true);
                });
            } catch (Exception error) {
                Log.w(TAG, "Unable to add live ball", error);
                ballAdded = false;
            }
        } else {
            clampBallPosition(false);
            try {
                wm.updateViewLayout(ball, ballLp);
            } catch (Exception ignored) {
            }
        }
        refreshStateNow();
        LiveAnnotationOverlay.setVisible(true);
    }

    private static View buildBall() {
        try {
            View root = LayoutInflater.from(service).inflate(R.layout.live_hud_ball, null);
            root.setOnTouchListener(LiveHudOverlay::onBallTouch);
            disableSoundEffects(root);
            return root;
        } catch (Exception error) {
            Log.w(TAG, "Unable to inflate live ball", error);
            return null;
        }
    }

    private static boolean onBallTouch(View view, MotionEvent event) {
        if (ballLp == null || wm == null) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                startX = ballLp.x;
                startY = ballLp.y;
                dragging = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = event.getRawX() - downRawX;
                float dy = event.getRawY() - downRawY;
                if (!dragging && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                    dragging = true;
                }
                if (dragging) {
                    int w = ballWidthPx();
                    int h = ballHeightPx();
                    ballLp.x = clamp(startX + Math.round(dx), 0, Math.max(0, screenW - w));
                    ballLp.y = clamp(startY + Math.round(dy), 0, Math.max(0, screenH - h));
                    try {
                        wm.updateViewLayout(ball, ballLp);
                    } catch (Exception ignored) {
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    dragging = false;
                    snapBallToEdge();
                } else {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    if (panelOpen) closePanelToBall();
                    else openPanel();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) {
                    dragging = false;
                    snapBallToEdge();
                }
                return true;
            default:
                return true;
        }
    }

    private static void clampBallPosition(boolean persist) {
        if (ballLp == null || ball == null) return;
        int w = ballWidthPx();
        int h = ballHeightPx();
        int nx = clamp(ballLp.x, 0, Math.max(0, screenW - w));
        int ny = clamp(ballLp.y, 0, Math.max(0, screenH - h));
        if (nx != ballLp.x || ny != ballLp.y) {
            ballLp.x = nx;
            ballLp.y = ny;
            try {
                wm.updateViewLayout(ball, ballLp);
            } catch (Exception ignored) {
            }
        }
        if (persist) saveBallPosition();
    }

    private static void snapBallToEdge() {
        if (ballLp == null || ball == null) return;
        int w = ballWidthPx();
        int h = ballHeightPx();
        int margin = dp(4);
        ballLp.x = ballLp.x + w / 2 < screenW / 2 ? margin : Math.max(margin, screenW - w - margin);
        ballLp.y = clamp(ballLp.y, 0, Math.max(0, screenH - h));
        try {
            wm.updateViewLayout(ball, ballLp);
        } catch (Exception ignored) {
        }
        saveBallPosition();
    }

    private static void saveBallPosition() {
        if (service == null || ballLp == null) return;
        LiveAgentConfig.prefs(service).edit()
                .putInt("hud_x", ballLp.x)
                .putInt("hud_y", ballLp.y).apply();
    }

    private static void removeBallWindow() {
        if (!ballAdded) return;
        try {
            if (ball != null) ball.animate().cancel();
            if (wm != null && ball != null) wm.removeView(ball);
        } catch (Exception ignored) {
        }
        ballAdded = false;
    }

    private static void animateBallIn() {
        if (ball == null) return;
        ball.animate().cancel();
        ball.setScaleX(0.86f);
        ball.setScaleY(0.86f);
        ball.setAlpha(0f);
        ball.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(210L)
                .setInterpolator(new DecelerateInterpolator(1.8f))
                .start();
    }

    private static int ballWidthPx() {
        if (ball != null && ball.getWidth() > 0) return ball.getWidth();
        return ballSizePx();
    }

    private static int ballHeightPx() {
        if (ball != null && ball.getHeight() > 0) return ball.getHeight();
        return ballSizePx();
    }

    private static int ballSizePx() {
        return dp(54);
    }

    // ------------------------------------------------------------------ panel (open state)

    private static void showPanel() {
        if (!attached || service == null || wm == null) return;
        boolean layered = panelAdded && scrimAdded && ballAdded;
        if (!layered) {
            // Layer order: scrim (bottom), panel, then the ball on top so the ball
            // stays visible and tappable while the conversation panel is open.
            removeBallWindow();
            if (panelAdded && !scrimAdded) removePanelWindow();
            if (!scrimAdded) addScrim();
            if (!panelAdded) {
                if (panel == null) panel = buildPanel();
                if (panel == null) {
                    showBallWindow(false);
                    return;
                }
                int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
                if (gesturePassThrough) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        panelWidthPx(),
                        WindowManager.LayoutParams.WRAP_CONTENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        flags,
                        PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                lp.y = panelTopPx();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                        .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                lp.setFitInsetsTypes(0);
                lp.setFitInsetsSides(0);
                panelLp = lp;
                try {
                    wm.addView(panel, lp);
                    panelAdded = true;
                    animatePanelIn();
                    panel.post(() -> {
                        applyPanelHeightCap();
                        applyGestureExclusion(panel);
                    });
                } catch (Exception error) {
                    Log.w(TAG, "Unable to add live panel", error);
                    panelAdded = false;
                }
            } else {
                panelLp.width = panelWidthPx();
                panelLp.y = panelTopPx();
                try {
                    wm.updateViewLayout(panel, panelLp);
                } catch (Exception ignored) {
                }
            }
            showBallWindow(false);
        } else {
            panelLp.width = panelWidthPx();
            panelLp.y = panelTopPx();
            try {
                wm.updateViewLayout(panel, panelLp);
            } catch (Exception ignored) {
            }
        }
        refreshStateNow();
        if (panel != null) {
            panel.post(() -> {
                applyPanelHeightCap();
                applyGestureExclusion(panel);
                View scroll = panel.findViewById(R.id.live_panel_scroll);
                if (scroll instanceof ScrollView) {
                    scroll.post(() -> ((ScrollView) scroll).fullScroll(View.FOCUS_DOWN));
                }
            });
        }
        LiveAnnotationOverlay.setVisible(true);
    }

    private static void addScrim() {
        if (scrimAdded || service == null || wm == null) return;
        if (scrim == null) {
            scrim = new View(service);
            scrim.setBackgroundColor(Color.TRANSPARENT);
            scrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            scrim.setOnTouchListener((v, event) -> {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_UP) closePanelToBall();
                return true;
            });
        }
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        if (gesturePassThrough) flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        lp.setFitInsetsSides(0);
        scrimLp = lp;
        try {
            wm.addView(scrim, lp);
            scrimAdded = true;
        } catch (Exception error) {
            Log.w(TAG, "Unable to add live scrim", error);
            scrimLp = null;
            scrimAdded = false;
        }
    }

    private static void removeScrimWindow() {
        if (!scrimAdded) return;
        try {
            if (wm != null && scrim != null) wm.removeView(scrim);
        } catch (Exception ignored) {
        }
        scrimAdded = false;
        scrimLp = null;
    }

    private static View buildPanel() {
        try {
            View root = LayoutInflater.from(service).inflate(R.layout.live_hud_panel, null);
            root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyPanelHeightCap());
            View footer = root.findViewById(R.id.live_panel_footer);
            if (footer != null) {
                footer.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> applyPanelHeightCap());
            }
            ScrollView scroll = root.findViewById(R.id.live_panel_scroll);
            if (scroll != null) {
                scroll.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) -> {
                    View child = scroll.getChildAt(0);
                    if (child != null) {
                        int max = Math.max(0, child.getHeight() - scroll.getHeight());
                        userScrolledUp = scrollY < max - dp(24);
                    }
                });
            }
            View handle = root.findViewById(R.id.live_panel_handle);
            if (handle != null) {
                handle.setOnClickListener(v -> closePanelToBall());
                handle.setOnTouchListener((v, event) -> {
                    int action = event.getActionMasked();
                    if (action == MotionEvent.ACTION_DOWN) {
                        handleDownY = event.getRawY();
                        handleDragged = false;
                        return false;
                    }
                    if (action == MotionEvent.ACTION_MOVE && !handleDragged
                            && event.getRawY() - handleDownY > dp(18)) {
                        handleDragged = true;
                        closePanelToBall();
                        return true;
                    }
                    return false;
                });
            }
            View pause = root.findViewById(R.id.live_btn_pause);
            if (pause != null) pause.setOnClickListener(v -> onPauseButton());
            View stop = root.findViewById(R.id.live_btn_stop);
            if (stop != null) stop.setOnClickListener(v -> onStopButton());
            disableSoundEffects(root);
            return root;
        } catch (Exception error) {
            Log.w(TAG, "Unable to inflate live panel", error);
            return null;
        }
    }

    private static void onPauseButton() {
        LiveAgentSession s = LiveAgentSession.current();
        if (s == null) return;
        if (s.isApprovalPending()) {
            s.approve(false);
            closePanelToBall();
        } else {
            s.togglePauseByUser();
        }
    }

    private static void onStopButton() {
        LiveAgentSession s = LiveAgentSession.current();
        if (s == null) return;
        if (s.isApprovalPending()) {
            s.approve(true);
            closePanelToBall();
        } else {
            s.stopByUser("hud_stop");
        }
    }

    private static void applyPanelHeightCap() {
        if (!panelAdded || panel == null) return;
        try {
            View scroll = panel.findViewById(R.id.live_panel_scroll);
            View footer = panel.findViewById(R.id.live_panel_footer);
            int footerH = footer != null ? footer.getHeight() : 0;
            if (footerH <= 0) footerH = dp(42);
            int chrome = panel.getPaddingTop() + panel.getPaddingBottom();
            if (footer != null) {
                ViewGroup.LayoutParams flp = footer.getLayoutParams();
                if (flp instanceof LinearLayout.LayoutParams) {
                    chrome += ((LinearLayout.LayoutParams) flp).topMargin;
                }
            }
            int maxScroll = Math.max(dp(84), maxPanelHeightPx() - chrome - footerH);
            if (scroll instanceof MaxHeightScrollView) {
                ((MaxHeightScrollView) scroll).setMaxHeight(maxScroll);
            }
        } catch (Throwable ignored) {
        }
    }

    private static int maxPanelHeightPx() {
        int available = Math.max(dp(220), screenH - statusBarHeight() - dp(24));
        int cap = Math.max(dp(200), Math.round(screenH * 0.66f));
        return Math.min(available, cap);
    }

    private static void applyGestureExclusion(View root) {
        if (root == null || Build.VERSION.SDK_INT < 29) return;
        int width = root.getWidth();
        int height = root.getHeight();
        if (width <= 0 || height <= 0) return;
        try {
            Rect rect = new Rect(0, 0, width, height);
            root.setSystemGestureExclusionRects(Collections.singletonList(rect));
        } catch (Throwable ignored) {
        }
    }

    private static void removePanelWindow() {
        removeScrimWindow();
        if (!panelAdded) return;
        try {
            if (panel != null) {
                panel.animate().cancel();
                panel.setAlpha(1f);
                panel.setScaleX(1f);
                panel.setScaleY(1f);
            }
            if (wm != null && panel != null) wm.removeView(panel);
        } catch (Exception ignored) {
        }
        panelAdded = false;
    }

    private static void removeAllWindows() {
        removePanelWindow();
        removeBallWindow();
    }

    private static void animatePanelIn() {
        if (panel == null) return;
        panel.animate().cancel();
        panel.setScaleX(0.84f);
        panel.setScaleY(0.84f);
        panel.setAlpha(0f);
        panel.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(240L)
                .setInterpolator(new DecelerateInterpolator(1.7f))
                .start();
    }

    private static int panelWidthPx() {
        return Math.max(dp(280), screenW - dp(PANEL_MARGIN_DP) * 2);
    }

    private static int panelTopPx() {
        return statusBarHeight() + dp(PANEL_TOP_GAP_DP);
    }

    private static void disableSoundEffects(View view) {
        if (view == null) return;
        try {
            view.setSoundEffectsEnabled(false);
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    disableSoundEffects(group.getChildAt(i));
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ state binding

    private static void refreshState() {
        LiveAgentSession session = LiveAgentSession.current();
        if (session == null) return;
        int color = stateColor(session);
        if (ballAdded && ball != null) {
            View dot = ball.findViewById(R.id.live_ball_dot);
            if (dot != null) dot.setBackgroundTintList(ColorStateList.valueOf(color));
            String vad = session.vadStatusLabel();
            ball.setContentDescription("打开实时面板 · " + vad);
        }
        if (!panelAdded || panel == null) return;
        renderTimeline(panel, session);

        View vadDot = panel.findViewById(R.id.live_vad_dot);
        if (vadDot != null) {
            vadDot.setBackgroundTintList(ColorStateList.valueOf(vadColor(session)));
        }
        TextView vadState = panel.findViewById(R.id.live_vad_state);
        if (vadState != null) {
            int vad = session.getVadState();
            vadState.setText(session.vadStatusLabel());
            if (vad == LiveAgentSession.VAD_STATE_ERROR) {
                vadState.setTextColor(service.getColor(R.color.agent_error_text));
            } else if (vad == LiveAgentSession.VAD_STATE_PAUSED || vad == LiveAgentSession.VAD_STATE_STOPPED) {
                vadState.setTextColor(service.getColor(R.color.muted));
            } else {
                vadState.setTextColor(service.getColor(R.color.ink_soft));
            }
        }

        TextView pause = panel.findViewById(R.id.live_btn_pause);
        TextView stop = panel.findViewById(R.id.live_btn_stop);
        if (pause != null && stop != null) {
            if (session.isApprovalPending()) {
                pause.setText("拒绝");
                pause.setBackgroundResource(R.drawable.live_chip_bg);
                pause.setTextColor(service.getColor(R.color.ink_soft));
                stop.setText("允许");
                stop.setBackgroundResource(R.drawable.live_chip_on_bg);
                stop.setTextColor(service.getColor(R.color.paper));
            } else {
                pause.setText(session.isPausedByUser() ? "继续" : "暂停");
                pause.setBackgroundResource(R.drawable.live_chip_bg);
                pause.setTextColor(service.getColor(R.color.ink_soft));
                stop.setText("结束");
                stop.setBackgroundResource(R.drawable.agent_control_stop_bg);
                stop.setTextColor(service.getColor(R.color.paper));
            }
        }
    }

    private static void resetTimelineViews() {
        entryViews.clear();
        renderedIds.clear();
        userScrolledUp = false;
        lastTailStamp = "";
        lastEntryCount = -1;
        if (panel != null) {
            View container = panel.findViewById(R.id.live_panel_entries);
            if (container instanceof ViewGroup) ((ViewGroup) container).removeAllViews();
        }
    }

    private static void renderTimeline(View root, LiveAgentSession session) {
        LinearLayout container = root.findViewById(R.id.live_panel_entries);
        if (container == null) return;
        List<LiveAgentSession.TimelineEntry> entries = session.timelineSnapshot();
        boolean needReset = renderedIds.size() > entries.size();
        if (!needReset) {
            for (int i = 0; i < renderedIds.size(); i++) {
                if (renderedIds.get(i) != entries.get(i).id) {
                    needReset = true;
                    break;
                }
            }
        }
        if (needReset) {
            container.removeAllViews();
            entryViews.clear();
            renderedIds.clear();
            lastTailStamp = "";
            lastEntryCount = -1;
        }
        boolean appended = false;
        for (LiveAgentSession.TimelineEntry entry : entries) {
            EntryHolder holder = entryViews.get(entry.id);
            if (holder == null) {
                holder = createEntryHolder(container);
                if (holder == null) continue;
                entryViews.put(entry.id, holder);
                container.addView(holder.root);
                renderedIds.add(entry.id);
                appended = true;
            }
            bindEntryHolder(holder, entry);
        }
        String tailStamp = "";
        if (!entries.isEmpty()) {
            LiveAgentSession.TimelineEntry tail = entries.get(entries.size() - 1);
            String body = tail.body == null ? "" : tail.body;
            String meta = tail.meta == null ? "" : tail.meta;
            tailStamp = tail.id + "|" + tail.state + "|" + body.length() + "|" + meta.length();
        }
        boolean changed = appended || entries.size() != lastEntryCount || !tailStamp.equals(lastTailStamp);
        lastTailStamp = tailStamp;
        lastEntryCount = entries.size();
        ScrollView scroll = root.findViewById(R.id.live_panel_scroll);
        if (changed && scroll != null && !userScrolledUp) {
            scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private static EntryHolder createEntryHolder(LinearLayout container) {
        try {
            View item = LayoutInflater.from(service).inflate(R.layout.live_entry_item, container, false);
            EntryHolder holder = new EntryHolder();
            holder.root = item;
            holder.title = item.findViewById(R.id.live_entry_title);
            holder.body = item.findViewById(R.id.live_entry_body);
            holder.meta = item.findViewById(R.id.live_entry_meta);
            return holder;
        } catch (Exception error) {
            Log.w(TAG, "Unable to inflate live transcript entry", error);
            return null;
        }
    }

    private static void bindEntryHolder(EntryHolder holder, LiveAgentSession.TimelineEntry entry) {
        if (holder == null || entry == null || service == null) return;
        String title = entry.title == null ? "" : entry.title;
        String body = entry.body == null ? "" : entry.body;
        String meta = entry.meta == null ? "" : entry.meta;
        boolean running = entry.state == LiveAgentSession.TL_STATE_RUNNING;
        boolean pending = entry.state == LiveAgentSession.TL_STATE_PENDING;
        boolean error = entry.state == LiveAgentSession.TL_STATE_ERROR;
        if (body.isEmpty() && running && entry.kind == LiveAgentSession.TL_THOUGHT) {
            body = "思考中…";
        }
        if (meta.isEmpty()) {
            if (running && entry.kind == LiveAgentSession.TL_TOOL) meta = "执行中…";
            else if (pending) meta = "等待你确认…";
        }
        holder.title.setText(title);
        holder.title.setVisibility(title.isEmpty() ? View.GONE : View.VISIBLE);
        holder.body.setText(body);
        holder.body.setVisibility(body.isEmpty() ? View.GONE : View.VISIBLE);
        holder.meta.setText(meta);
        holder.meta.setVisibility(meta.isEmpty() ? View.GONE : View.VISIBLE);

        int titleColor = service.getColor(R.color.ink_soft);
        int bodyColor = service.getColor(R.color.ink);
        int metaColor = service.getColor(R.color.muted);
        float bodySize = 15f;
        switch (entry.kind) {
            case LiveAgentSession.TL_USER:
                titleColor = service.getColor(R.color.accent);
                bodyColor = service.getColor(R.color.ink_soft);
                bodySize = 14f;
                break;
            case LiveAgentSession.TL_THOUGHT:
                titleColor = service.getColor(R.color.muted);
                bodyColor = service.getColor(R.color.muted);
                bodySize = 13f;
                break;
            case LiveAgentSession.TL_ASSISTANT:
                titleColor = service.getColor(R.color.ink_soft);
                bodyColor = service.getColor(R.color.ink);
                bodySize = 16f;
                break;
            case LiveAgentSession.TL_TOOL:
                titleColor = service.getColor(R.color.ink_soft);
                bodyColor = service.getColor(R.color.ink_soft);
                bodySize = 13.5f;
                break;
            case LiveAgentSession.TL_SYSTEM:
            default:
                titleColor = pending ? WARNING_COLOR : (error
                        ? service.getColor(R.color.agent_error_text)
                        : service.getColor(R.color.ink_soft));
                bodyColor = service.getColor(R.color.ink_soft);
                bodySize = 14f;
                break;
        }
        if (error) {
            titleColor = service.getColor(R.color.agent_error_text);
            metaColor = service.getColor(R.color.agent_error_text);
        }
        if (pending) {
            titleColor = WARNING_COLOR;
            metaColor = WARNING_COLOR;
        }
        if (entry.kind == LiveAgentSession.TL_TOOL && !error && !running && !pending && !meta.isEmpty()) {
            metaColor = service.getColor(R.color.agent_ok);
        }
        holder.title.setTextColor(titleColor);
        holder.body.setTextColor(bodyColor);
        holder.meta.setTextColor(metaColor);
        holder.body.setTextSize(TypedValue.COMPLEX_UNIT_SP, bodySize);
    }

    private static int stateColor(LiveAgentSession session) {
        switch (session.getUiState()) {
            case LiveAgentSession.UI_LISTENING:
                return service.getColor(R.color.agent_ok);
            case LiveAgentSession.UI_THINKING:
            case LiveAgentSession.UI_ACTING:
            case LiveAgentSession.UI_OBSERVING:
                return service.getColor(R.color.accent);
            case LiveAgentSession.UI_APPROVAL:
                return WARNING_COLOR;
            case LiveAgentSession.UI_ERROR:
                return service.getColor(R.color.agent_error_text);
            case LiveAgentSession.UI_PAUSED:
            case LiveAgentSession.UI_CONNECTING:
            default:
                return service.getColor(R.color.muted);
        }
    }

    private static int vadColor(LiveAgentSession session) {
        switch (session.getVadState()) {
            case LiveAgentSession.VAD_STATE_LISTENING:
                return service.getColor(R.color.agent_ok);
            case LiveAgentSession.VAD_STATE_SPEAKING:
                return service.getColor(R.color.accent);
            case LiveAgentSession.VAD_STATE_ERROR:
                return service.getColor(R.color.agent_error_text);
            case LiveAgentSession.VAD_STATE_PAUSED:
            case LiveAgentSession.VAD_STATE_STOPPED:
            default:
                return service.getColor(R.color.muted);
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

    private static boolean isLocked(Context context) {
        try {
            KeyguardManager km = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Exception error) {
            return false;
        }
    }

    private static int statusBarHeight() {
        if (service == null) return dp(28);
        int id = service.getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? service.getResources().getDimensionPixelSize(id) : dp(28);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int dp(float value) {
        if (service == null) return Math.round(value * 2f);
        return Math.round(value * service.getResources().getDisplayMetrics().density);
    }
}
