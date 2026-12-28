package com.conatus.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * The translucent, wide shallow arc sheet that rises from the bottom while the
 * voice button is held. Its top edge has a large radius and meets the screen
 * sides above the bottom corners, matching the old home-mic recording sheet.
 */
public final class VoiceArcView extends View {

    private static final float PEAK_DP = 270f;
    private static final float VIEW_HEIGHT_DP = 300f;
    private static final float SAGITTA_RATIO = 0.095f;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path fillPath = new Path();
    private final Path arcPath = new Path();
    private final RectF oval = new RectF();
    private ValueAnimator pulse;
    private float phase;

    public VoiceArcView(Context context) {
        this(context, null);
    }

    public VoiceArcView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public VoiceArcView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xFFFFE9DE);
        int accent = context.getColor(R.color.accent);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(dp(1f));
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setColor(Color.argb(42, Color.red(accent), Color.green(accent),
                Color.blue(accent)));
    }

    public void startPulse() {
        stopPulse();
        pulse = ValueAnimator.ofFloat(0f, 1f);
        pulse.setDuration(760L);
        pulse.setRepeatMode(ValueAnimator.REVERSE);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.addUpdateListener(animation -> {
            phase = (float) animation.getAnimatedValue();
            invalidate();
        });
        pulse.start();
    }

    public void stopPulse() {
        if (pulse != null) {
            pulse.cancel();
            pulse = null;
        }
        phase = 0f;
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopPulse();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = resolveSize((int) dp(240f), widthMeasureSpec);
        int height = resolveSize((int) dp(VIEW_HEIGHT_DP), heightMeasureSpec);
        setMeasuredDimension(width, height);
    }

    /** True when the point (in this view's local coordinates) is within the sheet. */
    public boolean containsSheetPoint(float localX, float localY) {
        float width = getWidth();
        float height = getHeight();
        if (width <= 0f || height <= 0f) return false;
        if (localX < 0f || localX > width || localY < 0f || localY > height) return false;
        float half = width / 2f;
        float sagitta = Math.max(dp(16f), width * SAGITTA_RATIO);
        float apexY = Math.max(dp(8f), height - dp(PEAK_DP));
        float radius = (half * half + sagitta * sagitta) / (2f * sagitta);
        float centerX = half;
        float centerY = apexY + radius;
        float dx = localX - centerX;
        float under = radius * radius - dx * dx;
        if (under < 0f) return false;
        float arcY = centerY - (float) Math.sqrt(under);
        return localY >= arcY;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float width = getWidth();
        float height = getHeight();
        if (width <= 0f || height <= 0f) return;
        float half = width / 2f;
        float sagitta = Math.max(dp(16f), width * SAGITTA_RATIO);
        float apexY = Math.max(dp(8f), height - dp(PEAK_DP));
        float edgeY = apexY + sagitta;
        float radius = (half * half + sagitta * sagitta) / (2f * sagitta);
        float centerX = half;
        float centerY = apexY + radius;
        float startDeg = (float) Math.toDegrees(Math.atan2(-Math.sqrt(
                Math.max(0.0001, radius * radius - half * half)), -half));
        float endDeg = (float) Math.toDegrees(Math.atan2(-Math.sqrt(
                Math.max(0.0001, radius * radius - half * half)), half));
        float sweep = endDeg - startDeg;

        oval.set(centerX - radius, centerY - radius, centerX + radius, centerY + radius);
        arcPath.reset();
        arcPath.arcTo(oval, startDeg, sweep, true);
        fillPath.reset();
        fillPath.moveTo(0f, edgeY);
        fillPath.arcTo(oval, startDeg, sweep, false);
        fillPath.lineTo(width, height);
        fillPath.lineTo(0f, height);
        fillPath.close();
        fill.setAlpha((int) (116f + 22f * phase));
        canvas.drawPath(fillPath, fill);
        canvas.drawPath(arcPath, stroke);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
