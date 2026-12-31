package com.j7lite.cam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * 18-segment LED audio peak meter with peak-hold indicator (emerald -> amber -> red).
 * Zero allocations inside onDraw.
 */
final class AudioMeterView extends View {
    private static final int SEGMENTS = 18;

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint segPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint peakPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF segRect = new RectF();

    private float level = 0f;
    private float peakHold = 0f;
    private final float density;

    public AudioMeterView(Context context) {
        this(context, null);
    }

    public AudioMeterView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = context.getResources().getDisplayMetrics().density;
        trackPaint.setColor(0xFF232329);
        peakPaint.setColor(0xFFF4F4F5);
    }

    void setLevel(float level01) {
        float clamped = Math.max(0f, Math.min(1f, level01));
        this.level = clamped;
        if (clamped >= peakHold) {
            peakHold = clamped;
        } else {
            peakHold = Math.max(clamped, peakHold - 0.045f);
        }
        invalidate();
    }

    void reset() {
        level = 0f;
        peakHold = 0f;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }

        float gap = density * 2.5f;
        float segW = (w - gap * (SEGMENTS - 1)) / SEGMENTS;
        float r = density * 2f;
        int activeCount = Math.round(level * SEGMENTS);
        int peakIdx = Math.min(SEGMENTS - 1, Math.round(peakHold * SEGMENTS) - 1);

        for (int i = 0; i < SEGMENTS; i++) {
            float x = i * (segW + gap);
            segRect.set(x, 0, x + segW, h);
            if (i < activeCount) {
                if (i >= 15) {
                    segPaint.setColor(0xFFFF3B30); // clip red
                } else if (i >= 11) {
                    segPaint.setColor(0xFFF7C631); // warm amber
                } else {
                    segPaint.setColor(0xFF34D399); // nominal emerald
                }
                canvas.drawRoundRect(segRect, r, r, segPaint);
            } else {
                canvas.drawRoundRect(segRect, r, r, trackPaint);
            }
        }

        if (peakIdx >= 0 && peakHold > 0.05f) {
            float px = peakIdx * (segW + gap);
            segRect.set(px, 0, px + Math.max(density * 2f, segW * 0.65f), h);
            canvas.drawRoundRect(segRect, r, r, peakPaint);
        }
    }
}
