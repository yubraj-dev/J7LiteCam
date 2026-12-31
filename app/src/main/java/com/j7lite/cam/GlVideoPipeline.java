package com.j7lite.cam;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Zero-copy OpenGL ES 2.0 pipeline connecting Camera2 SurfaceTexture to BOTH the preview
 * SurfaceView and MediaCodec encoder Surface.
 *
 * Features:
 *  - Real-time gyro-free optical stabilization (no CPU YUV copy)
 *  - Tamed grain-free STD / FLAT / LOG color profiles
 *  - Universal GLES 2.0 3D LUT (.cube) via 2D atlas with trilinear slice interpolation
 *  - Preview-only Zebra clipping stripes (95%) and Focus Peaking (NEVER baked into MP4)
 *  - Front-camera horizontal mirroring (preview + optional encoder mirror)
 *  - Live 32-bin luma histogram callback reusing the 36x64 thumbnail buffer
 *  - Pause/resume encoder gating
 */
final class GlVideoPipeline implements SurfaceTexture.OnFrameAvailableListener {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    static final int COLOR_STD = 0;
    static final int COLOR_FLAT = 1;
    static final int COLOR_LOG = 2;

    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "uniform mat4 uPosMatrix;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "uniform float uZoom;\n" +
            "uniform vec2 uShift;\n" +
            "uniform vec2 uMirror;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    vec4 pos = uPosMatrix * aPosition;\n" +
            "    pos.xy *= uMirror;\n" +
            "    gl_Position = pos;\n" +
            "    vec2 centered = aTexCoord - vec2(0.5, 0.5);\n" +
            "    vec2 stabUV = clamp(centered / uZoom + vec2(0.5 + uShift.x, 0.5 + uShift.y), 0.0, 1.0);\n" +
            "    vTexCoord = (uTexMatrix * vec4(stabUV, 0.0, 1.0)).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "uniform sampler2D uLutTex;\n" +
            "uniform int uColorMode;\n" +
            "uniform int uLutEnabled;\n" +
            "uniform float uLutSize;\n" +
            "uniform float uLutStrength;\n" +
            "uniform int uShowZebras;\n" +
            "uniform int uShowPeaking;\n" +
            "varying vec2 vTexCoord;\n" +
            "\n" +
            "vec3 applyFlat(vec3 c) {\n" +
            "    vec3 lin = pow(max(c, vec3(0.0001)), vec3(2.2));\n" +
            "    vec3 soft = log(lin * 3.0 + vec3(1.0)) * 0.7213475;\n" +
            "    vec3 outc = mix(c, soft * 0.94 + vec3(0.025), 0.58);\n" +
            "    float luma = dot(outc, vec3(0.2126, 0.7152, 0.0722));\n" +
            "    return clamp(mix(vec3(luma), outc, 0.86), 0.0, 1.0);\n" +
            "}\n" +
            "\n" +
            "vec3 applyLog(vec3 c) {\n" +
            "    vec3 lin = pow(max(c, vec3(0.0001)), vec3(2.2));\n" +
            "    vec3 logc = log(lin * 8.0 + vec3(1.0)) * 0.4551196;\n" +
            "    logc = logc * 0.92 + vec3(0.03);\n" +
            "    float luma = dot(logc, vec3(0.2126, 0.7152, 0.0722));\n" +
            "    return clamp(mix(vec3(luma), logc, 0.72), 0.0, 1.0);\n" +
            "}\n" +
            "\n" +
            "vec3 applyLut3D(vec3 color) {\n" +
            "    float maxIdx = uLutSize - 1.0;\n" +
            "    float blue = clamp(color.b, 0.0, 1.0) * maxIdx;\n" +
            "    float slice0 = floor(blue);\n" +
            "    float slice1 = min(slice0 + 1.0, maxIdx);\n" +
            "    float frac = blue - slice0;\n" +
            "    float invW = 1.0 / (uLutSize * uLutSize);\n" +
            "    float invH = 1.0 / uLutSize;\n" +
            "    float xBase = 0.5 + clamp(color.r, 0.0, 1.0) * maxIdx;\n" +
            "    float v = (0.5 + clamp(color.g, 0.0, 1.0) * maxIdx) * invH;\n" +
            "    vec3 c0 = texture2D(uLutTex, vec2((slice0 * uLutSize + xBase) * invW, v)).rgb;\n" +
            "    vec3 c1 = texture2D(uLutTex, vec2((slice1 * uLutSize + xBase) * invW, v)).rgb;\n" +
            "    return mix(c0, c1, frac);\n" +
            "}\n" +
            "\n" +
            "float lumaOf(vec3 c) {\n" +
            "    return dot(c, vec3(0.2126, 0.7152, 0.0722));\n" +
            "}\n" +
            "\n" +
            "void main() {\n" +
            "    vec3 rgb = texture2D(sTexture, vTexCoord).rgb;\n" +
            "    if (uColorMode == 1) {\n" +
            "        rgb = applyFlat(rgb);\n" +
            "    } else if (uColorMode == 2) {\n" +
            "        rgb = applyLog(rgb);\n" +
            "    }\n" +
            "    if (uLutEnabled == 1) {\n" +
            "        vec3 graded = applyLut3D(rgb);\n" +
            "        rgb = mix(rgb, graded, uLutStrength);\n" +
            "    }\n" +
            "    if (uShowPeaking == 1) {\n" +
            "        vec2 d = vec2(0.0014, 0.0008);\n" +
            "        float lC = lumaOf(texture2D(sTexture, vTexCoord).rgb);\n" +
            "        float lR = lumaOf(texture2D(sTexture, clamp(vTexCoord + vec2(d.x, 0.0), 0.0, 1.0)).rgb);\n" +
            "        float lL = lumaOf(texture2D(sTexture, clamp(vTexCoord - vec2(d.x, 0.0), 0.0, 1.0)).rgb);\n" +
            "        float lU = lumaOf(texture2D(sTexture, clamp(vTexCoord + vec2(0.0, d.y), 0.0, 1.0)).rgb);\n" +
            "        float lD = lumaOf(texture2D(sTexture, clamp(vTexCoord - vec2(0.0, d.y), 0.0, 1.0)).rgb);\n" +
            "        float edge = abs(lR - lL) + abs(lU - lD) + abs(4.0 * lC - lR - lL - lU - lD) * 0.4;\n" +
            "        if (edge > 0.16) {\n" +
            "            rgb = mix(rgb, vec3(0.15, 1.0, 0.25), 0.85);\n" +
            "        }\n" +
            "    }\n" +
            "    if (uShowZebras == 1) {\n" +
            "        float y = lumaOf(rgb);\n" +
            "        if (y >= 0.94) {\n" +
            "            float stripe = mod(floor((gl_FragCoord.x + gl_FragCoord.y) * 0.14), 2.0);\n" +
            "            if (stripe < 1.0) {\n" +
            "                rgb = vec3(1.0, 0.18, 0.18);\n" +
            "            }\n" +
            "        }\n" +
            "    }\n" +
            "    gl_FragColor = vec4(rgb, 1.0);\n" +
            "}\n";

