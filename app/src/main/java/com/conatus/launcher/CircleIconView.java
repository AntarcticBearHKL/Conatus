package com.conatus.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;

import androidx.annotation.Nullable;

/**
 * App icon clipped to a circle with a faint hairline ring, used by the app
 * index and search results. Flat: no shadow, no background plate.
 */
public final class CircleIconView extends ImageView {
    private static final int RING_COLOR = 0x24201E1A;

    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float ringWidth;

    public CircleIconView(Context context) {
        this(context, null);
    }

    public CircleIconView(Context context, @Nullable AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public CircleIconView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        ringWidth = Math.max(1f, getResources().getDisplayMetrics().density);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(ringWidth);
        ringPaint.setColor(RING_COLOR);
        setScaleType(ScaleType.CENTER_CROP);
        setClipToOutline(true);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float inset = ringWidth / 2f;
        float radius = Math.min(getWidth(), getHeight()) / 2f - inset;
        if (radius <= 0f) return;
        canvas.drawCircle(getWidth() / 2f, getHeight() / 2f, radius, ringPaint);
    }
}
