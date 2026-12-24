package com.cream.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * The frosted bottom dock and its chat-list drawer. Closed, only the frosted
 * peek is visible (the old orange voice mic was replaced by the global floating
 * dock, whose mic can start the same upward drawer drag). Swiping up (or tapping
 * the peek) drags the chat sheet up over the home screen; dragging down from the
 * header or the open peek, tapping the scrim or pressing back closes it. The
 * sheet backdrop is the blurred snapshot of the home agenda captured by
 * {@link AgendaHomeView}.
 */
final class HomeDrawer extends FrameLayout {

    interface Listener {
        void onChatClick(String taskId);

        void onOpened();

        void onClosed();

        /** Called once the open/close animation has fully settled. */
        void onSettled();

        void onProactiveClick();

        void onRagMemClick();

        void onSettingsClick();

        void onArchiveClick();
    }

    static final class ChatItem {
        final String taskId;
        final String title;
        final String preview;
        final long updatedAt;
        final String variant;
        final String chip;

        ChatItem(String taskId, String title, String preview, long updatedAt) {
            this.taskId = taskId == null ? "" : taskId;
            this.title = title == null ? "" : title;
            this.preview = preview == null ? "" : preview;
            this.updatedAt = updatedAt > 0L ? updatedAt : System.currentTimeMillis();
            String hay = (this.title + " " + this.preview).toLowerCase(Locale.ROOT);
            String v = "paper";
            boolean topicFound = true;
            if (containsAny(hay, "待办", "todo", "清单", "提醒", "日程", "会议", "任务")) {
                v = "todo";
            } else if (containsAny(hay, "页面", "屏幕", "截图", "视频", "通知", "显示", "这个", "页面在")) {
                v = "note";
            } else if (containsAny(hay, "花", "账", "支出", "消费", "收入", "钱", "价格", "付款", "买")) {
                v = "event";
            } else if (containsAny(hay, "报告", "分析", "总结", "回复", "整理", "会议记录", "写")) {
                v = "report";
            } else {
                topicFound = false;
                String[] fallback = {"todo", "note", "report", "event"};
                v = fallback[(this.title + this.preview).hashCode() & 3];
            }
            this.variant = v;
            String source;
            if (containsAny(hay, "语音", "实时", "录音", "麦克风")) {
                source = "语音";
            } else if (containsAny(hay, "屏幕", "截图", "页面", "视频", "显示")) {
                source = "屏幕";
            } else {
                source = "文字";
            }
            String topic = null;
            if (topicFound) {
                if ("todo".equals(v)) topic = "待办";
                else if ("note".equals(v)) topic = "屏幕";
                else if ("event".equals(v)) topic = "账目";
                else if ("report".equals(v)) topic = "整理";
            }
            this.chip = topic == null || topic.equals(source) ? source : topic + " · " + source;
        }

        private static boolean containsAny(String hay, String... keys) {
            for (String key : keys) {
                if (hay.contains(key)) return true;
            }
            return false;
        }
    }

    private static final int COLOR_INK = 0xFF211B14;
    private static final int COLOR_INK_SOFT = 0xFF655A4E;
    private static final int COLOR_MUTED = 0xFF9C8E7D;
    private static final int COLOR_WARM = 0xFFF3E2CC;
    private static final int COLOR_TINT = 0x80FFFDF8;
    private static final int COLOR_WHITE = 0xFFFFFFFF;
    private static final int COLOR_DATE_CORAL = 0xFFF58D86;
    private static final int COLOR_DATE_MUTED = 0xFFC3B7A8;
    private static final int COLOR_TODO = 0xFF56774A;
    private static final int COLOR_TODO_BG = 0xFFF3F8EE;
    private static final int COLOR_TODO_LINE = 0xFFDCE9D2;
    private static final int COLOR_TODO_BADGE = 0xFFE8F1E1;
    private static final int COLOR_NOTE = 0xFF526B8A;
    private static final int COLOR_NOTE_BG = 0xFFF4F7FA;
    private static final int COLOR_NOTE_LINE = 0xFFDFE7F0;
    private static final int COLOR_NOTE_BADGE = 0xFFE6EDF5;
    private static final int COLOR_REPORT = 0xFFB4472A;
    private static final int COLOR_REPORT_BG = 0xFFFFF9F4;
    private static final int COLOR_REPORT_LINE = 0xFFF3D9CD;
    private static final int COLOR_REPORT_BADGE = 0xFFFFE7DC;
    private static final int COLOR_EVENT = 0xFF956C2B;
    private static final int COLOR_EVENT_BG = 0xFFFBF5E9;
    private static final int COLOR_EVENT_LINE = 0xFFEEDFC2;
    private static final int COLOR_EVENT_BADGE = 0xFFF6EACF;
    private static final int COLOR_PAPER_BG = 0xFFFFFDF8;
    private static final int COLOR_PAPER_LINE = 0xFFEFE3D3;
    private static final int COLOR_PAPER_BADGE = 0xFFF2ECE3;
    private static final int COLOR_PAPER_TEXT = 0xFF7A6C5C;
    private static final float CARD_RADIUS_DP = 16f;
    /** Visible height of the closed peek, excluding the system bottom inset. */
    private static final int PEEK_HEIGHT_DP = 104;

