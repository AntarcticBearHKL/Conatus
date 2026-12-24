package com.cream.launcher;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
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
 * Function-oriented floating entry replacing the old round star bubble.
 *
 * <p>Two explicit actions: "语音" opens the floating conversation and starts
 * one-shot voice capture; "文字" opens the same conversation with the text
 * keyboard. The strip can be dragged directly anywhere on screen and remembers
 * its normalized position; before any drag it defaults to the midpoint of the
 * physical long edge and follows rotation without drifting.</p>
 *
 * <p>Its background is a fixed, pre-painted full-screen diffuse gradient
 * (neutral cool pastel mesh for light mode, deep neutral mesh for dark mode)
 * blurred once with a true separable Gaussian kernel. On show / drag the dock
 * simply samples the corresponding region of that already-blurred full-screen
 * picture, so moving it reveals different parts of the same diffuse field with
 * no screen capture, no system blur dependency and no per-frame sampling cost.</p>
 */
final class AgentLauncherOverlay {
    private static final String TAG = "CreamAgentBubble";
    private static final String PREFS = "cream_launcher";
    private static final String PREF_CUSTOM = "agent_dock_custom";
    private static final String PREF_FRAC_X = "agent_dock_frac_x";
    private static final String PREF_FRAC_Y = "agent_dock_frac_y";
    private static final int DOCK_SHORT_DP = 68;
    private static final int DOCK_LONG_DP = 128;
    private static final int DOCK_CORNER_DP = 8;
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
    private static int startX;
    private static int startY;
    private static boolean dragging;
    private static boolean drawerDragActive;
    private static String dismissedPackage = "";

