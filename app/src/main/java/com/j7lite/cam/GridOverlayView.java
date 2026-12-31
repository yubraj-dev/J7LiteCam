package com.j7lite.cam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * Lightweight viewfinder overlay drawn with zero allocations per frame:
 *  - Composition grids (3x3, 4x4, Golden Phi, Diagonals, Crosshair)
 *  - Aspect frame guides (2.39:1, 16:9, 4:3, 1:1, 9:16) with subtle matte
 *  - Accelerometer spirit level (snaps emerald within +/- 1.5 deg)
 *  - Framed live 32-bin luma histogram with hairline border and clip tick
 *  - Corner-bracket focus reticle with center dot
 *  - Self-timer countdown number
 */
final class GridOverlayView extends View {
    private static final float PHI = 0.381966f;
    static final int HIST_BINS = 32;

    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guideDimPaint = new Paint();
    private final Paint guideLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint levelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint levelOkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint focusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint focusDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint histBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint histBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint histFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint histStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint histClipPaint = new Paint();
    private final Paint timerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path histPath = new Path();
    private final Path histLinePath = new Path();
    private final RectF histRect = new RectF();

    private int gridMode = CamPrefs.GRID_OFF;
    private int frameGuide = CamPrefs.GUIDE_OFF;
    private boolean showHorizon = false;
    private boolean showHistogram = false;
    private float rollDeg = 0f;
    private boolean hasRoll = false;

    private final int[] histBins = new int[HIST_BINS];
    private int histMax = 1;
    private boolean hasHist = false;

    private float focusX = -1f;
    private float focusY = -1f;
    private long focusHideAtMs = 0L;
    private int countdownSec = 0;

    private final float density;

    public GridOverlayView(Context context) {
        this(context, null);
    }

    public GridOverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = context.getResources().getDisplayMetrics().density;

        gridPaint.setColor(0x4DFFFFFF); // subtle 30% white rule lines
        gridPaint.setStrokeWidth(Math.max(1f, density * 0.9f));
        gridPaint.setStyle(Paint.Style.STROKE);

        guideDimPaint.setColor(0x80000000);
        guideDimPaint.setStyle(Paint.Style.FILL);

        guideLinePaint.setColor(0xCCF7C631);
        guideLinePaint.setStrokeWidth(Math.max(1f, density * 1.1f));
        guideLinePaint.setStyle(Paint.Style.STROKE);

        levelPaint.setColor(0x99FFFFFF);
        levelPaint.setStrokeWidth(density * 1.5f);
        levelPaint.setStrokeCap(Paint.Cap.ROUND);

        levelOkPaint.setColor(0xEE34D399);
        levelOkPaint.setStrokeWidth(density * 2.2f);
        levelOkPaint.setStrokeCap(Paint.Cap.ROUND);

        focusPaint.setColor(0xFFF7C631);
        focusPaint.setStrokeWidth(density * 1.8f);
        focusPaint.setStrokeCap(Paint.Cap.SQUARE);
        focusPaint.setStyle(Paint.Style.STROKE);

        focusDotPaint.setColor(0xFFF7C631);
        focusDotPaint.setStyle(Paint.Style.FILL);

        histBgPaint.setColor(0xAA0C0C0E);
        histBgPaint.setStyle(Paint.Style.FILL);

        histBorderPaint.setColor(0x2EFFFFFF);
        histBorderPaint.setStyle(Paint.Style.STROKE);
        histBorderPaint.setStrokeWidth(Math.max(1f, density * 0.8f));

        histFillPaint.setColor(0x77E4E4E7);
        histFillPaint.setStyle(Paint.Style.FILL);

        histStrokePaint.setColor(0xEEFFFFFF);
        histStrokePaint.setStyle(Paint.Style.STROKE);
        histStrokePaint.setStrokeWidth(Math.max(1f, density * 0.9f));

        histClipPaint.setColor(0xEEFF3B30);
        histClipPaint.setStyle(Paint.Style.FILL);

        timerPaint.setColor(0xF2FFFFFF);
        timerPaint.setTextSize(density * 76f);
        timerPaint.setTextAlign(Paint.Align.CENTER);
        timerPaint.setFakeBoldText(true);
        timerPaint.setShadowLayer(density * 10f, 0f, 0f, 0xCC000000);