    private static final String LUMA_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    vec3 c = texture2D(sTexture, vTexCoord).rgb;\n" +
            "    float l = dot(c, vec3(0.299, 0.587, 0.114));\n" +
            "    gl_FragColor = vec4(l, l, l, 1.0);\n" +
            "}\n";

    private static final float[] FULL_QUAD_VERTICES = {
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
    };

    private static final float[] FULL_QUAD_TEXCOORDS = {
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
    };

    private final OpticalStabilizer stabilizer = new OpticalStabilizer();
    private final FloatBuffer vertexBuf;
    private final FloatBuffer texCoordBuf;
    private final ByteBuffer thumbBuffer;
    private final int[] histBins = new int[GridOverlayView.HIST_BINS];

    private final float[] texMatrix = new float[16];
    private final float[] identityMatrix = new float[16];
    private final float[] previewRotMatrix = new float[16];
    private final float[] encoderRotMatrix = new float[16];

    private HandlerThread glThread;
    private Handler glHandler;

    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLConfig eglConfig;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface pbufferSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface previewEglSurface = EGL14.EGL_NO_SURFACE;
    private EGLSurface encoderEglSurface = EGL14.EGL_NO_SURFACE;

    private int previewWidth = 1080;
    private int previewHeight = 1920;
    private int encoderWidth = 1920;
    private int encoderHeight = 1080;

