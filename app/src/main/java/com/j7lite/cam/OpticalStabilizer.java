package com.j7lite.cam;

import java.nio.ByteBuffer;

/**
 * Lightweight, gyroscope-free Optical Electronic Image Stabilization (EIS) estimator.
 *
 * Built specifically for devices like the Samsung Galaxy J7 Prime (SM-G610F) which do NOT have
 * a hardware gyroscope. Operates on a tiny 64x36 RGBA luma thumbnail read from the GPU (<0.5 ms),
 * using 1D high-pass integral projections with sub-pixel parabolic refinement and a smooth
 * pan-follow filter with tanh soft clamping so there are never hard walls or black borders.
 */
final class OpticalStabilizer {
    static final int MODE_OFF = 0;
    static final int MODE_SOFT = 1;
    static final int MODE_MAX = 2;

    static final int THUMB_W = 64;
    static final int THUMB_H = 36;
    private static final int MAX_SEARCH_X = 7;
    private static final int MAX_SEARCH_Y = 5;

    private final float[] prevRowProj = new float[THUMB_H];
    private final float[] prevColProj = new float[THUMB_W];
    private final float[] currRowProj = new float[THUMB_H];
    private final float[] currColProj = new float[THUMB_W];
    private final float[] tempProjX = new float[THUMB_W];
    private final float[] tempProjY = new float[THUMB_H];
    private final float[] errorsX = new float[MAX_SEARCH_X * 2 + 1];
    private final float[] errorsY = new float[MAX_SEARCH_Y * 2 + 1];

    private boolean hasPrev = false;
    private int mode = MODE_SOFT;

    // Cumulative sensor displacement & smoothed intentional pan (normalized UV units)
    private float cumU = 0f;
    private float cumV = 0f;
    private float smoothU = 0f;
    private float smoothV = 0f;

    // Output correction shift applied to sample texcoords
    private float shiftU = 0f;
    private float shiftV = 0f;

    int getMode() {
        return mode;
    }

    void setMode(int newMode) {
        if (this.mode != newMode) {
            this.mode = newMode;
            reset();
        }
    }

    void reset() {
        hasPrev = false;
        cumU = 0f;
        cumV = 0f;
        smoothU = 0f;
        smoothV = 0f;
        shiftU = 0f;
        shiftV = 0f;
    }

    float getZoom() {
        switch (mode) {
            case MODE_SOFT:
                return 1.12f;
            case MODE_MAX:
                return 1.20f;
            default:
                return 1.0f;
        }
    }

    String getModeLabel() {
        switch (mode) {
            case MODE_SOFT:
                return "SOFT";
            case MODE_MAX:
                return "MAX";
            default:
                return "OFF";
        }
    }

    float getShiftU() {
        return shiftU;
    }

    float getShiftV() {
        return shiftV;
    }

    /**
     * Updates stabilization shift from a tightly packed 64x36 RGBA buffer (luma in R channel).
     * Row 0 corresponds to v = 0 (bottom of texture), matching OpenGL glReadPixels ordering.
     */
    void processThumbnail(ByteBuffer rgba) {
        if (mode == MODE_OFF || rgba == null || rgba.capacity() < THUMB_W * THUMB_H * 4) {
            shiftU = 0f;
            shiftV = 0f;
            return;
        }

        rgba.position(0);

        // Compute horizontal (column) and vertical (row) intensity projections
        for (int x = 0; x < THUMB_W; x++) {
            tempProjX[x] = 0f;
        }
        for (int y = 0; y < THUMB_H; y++) {
            float rowSum = 0f;
            int rowBase = y * THUMB_W * 4;
            for (int x = 0; x < THUMB_W; x++) {
                // R channel holds grayscale luma (0..255)
                float luma = (rgba.get(rowBase + x * 4) & 0xFF);
                rowSum += luma;
                tempProjX[x] += luma;
            }
            tempProjY[y] = rowSum / THUMB_W;
        }
        for (int x = 0; x < THUMB_W; x++) {
            tempProjX[x] /= THUMB_H;
        }

        // Convert to zero-mean high-pass derivative profiles to reject global flicker/exposure shifts
        buildGradientProfile(tempProjX, currColProj, THUMB_W);
        buildGradientProfile(tempProjY, currRowProj, THUMB_H);

        if (!hasPrev) {
            System.arraycopy(currColProj, 0, prevColProj, 0, THUMB_W);
            System.arraycopy(currRowProj, 0, prevRowProj, 0, THUMB_H);
            hasPrev = true;
            shiftU = 0f;
            shiftV = 0f;
            return;
        }

        // Estimate inter-frame pixel displacement in thumbnail coordinates
        float dxPx = estimateShift1D(prevColProj, currColProj, THUMB_W, MAX_SEARCH_X, errorsX);
        float dyPx = estimateShift1D(prevRowProj, currRowProj, THUMB_H, MAX_SEARCH_Y, errorsY);

        System.arraycopy(currColProj, 0, prevColProj, 0, THUMB_W);
        System.arraycopy(currRowProj, 0, prevRowProj, 0, THUMB_H);

        // Convert thumbnail pixels to normalized UV space [0..1]
        float du = dxPx / (float) THUMB_W;
        float dv = dyPx / (float) THUMB_H;

        // Deadband rejects tiny sensor-noise jitter when phone is resting still
        if (Math.abs(du) < 0.0012f) {
            du = 0f;
        }
        if (Math.abs(dv) < 0.0018f) {
            dv = 0f;
        }

        cumU += du;
        cumV += dv;

        // Low-pass filter tracks intentional panning smoothly while canceling high-frequency shake
        float panAlpha = (mode == MODE_MAX) ? 0.075f : 0.14f;
        smoothU += (cumU - smoothU) * panAlpha;
        smoothV += (cumV - smoothV) * panAlpha;

        float rawCorrU = cumU - smoothU;
        float rawCorrV = cumV - smoothV;

        // Keep cumulative values bounded over long recordings (preserves difference exactly)
        if (Math.abs(smoothU) > 10f) {
            cumU -= smoothU;
            smoothU = 0f;
        }
        if (Math.abs(smoothV) > 10f) {
            cumV -= smoothV;
            smoothV = 0f;
        }

        // Safe margin so sampling stays strictly inside the zoomed frame (zero black borders)
        float zoom = getZoom();
        float maxShift = 0.5f * (1.0f - (1.0f / zoom)) * 0.94f;

        shiftU = softClamp(rawCorrU, maxShift);
        shiftV = softClamp(rawCorrV, maxShift);
    }

