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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Zero-copy OpenGL ES 2.0 pipeline connecting Camera2 SurfaceTexture to BOTH the preview
 * SurfaceView and MediaCodec encoder Surface, with real-time GPU stabilization (no CPU YUV copy).
 */
final class GlVideoPipeline implements SurfaceTexture.OnFrameAvailableListener {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n" +
            "attribute vec2 aTexCoord;\n" +
            "uniform mat4 uPosMatrix;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "uniform float uZoom;\n" +
            "uniform vec2 uShift;\n" +
            "varying vec2 vTexCoord;\n" +
            "void main() {\n" +
            "    gl_Position = uPosMatrix * aPosition;\n" +
            "    vec2 centered = aTexCoord - vec2(0.5, 0.5);\n" +
            "    vec2 stabUV = clamp(centered / uZoom + vec2(0.5 + uShift.x, 0.5 + uShift.y), 0.0, 1.0);\n" +
            "    vTexCoord = (uTexMatrix * vec4(stabUV, 0.0, 1.0)).xy;\n" +
            "}\n";

    static final int COLOR_STD = 0;
    static final int COLOR_FLAT = 1;
    static final int COLOR_LOG = 2;

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "uniform int uColorMode;\n" +
            "varying vec2 vTexCoord;\n" +
            "vec3 applyFlat(vec3 c) {\n" +
            "    vec3 lin = pow(max(c, vec3(0.0001)), vec3(2.2));\n" +
            "    vec3 logc = log(lin * 6.0 + vec3(1.0)) * 0.5138983;\n" +
            "    logc = logc * 0.88 + vec3(0.04);\n" +
            "    float luma = dot(logc, vec3(0.2126, 0.7152, 0.0722));\n" +
            "    return clamp(mix(vec3(luma), logc, 0.78), 0.0, 1.0);\n" +
            "}\n" +
            "vec3 applyLog(vec3 c) {\n" +
            "    vec3 lin = pow(max(c, vec3(0.0001)), vec3(2.2));\n" +
            "    vec3 logc = log(lin * 24.0 + vec3(1.0)) * 0.3106675;\n" +
            "    logc = logc * 0.86 + vec3(0.07);\n" +
            "    float luma = dot(logc, vec3(0.2126, 0.7152, 0.0722));\n" +
            "    return clamp(mix(vec3(luma), logc, 0.62), 0.0, 1.0);\n" +
            "}\n" +
            "void main() {\n" +
            "    vec3 rgb = texture2D(sTexture, vTexCoord).rgb;\n" +
            "    if (uColorMode == 1) {\n" +
            "        rgb = applyFlat(rgb);\n" +
            "    } else if (uColorMode == 2) {\n" +
            "        rgb = applyLog(rgb);\n" +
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
    private int mainPosMatLoc;
    private int mainTexMatLoc;
    private int mainZoomLoc;
    private int mainShiftLoc;
    private int mainColorModeLoc;

    private int lumaProgram;
    private int lumaPosLoc;
    private int lumaTexLoc;
    private int lumaPosMatLoc;
    private int lumaTexMatLoc;
    private int lumaZoomLoc;
    private int lumaShiftLoc;

    private int oesTexId = 0;
    private int thumbFbo = 0;
    private int thumbTexId = 0;

    private SurfaceTexture cameraSurfaceTexture;
    private Surface cameraInputSurface;

    private volatile boolean released = false;
    private volatile int previewRotationDeg = 0;
    private volatile int encoderRotationDeg = -90;
    private volatile boolean encoderActive = false;
    private volatile int colorMode = COLOR_STD;
    private volatile String lastTexMatrixStr = "pending";

    interface ShiftListener {
        void onStabilizerShift(float shiftU, float shiftV);
    }

    private ShiftListener shiftListener;
    private long lastUiNotifyMs = 0L;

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

    int getPreviewRotation() {
        return previewRotationDeg;
    }

    String getDiagnostics() {
        return "GL Rot  : " + previewRotationDeg + " deg | EncRot: " + encoderRotationDeg + " deg\n"
                + "View    : " + previewWidth + "x" + previewHeight + "\n"
                + "TexMat  : " + lastTexMatrixStr;
    }

    void attachEncoderSurface(final Surface surface, final int width, final int height, final int rotDeg) {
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
                        Matrix.setRotateM(encoderRotMatrix, 0, rotDeg, 0f, 0f, 1f);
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

    /**
     * Initializes EGL context, shaders, FBO, and camera input SurfaceTexture on a dedicated GL thread.
     */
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

        // Make pbuffer current first so updateTexImage always has a valid context
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            return;
        }