    // Fixed pre-painted full-screen diffuse gradient (already Gaussian blurred),
    // sampled at the dock's current screen position into a small reusable bitmap.
    private static Bitmap gradientField;
    private static boolean gradientFieldNight;
    private static int gradientFieldW;
    private static int gradientFieldH;
    private static ImageView blurView;
    private static Bitmap dockBackgroundBitmap;
    private static Canvas dockBackgroundCanvas;
    private static Paint samplePaint;
    private static final Rect sampleSrc = new Rect();
    private static final Rect sampleDst = new Rect();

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
            blurView = null;
            lastForeignPackage = "";
            dismissedPackage = "";
            drawerDragActive = false;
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
                updateDockBackgroundSample();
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
                    // Switched to the launcher home from the app where the dock was hidden.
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
            // Switched to another window/app: show the dock again.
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
     * Computes {width, height, x, y}. Default (never dragged) is the midpoint of
     * the physical long edge (natural right side); once the user drags the dock,
     * its normalized center is remembered and restored on rotation.
     */
    private static int[] computeDockFrame(Context context) {
        int rotation = currentRotation(context);
        boolean landscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        int shortSide = dp(context, DOCK_SHORT_DP);
        int longSide = dp(context, DOCK_LONG_DP);
        int w = landscape ? longSide : shortSide;
        int h = landscape ? shortSide : longSide;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int x;
        int y;
        if (prefs.getBoolean(PREF_CUSTOM, false)) {
            float fx = clampFloat(prefs.getFloat(PREF_FRAC_X, 0.94f), 0f, 1f);
            float fy = clampFloat(prefs.getFloat(PREF_FRAC_Y, 0.5f), 0f, 1f);
            x = Math.round(fx * screenW - w / 2f);
            y = Math.round(fy * screenH - h / 2f);
            x = clamp(x, 0, Math.max(0, screenW - w));
            y = clamp(y, 0, Math.max(0, screenH - h));
        } else if (rotation == Surface.ROTATION_90) {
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

    private static void saveCustomDockPosition() {
        if (service == null || lp == null) return;
        float cx = (lp.x + widthPx / 2f) / Math.max(1, screenW);
        float cy = (lp.y + heightPx / 2f) / Math.max(1, screenH);
        service.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_CUSTOM, true)
                .putFloat(PREF_FRAC_X, clampFloat(cx, 0f, 1f))
                .putFloat(PREF_FRAC_Y, clampFloat(cy, 0f, 1f))
                .apply();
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

    private static void applyDockTheme(View root, Context context) {
        if (root == null || context == null) return;
        boolean night = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int fgColor = night ? DOCK_FG_DARK : DOCK_FG_LIGHT;
        int dividerColor = night ? DOCK_DIVIDER_DARK : DOCK_DIVIDER_LIGHT;
        blurView = root.findViewById(R.id.agent_dock_blur);
        if (blurView != null) blurView.setVisibility(View.VISIBLE);
        try {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setColor(night ? 0xF21B1D22 : 0xF2F5F7FA);
            bg.setCornerRadius(dp(context, DOCK_CORNER_DP));
            root.setBackground(bg);
        } catch (Throwable ignored) {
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
        ensureGradientField(context, night);
    }

    // ------------------------------------------------------------------ fixed diffuse gradient field

    private static void ensureGradientField(Context context, boolean night) {
        if (screenW <= 0 || screenH <= 0) refreshScreenMetrics(context);
        int fw = 128;
        int fh = Math.max(32, Math.round(fw * (screenH / (float) Math.max(1, screenW))));
        if (gradientField != null && gradientFieldW == fw && gradientFieldH == fh
                && gradientFieldNight == night) {
            return;
        }
        if (gradientField != null) {
            try {
                gradientField.recycle();
            } catch (Throwable ignored) {
            }
            gradientField = null;
        }
        gradientField = buildDiffuseGradientField(fw, fh, night);
        gradientFieldW = fw;
        gradientFieldH = fh;
        gradientFieldNight = night;
    }

    /**
     * Paints a full-screen diffuse mesh gradient (soft color blobs over a
     * neutral base) and blurs the whole field with a true separable Gaussian
     * kernel. The result is cached and only rebuilt for theme/orientation.
     */
    private static Bitmap buildDiffuseGradientField(int w, int h, boolean night) {
        int base;
        int[] colors;
        float[][] blobs; // {cx, cy, radius, strength}
        if (night) {
            base = 0xFF1B1D22;
            colors = new int[]{0xFF2C4C7E, 0xFF1E5A4C, 0xFF503A7A, 0xFF6B3B2A, 0xFF2D425F};
            blobs = new float[][]{
                    {0.12f, 0.10f, 0.50f, 0.95f},
                    {0.90f, 0.16f, 0.46f, 0.85f},
                    {0.22f, 0.88f, 0.48f, 0.85f},
                    {0.86f, 0.86f, 0.44f, 0.78f},
                    {0.54f, 0.48f, 0.60f, 0.55f}
            };
        } else {
            base = 0xFFF5F7FA;
            colors = new int[]{0xFFC9DEFF, 0xFFCDEDDD, 0xFFE3D3F7, 0xFFFFD7C9, 0xFFD6E8FF};
            blobs = new float[][]{
                    {0.12f, 0.10f, 0.50f, 0.95f},
                    {0.90f, 0.16f, 0.46f, 0.85f},
                    {0.22f, 0.88f, 0.48f, 0.85f},
                    {0.86f, 0.86f, 0.44f, 0.80f},
                    {0.54f, 0.48f, 0.60f, 0.55f}
            };
        }
        float baseR = (base >> 16) & 0xff;
        float baseG = (base >> 8) & 0xff;
        float baseB = base & 0xff;
        float aspect = w / (float) Math.max(1, h);
        float[] blobR = new float[blobs.length];
        float[] blobG = new float[blobs.length];
        float[] blobB = new float[blobs.length];
        for (int i = 0; i < blobs.length; i++) {
            blobR[i] = (colors[i] >> 16) & 0xff;
            blobG[i] = (colors[i] >> 8) & 0xff;
            blobB[i] = colors[i] & 0xff;
        }
        int[] pixels = new int[w * h];
        for (int y = 0; y < h; y++) {
            float v = (y + 0.5f) / h;
            for (int x = 0; x < w; x++) {
                float u = (x + 0.5f) / w;
                float total = 0.55f;
                float r = baseR * 0.55f;
                float g = baseG * 0.55f;
                float b = baseB * 0.55f;
                for (int i = 0; i < blobs.length; i++) {
                    float dx = (u - blobs[i][0]) * aspect;
                    float dy = v - blobs[i][1];
                    float radius = blobs[i][2];
                    float dist2 = dx * dx + dy * dy;
                    float weight = (float) Math.exp(-dist2 / (2f * radius * radius))
                            * blobs[i][3];
                    total += weight;
                    r += blobR[i] * weight;
                    g += blobG[i] * weight;
                    b += blobB[i] * weight;
                }
                pixels[y * w + x] = 0xff000000
                        | (clampByte(r / total) << 16)
                        | (clampByte(g / total) << 8)
                        | clampByte(b / total);
            }
        }
        int radius = Math.max(6, Math.min(18, Math.round(Math.min(w, h) * 0.14f)));
        int[] blurred = gaussianBlurPixels(pixels, w, h, radius);
        Bitmap field = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        field.setPixels(blurred, 0, w, 0, 0, w, h);
        return field;
    }

    private static int[] gaussianBlurPixels(int[] src, int w, int h, int radius) {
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
        return out;
    }

    /** Samples the dock's current screen region from the pre-blurred full-screen gradient picture. */
    private static void updateDockBackgroundSample() {
        if (gradientField == null || gradientField.isRecycled() || blurView == null
                || lp == null || widthPx <= 0 || heightPx <= 0 || screenW <= 0 || screenH <= 0) {
            return;
        }
        try {
            if (dockBackgroundBitmap == null || dockBackgroundBitmap.isRecycled()
                    || dockBackgroundBitmap.getWidth() != widthPx
                    || dockBackgroundBitmap.getHeight() != heightPx) {
                if (dockBackgroundBitmap != null) {
                    try {
                        dockBackgroundBitmap.recycle();
                    } catch (Throwable ignored) {
                    }
                }
                dockBackgroundBitmap = Bitmap.createBitmap(widthPx, heightPx,
                        Bitmap.Config.ARGB_8888);
                dockBackgroundCanvas = new Canvas(dockBackgroundBitmap);
                samplePaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
                blurView.setImageBitmap(dockBackgroundBitmap);
            }
            int fw = gradientField.getWidth();
            int fh = gradientField.getHeight();
            float fx = fw / (float) screenW;
            float fy = fh / (float) screenH;
            int left = clamp(Math.round(lp.x * fx), 0, Math.max(0, fw - 1));
            int top = clamp(Math.round(lp.y * fy), 0, Math.max(0, fh - 1));
            int right = clamp(Math.round((lp.x + widthPx) * fx), left + 1, fw);
            int bottom = clamp(Math.round((lp.y + heightPx) * fy), top + 1, fh);
            sampleSrc.set(left, top, right, bottom);
            sampleDst.set(0, 0, widthPx, heightPx);
            dockBackgroundCanvas.drawBitmap(gradientField, sampleSrc, sampleDst, samplePaint);
            blurView.invalidate();
        } catch (Throwable error) {
            Log.w(TAG, "Unable to sample dock diffuse background", error);
        }
    }

    // ------------------------------------------------------------------ window lifecycle / drag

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
        updateDockBackgroundSample();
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
            blurView = root.findViewById(R.id.agent_dock_blur);
            root.setClickable(true);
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
                    if (!dragging && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) {
                        // Mic / 语音 drag: on launcher home, an upward vertical pull
                        // takes over the old mic gesture and drags the chat drawer open.
                        if (action == 1 && dy < -touchSlop && Math.abs(dy) > Math.abs(dx) * 1.15f
                                && MainActivity.startFloatingDockDrawerDrag(downRawX, downRawY)) {
                            drawerDragActive = true;
                            v.setAlpha(1f);
                            MainActivity.dragFloatingDockDrawer(event);
                            return true;
                        }
                        dragging = true;
                    }
                    if (dragging) {
                        lp.x = clamp(startX + Math.round(dx), 0, Math.max(0, screenW - widthPx));
                        lp.y = clamp(startY + Math.round(dy), 0, Math.max(0, screenH - heightPx));
                        try {
                            wm.updateViewLayout(dock, lp);
                        } catch (Exception ignored) {
                        }
                        updateDockBackgroundSample();
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    v.setAlpha(1f);
                    if (drawerDragActive) {
                        drawerDragActive = false;
                        MainActivity.endFloatingDockDrawerDrag(event);
                        return true;
                    }
                    if (dragging) {
                        dragging = false;
                        lp.x = clamp(lp.x, 0, Math.max(0, screenW - widthPx));
                        lp.y = clamp(lp.y, 0, Math.max(0, screenH - heightPx));
                        try {
                            wm.updateViewLayout(dock, lp);
                        } catch (Exception ignored) {
                        }
                        saveCustomDockPosition();
                        updateDockBackgroundSample();
                    } else {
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
                        return true;
                    }
                    if (dragging) {
                        dragging = false;
                        saveCustomDockPosition();
                        updateDockBackgroundSample();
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

    /** Bottom key: temporarily hide the dock in the current app; it returns after switching windows. */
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

    private static int clampByte(float value) {
        int v = Math.round(value);
        return v < 0 ? 0 : (v > 255 ? 255 : v);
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