    private static void buildGradientProfile(float[] src, float[] dst, int len) {
        dst[0] = 0f;
        float mean = 0f;
        for (int i = 1; i < len - 1; i++) {
            float g = 0.5f * (src[i + 1] - src[i - 1]);
            dst[i] = g;
            mean += g;
        }
        dst[len - 1] = 0f;
        mean /= Math.max(1, len - 2);
        for (int i = 1; i < len - 1; i++) {
            dst[i] -= mean;
        }
    }

    /**
     * Finds shift s (in [-maxShift, +maxShift]) minimizing mean SAD between prev[i] and curr[i + s].
     * Uses parabolic interpolation around the best integer shift for smooth sub-pixel accuracy.
     */
    private static float estimateShift1D(float[] prev, float[] curr, int len, int maxShift, float[] errors) {
        int bestS = 0;
        float bestErr = Float.MAX_VALUE;
        float zeroErr = Float.MAX_VALUE;

        // Compute energy so we can ignore flat/dark/covered frames
        float signalEnergy = 0f;
        for (int i = maxShift; i < len - maxShift; i++) {
            signalEnergy += Math.abs(prev[i]);
        }
        float avgEnergy = signalEnergy / Math.max(1, len - 2 * maxShift);
        if (avgEnergy < 0.35f) {
            return 0f;
        }

        for (int s = -maxShift; s <= maxShift; s++) {
            float sum = 0f;
            int count = 0;
            for (int i = maxShift + 1; i < len - maxShift - 1; i++) {
                sum += Math.abs(prev[i] - curr[i + s]);
                count++;
            }
            float err = count > 0 ? sum / count : Float.MAX_VALUE;
            errors[s + maxShift] = err;
            if (s == 0) {
                zeroErr = err;
            }
            if (err < bestErr) {
                bestErr = err;
                bestS = s;
            }
        }

        // Confidence gate: if shifted error is not meaningfully better than zero shift, reject drift
        if (bestS != 0 && bestErr > zeroErr * 0.96f) {
            return 0f;
        }
        // Reject wild mismatch (e.g. fast object passing right across lens or sudden flash)
        if (bestErr > avgEnergy * 1.4f) {
            return 0f;
        }

        // Parabolic sub-pixel refinement
        float sub = bestS;
        if (bestS > -maxShift && bestS < maxShift) {
            float eL = errors[bestS - 1 + maxShift];
            float eC = errors[bestS + maxShift];
            float eR = errors[bestS + 1 + maxShift];
            float denom = 2.0f * (eL - 2.0f * eC + eR);
            if (Math.abs(denom) > 1e-4f) {
                float delta = (eL - eR) / denom;
                if (delta > -0.5f && delta < 0.5f) {
                    sub = bestS + delta;
                }
            }
        }
        return sub;
    }

    private static float softClamp(float value, float limit) {
        if (limit <= 0f) {
            return 0f;
        }
        return (float) (limit * Math.tanh(value / limit));
    }
}
