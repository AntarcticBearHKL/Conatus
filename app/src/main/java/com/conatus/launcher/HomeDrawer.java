package com.conatus.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Configuration;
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
 * Flat, minimal chat-list drawer. Closed it is a thin bottom peek with
 * "聊天 + count" and four icon-only shortcut actions; swiping up (or tapping
 * the peek) lifts the opaque flat sheet over a dimmed home. The open list shows
 * only day numerals and conversation titles grouped by day.
 */
final class HomeDrawer extends FrameLayout {

    interface Listener {
        void onChatClick(String taskId);

        void onOpened();

        void onClosed();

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

        ChatItem(String taskId, String title, String preview, long updatedAt) {
            this.taskId = taskId == null ? "" : taskId;
            this.title = title == null ? "" : title;
            this.preview = preview == null ? "" : preview;
            this.updatedAt = updatedAt > 0L ? updatedAt : System.currentTimeMillis();
        }
    }

    private static final int COLOR_BG = 0xFFFBF9F5;
    private static final int COLOR_INK = 0xFF201E1A;
    private static final int COLOR_MUTED = 0xFF8D857A;
    private static final int COLOR_FAINT = 0xFFC5BCB0;
    private static final int COLOR_ACCENT = 0xFFB5533C;
    private static final int COLOR_LINE = 0xFFE5DFD6;
    private static final int COLOR_LINE_2 = 0xFFEEE9E1;
    private static final int COLOR_ICON = 0xFF5F584F;
    private static final int COLOR_SCRIM = 0x3D181410;
    private static final int PEEK_HEIGHT_DP = 80;

    private final View scrim;
    private final SheetLayout sheet;
    private final LinearLayout content;
    private final RecyclerView list;
    private final TextView emptyView;
    private final TextView countBadge;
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
        sheetHeightPx = Math.max(peekHeightPx + dp(160), Math.round(screenHeight * 0.85f));
        travelPx = Math.max(dp(80), sheetHeightPx - peekHeightPx);