    private int mainProgram;
    private int mainPosLoc;
    private int mainTexLoc;
    private int mainTexSamplerLoc;
    private int mainPosMatLoc;
    private int mainTexMatLoc;
    private int mainZoomLoc;
    private int mainShiftLoc;
    private int mainMirrorLoc;
    private int mainColorModeLoc;
    private int mainLutTexLoc;
    private int mainLutEnabledLoc;
    private int mainLutSizeLoc;
    private int mainLutStrengthLoc;
    private int mainShowZebrasLoc;
    private int mainShowPeakingLoc;

    private int lumaProgram;
    private int lumaPosLoc;
    private int lumaTexLoc;
    private int lumaTexSamplerLoc;
    private int lumaPosMatLoc;
    private int lumaTexMatLoc;
    private int lumaZoomLoc;
    private int lumaShiftLoc;
    private int lumaMirrorLoc;

    private int oesTexId = 0;
    private int thumbFbo = 0;
    private int thumbTexId = 0;
    private int lutTexId = 0;
    private int dummyLutTexId = 0;
    private int lutSize = 0;
    private volatile int lastGlError = 0;
    private boolean lutUploaded = false;
    private LutLoader.LutData pendingLut = null;
    private boolean pendingLutClear = false;
    private final Object lutLock = new Object();

    private SurfaceTexture cameraSurfaceTexture;
    private Surface cameraInputSurface;

    private volatile boolean released = false;
    private volatile int previewRotationDeg = 0;
    private volatile int encoderRotationDeg = -90;
    private volatile int encoderHintDeg = 270;
    private volatile boolean encoderActive = false;
    private volatile boolean encoderPaused = false;
    private volatile int colorMode = COLOR_STD;
    private volatile float lutStrength = 1.0f;
    private volatile boolean lutBake = true;
    private volatile boolean showZebras = false;
    private volatile boolean showPeaking = false;
    private volatile boolean showHistogram = false;
    private volatile boolean mirrorPreviewX = false;
    private volatile boolean mirrorEncoder = false;
    private volatile String lastTexMatrixStr = "pending";

    interface ShiftListener {
        void onStabilizerShift(float shiftU, float shiftV);
    }

    interface HistogramListener {
        void onHistogram(int[] bins, int maxVal);
    }

    private ShiftListener shiftListener;
    private HistogramListener histogramListener;
    private long lastUiNotifyMs = 0L;
    private long lastHistNotifyMs = 0L;