        setWillNotDraw(false);
    }

    void setGridMode(int mode) {
        if (this.gridMode != mode) {
            this.gridMode = mode;
            invalidate();
        }
    }

    void setFrameGuide(int guide) {
        if (this.frameGuide != guide) {
            this.frameGuide = guide;
            invalidate();
        }
    }

    void setShowHorizon(boolean show) {
        if (this.showHorizon != show) {
            this.showHorizon = show;
            invalidate();
        }
    }

    void setShowHistogram(boolean show) {
        if (this.showHistogram != show) {
            this.showHistogram = show;
            invalidate();
        }
    }

    void updateRollDegrees(float roll) {
        this.rollDeg = roll;
        this.hasRoll = true;
        if (showHorizon) {
            invalidate();
        }
    }

    void updateHistogram(int[] bins, int maxVal) {
        if (bins == null || bins.length < HIST_BINS) {
            return;
        }
        System.arraycopy(bins, 0, histBins, 0, HIST_BINS);
        this.histMax = Math.max(1, maxVal);
        this.hasHist = true;
        if (showHistogram) {
            postInvalidate();
        }
    }

    void showFocusReticle(float x, float y) {
        this.focusX = x;
        this.focusY = y;
        this.focusHideAtMs = android.os.SystemClock.uptimeMillis() + 950L;
        invalidate();
        postDelayed(new Runnable() {
            @Override
            public void run() {
                if (android.os.SystemClock.uptimeMillis() >= focusHideAtMs) {
                    focusX = -1f;
                    invalidate();
                }
            }
        }, 1000L);
    }

    void setCountdownSeconds(int sec) {
        if (this.countdownSec != sec) {
            this.countdownSec = sec;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }

        drawFrameGuide(canvas, w, h);
        drawGrid(canvas, w, h);
        if (showHorizon && hasRoll) {
            drawHorizonLevel(canvas, w, h);
        }
        if (showHistogram && hasHist) {
            drawHistogram(canvas, w, h);
        }
        if (focusX >= 0f && focusY >= 0f && android.os.SystemClock.uptimeMillis() < focusHideAtMs) {
            drawFocusBrackets(canvas, focusX, focusY);
        }
        if (countdownSec > 0) {
            float cy = h * 0.5f - (timerPaint.descent() + timerPaint.ascent()) * 0.5f;
            canvas.drawText(String.valueOf(countdownSec), w * 0.5f, cy, timerPaint);
        }
    }

    private void drawFocusBrackets(Canvas canvas, float cx, float cy) {
        float half = density * 24f;
        float leg = density * 9f;
        float l = cx - half;
        float r = cx + half;
        float t = cy - half;
        float b = cy + half;

        // Top-left
        canvas.drawLine(l, t, l + leg, t, focusPaint);
        canvas.drawLine(l, t, l, t + leg, focusPaint);
        // Top-right
        canvas.drawLine(r, t, r - leg, t, focusPaint);
        canvas.drawLine(r, t, r, t + leg, focusPaint);
        // Bottom-left
        canvas.drawLine(l, b, l + leg, b, focusPaint);
        canvas.drawLine(l, b, l, b - leg, focusPaint);
        // Bottom-right
        canvas.drawLine(r, b, r - leg, b, focusPaint);
        canvas.drawLine(r, b, r, b - leg, focusPaint);

        canvas.drawCircle(cx, cy, density * 2f, focusDotPaint);
    }

    private void drawGrid(Canvas canvas, int w, int h) {
        switch (gridMode) {
            case CamPrefs.GRID_3X3:
                canvas.drawLine(w / 3f, 0, w / 3f, h, gridPaint);
                canvas.drawLine(w * 2f / 3f, 0, w * 2f / 3f, h, gridPaint);
                canvas.drawLine(0, h / 3f, w, h / 3f, gridPaint);
                canvas.drawLine(0, h * 2f / 3f, w, h * 2f / 3f, gridPaint);
                break;
            case CamPrefs.GRID_4X4:
                for (int i = 1; i <= 3; i++) {
                    float fx = w * (i / 4f);
                    float fy = h * (i / 4f);
                    canvas.drawLine(fx, 0, fx, h, gridPaint);
                    canvas.drawLine(0, fy, w, fy, gridPaint);
                }
                break;
            case CamPrefs.GRID_GOLDEN:
                canvas.drawLine(w * PHI, 0, w * PHI, h, gridPaint);
                canvas.drawLine(w * (1f - PHI), 0, w * (1f - PHI), h, gridPaint);
                canvas.drawLine(0, h * PHI, w, h * PHI, gridPaint);
                canvas.drawLine(0, h * (1f - PHI), w, h * (1f - PHI), gridPaint);
                break;
            case CamPrefs.GRID_DIAGONAL:
                canvas.drawLine(0, 0, w, h, gridPaint);
                canvas.drawLine(w, 0, 0, h, gridPaint);
                break;
            case CamPrefs.GRID_CROSSHAIR: {
                float cx = w * 0.5f;
                float cy = h * 0.5f;
                float len = density * 18f;
                canvas.drawLine(cx - len, cy, cx - density * 4f, cy, gridPaint);
                canvas.drawLine(cx + density * 4f, cy, cx + len, cy, gridPaint);
                canvas.drawLine(cx, cy - len, cx, cy - density * 4f, gridPaint);
                canvas.drawLine(cx, cy + density * 4f, cx, cy + len, gridPaint);
                canvas.drawCircle(cx, cy, density * 1.8f, gridPaint);
                break;
            }
            default:
                break;
        }
    }

    private void drawFrameGuide(Canvas canvas, int w, int h) {
        if (frameGuide == CamPrefs.GUIDE_OFF) {
            return;
        }
        float targetAspect;
        switch (frameGuide) {
            case CamPrefs.GUIDE_239:
                targetAspect = 1f / 2.39f;
                break;
            case CamPrefs.GUIDE_16_9:
                targetAspect = 16f / 9f;
                break;
            case CamPrefs.GUIDE_4_3:
                targetAspect = 4f / 3f;
                break;
            case CamPrefs.GUIDE_1_1:
                targetAspect = 1f;
                break;
            case CamPrefs.GUIDE_9_16:
                targetAspect = 9f / 16f;
                break;
            default:
                return;
        }
        float currentAspect = (float) w / h;
        float left = 0f, top = 0f, right = w, bottom = h;
        if (currentAspect > targetAspect) {
            float gw = h * targetAspect;
            left = (w - gw) * 0.5f;
            right = left + gw;
            canvas.drawRect(0, 0, left, h, guideDimPaint);
            canvas.drawRect(right, 0, w, h, guideDimPaint);
        } else {
            float gh = w / targetAspect;
            top = (h - gh) * 0.5f;
            bottom = top + gh;
            canvas.drawRect(0, 0, w, top, guideDimPaint);
            canvas.drawRect(0, bottom, w, h, guideDimPaint);
        }
        canvas.drawRect(left, top, right, bottom, guideLinePaint);
    }

    private void drawHorizonLevel(Canvas canvas, int w, int h) {
        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float span = density * 54f;
        float tick = density * 5f;
        // Fixed reference end ticks
        canvas.drawLine(cx - span - density * 14f, cy, cx - span - density * 4f, cy, gridPaint);
        canvas.drawLine(cx + span + density * 4f, cy, cx + span + density * 14f, cy, gridPaint);

        float mod = ((rollDeg % 90f) + 90f) % 90f;
        float diff = mod > 45f ? mod - 90f : mod;
        boolean level = Math.abs(diff) <= 1.5f;
        Paint p = level ? levelOkPaint : levelPaint;

        canvas.save();
        canvas.rotate(-diff, cx, cy);
        canvas.drawLine(cx - span, cy, cx + span, cy, p);
        canvas.drawLine(cx - span, cy - tick, cx - span, cy + tick, p);
        canvas.drawLine(cx + span, cy - tick, cx + span, cy + tick, p);
        canvas.restore();
    }

    private void drawHistogram(Canvas canvas, int w, int h) {
        float bw = density * 98f;
        float bh = density * 42f;
        float left = density * 10f;
        float bottom = h - density * 10f;
        histRect.set(left, bottom - bh, left + bw, bottom);
        float r = density * 7f;
        canvas.drawRoundRect(histRect, r, r, histBgPaint);
        canvas.drawRoundRect(histRect, r, r, histBorderPaint);

        float pad = density * 4f;
        float innerW = bw - pad * 2f;
        float innerH = bh - pad * 2f;
        float base = histRect.bottom - pad;
        float binW = innerW / (HIST_BINS - 1);

        histPath.reset();
        histLinePath.reset();
        histPath.moveTo(histRect.left + pad, base);
        for (int i = 0; i < HIST_BINS; i++) {
            float frac = Math.min(1f, (float) histBins[i] / histMax);
            float x = histRect.left + pad + i * binW;
            float y = base - frac * innerH;
            histPath.lineTo(x, y);
            if (i == 0) {
                histLinePath.moveTo(x, y);
            } else {
                histLinePath.lineTo(x, y);
            }
        }
        histPath.lineTo(histRect.left + pad + innerW, base);
        histPath.close();
        canvas.drawPath(histPath, histFillPaint);
        canvas.drawPath(histLinePath, histStrokePaint);

        if (histBins[HIST_BINS - 1] > histMax * 0.12f) {
            float clipW = Math.max(density * 2.5f, binW);
            float frac = Math.min(1f, (float) histBins[HIST_BINS - 1] / histMax);
            canvas.drawRect(histRect.right - pad - clipW, base - frac * innerH,
                    histRect.right - pad, base, histClipPaint);
        }
    }
}
