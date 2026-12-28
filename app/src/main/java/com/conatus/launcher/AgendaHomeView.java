package com.conatus.launcher;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal flat home: a solid paper background with a single typographic feed.
 * Today's header shows the large terracotta date with the weekday and weather
 * stacked on its right; empty future days collapse to faint compact numerals.
 * A flat opaque strip sits under the status bar so scrolled content disappears
 * cleanly, and the undo bar floats above the bottom chat peek.
 */
public final class AgendaHomeView extends FrameLayout {

    interface Listener {
        void onAgendaItemClick(AgendaFeed.Item item, AgendaFeed.Day day);

        void onHorizontalSwipe();

        /** A notification row was swiped away or acknowledged. */
        void onNotificationDismiss(AgendaFeed.Item item);

        /** An inline checklist item was toggled in the home TODO card. */
        void onTodoToggle(AgendaFeed.Item item, String todoId);

        /** One or more report cards were archived. */
        void onReportArchive(List<AgendaFeed.Item> items);
    }

    private static final int COLOR_PAPER = 0xFFF7F5F1;
    private static final int COLOR_INK = 0xFF201E1A;
    private static final int COLOR_INK_SOFT = 0xFF4D4841;
    private static final int COLOR_MUTED = 0xFF8D857A;
    private static final int COLOR_DATE_MUTED = 0xFFC5BCB0;
    private static final int COLOR_LABEL = 0xFF8D857A;
    private static final int COLOR_CORAL = 0xFFB5533C;
    private static final int COLOR_ACCENT = 0xFFB5533C;
    private static final int COLOR_LINE = 0xFFE5DFD6;

    private static final int COLOR_TODO = 0xFF7B8E78;
    private static final int COLOR_TODO_BG = 0xFFF7F5F1;
    private static final int COLOR_TODO_LINE = 0xFFE5DFD6;
    private static final int COLOR_TODO_BADGE_TEXT = 0xFF5F735D;
    private static final int COLOR_TODO_BADGE_BG = 0xFFEDF0EA;

    private static final int COLOR_NOTE = 0xFF8D857A;
    private static final int COLOR_NOTE_BG = 0xFFF7F5F1;
    private static final int COLOR_NOTE_LINE = 0xFFE5DFD6;
    private static final int COLOR_NOTE_BADGE_TEXT = 0xFF8D857A;
    private static final int COLOR_NOTE_BADGE_BG = 0xFFEDF0EA;

    private static final int COLOR_REPORT_BG = 0xFFF7F5F1;
    private static final int COLOR_REPORT_LINE = 0xFFE5DFD6;
    private static final int COLOR_REPORT_BADGE_TEXT = 0xFFB5533C;
    private static final int COLOR_REPORT_BADGE_BG = 0xFFF7F5F1;

    private static final int COLOR_EVENT_BG = 0xFFF7F5F1;
    private static final int COLOR_EVENT_LINE = 0xFFE5DFD6;
    private static final int COLOR_EVENT_BADGE_TEXT = 0xFF8D857A;
    private static final int COLOR_EVENT_BADGE_BG = 0xFFF7F5F1;

    private static final Typeface FONT_HEAD = Fonts.regular();
    private static final Typeface FONT_BOLD = Fonts.bold();
    private static final Typeface FONT_MEDIUM = Fonts.regular();
    private static final Typeface FONT_REGULAR = Fonts.regular();

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_TODO = 1;
    private static final int TYPE_NOTIFICATION = 2;
    private static final int TYPE_REPORT = 3;
    private static final int TYPE_EVENT = 4;
    private static final int TYPE_SURFACE = 5;
    private static final int MAX_TODO_PREVIEW = 4;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final RecyclerView recycler;
    private final LinearLayoutManager layoutManager;
    private final AgendaAdapter adapter = new AgendaAdapter();
    private final View topVeil;
    private final HeaderHolder stickyHolder;

    private final LinearLayout undoBar;
    private TextView undoText;
    private TextView undoBtn;
    private final Runnable undoHideRunnable = this::hideUndoBar;
    @Nullable
    private Runnable pendingUndo;

    private final List<Row> rows = new ArrayList<>();
    private int stickyHeaderPos = -1;
    @Nullable
    private View stickySourceView;

    private int topBandHeight;
    private int bottomInset;
    private int dockHeight;
    private boolean hasPositioned;
    private String positionedDay = "";
    private int todayHeaderRow = -1;
    private String lastTodayKey = "";
    private boolean userScrolledSinceAnchor;

    @Nullable
    private AgendaFeed lastFeed;

    private float downX;
    private float downY;
    private boolean swipeCandidate;
    private long suppressClickUntil;

    @Nullable
    private Listener listener;

    public AgendaHomeView(Context context) {
        this(context, null);
    }

    public AgendaHomeView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public AgendaHomeView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        setBackgroundColor(COLOR_PAPER);
        setClipChildren(true);
        setClipToPadding(true);

        topBandHeight = dp(38);
        bottomInset = dp(16);
        dockHeight = dp(80) + bottomInset;

        recycler = new RecyclerView(context);
        recycler.setLayoutManager(new LinearLayoutManager(context));
        layoutManager = (LinearLayoutManager) recycler.getLayoutManager();
        recycler.setAdapter(adapter);
        recycler.setItemAnimator(null);
        recycler.setHasFixedSize(false);
        recycler.setVerticalScrollBarEnabled(false);
        recycler.setOverScrollMode(View.OVER_SCROLL_NEVER);
        recycler.setClipToPadding(false);
        recycler.setBackgroundColor(COLOR_PAPER);
        addView(recycler, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        topVeil = new View(context);
        topVeil.setBackgroundColor(COLOR_PAPER);
        topVeil.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(topVeil, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, topBandHeight, Gravity.TOP));