        scrim = new View(context);
        scrim.setBackgroundColor(COLOR_SCRIM);
        scrim.setAlpha(0f);
        scrim.setClickable(false);
        scrim.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        scrim.setOnClickListener(v -> close());
        addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        sheet = new SheetLayout(context);
        GradientDrawable sheetBg = new GradientDrawable();
        sheetBg.setShape(GradientDrawable.RECTANGLE);
        sheetBg.setColor(COLOR_BG);
        sheet.setBackground(sheetBg);
        addView(sheet, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, sheetHeightPx, Gravity.BOTTOM));

        content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(8), dp(20), 0);
        sheet.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View handle = new View(context);
        handle.setBackground(rounded(0xFFCFC6BA, 2));
        LinearLayout.LayoutParams handleLp = new LinearLayout.LayoutParams(dp(28), dp(3));
        handleLp.gravity = Gravity.CENTER_HORIZONTAL;
        handleLp.bottomMargin = dp(4);
        content.addView(handle, handleLp);

        LinearLayout head = new LinearLayout(context);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        content.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(40)));

        TextView title = new TextView(context);
        title.setText("聊天");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        title.setTypeface(Fonts.bold());
        title.setLetterSpacing(0.005f);
        title.setTextColor(COLOR_INK);
        title.setIncludeFontPadding(false);
        head.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        countBadge = new TextView(context);
        countBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        countBadge.setTypeface(Fonts.regular());
        countBadge.setTextColor(COLOR_MUTED);
        countBadge.setIncludeFontPadding(false);
        countBadge.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        countLp.leftMargin = dp(7);
        head.addView(countBadge, countLp);

        View spacer = new View(context);
        head.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        addIconAction(actions, R.drawable.ic_report_proactive, "主动", () -> {
            if (listener != null) listener.onProactiveClick();
        });
        addIconAction(actions, R.drawable.ic_report_ragmem, "记忆", () -> {
            if (listener != null) listener.onRagMemClick();
        });
        addIconAction(actions, R.drawable.ic_report_settings, "设置", () -> {
            if (listener != null) listener.onSettingsClick();
        });
        addIconAction(actions, R.drawable.ic_report_archive, "归档", () -> {
            if (listener != null) listener.onArchiveClick();
        });
        head.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));

        View rule = new View(context);
        rule.setBackgroundColor(COLOR_LINE);
        content.addView(rule, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        list = new RecyclerView(context);
        list.setLayoutManager(new LinearLayoutManager(context));
        list.setAdapter(adapter);
        list.setItemAnimator(null);
        list.setVerticalScrollBarEnabled(false);
        list.setOverScrollMode(View.OVER_SCROLL_NEVER);
        list.setClipToPadding(false);
        list.setPadding(0, dp(2), 0, dp(24) + bottomInsetPx);
        content.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        emptyView = new TextView(context);
        emptyView.setText("暂无记录");
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        emptyView.setTextColor(COLOR_MUTED);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(0, dp(28), 0, dp(28));
        emptyView.setVisibility(View.GONE);
        content.addView(emptyView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        applyMetrics();
        applyChatList();
    }

    private void addIconAction(LinearLayout parent, int iconRes, String label, Runnable action) {
        ImageView button = new ImageView(getContext());
        button.setImageResource(iconRes);
        button.setColorFilter(COLOR_ICON);
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setPadding(dp(7), dp(7), dp(7), dp(7));
        button.setContentDescription(label);
        button.setTooltipText(label);
        button.setBackground(null);
        button.setClickable(true);
        button.setFocusable(true);
        PressMotion.attach(button, 0.88f, 0.55f);
        button.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(33), dp(33));
        if (parent.getChildCount() > 0) lp.leftMargin = dp(2);
        parent.addView(button, lp);
    }

    void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    boolean isMicInteractive() {
        return !dragging && progress < 0.55f;
    }

    boolean canStartMicDrag() {
        return !open && !dragging && progress < 0.05f;
    }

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

    private void applyMetrics() {
        if (getWidth() > 0) screenWidth = getWidth();
        if (getHeight() > 0) screenHeight = getHeight();
        sheetHeightPx = Math.max(peekHeightPx + dp(160), Math.round(screenHeight * 0.85f));
        travelPx = Math.max(dp(80), sheetHeightPx - peekHeightPx);
        ViewGroup.LayoutParams sheetLp = sheet.getLayoutParams();
        if (sheetLp.height != sheetHeightPx) {
            sheetLp.height = sheetHeightPx;
            sheet.setLayoutParams(sheetLp);
        }
        int listBottom = dp(24) + bottomInsetPx;
        if (list.getPaddingBottom() != listBottom) {
            list.setPadding(0, dp(2), 0, listBottom);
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

        float contentAlpha = Math.max(0f, Math.min(1f, (p - 0.12f) / 0.42f));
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
    // Drag handling
    // ------------------------------------------------------------------

    private boolean canStartDrawerDrag(MotionEvent ev) {
        float yInSheet = ev.getY();
        if (yInSheet >= 0f && yInSheet <= dp(90)) return true;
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
            downDragCandidate = false;
            settle(true);
        } else if (dy >= closeAutoDistancePx && progress < startProgress) {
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
                downDragCandidate = true;
                return false;
            }
            if (downDragCandidate && action == MotionEvent.ACTION_MOVE) {
                float dy = ev.getRawY() - downRawY;
                float dx = ev.getRawX() - downRawX;
                if (dy > touchSlop && dy > Math.abs(dx) * 1.2f && canStartDrawerDrag(ev)) {
                    downDragCandidate = false;
                    capturingTouch = true;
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
        final TextView dayNum;
        final TextView titleView;
        final View divider;
        final RowTouchGuard touchGuard;

        ChatHolder(LinearLayout wrapper, TextView dayNum, TextView titleView, View divider,
                   RowTouchGuard touchGuard) {
            super(wrapper);
            this.wrapper = wrapper;
            this.dayNum = dayNum;
            this.titleView = titleView;
            this.divider = divider;
            this.touchGuard = touchGuard;
        }
    }

    private final class ChatAdapter extends RecyclerView.Adapter<ChatHolder> {

        @NonNull
        @Override
        public ChatHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            Context context = getContext();
            LinearLayout wrapper = new LinearLayout(context);
            wrapper.setOrientation(LinearLayout.HORIZONTAL);
            wrapper.setBaselineAligned(false);
            wrapper.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            RowTouchGuard touchGuard = new RowTouchGuard(touchSlop);
            wrapper.setOnTouchListener(touchGuard);

            TextView dayNum = new TextView(context);
            dayNum.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f);
            dayNum.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
            dayNum.setIncludeFontPadding(false);
            dayNum.setLetterSpacing(-0.03f);
            dayNum.setTextColor(COLOR_FAINT);
            dayNum.setPadding(0, dp(10), 0, 0);
            wrapper.addView(dayNum, new LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.MATCH_PARENT));

            View gap = new View(context);
            wrapper.addView(gap, new LinearLayout.LayoutParams(dp(14), 1));

            LinearLayout column = new LinearLayout(context);
            column.setOrientation(LinearLayout.VERTICAL);
            wrapper.addView(column, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView titleView = new TextView(context);
            titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            titleView.setTypeface(Fonts.bold());
            titleView.setLetterSpacing(-0.008f);
            titleView.setTextColor(COLOR_INK);
            titleView.setIncludeFontPadding(false);
            titleView.setSingleLine(true);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            titleView.setPadding(0, dp(9), 0, dp(10));
            column.addView(titleView, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            View divider = new View(context);
            divider.setBackgroundColor(COLOR_LINE_2);
            column.addView(divider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

            return new ChatHolder(wrapper, dayNum, titleView, divider, touchGuard);
        }

        @Override
        public void onBindViewHolder(@NonNull ChatHolder holder, int position) {
            ChatItem item = chats.get(position);
            boolean firstGroup = position == 0
                    || !sameDay(item.updatedAt, chats.get(position - 1).updatedAt);
            boolean lastGroup = position == chats.size() - 1
                    || !sameDay(item.updatedAt, chats.get(position + 1).updatedAt);
            if (firstGroup) {
                holder.wrapper.setPadding(0, dp(11), 0, 0);
                holder.dayNum.setVisibility(View.VISIBLE);
                Calendar cal = Calendar.getInstance();
                cal.setTimeInMillis(item.updatedAt);
                holder.dayNum.setText(String.valueOf(cal.get(Calendar.DAY_OF_MONTH)));
                holder.dayNum.setTextColor(sameDay(item.updatedAt, System.currentTimeMillis())
                        ? COLOR_ACCENT : COLOR_FAINT);
            } else {
                holder.wrapper.setPadding(0, 0, 0, 0);
                holder.dayNum.setVisibility(View.INVISIBLE);
            }
            holder.divider.setVisibility(lastGroup ? View.INVISIBLE : View.VISIBLE);
            holder.titleView.setText(item.title);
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

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(color);
        bg.setCornerRadius(dp(radiusDp));
        return bg;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
