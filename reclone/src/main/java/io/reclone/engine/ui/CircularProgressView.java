package io.reclone.engine.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.provider.Settings;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Indeterminate ring drawn around the launching app's icon.
 *
 * <p>Deliberately a plain {@link View} with a {@link ValueAnimator} that only drives a rotation,
 * so the work is a single GPU-composited transform per frame and never a layout pass. The ring
 * sits outside the icon's bounds, which is why it is a sibling view rather than a decoration on
 * the icon itself.
 *
 * <p>When the user has disabled animations (accessibility, battery saver) the ring stops
 * animating and shows a static arc: a frozen progress indicator is still meaningful, an
 * endlessly spinning one is not.
 */
public final class CircularProgressView extends View {

    private static final long ROTATION_DURATION_MS = 1400L;
    private static final float STROKE_WIDTH_DP = 3f;
    private static final float SWEEP_ANGLE = 100f;

    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF ringBounds = new RectF();

    private ValueAnimator animator;
    private float rotation;

    public CircularProgressView(Context context) {
        this(context, null);
    }

    public CircularProgressView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public CircularProgressView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);

        float stroke = STROKE_WIDTH_DP * getResources().getDisplayMetrics().density;
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(stroke);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        ringPaint.setColor(0xFF5B7CFA);

        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(stroke);
        trackPaint.setColor(0x1F000000);
    }

    /** Sets the arc colour; kept so the host can theme the screen without touching the view. */
    public void setRingColor(int color) {
        ringPaint.setColor(color);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        float inset = ringPaint.getStrokeWidth() / 2f;
        ringBounds.set(inset, inset, width - inset, height - inset);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (animationsEnabled()) {
            startAnimation();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnimation();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE && animationsEnabled()) {
            startAnimation();
        } else {
            stopAnimation();
        }
    }

    private boolean animationsEnabled() {
        try {
            return Settings.Global.getFloat(getContext().getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void startAnimation() {
        if (animator != null && animator.isRunning()) {
            return;
        }
        animator = ValueAnimator.ofFloat(0f, 360f);
        animator.setDuration(ROTATION_DURATION_MS);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(animation -> {
            rotation = (float) animation.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    private void stopAnimation() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawOval(ringBounds, trackPaint);
        canvas.drawArc(ringBounds, rotation, SWEEP_ANGLE, false, ringPaint);
    }
}
