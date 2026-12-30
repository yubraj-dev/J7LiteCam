package com.j7lite.cam;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Ultra-lightweight Pro Video camera for Samsung Galaxy J7 Prime (SM-G610F, Android 8.1 LIMITED).
 *
 * Pipeline:
 *   Camera2 -> SurfaceTexture -> OpenGL ES 2.0 Optical Stabilizer (no gyroscope needed!)
 *     -> stabilized portrait SurfaceView preview
 *     -> zero-copy hardware MediaCodec H.264 -> MediaMuxer MP4
 *
 * Because Camera2 always targets the GL SurfaceTexture, pressing REC/STOP never tears down the
 * camera session—recording starts and stops instantly with zero viewfinder glitch.
 */
public final class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 2001;
    private static final int TARGET_FPS = 30;

    private static final int[][] RESOLUTIONS = {
            {1920, 1080},
            {1280, 720}
    };
    private static final int[] BITRATES_MBPS = {17, 25, 30, 40};
    private static final int[] PROC_MODES = {
            CameraMetadata.NOISE_REDUCTION_MODE_OFF,
            CameraMetadata.NOISE_REDUCTION_MODE_FAST,
            CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY
    };
    private static final int[] STAB_MODES = {
            OpticalStabilizer.MODE_OFF,
            OpticalStabilizer.MODE_SOFT,
            OpticalStabilizer.MODE_MAX
    };
    private static final int[] COLOR_MODES = {
            GlVideoPipeline.COLOR_STD,
            GlVideoPipeline.COLOR_FLAT,
            GlVideoPipeline.COLOR_LOG
    };
    private static final int ASPECT_AUTO = 0;
    private static final int ASPECT_16_9 = 1;
    private static final int ASPECT_9_16 = 2;

    private SurfaceView previewSurface;
    private TextView statusText;
    private TextView infoText;
    private ScrollView infoPanel;
    private TextView metricsText;
    private LinearLayout evRow;
    private TextView evLabel;
    private SeekBar evSeekBar;
    private Button resButton;
    private Button bitrateButton;
    private Button nrButton;
    private Button edgeButton;
    private Button stabButton;
    private Button aeLockButton;
    private Button afLockButton;
    private Button rotButton;
    private Button colorButton;
    private Button recButton;

    private CameraManager cameraManager;
    private CameraVideoInfo videoInfo;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CaptureRequest.Builder activeRequestBuilder;

    private final GlVideoPipeline glPipeline = new GlVideoPipeline();
    private Surface glInputSurface;
    private VideoRecorder recorder;
    private final Object recorderLock = new Object();

    private HandlerThread bgThread;
    private Handler bgHandler;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Semaphore cameraOpenCloseLock = new Semaphore(1);

    private volatile boolean surfaceReady = false;
    private volatile boolean isRecording = false;
    private volatile boolean isTransitioning = false;
    private long recStartMs = 0L;

    // Video tuning state
    private int resIndex = 0;      // 1080p default
    private int bitrateIndex = 2;  // 30 Mbps default (OMX.Exynos.AVC.Encoder max is 40 Mbps)
    private int nrModeIndex = 0;   // OFF default (no waxy smoothing)
    private int edgeModeIndex = 0; // OFF default (no halo sharpening)
    private int stabModeIndex = 1; // SOFT optical stabilizer ON by default
    private int colorModeIndex = 0; // STD default (tap top bar to switch FLAT / LOG)
    private int aspectMode = ASPECT_AUTO; // Auto-detects 16:9 landscape vs 9:16 portrait via accelerometer
    private volatile int deviceOrientDeg = 0; // Snapped to 0, 90, 180, 270
    private OrientationEventListener orientationListener;
    private boolean aeLocked = false;
    private boolean afLocked = false;
    private int evIndex = 0;       // actual Camera2 EV compensation step index

    private final Runnable recTimerRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRecording || recorder == null) {
                return;
            }
            long elapsedSec = Math.max(0L, (SystemClock.elapsedRealtime() - recStartMs) / 1000L);
            long mins = elapsedSec / 60L;
            long secs = elapsedSec % 60L;
            double mb = recorder.getBytesWritten() / (1024.0 * 1024.0);
            double mbps = elapsedSec > 0 ? (recorder.getBytesWritten() * 8.0) / (elapsedSec * 1_000_000.0) : 0.0;
            String audioTag = recorder.hasAudio() ? "MIC" : "NO-MIC";
            metricsText.setText(String.format(
                    Locale.US,
                    "REC %02d:%02d | %.1fMB | %.1fMbps | %s | %s | %s",
                    mins, secs, mb, mbps,
                    GlVideoPipeline.colorModeLabel(COLOR_MODES[colorModeIndex]),
                    glPipeline.getStabilizerLabel(),
                    audioTag
            ));
            uiHandler.postDelayed(this, 500);
        }
    };

    private final SurfaceHolder.Callback surfaceCallback = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            surfaceReady = true;
            if (glInputSurface != null) {
                adjustPreviewAspect();
            }
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (glInputSurface != null) {
                glPipeline.setPreviewSurface(holder.getSurface(), width, height);
            }
            if (cameraDevice == null && hasCameraAndStoragePermissions()) {
                tryOpenCamera();
            }
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            surfaceReady = false;
            glPipeline.clearPreviewSurfaceSync();
        }
    };

    private final CameraDevice.StateCallback cameraStateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            cameraOpenCloseLock.release();
            cameraDevice = camera;
            startCameraSession();
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            cameraOpenCloseLock.release();
            camera.close();
            cameraDevice = null;
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            cameraOpenCloseLock.release();
            camera.close();
            cameraDevice = null;
            updateStatus("Camera error: " + error);
        }
    };

    @SuppressLint("ClickableViewAccessibility")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        previewSurface = findViewById(R.id.previewSurface);
        statusText = findViewById(R.id.statusText);
        infoText = findViewById(R.id.infoText);
        infoPanel = findViewById(R.id.infoPanel);
        metricsText = findViewById(R.id.metricsText);
        evRow = findViewById(R.id.evRow);
        evLabel = findViewById(R.id.evLabel);
        evSeekBar = findViewById(R.id.evSeekBar);
        resButton = findViewById(R.id.resButton);
        bitrateButton = findViewById(R.id.bitrateButton);
        nrButton = findViewById(R.id.nrButton);
        edgeButton = findViewById(R.id.edgeButton);
        stabButton = findViewById(R.id.stabButton);
        aeLockButton = findViewById(R.id.aeLockButton);
        afLockButton = findViewById(R.id.afLockButton);
        rotButton = findViewById(R.id.rotButton);
        colorButton = findViewById(R.id.colorButton);
        recButton = findViewById(R.id.recButton);
        Button infoButton = findViewById(R.id.infoButton);

        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        previewSurface.getHolder().addCallback(surfaceCallback);

        glPipeline.setStabilizerMode(STAB_MODES[stabModeIndex]);
        glPipeline.setColorMode(COLOR_MODES[colorModeIndex]);
        glPipeline.setPreviewRotation(0);

        orientationListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int orientation) {
                if (orientation == OrientationEventListener.ORIENTATION_UNKNOWN) {
                    return;
                }
                int snapped;
                if (orientation >= 315 || orientation < 45) {
                    snapped = 0;
                } else if (orientation < 135) {
                    snapped = 90;
                } else if (orientation < 225) {
                    snapped = 180;
                } else {
                    snapped = 270;
                }
                if (snapped != deviceOrientDeg) {
                    deviceOrientDeg = snapped;
                    if (!isRecording) {
                        uiHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                updateControlLabels();
                            }
                        });
                    }
                }
            }
        };
        glPipeline.setShiftListener(new GlVideoPipeline.ShiftListener() {
            @Override
            public void onStabilizerShift(final float shiftU, final float shiftV) {
                if (isRecording || isTransitioning || glPipeline.getStabilizerMode() == OpticalStabilizer.MODE_OFF) {
                    return;
                }
                final int pxX = Math.round(shiftU * RESOLUTIONS[resIndex][1]);
                final int pxY = Math.round(shiftV * RESOLUTIONS[resIndex][0]);
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isRecording && !isTransitioning) {
                            metricsText.setText(String.format(
                                    Locale.US,
                                    "STAB:%s active (%+d, %+d px) | Tap to focus",
                                    glPipeline.getStabilizerLabel(), pxX, pxY
                            ));
                        }
                    }
                });
            }
        });

        previewSurface.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (event.getAction() == MotionEvent.ACTION_DOWN) {
                    handleTapToFocus(event.getX(), event.getY(), v.getWidth(), v.getHeight());
                    return true;
                }
                return false;
            }
        });

        infoButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (infoPanel.getVisibility() == View.VISIBLE) {
                    infoPanel.setVisibility(View.GONE);
                } else {
                    String base = videoInfo != null ? videoInfo.report : "Camera loading...";
                    infoText.setText(base + "\n" + glPipeline.getDiagnostics());
                    infoPanel.setVisibility(View.VISIBLE);
                }
            }
        });

        rotButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning) {
                    return;
                }
                aspectMode = (aspectMode + 1) % 3;
                updateControlLabels();
                if (aspectMode == ASPECT_AUTO) {
                    metricsText.setText("Export ratio: AUTO (turn phone sideways for 16:9)");
                } else if (aspectMode == ASPECT_16_9) {
                    metricsText.setText("Export ratio locked: 16:9 landscape");
                } else {
                    metricsText.setText("Export ratio locked: 9:16 portrait");
                }
            }
        });

        colorButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                colorModeIndex = (colorModeIndex + 1) % COLOR_MODES.length;
                int mode = COLOR_MODES[colorModeIndex];
                glPipeline.setColorMode(mode);
                updateControlLabels();
                if (!isRecording) {
                    if (mode == GlVideoPipeline.COLOR_LOG) {
                        metricsText.setText("LOG active (tip: use 50M/70M + NR:OFF + SH:OFF for grading)");
                    } else if (mode == GlVideoPipeline.COLOR_FLAT) {
                        metricsText.setText("FLAT profile active (soft contrast for easy grading)");
                    } else {
                        metricsText.setText("STD (Rec.709) color profile active");
                    }
                }
            }
        });

        resButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning) {
                    return;
                }
                int nextIdx = (resIndex + 1) % RESOLUTIONS.length;
                if (videoInfo != null && !videoInfo.supportsMediaCodecSize(RESOLUTIONS[nextIdx][0], RESOLUTIONS[nextIdx][1])) {
                    metricsText.setText(RESOLUTIONS[nextIdx][1] + "p not supported by encoder");
                    return;
                }
                resIndex = nextIdx;
                updateControlLabels();
                adjustPreviewAspect();
                if (bgHandler != null && cameraDevice != null) {
                    final int targetW = RESOLUTIONS[resIndex][0];
                    final int targetH = RESOLUTIONS[resIndex][1];
                    bgHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            glPipeline.updateCaptureSizeSync(targetW, targetH);
                            startCameraSession();
                        }
                    });
                }
            }
        });

        bitrateButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning) {
                    return;
                }
                bitrateIndex = (bitrateIndex + 1) % BITRATES_MBPS.length;
                updateControlLabels();
            }
        });

        nrButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                nrModeIndex = nextSupportedModeIndex(nrModeIndex, true);
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        edgeButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                edgeModeIndex = nextSupportedModeIndex(edgeModeIndex, false);
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        stabButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stabModeIndex = (stabModeIndex + 1) % STAB_MODES.length;
                glPipeline.setStabilizerMode(STAB_MODES[stabModeIndex]);
                updateControlLabels();
                pushRepeatingSettings();
                if (!isRecording && STAB_MODES[stabModeIndex] == OpticalStabilizer.MODE_OFF) {
                    metricsText.setText("Stabilizer OFF (full uncropped view)");
                }
            }
        });

        aeLockButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (videoInfo == null || !videoInfo.supportsAeLock) {
                    metricsText.setText("AE Lock not supported");
                    return;
                }
                aeLocked = !aeLocked;
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        afLockButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                afLocked = !afLocked;
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        evSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser || videoInfo == null || videoInfo.evRange == null) {
                    return;
                }
                evIndex = videoInfo.evRange.getLower() + progress;
                updateEvLabel();
                pushRepeatingSettings();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        recButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isTransitioning || bgHandler == null) {
                    return;
                }
                if (!isRecording) {
                    bgHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            beginRecording();
                        }
                    });
                } else {
                    bgHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            endRecording();
                        }
                    });
                }
            }
        });

        updateControlLabels();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (orientationListener != null && orientationListener.canDetectOrientation()) {
            orientationListener.enable();
        }
        startBackgroundThread();
        if (hasCameraAndStoragePermissions()) {
            initGlAndOpenIfReady();
        } else {
            requestRequiredPermissions();
        }
    }

    @Override
    protected void onPause() {
        if (orientationListener != null) {
            orientationListener.disable();
        }
        uiHandler.removeCallbacks(recTimerRunnable);
        closeCamera();
        stopBackgroundThread();
        endRecordingSync();
        glPipeline.release();
        glInputSurface = null;
        super.onPause();
    }

    private void initGlAndOpenIfReady() {
        if (glInputSurface == null) {
            try {
                glInputSurface = glPipeline.start(RESOLUTIONS[resIndex][0], RESOLUTIONS[resIndex][1]);
            } catch (RuntimeException e) {
                updateStatus("GL init failed: " + e.getMessage());
                return;
            }
        }
        if (surfaceReady && previewSurface.getWidth() > 0 && previewSurface.getHeight() > 0) {
            glPipeline.setPreviewSurface(
                    previewSurface.getHolder().getSurface(),
                    previewSurface.getWidth(),
                    previewSurface.getHeight()
            );
            tryOpenCamera();
        }
    }

    private boolean hasCameraAndStoragePermissions() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private boolean hasAudioPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRequiredPermissions() {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.CAMERA);
        perms.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        requestPermissions(perms.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_PERMISSIONS) {
            if (hasCameraAndStoragePermissions()) {
                initGlAndOpenIfReady();
            } else {
                updateStatus(getString(R.string.grant_permission));
                Toast.makeText(this, R.string.grant_permission, Toast.LENGTH_LONG).show();
            }
        }
    }

    private void startBackgroundThread() {
        if (bgThread != null) {
            return;
        }
        bgThread = new HandlerThread("J7VideoBg");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
    }

    private void stopBackgroundThread() {
        if (bgThread == null) {
            return;
        }
        bgThread.quitSafely();
        try {
            bgThread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            bgThread = null;
            bgHandler = null;
        }
    }

    private void tryOpenCamera() {
        if (cameraManager == null || !hasCameraAndStoragePermissions() || !surfaceReady || bgHandler == null) {
            return;
        }
        if (cameraDevice != null || glInputSurface == null) {
            return;
        }

        boolean lockAcquired = false;
        try {
            String cameraId = chooseBackCameraId();
            if (cameraId == null) {
                updateStatus("No camera found");
                return;
            }

            CameraCharacteristics chars = cameraManager.getCameraCharacteristics(cameraId);
            videoInfo = CameraVideoInfo.inspect(this, cameraId, chars);
            glPipeline.setPreviewRotation(0);

            nrModeIndex = findPreferredModeIndex(true);
            edgeModeIndex = findPreferredModeIndex(false);

            if (!videoInfo.supportsMediaCodecSize(RESOLUTIONS[resIndex][0], RESOLUTIONS[resIndex][1])) {
                resIndex = 1;
            }
            glPipeline.updateCaptureSizeSync(RESOLUTIONS[resIndex][0], RESOLUTIONS[resIndex][1]);

            final String report = videoInfo.report;
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    infoText.setText(report + "\n" + glPipeline.getDiagnostics());
                    configureEvSlider();
                    updateControlLabels();
                    adjustPreviewAspect();
                }
            });

            if (!cameraOpenCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                updateStatus("Timeout waiting to lock camera");
                return;
            }
            lockAcquired = true;
            cameraManager.openCamera(cameraId, cameraStateCallback, bgHandler);
        } catch (CameraAccessException | SecurityException | InterruptedException e) {
            if (lockAcquired) {
                cameraOpenCloseLock.release();
            }
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            updateStatus("Failed to open camera: " + e.getMessage());
        }
    }

    private void configureEvSlider() {
        if (videoInfo == null || videoInfo.evRange == null) {
            evRow.setVisibility(View.GONE);
            return;
        }
        int min = videoInfo.evRange.getLower();
        int max = videoInfo.evRange.getUpper();
        if (max <= min) {
            evRow.setVisibility(View.GONE);
            return;
        }
        evRow.setVisibility(View.VISIBLE);
        evSeekBar.setMax(max - min);
        evIndex = Math.max(min, Math.min(max, 0));
        evSeekBar.setProgress(evIndex - min);
        updateEvLabel();
    }

    private void updateEvLabel() {
        if (videoInfo == null || videoInfo.evStep == null) {
            evLabel.setText("EV 0.0");
            return;
        }
        float evValue = evIndex * videoInfo.evStep.floatValue();
        evLabel.setText(String.format(Locale.US, "EV %+.1f", evValue));
    }

    private void adjustPreviewAspect() {
        View parent = (View) previewSurface.getParent();
        int parentW = parent.getWidth();
        int parentH = parent.getHeight();
        if (parentW <= 0 || parentH <= 0) {
            return;
        }
        // On SM-G610F, SurfaceTexture delivers upright 9:16 portrait preview at 0 deg.
        int contentW = RESOLUTIONS[resIndex][1];
        int contentH = RESOLUTIONS[resIndex][0];
        float scale = Math.min((float) parentW / contentW, (float) parentH / contentH);
        int targetW = Math.round(contentW * scale);
        int targetH = Math.round(contentH * scale);

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) previewSurface.getLayoutParams();
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW;
            lp.height = targetH;
            lp.gravity = Gravity.CENTER;
            previewSurface.setLayoutParams(lp);
        }
    }

    private void startCameraSession() {
        if (cameraDevice == null || glInputSurface == null || bgHandler == null) {
            return;
        }
        closeCaptureSession();
        try {
            activeRequestBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            activeRequestBuilder.addTarget(glInputSurface);
            applyTuningToBuilder(activeRequestBuilder);

            cameraDevice.createCaptureSession(Arrays.asList(glInputSurface),
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (cameraDevice == null) {
                                return;
                            }
                            captureSession = session;
                            pushRepeatingSettings();
                            updateStatus(buildStatusLine());
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            updateStatus("Camera session failed");
                        }
                    }, bgHandler);
        } catch (CameraAccessException e) {
            updateStatus("Session error: " + e.getMessage());
        }
    }

    private void beginRecording() {
        if (cameraDevice == null || glInputSurface == null || isRecording || isTransitioning) {
            return;
        }
        isTransitioning = true;
        setUiTransitionState(true, "Starting stabilized H.264 encoder...");

        int w = RESOLUTIONS[resIndex][0];
        int h = RESOLUTIONS[resIndex][1];
        int bitrateBps = BITRATES_MBPS[bitrateIndex] * 1_000_000;
        if (videoInfo != null && videoInfo.encoderBitrateRange != null) {
            bitrateBps = Math.min(bitrateBps, videoInfo.encoderBitrateRange.getUpper());
        }
        int effectiveDeg = getEffectiveOrientationDeg();
        int encRot = computeEncoderRotationDeg(effectiveDeg);
        int orientation = computeMuxerOrientationHint(effectiveDeg);
        boolean withAudio = hasAudioPermission();

        VideoRecorder newRecorder = new VideoRecorder(this, w, h, TARGET_FPS, bitrateBps, orientation, withAudio);
        Surface recSurface;
        try {
            recSurface = newRecorder.prepare();
        } catch (IOException | RuntimeException e) {
            newRecorder.abort();
            isTransitioning = false;
            setUiTransitionState(false, "Encoder error: " + e.getMessage());
            return;
        }

        synchronized (recorderLock) {
            recorder = newRecorder;
            recorder.startDrainThreads();
        }
        // Attach encoder surface with exact 1:1 rotation matching SM-G610F TexMat — zero stretch!
        glPipeline.attachEncoderSurface(recSurface, w, h, encRot);

        isRecording = true;
        isTransitioning = false;
        recStartMs = SystemClock.elapsedRealtime();

        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                recButton.setText(R.string.rec_stop);
                recButton.setBackgroundColor(0xFF424242);
                resButton.setEnabled(false);
                bitrateButton.setEnabled(false);
                rotButton.setEnabled(false);
                resButton.setAlpha(0.45f);
                bitrateButton.setAlpha(0.45f);
                rotButton.setAlpha(0.45f);
                recButton.setEnabled(true);
                statusText.setText(buildStatusLine());
                uiHandler.post(recTimerRunnable);
            }
        });
    }

    private void endRecording() {
        if (!isRecording || isTransitioning) {
            return;
        }
        isTransitioning = true;
        uiHandler.removeCallbacks(recTimerRunnable);
        setUiTransitionState(true, "Finalizing MP4...");

        // Detach encoder EGLSurface first so GL stops swapping frames before EOS.
        glPipeline.detachEncoderSurfaceSync();

        String err = null;
        String savedPath = "";
        long mbFrames = 0;
        double mb = 0;
        VideoRecorder finished;
        synchronized (recorderLock) {
            finished = recorder;
            recorder = null;
        }
        if (finished != null) {
            err = finished.stopAndFinalize();
            savedPath = finished.getDisplayPath();
            mbFrames = finished.getVideoFramesWritten();
            mb = finished.getBytesWritten() / (1024.0 * 1024.0);
        }
        isRecording = false;
        isTransitioning = false;

        final String msg = err != null
                ? "Error: " + err
                : String.format(Locale.US, "Saved %s (%.1f MB, %d frames)", savedPath, mb, mbFrames);
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                recButton.setText(R.string.rec_start);
                recButton.setBackgroundColor(0xFFE53935);
                resButton.setEnabled(true);
                bitrateButton.setEnabled(true);
                rotButton.setEnabled(true);
                resButton.setAlpha(1.0f);
                bitrateButton.setAlpha(1.0f);
                rotButton.setAlpha(1.0f);
                recButton.setEnabled(true);
                metricsText.setText(msg);
            }
        });
    }

    private void endRecordingSync() {
        uiHandler.removeCallbacks(recTimerRunnable);
        glPipeline.detachEncoderSurfaceSync();
        VideoRecorder finished;
        synchronized (recorderLock) {
            finished = recorder;
            recorder = null;
        }
        if (finished != null) {
            finished.stopAndFinalize();
        }
        isRecording = false;
        isTransitioning = false;
    }

    private void applyTuningToBuilder(CaptureRequest.Builder builder) {
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);

        if (videoInfo != null) {
            Range<Integer> fpsRange = videoInfo.chooseBestFpsRange(TARGET_FPS);
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);

            if (videoInfo.supportsAeLock) {
                builder.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked);
            }

            if (videoInfo.evRange != null) {
                int clamped = Math.max(videoInfo.evRange.getLower(), Math.min(videoInfo.evRange.getUpper(), evIndex));
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped);
            }

            int nrMode = PROC_MODES[nrModeIndex];
            if (videoInfo.supportsNrMode(nrMode)) {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, nrMode);
            }

            int edgeMode = PROC_MODES[edgeModeIndex];
            if (videoInfo.supportsEdgeMode(edgeMode)) {
                builder.set(CaptureRequest.EDGE_MODE, edgeMode);
            }

            // Enable Camera2 HAL EIS as well if the device happens to advertise it
            if (videoInfo.supportsEis) {
                boolean halEis = STAB_MODES[stabModeIndex] != OpticalStabilizer.MODE_OFF;
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        halEis ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            }
        }

        builder.set(CaptureRequest.CONTROL_AF_MODE,
                afLocked ? CaptureRequest.CONTROL_AF_MODE_OFF
                        : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
    }

    private void pushRepeatingSettings() {
        if (bgHandler == null) {
            return;
        }
        bgHandler.post(new Runnable() {
            @Override
            public void run() {
                if (captureSession == null || activeRequestBuilder == null) {
                    return;
                }
                applyTuningToBuilder(activeRequestBuilder);
                try {
                    captureSession.setRepeatingRequest(activeRequestBuilder.build(), null, bgHandler);
                } catch (CameraAccessException | IllegalStateException ignored) {
                }
            }
        });
    }

    private void handleTapToFocus(final float x, final float y, final int viewW, final int viewH) {
        if (videoInfo == null || videoInfo.activeArray == null || bgHandler == null) {
            return;
        }
        if (videoInfo.maxAfRegions <= 0 && videoInfo.maxAeRegions <= 0) {
            return;
        }
        if (viewW <= 0 || viewH <= 0) {
            return;
        }

        final Rect sensor = videoInfo.activeArray;
        float normX = y / (float) viewH;
        float normY = 1.0f - (x / (float) viewW);
        int cx = sensor.left + Math.round(normX * sensor.width());
        int cy = sensor.top + Math.round(normY * sensor.height());
        int halfSize = Math.min(sensor.width(), sensor.height()) / 10;

        int left = Math.max(sensor.left, cx - halfSize);
        int top = Math.max(sensor.top, cy - halfSize);
        int right = Math.min(sensor.right, cx + halfSize);
        int bottom = Math.min(sensor.bottom, cy + halfSize);
        final MeteringRectangle rect = new MeteringRectangle(
                left, top, Math.max(1, right - left), Math.max(1, bottom - top),
                MeteringRectangle.METERING_WEIGHT_MAX
        );

        afLocked = false;
        updateControlLabels();
        metricsText.setText("Focusing...");

        bgHandler.post(new Runnable() {
            @Override
            public void run() {
                if (captureSession == null || activeRequestBuilder == null) {
                    return;
                }
                try {
                    if (videoInfo.maxAfRegions > 0) {
                        activeRequestBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, new MeteringRectangle[]{rect});
                    }
                    if (videoInfo.maxAeRegions > 0) {
                        activeRequestBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, new MeteringRectangle[]{rect});
                    }
                    activeRequestBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                    activeRequestBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                    captureSession.capture(activeRequestBuilder.build(), null, bgHandler);

                    activeRequestBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    captureSession.setRepeatingRequest(activeRequestBuilder.build(), null, bgHandler);
                    uiHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isRecording) {
                                metricsText.setText("Focus/metering updated");
                            }
                        }
                    });
                } catch (CameraAccessException | IllegalStateException ignored) {
                }
            }
        });
    }

    private int findPreferredModeIndex(boolean isNr) {
        for (int i = 0; i < PROC_MODES.length; i++) {
            boolean ok = isNr ? videoInfo.supportsNrMode(PROC_MODES[i]) : videoInfo.supportsEdgeMode(PROC_MODES[i]);
            if (ok) {
                return i;
            }
        }
        return 1;
    }

    private int nextSupportedModeIndex(int current, boolean isNr) {
        if (videoInfo == null) {
            return current;
        }
        for (int step = 1; step <= PROC_MODES.length; step++) {
            int idx = (current + step) % PROC_MODES.length;
            boolean ok = isNr ? videoInfo.supportsNrMode(PROC_MODES[idx]) : videoInfo.supportsEdgeMode(PROC_MODES[idx]);
            if (ok) {
                return idx;
            }
        }
        return current;
    }

    private void updateControlLabels() {
        resButton.setText(RESOLUTIONS[resIndex][1] + "p");
        bitrateButton.setText(BITRATES_MBPS[bitrateIndex] + "M");
        nrButton.setText("NR:" + modeLabel(PROC_MODES[nrModeIndex]));
        edgeButton.setText("SH:" + modeLabel(PROC_MODES[edgeModeIndex]));
        stabButton.setText("STAB:" + glPipeline.getStabilizerLabel());
        rotButton.setText(getAspectBadgeText());
        int rotBg = (aspectMode == ASPECT_AUTO && isCurrentOrientationLandscape())
                ? 0xCC00838F
                : (aspectMode == ASPECT_16_9 ? 0xCC1565C0 : (aspectMode == ASPECT_9_16 ? 0xCC6A1B9A : 0x44FFFFFF));
        rotButton.setBackgroundColor(rotBg);
        colorButton.setText(GlVideoPipeline.colorModeLabel(COLOR_MODES[colorModeIndex]));
        aeLockButton.setText(aeLocked ? "AE:LOCK" : "AE:AUTO");
        afLockButton.setText(afLocked ? "AF:LOCK" : "AF:CONT");

        int colorBg = COLOR_MODES[colorModeIndex] == GlVideoPipeline.COLOR_LOG
                ? 0xCC6A1B9A
                : (COLOR_MODES[colorModeIndex] == GlVideoPipeline.COLOR_FLAT ? 0xCC00838F : 0x44FFFFFF);
        colorButton.setBackgroundColor(colorBg);

        aeLockButton.setBackgroundColor(aeLocked ? 0xCCF57C00 : 0x44FFFFFF);
        afLockButton.setBackgroundColor(afLocked ? 0xCCF57C00 : 0x44FFFFFF);
        int stabColor = STAB_MODES[stabModeIndex] == OpticalStabilizer.MODE_MAX
                ? 0xCC1565C0
                : (STAB_MODES[stabModeIndex] == OpticalStabilizer.MODE_SOFT ? 0xCC2E7D32 : 0x33FFFFFF);
        stabButton.setBackgroundColor(stabColor);
        statusText.setText(buildStatusLine());
    }

    private String buildStatusLine() {
        return String.format(
                Locale.US,
                "%dp | %dM | %s | %s",
                RESOLUTIONS[resIndex][1], BITRATES_MBPS[bitrateIndex],
                GlVideoPipeline.colorModeLabel(COLOR_MODES[colorModeIndex]),
                glPipeline.getStabilizerLabel()
        );
    }

    private static String modeLabel(int mode) {
        switch (mode) {
            case CameraMetadata.NOISE_REDUCTION_MODE_OFF:
                return "OFF";
            case CameraMetadata.NOISE_REDUCTION_MODE_FAST:
                return "FAST";
            case CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY:
                return "HIGH";
            default:
                return String.valueOf(mode);
        }
    }

    private boolean isCurrentOrientationLandscape() {
        return deviceOrientDeg == 90 || deviceOrientDeg == 270;
    }

    private String getAspectBadgeText() {
        if (aspectMode == ASPECT_16_9) {
            return "16:9";
        }
        if (aspectMode == ASPECT_9_16) {
            return "9:16";
        }
        return isCurrentOrientationLandscape() ? "A·16:9" : "A·9:16";
    }

    private int getEffectiveOrientationDeg() {
        if (aspectMode == ASPECT_16_9) {
            return (deviceOrientDeg == 90) ? 90 : 270;
        }
        if (aspectMode == ASPECT_9_16) {
            return (deviceOrientDeg == 180) ? 180 : 0;
        }
        return deviceOrientDeg;
    }

    /**
     * Exact verified mapping for SM-G610F TexMat [0,-1,-1,0 | 1,1,0,1] into 1920x1080 encoder:
     *   deg =   0 (9:16 portrait upright)      -> encRot = -90, hint = 270 -> player 1080x1920 upright
     *   deg =  90 (16:9 landscape, left up)    -> encRot = -90, hint =   0 -> player 1920x1080 upright
     *   deg = 180 (9:16 portrait upside-down)  -> encRot = -90, hint =  90 -> player 1080x1920 upright
     *   deg = 270 (16:9 landscape, right up)   -> encRot = +90, hint =   0 -> player 1920x1080 upright
     * Always maps the 1920px sensor axis onto encoderX(1920) and 1080px onto encoderY(1080) (1.000:1.000).
     */
    private static int computeEncoderRotationDeg(int effectiveDeg) {
        return (effectiveDeg == 270) ? 90 : -90;
    }

    private static int computeMuxerOrientationHint(int effectiveDeg) {
        switch (effectiveDeg) {
            case 0:
                return 270;
            case 180:
                return 90;
            default:
                return 0; // 90 and 270 are already baked upright into 1920x1080 pixels!
        }
    }

    private String chooseBackCameraId() throws CameraAccessException {
        String[] ids = cameraManager.getCameraIdList();
        for (String id : ids) {
            CameraCharacteristics chars = cameraManager.getCameraCharacteristics(id);
            Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
            if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id;
            }
        }
        return ids.length > 0 ? ids[0] : null;
    }

    private void closeCaptureSession() {
        if (captureSession != null) {
            try {
                captureSession.stopRepeating();
            } catch (CameraAccessException | IllegalStateException ignored) {
            }
            try {
                captureSession.close();
            } catch (IllegalStateException ignored) {
            }
            captureSession = null;
        }
    }

    private void closeCamera() {
        try {
            cameraOpenCloseLock.acquire();
            closeCaptureSession();
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            cameraOpenCloseLock.release();
        }
    }

    private void updateStatus(final String text) {
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                statusText.setText(text);
            }
        });
    }

    private void setUiTransitionState(final boolean busy, final String msg) {
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                recButton.setEnabled(!busy);
                metricsText.setText(msg);
            }
        });
    }
}
