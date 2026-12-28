package com.conatus.launcher;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.ScrollView;

/**
 * ScrollView whose height is capped while still wrapping short content, used
 * by the compact live conversation panel so the control row stays visible.
 */
public final class MaxHeightScrollView extends ScrollView {
    private int maxHeightPx;

    public MaxHeightScrollView(Context context) {
        super(context);
    }

    public MaxHeightScrollView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public MaxHeightScrollView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    void setMaxHeight(int px) {
        int next = Math.max(0, px);
        if (next == maxHeightPx) return;
        maxHeightPx = next;
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        if (maxHeightPx > 0 && getMeasuredHeight() > maxHeightPx) {
            super.onMeasure(widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.EXACTLY));
        }
    }
}
