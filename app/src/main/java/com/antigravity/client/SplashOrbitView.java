package com.antigravity.client;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * Lightweight native Canvas orbiting-dot indicator for the splash screen.
 * Zero allocations during draw; pauses automatically when hidden or detached.
 */
public final class SplashOrbitView extends View {

    private static final int DOT_COUNT = 6;
    private static final long PERIOD_MS = 1600L;

    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public SplashOrbitView(Context context) {
        super(context);
        init();
    }

    public SplashOrbitView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public SplashOrbitView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        float dp = getResources().getDisplayMetrics().density;
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(1.5f * dp);
        ringPaint.setColor(0x288AB4F8);

        dotPaint.setStyle(Paint.Style.FILL);
        dotPaint.setColor(0xFF8AB4F8);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float dp = getResources().getDisplayMetrics().density;
        float orbitR = Math.min(w, h) * 0.38f;

        canvas.drawCircle(cx, cy, orbitR, ringPaint);

        long now = SystemClock.uptimeMillis();
        float baseAngle = (float) ((now % PERIOD_MS) / (double) PERIOD_MS * Math.PI * 2.0);
        for (int i = 0; i < DOT_COUNT; i++) {
            float frac = i / (float) DOT_COUNT;
            double angle = baseAngle - frac * Math.PI * 1.4;
            float x = cx + (float) Math.cos(angle) * orbitR;
            float y = cy + (float) Math.sin(angle) * orbitR;
            float scale = 1.0f - frac * 0.55f;
            int alpha = (int) (255 * (1.0f - frac * 0.72f));
            dotPaint.setAlpha(Math.max(40, Math.min(255, alpha)));
            canvas.drawCircle(x, y, 3.6f * dp * scale, dotPaint);
        }

        if (getVisibility() == VISIBLE && isAttachedToWindow()) {
            postInvalidateOnAnimation();
        }
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE && isAttachedToWindow()) {
            postInvalidateOnAnimation();
        }
    }
}