    GlVideoPipeline() {
        vertexBuf = ByteBuffer.allocateDirect(FULL_QUAD_VERTICES.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        vertexBuf.put(FULL_QUAD_VERTICES).position(0);

        texCoordBuf = ByteBuffer.allocateDirect(FULL_QUAD_TEXCOORDS.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        texCoordBuf.put(FULL_QUAD_TEXCOORDS).position(0);

        thumbBuffer = ByteBuffer.allocateDirect(
                OpticalStabilizer.THUMB_W * OpticalStabilizer.THUMB_H * 4
        ).order(ByteOrder.nativeOrder());

        Matrix.setIdentityM(identityMatrix, 0);
        Matrix.setIdentityM(previewRotMatrix, 0);
        Matrix.setRotateM(encoderRotMatrix, 0, -90f, 0f, 0f, 1f);
    }

    void setShiftListener(ShiftListener listener) {
        this.shiftListener = listener;
    }

    void setHistogramListener(HistogramListener listener) {
        this.histogramListener = listener;
    }

    void setStabilizerMode(final int mode) {
        if (glHandler == null) {
            stabilizer.setMode(mode);
            return;
        }
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                stabilizer.setMode(mode);
            }
        });
    }

    int getStabilizerMode() {
        return stabilizer.getMode();
    }

    String getStabilizerLabel() {
        return stabilizer.getModeLabel();
    }

    void setColorMode(int mode) {
        this.colorMode = mode;
    }

    int getColorMode() {
        return colorMode;
    }

    void setLut(LutLoader.LutData lut) {
        synchronized (lutLock) {
            if (lut == null) {
                pendingLut = null;
                pendingLutClear = true;
            } else {
                pendingLut = lut;
                pendingLutClear = false;
            }
        }
    }

    void setLutStrength(float strength01) {
        this.lutStrength = Math.max(0f, Math.min(1f, strength01));
    }

    void setLutBake(boolean bake) {
        this.lutBake = bake;
    }

    void setShowZebras(boolean show) {
        this.showZebras = show;
    }

    void setShowPeaking(boolean show) {
        this.showPeaking = show;
    }

    void setShowHistogram(boolean show) {
        this.showHistogram = show;
    }

    void setMirrorPreview(boolean mirror) {
        this.mirrorPreviewX = mirror;
    }

    void setMirrorEncoder(boolean mirror) {
        this.mirrorEncoder = mirror;
    }

    void setEncoderPaused(boolean paused) {
        this.encoderPaused = paused;
    }

    static String colorModeLabel(int mode) {
        switch (mode) {
            case COLOR_FLAT:
                return "FLAT";
            case COLOR_LOG:
                return "LOG";
            default:
                return "STD";
        }
    }

    void setPreviewRotation(final int degrees) {
        previewRotationDeg = degrees;
        if (glHandler != null) {
            glHandler.post(new Runnable() {
                @Override
                public void run() {
                    Matrix.setRotateM(previewRotMatrix, 0, degrees, 0f, 0f, 1f);
                }
            });
        } else {
            Matrix.setRotateM(previewRotMatrix, 0, degrees, 0f, 0f, 1f);
        }
    }

    void resetDiagnostics() {
        lastTexMatrixStr = "pending";
    }

    String getDiagnostics() {
        return "GL Rot  : " + previewRotationDeg + " deg | EncRot: " + encoderRotationDeg + " deg\n"
                + "View    : " + previewWidth + "x" + previewHeight + " | GLErr: " + lastGlError + "\n"
                + "TexMat  : " + lastTexMatrixStr;
    }

    void attachEncoderSurface(
            final Surface surface,
            final int width,
            final int height,
            final int rotDeg,
            final int hintDeg,
            final boolean mirrorSave
    ) {
        if (glHandler == null) {
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    destroyEncoderSurface();
                    if (surface != null && surface.isValid() && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                        int[] attrs = {EGL14.EGL_NONE};
                        encoderEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0);
                        encoderWidth = Math.max(1, width);
                        encoderHeight = Math.max(1, height);
                        encoderRotationDeg = rotDeg;
                        encoderHintDeg = hintDeg;
                        mirrorEncoder = mirrorSave;
                        Matrix.setRotateM(encoderRotMatrix, 0, rotDeg, 0f, 0f, 1f);
                        encoderPaused = false;
                        encoderActive = true;
                        stabilizer.reset();
                    }
                } finally {
                    latch.countDown();
                }
            }
        });
        awaitLatch(latch, 1500);
    }

    Surface start(final int captureW, final int captureH) {
        released = false;
        glThread = new HandlerThread("J7GlPipe");
        glThread.start();
        glHandler = new Handler(glThread.getLooper());

        final CountDownLatch latch = new CountDownLatch(1);
        final RuntimeException[] errorRef = new RuntimeException[1];

        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    initEgl();
                    initGlResources(captureW, captureH);
                } catch (RuntimeException e) {
                    errorRef[0] = e;
                } finally {
                    latch.countDown();
                }
            }
        });

        awaitLatch(latch, 3000);
        if (errorRef[0] != null) {
            throw errorRef[0];
        }
        return cameraInputSurface;
    }

    void updateCaptureSizeSync(final int width, final int height) {
        if (glHandler == null) {
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (cameraSurfaceTexture != null) {
                        cameraSurfaceTexture.setDefaultBufferSize(width, height);
                    }
                    stabilizer.reset();
                } finally {
                    latch.countDown();
                }
            }
        });
        awaitLatch(latch, 1000);
    }

    void setPreviewSurface(final Surface surface, final int width, final int height) {
        if (glHandler == null) {
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    destroyPreviewSurface();
                    if (surface != null && surface.isValid() && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                        int[] attrs = {EGL14.EGL_NONE};
                        previewEglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attrs, 0);
                        previewWidth = Math.max(1, width);
                        previewHeight = Math.max(1, height);
                    }
                } finally {
                    latch.countDown();
                }
            }
        });
        awaitLatch(latch, 1500);
    }

    void clearPreviewSurfaceSync() {
        if (glHandler == null) {
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    destroyPreviewSurface();
                } finally {
                    latch.countDown();
                }
            }
        });
        awaitLatch(latch, 1500);
    }

    void detachEncoderSurfaceSync() {
        encoderActive = false;
        encoderPaused = false;
        if (glHandler == null) {
            return;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                try {
                    destroyEncoderSurface();
                } finally {
                    latch.countDown();
                }
            }
        });
        awaitLatch(latch, 1500);
    }

    void release() {
        if (released) {
            return;
        }
        released = true;
        encoderActive = false;

        if (glHandler != null) {
            final CountDownLatch latch = new CountDownLatch(1);
            glHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        releaseGlAndEgl();
                    } finally {
                        latch.countDown();
                    }
                }
            });
            awaitLatch(latch, 2000);
        }

        if (glThread != null) {
            glThread.quitSafely();
            try {
                glThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            glThread = null;
            glHandler = null;
        }
    }

    @Override
    public void onFrameAvailable(SurfaceTexture surfaceTexture) {
        if (released || glHandler == null || eglDisplay == EGL14.EGL_NO_DISPLAY) {
            return;
        }
        glHandler.post(new Runnable() {
            @Override
            public void run() {
                renderFrame();
            }
        });
    }

    private void renderFrame() {
        if (released || cameraSurfaceTexture == null || eglDisplay == EGL14.EGL_NO_DISPLAY) {
            return;
        }

        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            return;
        }

        syncPendingLut();

        try {
            cameraSurfaceTexture.updateTexImage();
        } catch (RuntimeException e) {
            return;
        }
        cameraSurfaceTexture.getTransformMatrix(texMatrix);
        if ("pending".equals(lastTexMatrixStr)) {
            lastTexMatrixStr = String.format(
                    Locale.US,
                    "[%.2f,%.2f,%.2f,%.2f | %.2f,%.2f,%.2f,%.2f]",
                    texMatrix[0], texMatrix[1], texMatrix[4], texMatrix[5],
                    texMatrix[12], texMatrix[13], texMatrix[14], texMatrix[15]
            );
        }
        long timestampNs = cameraSurfaceTexture.getTimestamp();
        long now = System.currentTimeMillis();

        boolean needStab = stabilizer.getMode() != OpticalStabilizer.MODE_OFF;
        boolean needHist = showHistogram && histogramListener != null && (now - lastHistNotifyMs >= 180L);

        // 1. Optical motion estimation (and/or live histogram) on tiny 36x64 GPU luma thumbnail
        if (needStab || needHist) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, thumbFbo);
            GLES20.glViewport(0, 0, OpticalStabilizer.THUMB_W, OpticalStabilizer.THUMB_H);
            drawQuad(
                    lumaProgram, lumaPosLoc, lumaTexLoc,
                    lumaPosMatLoc, lumaTexMatLoc, lumaZoomLoc, lumaShiftLoc, lumaMirrorLoc,
                    false, false, false, false,
                    identityMatrix, 1.0f, 0.0f, 0.0f, 1.0f, 1.0f
            );
            thumbBuffer.position(0);
            GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4);
            GLES20.glReadPixels(
                    0, 0, OpticalStabilizer.THUMB_W, OpticalStabilizer.THUMB_H,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, thumbBuffer
            );
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            if (needStab) {
                stabilizer.processThumbnail(thumbBuffer);
            }
            if (needHist) {
                lastHistNotifyMs = now;
                computeAndDispatchHistogram(thumbBuffer);
            }
        }

        float zoom = stabilizer.getZoom();
        float shiftU = stabilizer.getShiftU();
        float shiftV = stabilizer.getShiftV();

        // 2. Render clean stabilized frame to MediaCodec encoder surface (NEVER zebras/peaking!)
        if (encoderActive && !encoderPaused && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
                GLES20.glViewport(0, 0, encoderWidth, encoderHeight);
                float encMirX = 1.0f;
                float encMirY = 1.0f;
                if (mirrorEncoder) {
                    if (encoderHintDeg == 90 || encoderHintDeg == 270) {
                        encMirY = -1.0f; // portrait: horizontal axis is encoder Y
                    } else {
                        encMirX = -1.0f; // landscape: horizontal axis is encoder X
                    }
                }
                drawQuad(
                        mainProgram, mainPosLoc, mainTexLoc,
                        mainPosMatLoc, mainTexMatLoc, mainZoomLoc, mainShiftLoc, mainMirrorLoc,
                        true, lutUploaded && lutBake, false, false,
                        encoderRotMatrix, zoom, shiftU, shiftV, encMirX, encMirY
                );
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, timestampNs);
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface);
            }
        }

        // 3. Render preview (with optional LUT preview, zebras, peaking, selfie mirror)
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                GLES20.glViewport(0, 0, previewWidth, previewHeight);
                drawQuad(
                        mainProgram, mainPosLoc, mainTexLoc,
                        mainPosMatLoc, mainTexMatLoc, mainZoomLoc, mainShiftLoc, mainMirrorLoc,
                        true, lutUploaded, showZebras, showPeaking,
                        previewRotMatrix, zoom, shiftU, shiftV,
                        mirrorPreviewX ? -1.0f : 1.0f, 1.0f
                );
                EGL14.eglSwapBuffers(eglDisplay, previewEglSurface);
            }
        }

        // Throttle stabilizer UI readout updates (~5 Hz)
        if (shiftListener != null && now - lastUiNotifyMs > 200) {
            lastUiNotifyMs = now;
            shiftListener.onStabilizerShift(shiftU, shiftV);
        }
    }

    private void computeAndDispatchHistogram(ByteBuffer rgba) {
        for (int i = 0; i < GridOverlayView.HIST_BINS; i++) {
            histBins[i] = 0;
        }
        int totalPx = OpticalStabilizer.THUMB_W * OpticalStabilizer.THUMB_H;
        for (int i = 0; i < totalPx; i++) {
            int luma = rgba.get(i * 4) & 0xFF;
            int bin = luma >>> 3; // 0..255 -> 0..31
            histBins[bin]++;
        }
        int maxVal = 1;
        for (int i = 0; i < GridOverlayView.HIST_BINS; i++) {
            if (histBins[i] > maxVal) {
                maxVal = histBins[i];
            }
        }
        HistogramListener l = histogramListener;
        if (l != null) {
            l.onHistogram(histBins, maxVal);
        }
    }

    private void syncPendingLut() {
        LutLoader.LutData upload = null;
        boolean clear = false;
        synchronized (lutLock) {
            if (pendingLutClear) {
                clear = true;
                pendingLutClear = false;
            } else if (pendingLut != null) {
                upload = pendingLut;
                pendingLut = null;
            }
        }
        if (clear) {
            lutUploaded = false;
            lutSize = 0;
        }
        if (upload != null) {
            if (lutTexId == 0) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                lutTexId = t[0];
            }
            upload.atlasRgba.position(0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                    upload.atlasWidth(), upload.atlasHeight(), 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, upload.atlasRgba
            );
            lutSize = upload.size;
            lutUploaded = true;
        }
    }

    private void drawQuad(
            int program,
            int posLoc,
            int texLoc,
            int posMatLoc,
            int texMatLoc,
            int zoomLoc,
            int shiftLoc,
            int mirrorLoc,
            boolean isMain,
            boolean useLut,
            boolean zebras,
            boolean peaking,
            float[] posMatrix,
            float zoom,
            float shiftU,
            float shiftV,
            float mirrorX,
            float mirrorY
    ) {
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        GLES20.glUniform1i(isMain ? mainTexSamplerLoc : lumaTexSamplerLoc, 0);

        vertexBuf.position(0);
        GLES20.glEnableVertexAttribArray(posLoc);
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf);

        texCoordBuf.position(0);
        GLES20.glEnableVertexAttribArray(texLoc);
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, texCoordBuf);

        GLES20.glUniformMatrix4fv(posMatLoc, 1, false, posMatrix, 0);
        GLES20.glUniformMatrix4fv(texMatLoc, 1, false, texMatrix, 0);
        GLES20.glUniform1f(zoomLoc, zoom);
        GLES20.glUniform2f(shiftLoc, shiftU, shiftV);
        GLES20.glUniform2f(mirrorLoc, mirrorX, mirrorY);

        if (isMain) {
            GLES20.glUniform1i(mainColorModeLoc, colorMode);
            // ALWAYS keep sampler2D uLutTex on unit 1 so it NEVER collides with samplerExternalOES on unit 0
            // (Adreno & Mali drivers silently abort glDrawArrays with GL_INVALID_OPERATION otherwise).
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
            if (useLut && lutTexId != 0 && lutSize > 1) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTexId);
                GLES20.glUniform1i(mainLutTexLoc, 1);
                GLES20.glUniform1i(mainLutEnabledLoc, 1);
                GLES20.glUniform1f(mainLutSizeLoc, (float) lutSize);
                GLES20.glUniform1f(mainLutStrengthLoc, lutStrength);
            } else {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dummyLutTexId);
                GLES20.glUniform1i(mainLutTexLoc, 1);
                GLES20.glUniform1i(mainLutEnabledLoc, 0);
                GLES20.glUniform1f(mainLutSizeLoc, 2.0f);
                GLES20.glUniform1f(mainLutStrengthLoc, 0.0f);
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glUniform1i(mainShowZebrasLoc, zebras ? 1 : 0);
            GLES20.glUniform1i(mainShowPeakingLoc, peaking ? 1 : 0);
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        int err = GLES20.glGetError();
        if (err != GLES20.GL_NO_ERROR) {
            lastGlError = err;
        }

        GLES20.glDisableVertexAttribArray(posLoc);
        GLES20.glDisableVertexAttribArray(texLoc);
    }

    private void initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw new RuntimeException("eglGetDisplay failed");
        }
        int[] version = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw new RuntimeException("eglInitialize failed");
        }

        int[] configAttribs = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                || numConfigs[0] <= 0) {
            throw new RuntimeException("eglChooseConfig failed");
        }
        eglConfig = configs[0];

        int[] contextAttribs = {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
        };
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0);
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            throw new RuntimeException("eglCreateContext failed");
        }

        int[] pbufferAttribs = {
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
        };
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0);
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            throw new RuntimeException("eglMakeCurrent (pbuffer) failed");
        }
    }

    private void initGlResources(int captureW, int captureH) {
        mainProgram = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        mainPosLoc = GLES20.glGetAttribLocation(mainProgram, "aPosition");
        mainTexLoc = GLES20.glGetAttribLocation(mainProgram, "aTexCoord");
        mainTexSamplerLoc = GLES20.glGetUniformLocation(mainProgram, "sTexture");
        mainPosMatLoc = GLES20.glGetUniformLocation(mainProgram, "uPosMatrix");
        mainTexMatLoc = GLES20.glGetUniformLocation(mainProgram, "uTexMatrix");
        mainZoomLoc = GLES20.glGetUniformLocation(mainProgram, "uZoom");
        mainShiftLoc = GLES20.glGetUniformLocation(mainProgram, "uShift");
        mainMirrorLoc = GLES20.glGetUniformLocation(mainProgram, "uMirror");
        mainColorModeLoc = GLES20.glGetUniformLocation(mainProgram, "uColorMode");
        mainLutTexLoc = GLES20.glGetUniformLocation(mainProgram, "uLutTex");
        mainLutEnabledLoc = GLES20.glGetUniformLocation(mainProgram, "uLutEnabled");
        mainLutSizeLoc = GLES20.glGetUniformLocation(mainProgram, "uLutSize");
        mainLutStrengthLoc = GLES20.glGetUniformLocation(mainProgram, "uLutStrength");
        mainShowZebrasLoc = GLES20.glGetUniformLocation(mainProgram, "uShowZebras");
        mainShowPeakingLoc = GLES20.glGetUniformLocation(mainProgram, "uShowPeaking");

        lumaProgram = linkProgram(VERTEX_SHADER, LUMA_FRAGMENT_SHADER);
        lumaPosLoc = GLES20.glGetAttribLocation(lumaProgram, "aPosition");
        lumaTexLoc = GLES20.glGetAttribLocation(lumaProgram, "aTexCoord");
        lumaTexSamplerLoc = GLES20.glGetUniformLocation(lumaProgram, "sTexture");
        lumaPosMatLoc = GLES20.glGetUniformLocation(lumaProgram, "uPosMatrix");
        lumaTexMatLoc = GLES20.glGetUniformLocation(lumaProgram, "uTexMatrix");
        lumaZoomLoc = GLES20.glGetUniformLocation(lumaProgram, "uZoom");
        lumaShiftLoc = GLES20.glGetUniformLocation(lumaProgram, "uShift");
        lumaMirrorLoc = GLES20.glGetUniformLocation(lumaProgram, "uMirror");

        int[] texIds = new int[3];
        GLES20.glGenTextures(3, texIds, 0);
        oesTexId = texIds[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        dummyLutTexId = texIds[2];
        ByteBuffer px = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
        px.put(new byte[]{(byte) 255, (byte) 255, (byte) 255, (byte) 255}).position(0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dummyLutTexId);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, px);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        thumbTexId = texIds[1];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, thumbTexId);
        GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                OpticalStabilizer.THUMB_W, OpticalStabilizer.THUMB_H, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        );
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        int[] fbos = new int[1];
        GLES20.glGenFramebuffers(1, fbos, 0);
        thumbFbo = fbos[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, thumbFbo);
        GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, thumbTexId, 0
        );
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);

        cameraSurfaceTexture = new SurfaceTexture(oesTexId);
        cameraSurfaceTexture.setDefaultBufferSize(captureW, captureH);
        cameraSurfaceTexture.setOnFrameAvailableListener(this, glHandler);
        cameraInputSurface = new Surface(cameraSurfaceTexture);
    }

    private void destroyPreviewSurface() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext);
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface);
            previewEglSurface = EGL14.EGL_NO_SURFACE;
        }
    }

    private void destroyEncoderSurface() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext);
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface);
            encoderEglSurface = EGL14.EGL_NO_SURFACE;
        }
    }

    private void releaseGlAndEgl() {
        destroyEncoderSurface();
        destroyPreviewSurface();

        if (cameraSurfaceTexture != null) {
            cameraSurfaceTexture.setOnFrameAvailableListener(null);
            cameraSurfaceTexture.release();
            cameraSurfaceTexture = null;
        }
        if (cameraInputSurface != null) {
            cameraInputSurface.release();
            cameraInputSurface = null;
        }

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            if (thumbFbo != 0) {
                GLES20.glDeleteFramebuffers(1, new int[]{thumbFbo}, 0);
                thumbFbo = 0;
            }
            if (oesTexId != 0 || thumbTexId != 0 || dummyLutTexId != 0) {
                GLES20.glDeleteTextures(3, new int[]{oesTexId, thumbTexId, dummyLutTexId}, 0);
                oesTexId = 0;
                thumbTexId = 0;
                dummyLutTexId = 0;
            }
            if (lutTexId != 0) {
                GLES20.glDeleteTextures(1, new int[]{lutTexId}, 0);
                lutTexId = 0;
                lutUploaded = false;
            }
            if (mainProgram != 0) {
                GLES20.glDeleteProgram(mainProgram);
                mainProgram = 0;
            }
            if (lumaProgram != 0) {
                GLES20.glDeleteProgram(lumaProgram);
                lumaProgram = 0;
            }
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, pbufferSurface);
                pbufferSurface = EGL14.EGL_NO_SURFACE;
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext);
                eglContext = EGL14.EGL_NO_CONTEXT;
            }
            EGL14.eglTerminate(eglDisplay);
            eglDisplay = EGL14.EGL_NO_DISPLAY;
        }
    }

    private static int linkProgram(String vertSrc, String fragSrc) {
        int vert = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc);
        int frag = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc);
        int prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, vert);
        GLES20.glAttachShader(prog, frag);
        GLES20.glLinkProgram(prog);
        int[] status = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0);
        GLES20.glDeleteShader(vert);
        GLES20.glDeleteShader(frag);
        if (status[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(prog);
            GLES20.glDeleteProgram(prog);
            throw new RuntimeException("Shader link failed: " + log);
        }
        return prog;
    }

    private static int compileShader(int type, String src) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("Shader compile failed: " + log);
        }
        return shader;
    }

    private static void awaitLatch(CountDownLatch latch, long timeoutMs) {
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