        // Added after the solid veil so that while a day header is pinned at the
        // top, its opaque background also covers the status bar area.
        stickyHolder = buildHeader();
        stickyHolder.wrapper.setBackgroundColor(COLOR_PAPER);
        stickyHolder.wrapper.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));
        stickyHolder.wrapper.setVisibility(View.GONE);
        stickyHolder.wrapper.setImportantForAccessibility(
                IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        addView(stickyHolder.wrapper);

        undoBar = buildUndoBar();
        addView(undoBar, overlayLayoutParams(dp(16)));
        undoBar.setVisibility(View.GONE);

        recycler.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                updateStickyHeader();
            }

            @Override
            public void onScrollStateChanged(@NonNull RecyclerView rv, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    userScrolledSinceAnchor = true;
                }
                updateStickyHeader();
            }
        });
        recycler.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                updateStickyHeader());
        applyLayoutMetrics();
        attachNotificationSwipe();
    }

    /** Horizontal swipe on a notification row slides the whole row away. */
    private void attachNotificationSwipe() {
        ItemTouchHelper helper = new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT, 0) {
            @Override
            public int getMovementFlags(@NonNull RecyclerView recyclerView,
                                        @NonNull RecyclerView.ViewHolder viewHolder) {
                int position = viewHolder.getBindingAdapterPosition();
                if (position == RecyclerView.NO_POSITION || position >= rows.size()) return 0;
                Row row = rows.get(position);
                if (row.type == TYPE_NOTIFICATION && row.item != null) {
                    return makeMovementFlags(0, ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT);
                }
                return 0;
            }

            @Override
            public boolean onMove(@NonNull RecyclerView recyclerView,
                                  @NonNull RecyclerView.ViewHolder viewHolder,
                                  @NonNull RecyclerView.ViewHolder target) {
                return false;
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
                int position = viewHolder.getBindingAdapterPosition();
                if (position == RecyclerView.NO_POSITION || position >= rows.size()) return;
                Row row = rows.get(position);
                if (row.type != TYPE_NOTIFICATION || row.item == null) return;
                AgendaFeed.Item item = row.item;
                if (item.kind != AgendaFeed.KIND_NOTIFICATION) return;
                viewHolder.itemView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                suppressClickUntil = SystemClock.uptimeMillis() + 320L;
                if (listener != null) listener.onNotificationDismiss(item);
            }

            @Override
            public boolean isLongPressDragEnabled() {
                return false;
            }
        });
        helper.attachToRecyclerView(recycler);
    }

    private boolean isNotificationRowAt(float x, float y) {
        if (recycler == null) return false;
        View child = recycler.findChildViewUnder(x - recycler.getLeft(), y - recycler.getTop());
        if (child == null) return false;
        int position = recycler.getChildAdapterPosition(child);
        if (position == RecyclerView.NO_POSITION || position >= rows.size()) return false;
        Row row = rows.get(position);
        return row.type == TYPE_NOTIFICATION && row.item != null;
    }

    private boolean isTouchOnControl(float x, float y) {
        return viewContains(undoBar, x, y);
    }

    private static boolean viewContains(View view, float x, float y) {
        return view != null && view.getVisibility() == View.VISIBLE
                && x >= view.getLeft() && x <= view.getRight()
                && y >= view.getTop() && y <= view.getBottom();
    }

    void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    void applySystemInsets(int topInset, int bottomInset) {
        int newBottom = Math.max(dp(12), bottomInset);
        int newTop = Math.max(dp(38), topInset + dp(2));
        if (newTop == topBandHeight && newBottom == this.bottomInset) return;
        topBandHeight = newTop;
        this.bottomInset = newBottom;
        dockHeight = dp(80) + this.bottomInset;
        stickyHeaderPos = -1;
        applyLayoutMetrics();
        recycler.post(this::updateStickyHeader);
    }

    private void applyLayoutMetrics() {
        FrameLayout.LayoutParams topLp = (FrameLayout.LayoutParams) topVeil.getLayoutParams();
        if (topLp.height != topBandHeight) {
            topLp.height = topBandHeight;
            topVeil.setLayoutParams(topLp);
        }
        int padTop = topBandHeight + dp(8);
        int padBottom = dockHeight + dp(24);
        if (recycler.getPaddingTop() != padTop || recycler.getPaddingBottom() != padBottom) {
            recycler.setPadding(0, padTop, 0, padBottom);
            hasPositioned = false;
            recycler.post(this::updateStickyHeader);
        }
        updateOverlayMargins();
    }

    private FrameLayout.LayoutParams overlayLayoutParams(int sideMargin) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        lp.leftMargin = sideMargin;
        lp.rightMargin = sideMargin;
        lp.bottomMargin = dockHeight + dp(30);
        return lp;
    }

    private void updateOverlayMargins() {
        int bottom = dockHeight + dp(30);
        FrameLayout.LayoutParams undoLp = (FrameLayout.LayoutParams) undoBar.getLayoutParams();
        if (undoLp.bottomMargin != bottom) {
            undoLp.bottomMargin = bottom;
            undoBar.setLayoutParams(undoLp);
        }
    }

    void showUndoMessage(String message, Runnable onUndo) {
        if (undoBar == null) return;
        handler.removeCallbacks(undoHideRunnable);
        pendingUndo = onUndo;
        undoText.setText(message == null ? "" : message);
        undoBar.animate().cancel();
        undoBar.setVisibility(View.VISIBLE);
        undoBar.setAlpha(0f);
        undoBar.animate().alpha(1f).setDuration(160L).start();
        updateOverlayMargins();
        handler.postDelayed(undoHideRunnable, 5200L);
    }

    private void hideUndoBar() {
        handler.removeCallbacks(undoHideRunnable);
        if (undoBar == null || undoBar.getVisibility() != View.VISIBLE) {
            pendingUndo = null;
            return;
        }
        undoBar.animate().cancel();
        undoBar.animate().alpha(0f).setDuration(140L).withEndAction(() -> {
            undoBar.setVisibility(View.GONE);
            undoBar.setAlpha(1f);
            pendingUndo = null;
        }).start();
    }

    void setFeed(AgendaFeed feed) {
        lastFeed = feed;
        rebuildRows();
        clearStickySource();
        stickyHeaderPos = -1;
        stickyHolder.wrapper.setVisibility(View.GONE);
        adapter.notifyDataSetChanged();
        String todayKey = lastTodayKey;
        boolean dayChanged = !todayKey.equals(positionedDay);
        // While the user has not dragged the feed, keep today's header pinned
        // under the top strip on every refresh so newly arriving rows above
        // today can never push the anchor two days back.
        boolean shouldAnchor = todayHeaderRow >= 0
                && (!hasPositioned || dayChanged || !userScrolledSinceAnchor);
        positionedDay = todayKey;
        final int target = todayHeaderRow;
        if (shouldAnchor) {
            hasPositioned = true;
            userScrolledSinceAnchor = false;
            if (layoutManager != null && target < adapter.getItemCount()) {
                layoutManager.scrollToPositionWithOffset(target, anchorOffset());
            }
            recycler.post(() -> {
                if (layoutManager != null && target >= 0 && target < adapter.getItemCount()
                        && !userScrolledSinceAnchor) {
                    layoutManager.scrollToPositionWithOffset(target, anchorOffset());
                }
                updateStickyHeader();
                recycler.post(this::updateStickyHeader);
            });
        } else {
            recycler.post(() -> {
                updateStickyHeader();
                recycler.post(this::updateStickyHeader);
            });
        }
    }

    private static int rowTypeForItem(AgendaFeed.Item item) {
        if (item == null) return TYPE_SURFACE;
        switch (item.kind) {
            case AgendaFeed.KIND_TODO:
                return TYPE_TODO;
            case AgendaFeed.KIND_NOTIFICATION:
                return TYPE_NOTIFICATION;
            case AgendaFeed.KIND_REPORT:
            case AgendaFeed.KIND_REPLY:
                return TYPE_REPORT;
            case AgendaFeed.KIND_EVENT:
                return TYPE_EVENT;
            default:
                return TYPE_SURFACE;
        }
    }

    private static boolean isReportItem(@Nullable AgendaFeed.Item item) {
        return item != null && (item.kind == AgendaFeed.KIND_REPORT
                || item.kind == AgendaFeed.KIND_REPLY);
    }

    private void rebuildRows() {
        rows.clear();
        todayHeaderRow = -1;
        lastTodayKey = "";
        if (lastFeed == null) return;
        for (AgendaFeed.Day day : lastFeed.days) {
            if (day == null) continue;
            int headerRow = rows.size();
            Row header = new Row(TYPE_HEADER, day, null);
            header.headerRow = headerRow;
            rows.add(header);
            if (day.today) {
                todayHeaderRow = headerRow;
                lastTodayKey = day.date == null ? "" : day.date.toString();
            }
            for (AgendaFeed.Item item : day.items) {
                Row entry = new Row(rowTypeForItem(item), day, item);
                entry.headerRow = headerRow;
                rows.add(entry);
            }
        }
        int nextHeader = -1;
        for (int i = rows.size() - 1; i >= 0; i--) {
            Row row = rows.get(i);
            if (row.type == TYPE_HEADER) {
                row.nextHeaderRow = nextHeader;
                nextHeader = i;
            }
        }
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            row.sectionEnd = i == rows.size() - 1 || rows.get(i + 1).type == TYPE_HEADER;
        }
    }

    private void archiveReport(AgendaFeed.Item item) {
        if (item == null || !isReportItem(item) || listener == null) return;
        List<AgendaFeed.Item> items = new ArrayList<>();
        items.add(item);
        listener.onReportArchive(items);
    }

    /** Places the anchored day header directly under the status/veil band. */
    private int anchorOffset() {
        return topBandHeight - recycler.getPaddingTop();
    }

    /** Scrolls back to today's header after the screen has been idle. */
    void returnToToday() {
        if (recycler == null || layoutManager == null || recycler.getWidth() <= 0) return;
        if (todayHeaderRow < 0 || todayHeaderRow >= rows.size()
                || todayHeaderRow >= adapter.getItemCount()) {
            return;
        }
        userScrolledSinceAnchor = false;
        View headerView = layoutManager.findViewByPosition(todayHeaderRow);
        if (headerView != null) {
            int dy = headerView.getTop() - topBandHeight;
            if (Math.abs(dy) <= 2) return;
            recycler.stopScroll();
            recycler.smoothScrollBy(0, dy);
        } else {
            recycler.stopScroll();
            layoutManager.scrollToPositionWithOffset(todayHeaderRow, anchorOffset());
        }
    }

    private void clearStickySource() {
        if (stickySourceView != null) {
            stickySourceView.setAlpha(1f);
            stickySourceView = null;
        }
    }

    private void updateStickyHeader() {
        int width = recycler.getWidth();
        if (width <= 0 || rows.isEmpty()) {
            stickyHolder.wrapper.setVisibility(View.GONE);
            stickyHeaderPos = -1;
            clearStickySource();
            return;
        }
        int stickyTop = topBandHeight;
        int activeHeaderPos = -1;
        int childCount = recycler.getChildCount();
        for (int i = 0; i < childCount; i++) {
            View child = recycler.getChildAt(i);
            if (child.getTop() <= stickyTop && child.getBottom() > stickyTop) {
                int position = recycler.getChildAdapterPosition(child);
                if (position != RecyclerView.NO_POSITION && position < rows.size()) {
                    activeHeaderPos = rows.get(position).headerRow;
                }
                break;
            }
        }
        if (activeHeaderPos < 0 || activeHeaderPos >= rows.size()) {
            stickyHolder.wrapper.setVisibility(View.GONE);
            stickyHeaderPos = -1;
            clearStickySource();
            return;
        }
        if (stickyHeaderPos != activeHeaderPos) {
            stickyHeaderPos = activeHeaderPos;
            bindHeader(stickyHolder, rows.get(activeHeaderPos), true);
            stickyHolder.wrapper.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        }
        int totalHeight = stickyHolder.wrapper.getMeasuredHeight();
        int headerHeight = totalHeight - topBandHeight;
        if (headerHeight <= 0) {
            stickyHolder.wrapper.setVisibility(View.GONE);
            clearStickySource();
            return;
        }
        int y = stickyTop;
        int nextHeaderPos = rows.get(activeHeaderPos).nextHeaderRow;
        if (nextHeaderPos >= 0) {
            View nextView = layoutManager.findViewByPosition(nextHeaderPos);
            if (nextView != null) {
                int nextTop = nextView.getTop();
                if (nextTop < stickyTop + headerHeight) {
                    y = nextTop - headerHeight;
                }
            }
        }
        if (stickyHolder.wrapper.getVisibility() != View.VISIBLE) {
            stickyHolder.wrapper.setVisibility(View.VISIBLE);
        }
        // The sticky wrapper has topBandHeight of solid background above its
        // content, so translate it to put the content top at y while covering
        // the status bar + veil with the same colour.
        stickyHolder.wrapper.setTranslationY(y - topBandHeight);
        // Hide the original header row while its pinned copy is on screen so
        // the translucent top veil never shows a duplicated header above it.
        View source = layoutManager.findViewByPosition(activeHeaderPos);
        if (stickySourceView != null && stickySourceView != source) {
            stickySourceView.setAlpha(1f);
            stickySourceView = null;
        }
        if (source != null) {
            source.setAlpha(0f);
            stickySourceView = source;
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getX();
                downY = ev.getY();
                // A swipe that starts on a notification row belongs to that row
                // (swipe-away), and swipes on overlay controls must never open
                // the app index.
                swipeCandidate = !isNotificationRowAt(downX, downY)
                        && !isTouchOnControl(downX, downY);
                break;
            case MotionEvent.ACTION_MOVE:
                if (swipeCandidate) {
                    float dx = ev.getX() - downX;
                    float dy = ev.getY() - downY;
                    if (Math.abs(dx) > dp(56) && Math.abs(dx) > Math.abs(dy) * 1.3f) {
                        swipeCandidate = false;
                        suppressClickUntil = SystemClock.uptimeMillis() + 320L;
                        if (listener != null) listener.onHorizontalSwipe();
                        return true;
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                swipeCandidate = false;
                break;
            default:
                break;
        }
        return super.dispatchTouchEvent(ev);
    }

    private boolean clickSuppressed() {
        return SystemClock.uptimeMillis() < suppressClickUntil;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------------------
    // Backgrounds / text helpers
    // ------------------------------------------------------------------

    private GradientDrawable rounded(int fill, float radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(fill);
        bg.setCornerRadius(dp(radiusDp));
        return bg;
    }

    private GradientDrawable roundedStroke(int fill, float radiusDp,
                                           int strokeColor, float strokeDp) {
        GradientDrawable bg = rounded(fill, radiusDp);
        bg.setStroke(Math.max(1, dp(strokeDp)), strokeColor);
        return bg;
    }

    private GradientDrawable circle(int fill, int strokeColor, float strokeDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(fill);
        if (strokeColor != 0) bg.setStroke(Math.max(1, dp(strokeDp)), strokeColor);
        return bg;
    }

    private GradientDrawable circle(int fill) {
        return circle(fill, 0, 0f);
    }

    private View dashedDivider(int color) {
        View divider = new View(getContext());
        GradientDrawable line = new GradientDrawable();
        line.setShape(GradientDrawable.LINE);
        line.setStroke(Math.max(1, dp(1)), color, dp(3), dp(3));
        divider.setBackground(line);
        return divider;
    }

    private TextView textView(String text, float sizeSp, Typeface typeface, int color) {
        TextView view = new TextView(getContext());
        view.setText(text == null ? "" : text);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTypeface(typeface);
        view.setIncludeFontPadding(false);
        view.setTextColor(color);
        return view;
    }

    private TextView typeBadge(String text, int textColor, int bgColor) {
        TextView view = textView(text, 9f, FONT_BOLD, textColor);
        view.setLetterSpacing(0.06f);
        view.setGravity(Gravity.CENTER);
        view.setBackground(rounded(bgColor, 999f));
        view.setPadding(dp(7), dp(4), dp(7), dp(4));
        return view;
    }

    private LinearLayout buildUndoBar() {
        LinearLayout bar = new LinearLayout(getContext());
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(rounded(0xFF2B261C, 14f));
        bar.setPadding(dp(12), dp(10), dp(12), dp(10));
        bar.setElevation(dp(14));
        bar.setClickable(true);

        undoText = textView("", 11.5f, FONT_MEDIUM, 0xFFFFFDF8);
        undoText.setSingleLine(true);
        undoText.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(undoText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        undoBtn = textView("撤销", 11.5f, FONT_BOLD, 0xFFFFB4A5);
        undoBtn.setPadding(dp(4), dp(2), dp(4), dp(2));
        undoBtn.setClickable(true);
        undoBtn.setFocusable(true);
        PressMotion.attach(undoBtn, 0.96f, 0.8f);
        undoBtn.setOnClickListener(v -> {
            Runnable action = pendingUndo;
            pendingUndo = null;
            hideUndoBar();
            if (action != null) action.run();
        });
        LinearLayout.LayoutParams undoBtnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        undoBtnLp.leftMargin = dp(8);
        bar.addView(undoBtn, undoBtnLp);
        return bar;
    }

    // ------------------------------------------------------------------
    // Row model + adapter
    // ------------------------------------------------------------------

    private static final class Row {
        final int type;
        final AgendaFeed.Day day;
        final AgendaFeed.Item item;
        int headerRow;
        int nextHeaderRow = -1;
        boolean sectionEnd;

        Row(int type, AgendaFeed.Day day, AgendaFeed.Item item) {
            this.type = type;
            this.day = day;
            this.item = item;
        }
    }

    private final class AgendaAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).type;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            switch (viewType) {
                case TYPE_HEADER: {
                    HeaderHolder holder = buildHeader();
                    holder.wrapper.setLayoutParams(new RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    return holder;
                }
                case TYPE_TODO:
                    return buildTodo();
                case TYPE_NOTIFICATION:
                    return buildNotification();
                case TYPE_REPORT:
                    return buildReport();
                case TYPE_EVENT:
                    return buildEvent();
                default:
                    return buildSurface();
            }
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            holder.itemView.setAlpha(1f);
            Row row = rows.get(position);
            if (holder instanceof HeaderHolder) {
                bindHeader((HeaderHolder) holder, row, false);
            } else if (holder instanceof TodoHolder) {
                bindTodo((TodoHolder) holder, row);
            } else if (holder instanceof NotificationHolder) {
                bindNotification((NotificationHolder) holder, row);
            } else if (holder instanceof ReportHolder) {
                bindReport((ReportHolder) holder, row);
            } else if (holder instanceof EventHolder) {
                bindEvent((EventHolder) holder, row);
            } else if (holder instanceof SurfaceHolder) {
                bindSurface((SurfaceHolder) holder, row);
            }
        }
    }

    private static final class HeaderHolder extends RecyclerView.ViewHolder {
        final LinearLayout wrapper;
        final LinearLayout fullHead;
        final TextView dateView;
        final TextView weekdayView;
        final TextView weatherView;
        final LinearLayout compactRow;
        final TextView compactDate;
        final TextView compactWeekday;
        final TextView compactWeather;

        HeaderHolder(LinearLayout wrapper, LinearLayout fullHead, TextView dateView,
                     TextView weekdayView, TextView weatherView, LinearLayout compactRow,
                     TextView compactDate, TextView compactWeekday, TextView compactWeather) {
            super(wrapper);
            this.wrapper = wrapper;
            this.fullHead = fullHead;
            this.dateView = dateView;
            this.weekdayView = weekdayView;
            this.weatherView = weatherView;
            this.compactRow = compactRow;
            this.compactDate = compactDate;
            this.compactWeekday = compactWeekday;
            this.compactWeather = compactWeather;
        }
    }

    private static final class TodoHolder extends RecyclerView.ViewHolder {
        final LinearLayout wrapper;
        final LinearLayout card;
        final LinearLayout todoList;

        TodoHolder(LinearLayout wrapper, LinearLayout card, LinearLayout todoList) {
            super(wrapper);
            this.wrapper = wrapper;
            this.card = card;
            this.todoList = todoList;
        }
    }

    private static final class NotificationHolder extends RecyclerView.ViewHolder {
        final LinearLayout wrapper;
        final LinearLayout card;
        final TextView title;
        final TextView body;
        final ImageView ack;

        NotificationHolder(LinearLayout wrapper, LinearLayout card, TextView title,
                           TextView body, ImageView ack) {
            super(wrapper);
            this.wrapper = wrapper;
            this.card = card;
            this.title = title;
            this.body = body;
            this.ack = ack;
        }
    }

    private static final class ReportHolder extends RecyclerView.ViewHolder {
        final LinearLayout wrapper;
        final TextView timeView;
        final LinearLayout card;
        final TextView badge;
        final TextView title;
        final TextView body;
        final TextView readBtn;
        final TextView archiveBtn;

        ReportHolder(LinearLayout wrapper, TextView timeView, LinearLayout card, TextView badge,
                     TextView title, TextView body, TextView readBtn, TextView archiveBtn) {
            super(wrapper);
            this.wrapper = wrapper;
            this.timeView = timeView;
            this.card = card;
            this.badge = badge;
            this.title = title;
            this.body = body;
            this.readBtn = readBtn;
            this.archiveBtn = archiveBtn;
        }
    }

    private static final class EventHolder extends RecyclerView.ViewHolder {
        final LinearLayout wrapper;
        final TextView timeView;
        final LinearLayout card;
        final TextView title;
        final TextView body;

        EventHolder(LinearLayout wrapper, TextView timeView, LinearLayout card,
                    TextView title, TextView body) {
            super(wrapper);
            this.wrapper = wrapper;
            this.timeView = timeView;
            this.card = card;
            this.title = title;
            this.body = body;
        }
    }

    private static final class SurfaceHolder extends RecyclerView.ViewHolder {
        final LinearLayout wrapper;
        final TextView timeView;
        final LinearLayout card;
        final TextView badge;
        final TextView title;
        final TextView body;
        final TextView readBtn;

        SurfaceHolder(LinearLayout wrapper, TextView timeView, LinearLayout card, TextView badge,
                      TextView title, TextView body, TextView readBtn) {
            super(wrapper);
            this.wrapper = wrapper;
            this.timeView = timeView;
            this.card = card;
            this.badge = badge;
            this.title = title;
            this.body = body;
            this.readBtn = readBtn;
        }
    }

    // ------------------------------------------------------------------
    // Header
    // ------------------------------------------------------------------

    private HeaderHolder buildHeader() {
        LinearLayout wrapper = new LinearLayout(getContext());
        wrapper.setOrientation(LinearLayout.VERTICAL);

        LinearLayout head = new LinearLayout(getContext());
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBaselineAligned(false);
        head.setPadding(dp(22), dp(4), dp(22), dp(2));

        TextView dateView = new TextView(getContext());
        dateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 62f);
        dateView.setTypeface(FONT_HEAD);
        dateView.setIncludeFontPadding(false);
        dateView.setLetterSpacing(-0.05f);
        dateView.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(dateView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View spacer = new View(getContext());
        head.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        LinearLayout meta = new LinearLayout(getContext());
        meta.setOrientation(LinearLayout.VERTICAL);
        meta.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        meta.setPadding(0, 0, dp(2), 0);

        TextView weekdayView = new TextView(getContext());
        weekdayView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        weekdayView.setTypeface(FONT_BOLD);
        weekdayView.setIncludeFontPadding(false);
        weekdayView.setLetterSpacing(0.01f);
        meta.addView(weekdayView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView weatherView = new TextView(getContext());
        weatherView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        weatherView.setTypeface(FONT_REGULAR);
        weatherView.setIncludeFontPadding(false);
        LinearLayout.LayoutParams weatherLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        weatherLp.topMargin = dp(4);
        meta.addView(weatherView, weatherLp);

        head.addView(meta, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wrapper.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(78)));

        // Empty future days stay compact but still show weekday + weather.
        LinearLayout compactRow = new LinearLayout(getContext());
        compactRow.setOrientation(LinearLayout.HORIZONTAL);
        compactRow.setGravity(Gravity.CENTER_VERTICAL);
        compactRow.setBaselineAligned(false);
        compactRow.setPadding(dp(22), dp(4), dp(22), dp(4));

        TextView compactDate = new TextView(getContext());
        compactDate.setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f);
        compactDate.setTypeface(FONT_HEAD);
        compactDate.setIncludeFontPadding(false);
        compactDate.setLetterSpacing(-0.045f);
        compactDate.setTextColor(0xFFC9C0B4);
        compactDate.setGravity(Gravity.CENTER_VERTICAL);
        compactRow.addView(compactDate, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View compactSpacer = new View(getContext());
        compactRow.addView(compactSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        LinearLayout compactMeta = new LinearLayout(getContext());
        compactMeta.setOrientation(LinearLayout.VERTICAL);
        compactMeta.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        compactMeta.setPadding(0, 0, dp(2), 0);

        TextView compactWeekday = new TextView(getContext());
        compactWeekday.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        compactWeekday.setTypeface(FONT_BOLD);
        compactWeekday.setIncludeFontPadding(false);
        compactWeekday.setLetterSpacing(0.01f);
        compactWeekday.setTextColor(0xFF9F968A);
        compactMeta.addView(compactWeekday, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView compactWeather = new TextView(getContext());
        compactWeather.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        compactWeather.setTypeface(FONT_REGULAR);
        compactWeather.setIncludeFontPadding(false);
        compactWeather.setTextColor(0xFFB0A79B);
        LinearLayout.LayoutParams compactWeatherLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        compactWeatherLp.topMargin = dp(3);
        compactMeta.addView(compactWeather, compactWeatherLp);

        compactRow.addView(compactMeta, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        wrapper.addView(compactRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return new HeaderHolder(wrapper, head, dateView, weekdayView, weatherView,
                compactRow, compactDate, compactWeekday, compactWeather);
    }

    private static boolean isCompactFutureDay(@Nullable AgendaFeed.Day day) {
        return day != null && !day.today && day.date != null
                && day.date.isAfter(LocalDate.now()) && day.items.isEmpty();
    }

    private void bindHeader(HeaderHolder holder, Row row, boolean sticky) {
        AgendaFeed.Day day = row.day;
        if (day == null) return;
        int stickyTop = sticky ? topBandHeight : 0;
        if (isCompactFutureDay(day)) {
            holder.fullHead.setVisibility(View.GONE);
            holder.compactRow.setVisibility(View.VISIBLE);
            holder.compactDate.setText(String.valueOf(day.dayOfMonth));
            bindDayMeta(holder.compactWeekday, holder.compactWeather, day);
            holder.wrapper.setPadding(0, stickyTop, 0, !sticky && row.sectionEnd ? dp(2) : 0);
            return;
        }
        holder.compactRow.setVisibility(View.GONE);
        holder.fullHead.setVisibility(View.VISIBLE);
        int bottomPadding = dp(4) + (!sticky && row.sectionEnd ? dp(10) : 0);
        holder.wrapper.setPadding(0, stickyTop + dp(5), 0, bottomPadding);
        holder.dateView.setText(String.valueOf(day.dayOfMonth));
        bindDayMeta(holder.weekdayView, holder.weatherView, day);
        if (day.today) {
            holder.dateView.setTextColor(COLOR_CORAL);
            holder.weekdayView.setTextColor(COLOR_INK);
            holder.weatherView.setTextColor(COLOR_MUTED);
        } else {
            holder.dateView.setTextColor(COLOR_DATE_MUTED);
            holder.weekdayView.setTextColor(0xFFB7AEA2);
            holder.weatherView.setTextColor(0xFFB7AEA2);
        }
    }

    private static void bindDayMeta(TextView weekdayView, TextView weatherView,
                                    AgendaFeed.Day day) {
        String weekday = day.weekday == null ? "" : day.weekday.trim();
        weekdayView.setText(weekday);
        weekdayView.setVisibility(weekday.isEmpty() ? View.GONE : View.VISIBLE);
        String weather = day.weather == null ? "" : day.weather.trim();
        weatherView.setText(weather);
        weatherView.setVisibility(weather.isEmpty() ? View.GONE : View.VISIBLE);
    }

    // ------------------------------------------------------------------
    // Shared entry row helpers
    // ------------------------------------------------------------------

    private LinearLayout buildEntryWrapper() {
        LinearLayout wrapper = new LinearLayout(getContext());
        wrapper.setOrientation(LinearLayout.HORIZONTAL);
        wrapper.setBaselineAligned(false);
        wrapper.setLayoutParams(new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrapper;
    }

    private TextView buildTimeView() {
        TextView time = new TextView(getContext());
        time.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        time.setTypeface(FONT_BOLD);
        time.setLetterSpacing(0.04f);
        time.setIncludeFontPadding(false);
        time.setTextColor(COLOR_LABEL);
        time.setPadding(0, dp(14), 0, 0);
        return time;
    }

    private int entryBottomPadding(Row row) {
        return row.sectionEnd ? dp(22) : dp(11);
    }

    // ------------------------------------------------------------------
    // TODO card
    // ------------------------------------------------------------------

    private TodoHolder buildTodo() {
        LinearLayout wrapper = buildEntryWrapper();
        wrapper.setOrientation(LinearLayout.VERTICAL);
        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClickable(true);
        card.setFocusable(true);
        wrapper.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout todoList = new LinearLayout(getContext());
        todoList.setOrientation(LinearLayout.VERTICAL);
        card.addView(todoList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return new TodoHolder(wrapper, card, todoList);
    }

    private void bindTodo(TodoHolder holder, Row row) {
        final AgendaFeed.Item item = row.item;
        if (item == null) return;
        holder.wrapper.setPadding(dp(22), dp(4), dp(22), row.sectionEnd ? dp(8) : dp(2));
        List<MiniAppStore.Todo> todos = item.groupedTodos == null
                ? new ArrayList<>() : item.groupedTodos;
        int total = todos.size();
        holder.todoList.removeAllViews();
        int shown = Math.min(total, MAX_TODO_PREVIEW);
        for (int i = 0; i < shown; i++) {
            MiniAppStore.Todo todo = todos.get(i);
            if (todo == null || todo.text == null || todo.text.trim().isEmpty()) continue;
            holder.todoList.addView(buildTodoRow(item, todo),
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        holder.card.setOnClickListener(v -> {
            if (clickSuppressed()) return;
            if (listener != null) listener.onAgendaItemClick(item, row.day);
        });
    }

    private View buildTodoRow(final AgendaFeed.Item item, final MiniAppStore.Todo todo) {
        final boolean isDone = todo.done;
        final String todoId = todo.id;
        LinearLayout line = new LinearLayout(getContext());
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.TOP);
        line.setBaselineAligned(false);
        line.setPadding(0, dp(7), 0, dp(7));
        line.setClickable(true);
        line.setFocusable(true);
        PressMotion.attach(line, 0.992f, 0.75f);

        TextView check = new TextView(getContext());
        check.setGravity(Gravity.CENTER);
        check.setIncludeFontPadding(false);
        check.setText(isDone ? "✓" : "");
        check.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f);
        check.setTypeface(FONT_BOLD);
        check.setTextColor(COLOR_PAPER);
        check.setBackground(isDone
                ? circle(COLOR_TODO, COLOR_TODO, 1.35f)
                : circle(0x00FFFFFF, COLOR_TODO, 1.35f));
        LinearLayout.LayoutParams checkLp = new LinearLayout.LayoutParams(dp(15), dp(15));
        checkLp.topMargin = dp(3);
        line.addView(check, checkLp);

        TextView text = textView(todo.text.trim(), 14.2f, FONT_REGULAR,
                isDone ? COLOR_MUTED : COLOR_INK);
        text.setLineSpacing(0f, 1.38f);
        if (isDone) {
            text.setPaintFlags(text.getPaintFlags()
                    | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
        }
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textLp.leftMargin = dp(11);
        line.addView(text, textLp);

        line.setOnClickListener(v -> {
            if (clickSuppressed()) return;
            if (listener != null && todoId != null && !todoId.isEmpty()) {
                listener.onTodoToggle(item, todoId);
            }
        });
        return line;
    }

    // ------------------------------------------------------------------
    // Notification card
    // ------------------------------------------------------------------

    private NotificationHolder buildNotification() {
        LinearLayout wrapper = buildEntryWrapper();
        wrapper.setOrientation(LinearLayout.VERTICAL);
        View rule = new View(getContext());
        rule.setBackgroundColor(COLOR_LINE);
        wrapper.addView(rule, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(0, dp(12), 0, dp(12));
        card.setClickable(true);
        card.setFocusable(true);
        wrapper.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout main = new LinearLayout(getContext());
        main.setOrientation(LinearLayout.VERTICAL);
        card.addView(main, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = textView("", 14.5f, FONT_BOLD, COLOR_INK);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        main.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView body = textView("", 12.2f, FONT_REGULAR, COLOR_MUTED);
        body.setLineSpacing(0f, 1.35f);
        body.setMaxLines(2);
        body.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.topMargin = dp(3);
        main.addView(body, bodyLp);

        ImageView ack = new ImageView(getContext());
        ack.setImageResource(R.drawable.ic_flat_check);
        ack.setColorFilter(COLOR_DATE_MUTED);
        ack.setScaleType(ImageView.ScaleType.CENTER);
        ack.setPadding(dp(9), dp(9), dp(9), dp(9));
        ack.setContentDescription("知道了");
        ack.setClickable(true);
        ack.setFocusable(true);
        PressMotion.attach(ack, 0.9f, 0.7f);
        LinearLayout.LayoutParams ackLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        ackLp.leftMargin = dp(8);
        card.addView(ack, ackLp);

        return new NotificationHolder(wrapper, card, title, body, ack);
    }

    private void bindNotification(NotificationHolder holder, Row row) {
        final AgendaFeed.Item item = row.item;
        if (item == null) return;
        holder.wrapper.setPadding(dp(22), 0, dp(22), row.sectionEnd ? dp(8) : 0);
        holder.title.setText(item.title == null ? "" : item.title);
        String body = item.body == null ? "" : item.body.trim();
        holder.body.setText(body);
        holder.body.setVisibility(body.isEmpty() ? View.GONE : View.VISIBLE);
        holder.ack.setOnClickListener(v -> {
            if (clickSuppressed()) return;
            if (listener != null) listener.onNotificationDismiss(item);
        });
        holder.card.setOnClickListener(v -> {
            if (clickSuppressed()) return;
            if (listener != null) listener.onAgendaItemClick(item, row.day);
        });
    }

    // ------------------------------------------------------------------
    // Report card
    // ------------------------------------------------------------------

    private ReportHolder buildReport() {
        LinearLayout wrapper = buildEntryWrapper();
        TextView timeView = buildTimeView();
        wrapper.addView(timeView, new LinearLayout.LayoutParams(
                dp(42), ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout box = new FrameLayout(getContext());
        wrapper.addView(box, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(13), dp(12), dp(13), dp(8));
        card.setClickable(true);
        card.setFocusable(true);
        box.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout head = new LinearLayout(getContext());
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView badge = typeBadge("✦ AGENT 报告", COLOR_REPORT_BADGE_TEXT, COLOR_REPORT_BADGE_BG);
        head.addView(badge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = textView("", 14f, FONT_BOLD, COLOR_INK);
        title.setLineSpacing(0f, 1.15f);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = dp(7);
        card.addView(title, titleLp);

        TextView body = textView("", 12f, FONT_REGULAR, COLOR_INK_SOFT);
        body.setLineSpacing(0f, 1.3f);
        body.setMaxLines(2);
        body.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.topMargin = dp(5);
        card.addView(body, bodyLp);

        View divider = new View(getContext());
        divider.setBackgroundColor(COLOR_LINE);
        LinearLayout.LayoutParams dividerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dividerLp.topMargin = dp(8);
        card.addView(divider, dividerLp);

        LinearLayout footer = new LinearLayout(getContext());
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = dp(6);
        card.addView(footer, footerLp);

        TextView readBtn = textView("阅读全文 →", 11f, FONT_BOLD, COLOR_ACCENT);
        readBtn.setPadding(0, dp(4), dp(8), dp(4));
        readBtn.setClickable(true);
        readBtn.setFocusable(true);
        PressMotion.attach(readBtn, 0.97f, 0.75f);
        footer.addView(readBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        View spacer = new View(getContext());
        footer.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        TextView archiveBtn = textView("归档", 11f, FONT_BOLD, 0xFF8A6F5C);
        archiveBtn.setGravity(Gravity.CENTER);
        archiveBtn.setPadding(dp(9), dp(4), dp(4), dp(4));
        archiveBtn.setClickable(true);
        archiveBtn.setFocusable(true);
        PressMotion.attach(archiveBtn, 0.97f, 0.75f);
        footer.addView(archiveBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return new ReportHolder(wrapper, timeView, card, badge, title, body,
                readBtn, archiveBtn);
    }

    private void bindReport(ReportHolder holder, Row row) {
        final AgendaFeed.Item item = row.item;
        if (item == null) return;
        holder.wrapper.setPadding(dp(22), 0, dp(22), row.sectionEnd ? dp(10) : dp(3));
        holder.timeView.setVisibility(View.GONE);
        holder.badge.setVisibility(View.GONE);
        holder.title.setText(item.title == null ? "" : item.title);
        String subtitle = item.subtitle == null ? "" : item.subtitle.trim();
        holder.body.setText(subtitle);
        holder.body.setVisibility(subtitle.isEmpty() ? View.GONE : View.VISIBLE);
        holder.card.setPadding(0, dp(6), 0, dp(2));
        holder.card.setBackground(null);
        holder.readBtn.setText("阅读");
        holder.readBtn.setTextColor(COLOR_ACCENT);
        holder.archiveBtn.setText("归档");
        holder.readBtn.setOnClickListener(v -> {
            if (clickSuppressed()) return;
            if (listener != null) listener.onAgendaItemClick(item, row.day);
        });
        holder.archiveBtn.setOnClickListener(v -> {
            if (clickSuppressed()) return;
            archiveReport(item);
        });
        holder.card.setOnClickListener(v -> {
            if (clickSuppressed()) return;
            if (listener != null) listener.onAgendaItemClick(item, row.day);
        });
    }

    // ------------------------------------------------------------------
    // Event card
    // ------------------------------------------------------------------

    private EventHolder buildEvent() {
        LinearLayout wrapper = buildEntryWrapper();
        TextView timeView = buildTimeView();
        wrapper.addView(timeView, new LinearLayout.LayoutParams(
                dp(42), ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(11), dp(12), dp(10));
        card.setClickable(true);
        card.setFocusable(true);
        wrapper.addView(card, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout head = new LinearLayout(getContext());
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        head.setVisibility(View.GONE);
        TextView title = textView("", 14f, FONT_BOLD, COLOR_INK);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = dp(0);
        card.addView(title, titleLp);

        TextView body = textView("", 12.2f, FONT_REGULAR, COLOR_MUTED);
        body.setLineSpacing(0f, 1.35f);
        body.setMaxLines(2);
        body.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.topMargin = dp(3);
        card.addView(body, bodyLp);
        return new EventHolder(wrapper, timeView, card, title, body);
    }

    private void bindEvent(EventHolder holder, Row row) {
        final AgendaFeed.Item item = row.item;
        if (item == null) return;
        holder.wrapper.setPadding(dp(22), 0, dp(22), row.sectionEnd ? dp(10) : dp(3));
        holder.timeView.setVisibility(View.GONE);
        holder.card.setBackground(null);
        holder.card.setPadding(0, dp(6), 0, dp(2));
        holder.title.setText(item.title == null ? "" : item.title);
        String note = item.subtitle == null ? "" : item.subtitle.trim();
        if (note.isEmpty() && item.body != null) note = item.body.trim();
        holder.body.setText(note);
        holder.body.setVisibility(note.isEmpty() ? View.GONE : View.VISIBLE);
        holder.card.setOnClickListener(v -> {
            if (clickSuppressed()) return;
            if (listener != null) listener.onAgendaItemClick(item, row.day);
        });
    }

    // ------------------------------------------------------------------
    // Generic agent surface card (questions, forms, alerts, ...)
    // ------------------------------------------------------------------

    private SurfaceHolder buildSurface() {
        LinearLayout wrapper = buildEntryWrapper();
        TextView timeView = buildTimeView();
        wrapper.addView(timeView, new LinearLayout.LayoutParams(
                dp(42), ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout card = new LinearLayout(getContext());
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(13), dp(12), dp(13), dp(9));
        card.setClickable(true);
        card.setFocusable(true);
        wrapper.addView(card, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout head = new LinearLayout(getContext());
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView badge = typeBadge("条目", COLOR_REPORT_BADGE_TEXT, COLOR_REPORT_BADGE_BG);
        head.addView(badge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = textView("", 14f, FONT_BOLD, COLOR_INK);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = dp(7);
        card.addView(title, titleLp);

        TextView body = textView("", 12f, FONT_REGULAR, COLOR_INK_SOFT);
        body.setLineSpacing(0f, 1.3f);
        body.setMaxLines(2);
        body.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.topMargin = dp(5);
        card.addView(body, bodyLp);

        View divider = new View(getContext());
        divider.setBackgroundColor(COLOR_LINE);
        LinearLayout.LayoutParams dividerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        dividerLp.topMargin = dp(8);
        card.addView(divider, dividerLp);

        TextView readBtn = textView("查看 →", 11f, FONT_BOLD, COLOR_ACCENT);
        readBtn.setPadding(0, dp(4), dp(8), dp(4));
        readBtn.setClickable(true);
        readBtn.setFocusable(true);
        PressMotion.attach(readBtn, 0.97f, 0.75f);
        LinearLayout.LayoutParams readLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        readLp.topMargin = dp(4);
        card.addView(readBtn, readLp);

        return new SurfaceHolder(wrapper, timeView, card, badge, title, body, readBtn);
    }

    private void bindSurface(SurfaceHolder holder, Row row) {
        final AgendaFeed.Item item = row.item;
        if (item == null) return;
        holder.wrapper.setPadding(dp(22), 0, dp(22), row.sectionEnd ? dp(10) : dp(3));
        holder.timeView.setVisibility(View.GONE);
        holder.badge.setVisibility(View.GONE);
        holder.card.setBackground(null);
        holder.card.setPadding(0, dp(6), 0, dp(2));
        String label = item.meta == null || item.meta.trim().isEmpty()
                ? AgendaFeed.surfaceTypeLabel(item.surface == null ? "" : item.surface.type)
                : item.meta.trim();
        holder.badge.setText(label);
        holder.readBtn.setText("查看");
        holder.readBtn.setTextColor(COLOR_ACCENT);
        holder.title.setText(item.title == null ? "" : item.title);
        String body = item.subtitle == null ? "" : item.subtitle.trim();
        if (body.isEmpty() && item.body != null) body = item.body.trim();
        holder.body.setText(body);
        holder.body.setVisibility(body.isEmpty() ? View.GONE : View.VISIBLE);
        View.OnClickListener open = v -> {
            if (clickSuppressed()) return;
            if (listener != null) listener.onAgendaItemClick(item, row.day);
        };
        holder.readBtn.setOnClickListener(open);
        holder.card.setOnClickListener(open);
    }
}