        try {
            cameraSurfaceTexture.updateTexImage();
        } catch (RuntimeException e) {
            return;
        }
        cameraSurfaceTexture.getTransformMatrix(texMatrix);
        if ("pending".equals(lastTexMatrixStr)) {
            lastTexMatrixStr = String.format(
                    java.util.Locale.US,
                    "[%.2f,%.2f,%.2f,%.2f | %.2f,%.2f,%.2f,%.2f]",
                    texMatrix[0], texMatrix[1], texMatrix[4], texMatrix[5],
                    texMatrix[12], texMatrix[13], texMatrix[14], texMatrix[15]
            );
        }
        long timestampNs = cameraSurfaceTexture.getTimestamp();

        // 1. Optical motion estimation on tiny 64x36 GPU luma thumbnail
        if (stabilizer.getMode() != OpticalStabilizer.MODE_OFF) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, thumbFbo);
            GLES20.glViewport(0, 0, OpticalStabilizer.THUMB_W, OpticalStabilizer.THUMB_H);
            drawQuad(
                    lumaProgram, lumaPosLoc, lumaTexLoc,
                    lumaPosMatLoc, lumaTexMatLoc, lumaZoomLoc, lumaShiftLoc,
                    -1, COLOR_STD,
                    identityMatrix, 1.0f, 0.0f, 0.0f
            );
            thumbBuffer.position(0);
            GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4);
            GLES20.glReadPixels(
                    0, 0, OpticalStabilizer.THUMB_W, OpticalStabilizer.THUMB_H,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, thumbBuffer
            );
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            stabilizer.processThumbnail(thumbBuffer);
        }

        float zoom = stabilizer.getZoom();
        float shiftU = stabilizer.getShiftU();
        float shiftV = stabilizer.getShiftV();

        // 2. Render stabilized frame to hardware MediaCodec encoder surface (1920x1080 exact 1:1)
        if (encoderActive && encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
                GLES20.glViewport(0, 0, encoderWidth, encoderHeight);
                drawQuad(
                        mainProgram, mainPosLoc, mainTexLoc,
                        mainPosMatLoc, mainTexMatLoc, mainZoomLoc, mainShiftLoc,
                        mainColorModeLoc, colorMode,
                        encoderRotMatrix, zoom, shiftU, shiftV
                );
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, timestampNs);
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface);
            }
        }

        // 3. Render exact same stabilized frame to portrait SurfaceView preview
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            if (EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                GLES20.glViewport(0, 0, previewWidth, previewHeight);
                drawQuad(
                        mainProgram, mainPosLoc, mainTexLoc,
                        mainPosMatLoc, mainTexMatLoc, mainZoomLoc, mainShiftLoc,
                        mainColorModeLoc, colorMode,
                        previewRotMatrix, zoom, shiftU, shiftV
                );
                EGL14.eglSwapBuffers(eglDisplay, previewEglSurface);
            }
        }

        // Throttle live UI readout updates (~5 Hz)
        if (shiftListener != null) {
            long now = System.currentTimeMillis();
            if (now - lastUiNotifyMs > 200) {
                lastUiNotifyMs = now;
                shiftListener.onStabilizerShift(shiftU, shiftV);
            }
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
            int colorModeLoc,
            int modeValue,
            float[] posMatrix,
            float zoom,
            float shiftU,
            float shiftV
    ) {
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);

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
        if (colorModeLoc >= 0) {
            GLES20.glUniform1i(colorModeLoc, modeValue);
        }

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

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
        mainPosMatLoc = GLES20.glGetUniformLocation(mainProgram, "uPosMatrix");
        mainTexMatLoc = GLES20.glGetUniformLocation(mainProgram, "uTexMatrix");
        mainZoomLoc = GLES20.glGetUniformLocation(mainProgram, "uZoom");
        mainShiftLoc = GLES20.glGetUniformLocation(mainProgram, "uShift");
        mainColorModeLoc = GLES20.glGetUniformLocation(mainProgram, "uColorMode");

        lumaProgram = linkProgram(VERTEX_SHADER, LUMA_FRAGMENT_SHADER);
        lumaPosLoc = GLES20.glGetAttribLocation(lumaProgram, "aPosition");
        lumaTexLoc = GLES20.glGetAttribLocation(lumaProgram, "aTexCoord");
        lumaPosMatLoc = GLES20.glGetUniformLocation(lumaProgram, "uPosMatrix");
        lumaTexMatLoc = GLES20.glGetUniformLocation(lumaProgram, "uTexMatrix");
        lumaZoomLoc = GLES20.glGetUniformLocation(lumaProgram, "uZoom");
        lumaShiftLoc = GLES20.glGetUniformLocation(lumaProgram, "uShift");

        // External OES texture for zero-copy Camera2 input
        int[] texIds = new int[2];
        GLES20.glGenTextures(2, texIds, 0);
        oesTexId = texIds[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        // Offscreen 64x36 RGBA FBO for fast optical motion estimation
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
            if (oesTexId != 0 || thumbTexId != 0) {
                GLES20.glDeleteTextures(2, new int[]{oesTexId, thumbTexId}, 0);
                oesTexId = 0;
                thumbTexId = 0;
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