    private final View sheetShadow;
    private final int shadowExtentPx;
    private final View scrim;
    private final SheetLayout sheet;
    private final DrawerBlurView sheetBlur;
    private final LinearLayout content;
    private final RecyclerView list;
    private final TextView emptyView;
    private final TextView countBadge;
    private final TextView recentStamp;
    private final ChatAdapter adapter = new ChatAdapter();
    private final List<ChatItem> chats = new ArrayList<>();
    private final int touchSlop;
    private final int openAutoDistancePx;
    private final int closeAutoDistancePx;

    @Nullable
    private Listener listener;
    @Nullable
    private ValueAnimator animator;
    @Nullable
    private VelocityTracker velocityTracker;
    @Nullable
    private Bitmap backdrop;

    private int bottomInsetPx;
    private int screenWidth;
    private int screenHeight;
    private int sheetHeightPx;
    private int peekHeightPx;
    private int travelPx;
    private float progress;
    private boolean open;
    private boolean dragging;
    private boolean moved;
    private boolean capturingTouch;
    private float downRawX;
    private float downRawY;
    private boolean downDragCandidate;
    private float startProgress;
    private float lastRawY;

    public HomeDrawer(Context context) {
        this(context, null);
    }

    public HomeDrawer(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public HomeDrawer(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        openAutoDistancePx = dp(48);
        closeAutoDistancePx = dp(48);
        screenWidth = getResources().getDisplayMetrics().widthPixels;
        screenHeight = getResources().getDisplayMetrics().heightPixels;
        bottomInsetPx = dp(12);
        peekHeightPx = dp(PEEK_HEIGHT_DP) + bottomInsetPx;
        sheetHeightPx = Math.max(peekHeightPx + dp(160), Math.round(screenHeight * 0.82f));
        travelPx = Math.max(dp(80), sheetHeightPx - peekHeightPx);

        scrim = new View(context);
        scrim.setBackgroundColor(0x6B18110C);
        scrim.setAlpha(0f);
        scrim.setClickable(false);
        scrim.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        scrim.setOnClickListener(v -> close());
        addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        shadowExtentPx = dp(36);
        sheetShadow = new SheetShadowView(context, shadowExtentPx, dp(24), dp(12), 0x998E8E8E);
        addView(sheetShadow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, sheetHeightPx + shadowExtentPx, Gravity.BOTTOM));

        sheet = new SheetLayout(context);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setShape(GradientDrawable.RECTANGLE);
        sheetBg.setColor(0xFFFFFBF6);
        float sheetRadius = dp(24);
        sheetBg.setCornerRadii(new float[]{
                sheetRadius, sheetRadius, sheetRadius, sheetRadius, 0f, 0f, 0f, 0f});
        sheet.setBackground(sheetBg);
        sheet.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int width = view.getWidth();
                int height = view.getHeight();
                if (width <= 0 || height <= 0) {
                    outline.setEmpty();
                    return;
                }
                float radius = Math.min(dp(24), Math.min(width, height) / 2f);
                Path path = new Path();
                path.addRoundRect(0f, 0f, width, height,
                        new float[]{radius, radius, radius, radius, 0f, 0f, 0f, 0f},
                        Path.Direction.CW);
                outline.setPath(path);
            }
        });
        sheet.setClipToOutline(true);
        sheet.setElevation(dp(20));
        sheet.setOutlineAmbientShadowColor(0x00000000);
        sheet.setOutlineSpotShadowColor(0x00000000);
        addView(sheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, sheetHeightPx, Gravity.BOTTOM));

        sheetBlur = new DrawerBlurView(context);
        sheetBlur.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        sheet.addView(sheetBlur, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View tint = new View(context);
        tint.setBackgroundColor(COLOR_TINT);
        tint.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        sheet.addView(tint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(8), dp(8), dp(8), 0);
        sheet.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View handle = new View(context);
        handle.setBackground(rounded(0x331C1816, 2));
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(42), dp(4));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.bottomMargin = dp(6);
        content.addView(handle, handleLp);

        LinearLayout head = new LinearLayout(context);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        content.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(30)));

        TextView title = new TextView(context);
        title.setText("聊天列表");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        title.setTypeface(Fonts.bold());
        title.setLetterSpacing(-0.02f);
        title.setTextColor(COLOR_INK);
        title.setIncludeFontPadding(false);
        head.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        countBadge = new TextView(context);
        countBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        countBadge.setTypeface(Fonts.bold());
        countBadge.setTextColor(0xFF3C2E20);
        countBadge.setBackground(rounded(COLOR_WARM, 9));
        countBadge.setPadding(dp(8), dp(4), dp(8), dp(4));
        countBadge.setIncludeFontPadding(false);
        countBadge.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        countLp.leftMargin = dp(7);
        head.addView(countBadge, countLp);

        View headerSpacer = new View(context);
        head.addView(headerSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        recentStamp = new TextView(context);
        recentStamp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        recentStamp.setTypeface(Fonts.bold());
        recentStamp.setTextColor(COLOR_MUTED);
        recentStamp.setIncludeFontPadding(false);
        recentStamp.setSingleLine(true);
        recentStamp.setText("最近 --:--");
        head.addView(recentStamp, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout quickRow = new LinearLayout(context);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setGravity(Gravity.CENTER_VERTICAL);
        addQuickAction(quickRow, R.drawable.ic_report_proactive, "主动",
                0xFFFFF4E8, 0xFFF5DFC9, 0xFFB16B3E, () -> {
                    if (listener != null) listener.onProactiveClick();
                });
        addQuickAction(quickRow, R.drawable.ic_report_ragmem, "记忆",
                0xFFF5F1FC, 0xFFE4DBF3, 0xFF7765AD, () -> {
                    if (listener != null) listener.onRagMemClick();
                });
        addQuickAction(quickRow, R.drawable.ic_report_settings, "设置",
                0xFFF3F8EE, 0xFFDCE9D2, 0xFF5F7E54, () -> {
                    if (listener != null) listener.onSettingsClick();
                });
        addQuickAction(quickRow, R.drawable.ic_report_archive, "归档",
                0xFFF4F7FA, 0xFFDFE7F0, 0xFF5D7695, () -> {
                    if (listener != null) listener.onArchiveClick();
                });
        LinearLayout.LayoutParams quickLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        quickLp.topMargin = dp(7);
        content.addView(quickRow, quickLp);

        list = new RecyclerView(context);
        list.setLayoutManager(new LinearLayoutManager(context));
        list.setAdapter(adapter);
        list.setItemAnimator(null);
        list.setVerticalScrollBarEnabled(false);
        list.setOverScrollMode(View.OVER_SCROLL_NEVER);
        list.setClipToPadding(false);
        list.setPadding(0, dp(4), 0, dp(28) + bottomInsetPx);
        content.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        emptyView = new TextView(context);
        emptyView.setText("暂无聊天记录");
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        emptyView.setTextColor(COLOR_MUTED);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(0, dp(28), 0, dp(28));
        emptyView.setVisibility(View.GONE);
        content.addView(emptyView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        applyMetrics();
        applyChatList();
    }

    void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    void setBackdrop(@Nullable Bitmap bitmap) {
        backdrop = bitmap;
        sheetBlur.setWindow(bitmap, sheetTopOnScreen(), screenHeight);
    }

    boolean isMicInteractive() {
        return !dragging && progress < 0.55f;
    }

    boolean canStartMicDrag() {
        return !open && !dragging && progress < 0.05f;
    }

    /** Takes over a vertical swipe that started on the mic button. */
    void startDragFrom(float rawX, float rawY) {
        cancelAnimator();
        dragging = true;
        moved = true;
        downRawX = rawX;
        downRawY = rawY;
        lastRawY = rawY;
        startProgress = progress;
        recycleVelocityTracker();
        velocityTracker = VelocityTracker.obtain();
    }

    void drag(MotionEvent event) {
        updateDrag(event);
    }

    void endDragFromMic(MotionEvent event) {
        endDrag(event);
    }

    boolean isOpenOrDragging() {
        return open || dragging || progress > 0.01f;
    }

    void applySystemInsets(int bottomInset) {
        int newBottom = Math.max(dp(12), bottomInset);
        if (newBottom == bottomInsetPx) return;
        bottomInsetPx = newBottom;
        peekHeightPx = dp(PEEK_HEIGHT_DP) + bottomInsetPx;
        applyMetrics();
    }

    void setChats(@Nullable List<ChatItem> items) {
        chats.clear();
        if (items != null) {
            for (ChatItem item : items) {
                if (item != null) chats.add(item);
            }
        }
        applyChatList();
    }

    private void applyChatList() {
        countBadge.setText(String.valueOf(chats.size()));
        if (recentStamp != null) {
            if (chats.isEmpty()) {
                recentStamp.setText("最近 --:--");
            } else {
                long latest = 0L;
                for (ChatItem item : chats) latest = Math.max(latest, item.updatedAt);
                recentStamp.setText("最近 " + new java.text.SimpleDateFormat(
                        "HH:mm", Locale.ENGLISH).format(new java.util.Date(latest)));
            }
        }
        adapter.notifyDataSetChanged();
        boolean empty = chats.isEmpty();
        list.setVisibility(empty ? View.GONE : View.VISIBLE);
        emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
    }

    private static boolean sameDay(long a, long b) {
        Calendar ca = Calendar.getInstance();
        ca.setTimeInMillis(a);
        Calendar cb = Calendar.getInstance();
        cb.setTimeInMillis(b);
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR)
                && ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR);
    }

    void close() {
        if (!isOpenOrDragging() && animator == null) return;
        settle(false);
    }

    void closeImmediately() {
        boolean changed = open || progress > 0.01f;
        cancelAnimator();
        dragging = false;
        moved = false;
        capturingTouch = false;
        downDragCandidate = false;
        recycleVelocityTracker();
        progress = 0f;
        open = false;
        applyVisuals();
        if (changed && listener != null) listener.onClosed();
        if (listener != null) listener.onSettled();
    }

    private void settle(boolean toOpen) {
        boolean changed = open != toOpen;
        open = toOpen;
        dragging = false;
        animateTo(toOpen ? 1f : 0f);
        if (changed && listener != null) {
            if (toOpen) listener.onOpened();
            else listener.onClosed();
        }
    }

    private void animateTo(float target) {
        cancelAnimator();
        final float from = progress;
        if (Math.abs(target - from) < 0.001f) {
            progress = target;
            applyVisuals();
            if (listener != null) listener.onSettled();
            return;
        }
        ValueAnimator animation = ValueAnimator.ofFloat(from, target);
        animation.setDuration((long) (190 + 130 * Math.abs(target - from)));
        animation.setInterpolator(new DecelerateInterpolator(1.6f));
        animation.addUpdateListener(a -> {
            progress = (float) a.getAnimatedValue();
            applyVisuals();
        });
        animation.addListener(new AnimatorListenerAdapter() {
            private boolean canceled;

            @Override
            public void onAnimationCancel(Animator animation) {
                canceled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (animator == animation) animator = null;
                if (canceled) return;
                progress = target;
                applyVisuals();
                if (listener != null) listener.onSettled();
            }
        });
        animator = animation;
        animation.start();
    }

    private void cancelAnimator() {
        if (animator != null) {
            ValueAnimator running = animator;
            animator = null;
            running.cancel();
        }
    }

    private void recycleVelocityTracker() {
        if (velocityTracker != null) {
            velocityTracker.recycle();
            velocityTracker = null;
        }
    }

    private float sheetTopOnScreen() {
        return screenHeight - sheetHeightPx + (1f - progress) * travelPx;
    }

    private void applyMetrics() {
        // Always trust the actual laid-out size once attached; cached display
        // metrics can be stale after an orientation / window-size change.
        if (getWidth() > 0) screenWidth = getWidth();
        if (getHeight() > 0) screenHeight = getHeight();
        sheetHeightPx = Math.max(peekHeightPx + dp(160), Math.round(screenHeight * 0.82f));
        travelPx = Math.max(dp(80), sheetHeightPx - peekHeightPx);
        ViewGroup.LayoutParams sheetLp = sheet.getLayoutParams();
        if (sheetLp.height != sheetHeightPx) {
            sheetLp.height = sheetHeightPx;
            sheet.setLayoutParams(sheetLp);
        }
        ViewGroup.LayoutParams shadowLp = sheetShadow.getLayoutParams();
        int shadowHeight = sheetHeightPx + shadowExtentPx;
        if (shadowLp.height != shadowHeight) {
            shadowLp.height = shadowHeight;
            sheetShadow.setLayoutParams(shadowLp);
        }
        int listBottom = dp(28) + bottomInsetPx;
        if (list.getPaddingBottom() != listBottom) {
            list.setPadding(0, dp(4), 0, listBottom);
        }
        applyVisuals();
    }

    private void applyVisuals() {
        float p = Math.max(0f, Math.min(1f, progress));
        float eased = p * p * (3f - 2f * p);
        scrim.setAlpha(eased);
        boolean scrimActive = p > 0.005f;
        if (scrim.isClickable() != scrimActive) scrim.setClickable(scrimActive);

        float translation = (1f - p) * travelPx;
        sheet.setTranslationY(translation);
        sheetShadow.setTranslationY(translation);
        float sheetTop = sheetTopOnScreen();
        sheetBlur.setWindow(backdrop, sheetTop, screenHeight);

        // The drawer header (title, count and the four shortcut icons) stays
        // visible on the closed peek like the prototype; only the chat list
        // fades in as the sheet rises.
        float contentAlpha = Math.max(0f, Math.min(1f, (p - 0.16f) / 0.52f));
        content.setAlpha(1f);
        list.setAlpha(contentAlpha);
        emptyView.setAlpha(contentAlpha);
        int contentAccessibility = p > 0.5f
                ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS;
        if (content.getImportantForAccessibility() != contentAccessibility) {
            content.setImportantForAccessibility(contentAccessibility);
        }

    }

    // ------------------------------------------------------------------
    // Drag handling (peek / handle / header; the list scrolls when open)
    // ------------------------------------------------------------------

    private boolean canStartDrawerDrag(MotionEvent ev) {
        // The header strip (handle / title / actions) always starts a drawer
        // drag; over the chat list wait until it has scrolled back to the top.
        float yInSheet = ev.getY();
        if (yInSheet >= 0f && yInSheet <= dp(112)) return true;
        return list.getVisibility() != View.VISIBLE || !list.canScrollVertically(-1);
    }

    private void beginDrag(MotionEvent event) {
        cancelAnimator();
        dragging = true;
        moved = false;
        downRawX = event.getRawX();
        downRawY = event.getRawY();
        lastRawY = downRawY;
        startProgress = progress;
        recycleVelocityTracker();
        velocityTracker = VelocityTracker.obtain();
        velocityTracker.addMovement(event);
    }

    private void updateDrag(MotionEvent event) {
        if (!dragging) return;
        float rawY = event.getRawY();
        float dy = rawY - downRawY;
        if (Math.abs(dy) > touchSlop || Math.abs(event.getRawX() - downRawX) > touchSlop) {
            moved = true;
        }
        float next = Math.max(0f, Math.min(1f, startProgress - dy / Math.max(1f, travelPx)));
        if (next != progress) {
            progress = next;
            applyVisuals();
        }
        lastRawY = rawY;
        if (velocityTracker != null) velocityTracker.addMovement(event);
        if (dy <= -openAutoDistancePx) {
            // Lifting the sheet by a comfortable distance is enough: let it
            // spring open on its own instead of requiring a full-height swipe.
            downDragCandidate = false;
            settle(true);
        } else if (dy >= closeAutoDistancePx && progress < startProgress) {
            // Pulling down anywhere on the sheet by a comfortable distance
            // closes the drawer right away.
            downDragCandidate = false;
            settle(false);
        }
    }

    private void endDrag(@Nullable MotionEvent event) {
        capturingTouch = false;
        downDragCandidate = false;
        if (!dragging) {
            recycleVelocityTracker();
            return;
        }
        if (event != null && velocityTracker != null) velocityTracker.addMovement(event);
        float rawY = event != null ? event.getRawY() : lastRawY;
        float dy = rawY - downRawY;
        float velocityY = 0f;
        if (velocityTracker != null) {
            velocityTracker.computeCurrentVelocity(1000);
            velocityY = velocityTracker.getYVelocity();
        }
        boolean wasMoved = moved;
        float start = startProgress;
        float current = progress;
        boolean canceled = event != null && event.getActionMasked() == MotionEvent.ACTION_CANCEL;
        dragging = false;
        moved = false;
        recycleVelocityTracker();

        boolean shouldOpen;
        if (canceled) {
            shouldOpen = current > 0.5f;
        } else if (!wasMoved && start < 0.5f) {
            // A tap on the closed peek opens the drawer.
            shouldOpen = true;
        } else if (dy < -dp(24) && velocityY < -350f) {
            shouldOpen = true;
        } else if (dy > dp(24) && velocityY > 350f) {
            shouldOpen = false;
        } else {
            shouldOpen = current > 0.5f;
        }
        settle(shouldOpen);
    }

    /** Recomputes drawer geometry after a configuration / size change. */
    void refreshScreenMetrics() {
        if (getWidth() > 0) screenWidth = getWidth();
        if (getHeight() > 0) screenHeight = getHeight();
        applyMetrics();
    }

    @Override
    protected void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        post(this::refreshScreenMetrics);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0 && (w != screenWidth || h != screenHeight)) {
            screenWidth = w;
            screenHeight = h;
            applyMetrics();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelAnimator();
        recycleVelocityTracker();
        super.onDetachedFromWindow();
    }

    private final class SheetLayout extends FrameLayout {
        SheetLayout(Context context) {
            super(context);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downDragCandidate = false;
                capturingTouch = progress < 0.85f;
                if (capturingTouch) return true;
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                // While open, a downward drag from the header or anywhere on
                // the sheet (once the chat list is at its top) pulls it closed.
                downDragCandidate = true;
                return false;
            }
            if (downDragCandidate && action == MotionEvent.ACTION_MOVE) {
                float dy = ev.getRawY() - downRawY;
                float dx = ev.getRawX() - downRawX;
                if (dy > touchSlop && dy > Math.abs(dx) * 1.2f && canStartDrawerDrag(ev)) {
                    downDragCandidate = false;
                    capturingTouch = true;
                    // Anchor at the point of capture so the sheet follows the
                    // finger without jumping after the list scrolled to top.
                    startDragFrom(ev.getRawX(), ev.getRawY());
                    updateDrag(ev);
                    return true;
                }
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                downDragCandidate = false;
            }
            if (capturingTouch
                    && (action == MotionEvent.ACTION_MOVE
                    || action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL)) {
                return true;
            }
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (!dragging) beginDrag(event);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    updateDrag(event);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    endDrag(event);
                    return true;
                default:
                    return true;
            }
        }
    }

    // ------------------------------------------------------------------
    // Header actions and chat rows
    // ------------------------------------------------------------------

    private void addQuickAction(LinearLayout parent, int iconRes, String label,
                                int bgColor, int borderColor, int tint, Runnable action) {
        LinearLayout chip = new LinearLayout(getContext());
        chip.setOrientation(LinearLayout.VERTICAL);
        chip.setGravity(Gravity.CENTER);
        chip.setBackground(roundedStroke(bgColor, borderColor, 11f));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setContentDescription(label);
        chip.setTooltipText(label);
        PressMotion.attach(chip, 0.94f, 0.6f);
        chip.setOnClickListener(v -> action.run());

        ImageView icon = new ImageView(getContext());
        icon.setImageResource(iconRes);
        icon.setColorFilter(tint);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        chip.addView(icon, new LinearLayout.LayoutParams(dp(17), dp(17)));

        TextView text = new TextView(getContext());
        text.setText(label);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        text.setTypeface(Fonts.bold());
        text.setTextColor(tint);
        text.setIncludeFontPadding(false);
        text.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        textLp.topMargin = dp(2);
        chip.addView(text, textLp);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        if (parent.getChildCount() > 0) lp.leftMargin = dp(6);
        parent.addView(chip, lp);
    }

    private static final class RowTouchGuard implements View.OnTouchListener {
        private final int slop;
        private float downX;
        private float downY;
        boolean moved;

        RowTouchGuard(int slop) {
            this.slop = slop;
        }

        @Override
        public boolean onTouch(View view, MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downX = event.getX();
                downY = event.getY();
                moved = false;
            } else if (action == MotionEvent.ACTION_MOVE && !moved) {
                if (Math.abs(event.getX() - downX) > slop
                        || Math.abs(event.getY() - downY) > slop) {
                    moved = true;
                }
            }
            return false;
        }
    }

    private static final class ChatHolder extends RecyclerView.ViewHolder {
        final LinearLayout wrapper;
        final LinearLayout card;
        final RowTouchGuard touchGuard;
        final TextView dayNum;
        final TextView dayWeek;
        final TextView dayCount;
        final LinearLayout chipBox;
        final ImageView chipIcon;
        final TextView chipText;
        final TextView timeView;
        final TextView titleView;
        final TextView previewView;

        ChatHolder(LinearLayout wrapper, LinearLayout card, RowTouchGuard touchGuard,
                   TextView dayNum, TextView dayWeek, TextView dayCount,
                   LinearLayout chipBox, ImageView chipIcon, TextView chipText,
                   TextView timeView, TextView titleView, TextView previewView) {
            super(wrapper);
            this.wrapper = wrapper;
            this.card = card;
            this.touchGuard = touchGuard;
            this.dayNum = dayNum;
            this.dayWeek = dayWeek;
            this.dayCount = dayCount;
            this.chipBox = chipBox;
            this.chipIcon = chipIcon;
            this.chipText = chipText;
            this.timeView = timeView;
            this.titleView = titleView;
            this.previewView = previewView;
        }
    }

    private final class ChatAdapter extends RecyclerView.Adapter<ChatHolder> {

        @NonNull
        @Override
        public ChatHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context context = getContext();
            LinearLayout wrapper = new LinearLayout(context);
            wrapper.setOrientation(LinearLayout.HORIZONTAL);
            wrapper.setPadding(dp(6), dp(8), dp(8), 0);
            wrapper.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            RowTouchGuard touchGuard = new RowTouchGuard(touchSlop);
            wrapper.setOnTouchListener(touchGuard);

            LinearLayout rail = new LinearLayout(context);
            rail.setOrientation(LinearLayout.VERTICAL);
            rail.setPadding(0, dp(2), 0, 0);
            LinearLayout.LayoutParams railLp = new LinearLayout.LayoutParams(
                    dp(44), ViewGroup.LayoutParams.MATCH_PARENT);
            railLp.rightMargin = dp(10);
            wrapper.addView(rail, railLp);

            TextView dayNum = new TextView(context);
            dayNum.setTextSize(TypedValue.COMPLEX_UNIT_SP, 31f);
            dayNum.setTypeface(Fonts.bold());
            dayNum.setLetterSpacing(-0.04f);
            dayNum.setIncludeFontPadding(false);
            dayNum.setTextColor(COLOR_DATE_MUTED);
            rail.addView(dayNum, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView dayWeek = new TextView(context);
            dayWeek.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            dayWeek.setTypeface(Fonts.bold());
            dayWeek.setIncludeFontPadding(false);
            dayWeek.setTextColor(0xFF8F8273);
            LinearLayout.LayoutParams weekLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            weekLp.topMargin = dp(4);
            rail.addView(dayWeek, weekLp);

            TextView dayCount = new TextView(context);
            dayCount.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
            dayCount.setTypeface(Fonts.regular());
            dayCount.setIncludeFontPadding(false);
            dayCount.setTextColor(0xFFB3A696);
            LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            countLp.topMargin = dp(1);
            rail.addView(dayCount, countLp);

            LinearLayout card = new LinearLayout(context);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(13), dp(11), dp(13), dp(12));
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            wrapper.addView(card, cardLp);

            LinearLayout meta = new LinearLayout(context);
            meta.setOrientation(LinearLayout.HORIZONTAL);
            meta.setGravity(Gravity.CENTER_VERTICAL);

            LinearLayout chipBox = new LinearLayout(context);
            chipBox.setOrientation(LinearLayout.HORIZONTAL);
            chipBox.setGravity(Gravity.CENTER_VERTICAL);
            chipBox.setPadding(dp(6), 0, dp(7), 0);
            ImageView chipIcon = new ImageView(context);
            chipIcon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            chipBox.addView(chipIcon, new LinearLayout.LayoutParams(dp(11), dp(11)));
            TextView chipText = new TextView(context);
            chipText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            chipText.setTypeface(Fonts.bold());
            chipText.setLetterSpacing(0.01f);
            chipText.setIncludeFontPadding(false);
            chipText.setSingleLine(true);
            LinearLayout.LayoutParams chipTextLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chipTextLp.leftMargin = dp(4);
            chipBox.addView(chipText, chipTextLp);
            LinearLayout.LayoutParams chipBoxLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(21));
            meta.addView(chipBox, chipBoxLp);

            View spacer = new View(context);
            meta.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

            TextView timeView = new TextView(context);
            timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            timeView.setTypeface(Fonts.regular());
            timeView.setIncludeFontPadding(false);
            timeView.setTextColor(COLOR_MUTED);
            meta.addView(timeView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            card.addView(meta, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
            titleView.setTypeface(Fonts.bold());
            titleView.setLetterSpacing(-0.012f);
            titleView.setTextColor(COLOR_INK);
            titleView.setIncludeFontPadding(false);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            titleLp.topMargin = dp(7);
            card.addView(titleView, titleLp);

            TextView previewView = new TextView(context);
            previewView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            previewView.setTypeface(Fonts.regular());
            previewView.setTextColor(COLOR_INK_SOFT);
            previewView.setIncludeFontPadding(false);
            previewView.setLineSpacing(dp(1), 1.28f);
            previewView.setMaxLines(2);
            previewView.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            previewLp.topMargin = dp(4);
            card.addView(previewView, previewLp);

            return new ChatHolder(wrapper, card, touchGuard, dayNum, dayWeek, dayCount,
                    chipBox, chipIcon, chipText, timeView, titleView, previewView);
        }

        @Override
        public void onBindViewHolder(@NonNull ChatHolder holder, int position) {
            ChatItem item = chats.get(position);
            boolean firstGroup = position == 0
                    || !sameDay(item.updatedAt, chats.get(position - 1).updatedAt);
            if (firstGroup) {
                Calendar cal = Calendar.getInstance();
                cal.setTimeInMillis(item.updatedAt);
                holder.dayNum.setText(String.valueOf(cal.get(Calendar.DAY_OF_MONTH)));
                holder.dayNum.setTextColor(sameDay(item.updatedAt, System.currentTimeMillis())
                        ? COLOR_DATE_CORAL : COLOR_DATE_MUTED);
                holder.dayWeek.setText(new java.text.SimpleDateFormat(
                        "EEE", Locale.SIMPLIFIED_CHINESE).format(new java.util.Date(item.updatedAt)));
                int groupCount = 1;
                for (int i = position + 1; i < chats.size()
                        && sameDay(item.updatedAt, chats.get(i).updatedAt); i++) {
                    groupCount++;
                }
                holder.dayCount.setText(groupCount + " 段");
                holder.dayNum.setVisibility(View.VISIBLE);
                holder.dayWeek.setVisibility(View.VISIBLE);
                holder.dayCount.setVisibility(View.VISIBLE);
            } else {
                holder.dayNum.setVisibility(View.INVISIBLE);
                holder.dayWeek.setVisibility(View.INVISIBLE);
                holder.dayCount.setVisibility(View.INVISIBLE);
            }

            int cardBg;
            int cardLine;
            int chipBg;
            int chipText;
            switch (item.variant) {
                case "todo":
                    cardBg = COLOR_TODO_BG; cardLine = COLOR_TODO_LINE;
                    chipBg = COLOR_TODO_BADGE; chipText = COLOR_TODO; break;
                case "note":
                    cardBg = COLOR_NOTE_BG; cardLine = COLOR_NOTE_LINE;
                    chipBg = COLOR_NOTE_BADGE; chipText = COLOR_NOTE; break;
                case "report":
                    cardBg = COLOR_REPORT_BG; cardLine = COLOR_REPORT_LINE;
                    chipBg = COLOR_REPORT_BADGE; chipText = COLOR_REPORT; break;
                case "event":
                    cardBg = COLOR_EVENT_BG; cardLine = COLOR_EVENT_LINE;
                    chipBg = COLOR_EVENT_BADGE; chipText = COLOR_EVENT; break;
                default:
                    cardBg = COLOR_PAPER_BG; cardLine = COLOR_PAPER_LINE;
                    chipBg = COLOR_PAPER_BADGE; chipText = COLOR_PAPER_TEXT; break;
            }
            holder.card.setBackground(roundedStroke(cardBg, cardLine, CARD_RADIUS_DP));
            holder.chipBox.setBackground(rounded(chipBg, 6));
            holder.chipText.setTextColor(chipText);
            holder.chipText.setText(item.chip);
            holder.chipIcon.setColorFilter(chipText);
            holder.chipIcon.setImageResource(chipIconRes(item.chip));
            holder.timeView.setText(new java.text.SimpleDateFormat(
                    "HH:mm", Locale.ENGLISH).format(new java.util.Date(item.updatedAt)));
            holder.titleView.setText(item.title);
            if (item.preview.isEmpty()) {
                holder.previewView.setVisibility(View.GONE);
            } else {
                holder.previewView.setVisibility(View.VISIBLE);
                holder.previewView.setText(item.preview);
            }
            holder.wrapper.setContentDescription(item.title);
            holder.wrapper.setOnClickListener(v -> {
                if (holder.touchGuard.moved) return;
                int adapterPosition = holder.getBindingAdapterPosition();
                if (adapterPosition == RecyclerView.NO_POSITION
                        || adapterPosition >= chats.size()) {
                    return;
                }
                if (listener != null) listener.onChatClick(chats.get(adapterPosition).taskId);
            });
        }

        @Override
        public int getItemCount() {
            return chats.size();
        }
    }

    private static int chipIconRes(String chip) {
        if (chip == null) return R.drawable.ic_agent_chip_chat;
        if (chip.contains("语音")) return R.drawable.ic_agent_chip_voice;
        if (chip.contains("屏幕")) return R.drawable.ic_agent_chip_screen;
        if (chip.contains("待办")) return R.drawable.ic_agent_chip_check;
        return R.drawable.ic_agent_chip_chat;
    }

    /**
     * Soft light-gray shadow that follows the sheet's rounded top corners. The
     * shape matches the sheet outline and is blurred so the shadow wraps around
     * the corner curves instead of forming a straight full-width band.
     */
    private static final class SheetShadowView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shape = new Path();
        private final float[] radii = new float[8];
        private final float topPadPx;
        private final float cornerRadiusPx;

        SheetShadowView(Context context, float topPadPx, float cornerRadiusPx,
                        float blurRadiusPx, int color) {
            super(context);
            this.topPadPx = topPadPx;
            this.cornerRadiusPx = cornerRadiusPx;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setRenderEffect(RenderEffect.createBlurEffect(
                    blurRadiusPx, blurRadiusPx, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int width = getWidth();
            int height = getHeight();
            float sheetHeight = height - topPadPx;
            if (width <= 0 || sheetHeight <= 0f) return;
            float r = Math.min(cornerRadiusPx, Math.min(width, sheetHeight) / 2f);
            radii[0] = r;
            radii[1] = r;
            radii[2] = r;
            radii[3] = r;
            radii[4] = 0f;
            radii[5] = 0f;
            radii[6] = 0f;
            radii[7] = 0f;
            shape.reset();
            shape.addRoundRect(0f, topPadPx, width, height, radii, Path.Direction.CW);
            canvas.drawPath(shape, paint);
        }
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(color);
        bg.setCornerRadius(dp(radiusDp));
        return bg;
    }

    private GradientDrawable roundedStroke(int fill, int stroke, float radiusDp) {
        GradientDrawable bg = rounded(fill, radiusDp);
        bg.setStroke(Math.max(1, dp(1)), stroke);
        return bg;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
