package com.j7lite.cam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * Tactile horizontal precision tick-ruler scrubber inspired by Halide Mark III and Leica OLED UI.
 * Drag horizontally (or tap anywhere) to adjust progress in [0..max] with zero allocations in onDraw.
 */
final class TickRulerView extends View {
    interface OnProgressChangeListener {
        void onProgressChanged(TickRulerView ruler, int progress, boolean fromUser);
        void onStopTrackingTouch(TickRulerView ruler);
    }

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint minorTickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint majorTickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint needlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activeFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF bgRect = new RectF();

    private int max = 1000;
    private int progress = 0;
    private int accentColor = 0xFFF7C631;
    private boolean dragMode = false;
    private boolean centerOrigin = false; // true for EV offset
    private final float density;
    private OnProgressChangeListener listener;

    public TickRulerView(Context context) {
        this(context, null);
    }

    public TickRulerView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = context.getResources().getDisplayMetrics().density;

        bgPaint.setColor(0xFF1A1A1E);
        bgPaint.setStyle(Paint.Style.FILL);

        borderPaint.setColor(0xFF2B2B31);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, density));

        minorTickPaint.setColor(0xFF52525B);
        minorTickPaint.setStrokeWidth(Math.max(1f, density));
        minorTickPaint.setStrokeCap(Paint.Cap.ROUND);

        majorTickPaint.setColor(0xFFB4B4BD);
        majorTickPaint.setStrokeWidth(density * 1.4f);
        majorTickPaint.setStrokeCap(Paint.Cap.ROUND);

        needlePaint.setColor(accentColor);
        needlePaint.setStrokeWidth(density * 2.2f);
        needlePaint.setStrokeCap(Paint.Cap.ROUND);

        activeFillPaint.setColor(0x22F7C631);
        activeFillPaint.setStyle(Paint.Style.FILL);
    }

    void setOnProgressChangeListener(OnProgressChangeListener l) {
        this.listener = l;
    }

    void setMax(int max) {
        this.max = Math.max(1, max);
        if (progress > this.max) {
            progress = this.max;
        }
        invalidate();
    }

    int getMax() {
        return max;
    }

    void setProgress(int value) {
        int clamped = Math.max(0, Math.min(max, value));
        if (clamped != progress) {
            progress = clamped;
            invalidate();
        }
    }

    int getProgress() {
        return progress;
    }

    void setAccentColor(int color) {
        this.accentColor = color;
        needlePaint.setColor(color);
        activeFillPaint.setColor((color & 0x00FFFFFF) | 0x26000000);
        invalidate();
    }

    void setCenterOrigin(boolean center) {
        this.centerOrigin = center;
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

        float pad = density * 1f;
        float r = density * 9f;
        bgRect.set(pad, pad, w - pad, h - pad);
        canvas.drawRoundRect(bgRect, r, r, bgPaint);

        float innerL = density * 10f;
        float innerR = w - density * 10f;
        float innerW = Math.max(1f, innerR - innerL);
        float frac = (float) progress / max;
        float needleX = innerL + frac * innerW;

        // Subtle fill from origin (either left edge or center for EV) to needle
        float originX = centerOrigin ? (innerL + innerW * 0.5f) : innerL;
        float fillL = Math.min(originX, needleX);
        float fillR = Math.max(originX, needleX);
        canvas.drawRect(fillL, density * 2f, fillR, h - density * 2f, activeFillPaint);

        // Draw tick marks
        int tickCount = 28;
        float cy = h * 0.5f;
        for (int i = 0; i <= tickCount; i++) {
            float tx = innerL + (innerW * i) / tickCount;
            boolean major = (i % 7 == 0) || (centerOrigin && i == tickCount / 2);
            float halfLen = major ? density * 8.5f : density * 5f;
            canvas.drawLine(tx, cy - halfLen, tx, cy + halfLen, major ? majorTickPaint : minorTickPaint);
        }

        // Fixed border on top
        canvas.drawRoundRect(bgRect, r, r, borderPaint);

        // Glowing indicator needle
        canvas.drawLine(needleX, density * 4f, needleX, h - density * 4f, needlePaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) {
            return false;
        }
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            dragMode = true;
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            updateFromX(event.getX());
            return true;
        } else if (action == MotionEvent.ACTION_MOVE && dragMode) {
            updateFromX(event.getX());
            return true;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (dragMode) {
                dragMode = false;
                if (listener != null) {
                    listener.onStopTrackingTouch(this);
                }
            }
            return true;
        }
        return super.onTouchEvent(event);
    }

    private void updateFromX(float x) {
        float innerL = density * 10f;
        float innerR = getWidth() - density * 10f;
        float frac = (x - innerL) / Math.max(1f, innerR - innerL);
        frac = Math.max(0f, Math.min(1f, frac));
        int next = Math.round(frac * max);
        if (next != progress) {
            progress = next;
            invalidate();
            if (listener != null) {
                listener.onProgressChanged(this, progress, true);
            }
        }
    }
}
