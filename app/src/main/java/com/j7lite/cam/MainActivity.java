package com.j7lite.cam;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaActionSound;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Range;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight zero-dependency Pro Video & Photo camera.
 * Works cleanly on both older LIMITED devices (Samsung SM-G610F, Android 8.1)
 * and modern LEVEL_3 devices (Xiaomi 25062RN2DA, Android 16).
 */
public final class MainActivity extends Activity implements SensorEventListener {
    private static final int REQ_PERMISSIONS = 2001;
    private static final int REQ_IMPORT_LUT = 2002;
    private static final long LOW_STORAGE_WARN_BYTES = 500L * 1024L * 1024L;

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
    private static final int[] AWB_CANDIDATES = {
            CaptureRequest.CONTROL_AWB_MODE_AUTO,
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT,
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT,
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT,
            CaptureRequest.CONTROL_AWB_MODE_SHADE
    };
    private static final int[] TIMER_OPTIONS = {0, 3, 10};

    private static final int ASPECT_AUTO = 0;
    private static final int ASPECT_16_9 = 1;
    private static final int ASPECT_9_16 = 2;

    private static final int FLASH_OFF = 0;
    private static final int FLASH_AUTO = 1;
    private static final int FLASH_ON = 2;
    private static final int FLASH_TORCH = 3;

    // Views
    private SurfaceView previewSurface;
    private GridOverlayView gridOverlay;
    private TextView statusText;
    private TextView infoText;
    private ScrollView infoPanel;
    private TextView metricsText;

    private Button lensButton;
    private Button flashButton;
    private Button gridButton;
    private Button settingsButton;
    private LinearLayout recIsland;
    private View recDot;
    private TextView recIslandTimer;
    private TextView recIslandMeta;

    private LinearLayout proDrawer;
    private TextView tabImg, tabExp, tabFoc, tabLut, tabAud;
    private LinearLayout panelImg, panelExp, panelFoc, panelLut, panelAud;

    private Button fpsButton, codecButton, edgeButton, colorButton, rotButton;
    private Button rawButton, histToggleButton, horizonToggleButton;

    private LinearLayout evRow, isoRow, shutterRow, mfRow, zoomRow;
    private TextView evLabel, isoLabel, shutterLabel, mfLabel, zoomLabel;
    private TickRulerView evSeekBar, isoSeekBar, shutterSeekBar, mfSeekBar, zoomSeekBar;
    private Button aeLockButton, isoAutoButton, shutter180Button, shutterAutoButton, afLockButton;
    private Button wbButton, zebraButton, peakButton;

    private LinearLayout lutStrip;
    private TextView lutStrengthLabel;
    private TickRulerView lutStrengthSeekBar;
    private Button lutBakeButton, lutDeleteButton;

    private Button audioSourceButton, audioMuteButton;
    private AudioMeterView audioPeakBar;

    private View resButton, bitrateButton, nrButton, lutQuickButton, stabButton;
    private TextView resValueText, bitrateValueText, nrValueText, lutValueText, stabValueText;
    private TextView modeVideoPill, modePhotoPill;
    private Button flipOrPauseButton, timerButton, proButton, ratioQuickButton;
    private FrameLayout recButton;
    private View shutterCore;

    // Hardware & pipeline
    private CamPrefs prefs;
    private CameraManager cameraManager;
    private final List<CameraVideoInfo.CameraEntry> cameraEntries = new ArrayList<>();
    private int currentCameraIdx = 0;
    private CameraVideoInfo videoInfo;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CaptureRequest.Builder activeRequestBuilder;
    private ImageReader jpegReader;
    private ImageReader rawReader;
    private MediaActionSound actionSound;

    private SensorManager sensorManager;
    private Sensor accelSensor;
    private float smoothedRoll = 0f;

    private final GlVideoPipeline glPipeline = new GlVideoPipeline();
    private Surface glInputSurface;
    private VideoRecorder recorder;
    private final Object recorderLock = new Object();

    private HandlerThread bgThread;
    private Handler bgHandler;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Semaphore cameraOpenCloseLock = new Semaphore(1);
    private ScaleGestureDetector scaleDetector;

    // State
    private volatile boolean surfaceReady = false;
    private volatile boolean isRecording = false;
    private volatile boolean isPaused = false;
    private volatile boolean isTransitioning = false;
    private volatile boolean isPhotoBusy = false;
    private long recActiveAccumMs = 0L;
    private long recSegmentStartMs = 0L;
    private int activeCountdown = 0;
    private int activeProTab = 0;

    // Dynamic per-camera options
    private int resIndex = 0;
    private int fpsIndex = 0;
    private int[] bitrateLadder = {17, 25, 30, 40};
    private int bitrateIndex = 2;
    private int nrModeIndex = 0;
    private int edgeModeIndex = 0;
    private int awbModeIndex = 0;
    private int flashMode = FLASH_OFF;

    // Exposure / Focus / Zoom state
    private boolean aeLocked = false;
    private boolean afLocked = false;
    private int evIndex = 0;
    private boolean manualIso = false;
    private int manualIsoValue = 200;
    private boolean manualShutter = false;
    private long manualExposureNs = 16_666_667L;
    private boolean manualFocus = false;
    private float manualFocusDiopters = 0f;
    private float currentZoom = 1.0f;

    // Latest metered AE values (for glitch-free Auto -> Manual transition)
    private volatile int lastMeteredIso = 200;
    private volatile long lastMeteredExposureNs = 16_666_667L;

    // Pending RAW capture matching & JPEG orientation
    private volatile TotalCaptureResult pendingRawResult = null;
    private volatile Image pendingRawImage = null;
    private volatile int lastPhotoOrientationDeg = 90;
    private final Object rawLock = new Object();

    // LUT state
    private final List<LutLoader.LutEntry> lutEntries = new ArrayList<>();
    private LutLoader.LutData activeLutData = null;

    // Orientation
    private volatile int deviceOrientDeg = 0;
    private OrientationEventListener orientationListener;

    private final CameraCaptureSession.CaptureCallback previewMetaCallback =
            new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(
                        CameraCaptureSession session,
                        CaptureRequest request,
                        TotalCaptureResult result
                ) {
                    Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
                    Long exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                    if (iso != null && iso > 0) {
                        lastMeteredIso = iso;
                    }
                    if (exp != null && exp > 0) {
                        lastMeteredExposureNs = exp;
                    }
                }
            };

    private final Runnable recTimerRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRecording || recorder == null) {
                return;
            }
            long totalMs = recActiveAccumMs;
            if (!isPaused) {
                totalMs += Math.max(0L, SystemClock.elapsedRealtime() - recSegmentStartMs);
            }
            long elapsedSec = totalMs / 1000L;
            long mins = elapsedSec / 60L;
            long secs = elapsedSec % 60L;
            double mb = recorder.getBytesWritten() / (1024.0 * 1024.0);
            double mbps = elapsedSec > 0
                    ? (recorder.getBytesWritten() * 8.0) / (elapsedSec * 1_000_000.0)
                    : 0.0;
            String audioTag = !recorder.hasAudio() ? "NO-MIC"
                    : (prefs.audioMuted ? "MUTE" : CamPrefs.audioSourceLabel(prefs.audioSource));
            String timeStr = String.format(Locale.US, "%02d:%02d", mins, secs);
            String prefix = isPaused ? "PAUSED" : "REC";
            if (recIsland != null) {
                recIsland.setVisibility(View.VISIBLE);
                recIslandTimer.setText(timeStr);
                recIslandMeta.setText(String.format(Locale.US, "%.1fMB", mb));
                recDot.setAlpha(isPaused ? 0.35f : ((totalMs / 500L) % 2L == 0L ? 1.0f : 0.35f));
            }
            metricsText.setText(String.format(
                    Locale.US,
                    "%s · %.1f Mbps · %s · %s",
                    prefix, mbps,
                    recorder.getActiveCodecLabel(),
                    audioTag
            ));
            if (audioPeakBar != null) {
                audioPeakBar.setLevel(recorder.getAudioPeak());
            }
            uiHandler.postDelayed(this, 250);
        }
    };

    private final Runnable countdownRunnable = new Runnable() {
        @Override
        public void run() {
            if (activeCountdown <= 0) {
                gridOverlay.setCountdownSeconds(0);
                triggerShutterActionNow();
                return;
            }
            gridOverlay.setCountdownSeconds(activeCountdown);
            activeCountdown--;
            uiHandler.postDelayed(this, 1000L);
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

        prefs = new CamPrefs(this);
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        if (sensorManager != null) {
            accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        }
        try {
            actionSound = new MediaActionSound();
            actionSound.load(MediaActionSound.SHUTTER_CLICK);
        } catch (RuntimeException ignored) {
            actionSound = null;
        }

        bindViews();
        cameraEntries.addAll(CameraVideoInfo.listCameras(cameraManager));
        previewSurface.getHolder().addCallback(surfaceCallback);

        // Apply persisted pipeline options
        glPipeline.setStabilizerMode(prefs.stabMode);
        glPipeline.setColorMode(prefs.colorMode);
        glPipeline.setLutStrength(prefs.lutStrengthPct / 100f);
        glPipeline.setLutBake(prefs.lutBake);
        glPipeline.setShowZebras(prefs.showZebras);
        glPipeline.setShowPeaking(prefs.showPeaking);
        glPipeline.setShowHistogram(prefs.showHistogram);
        glPipeline.setPreviewRotation(0);

        gridOverlay.setGridMode(prefs.gridMode);
        gridOverlay.setFrameGuide(prefs.frameGuide);
        gridOverlay.setShowHorizon(prefs.showHorizon);
        gridOverlay.setShowHistogram(prefs.showHistogram);

        glPipeline.setHistogramListener(new GlVideoPipeline.HistogramListener() {
            @Override
            public void onHistogram(int[] bins, int maxVal) {
                gridOverlay.updateHistogram(bins, maxVal);
            }
        });

        glPipeline.setShiftListener(new GlVideoPipeline.ShiftListener() {
            @Override
            public void onStabilizerShift(final float shiftU, final float shiftV) {
                if (isRecording || isTransitioning || activeCountdown > 0
                        || glPipeline.getStabilizerMode() == OpticalStabilizer.MODE_OFF) {
                    return;
                }
                int[] curRes = getCurrentResolution();
                final int pxX = Math.round(shiftU * curRes[1]);
                final int pxY = Math.round(shiftV * curRes[0]);
                uiHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isRecording && !isTransitioning && activeCountdown == 0) {
                            metricsText.setText(String.format(
                                    Locale.US,
                                    "STAB:%s (%+d,%+dpx) | Tap to focus",
                                    glPipeline.getStabilizerLabel(), pxX, pxY
                            ));
                        }
                    }
                });
            }
        });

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

        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                if (videoInfo == null || videoInfo.maxZoom <= videoInfo.minZoom) {
                    return false;
                }
                setZoom(currentZoom * detector.getScaleFactor());
                return true;
            }
        });

        previewSurface.setOnTouchListener(new View.OnTouchListener() {
            private boolean wasScaling = false;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                scaleDetector.onTouchEvent(event);
                if (scaleDetector.isInProgress()) {
                    wasScaling = true;
                    return true;
                }
                if (event.getAction() == MotionEvent.ACTION_UP) {
                    if (!wasScaling) {
                        handleTapToFocus(event.getX(), event.getY(), v.getWidth(), v.getHeight());
                    }
                    wasScaling = false;
                    return true;
                }
                return event.getAction() == MotionEvent.ACTION_DOWN;
            }
        });

        refreshLutListAndApply(prefs.lutId);
        wireListeners();
        selectProTab(0);
        updateControlLabels();
        checkStorageSpace();
    }

    private void bindViews() {
        previewSurface = findViewById(R.id.previewSurface);
        gridOverlay = findViewById(R.id.gridOverlay);
        statusText = findViewById(R.id.statusText);
        infoText = findViewById(R.id.infoText);
        infoPanel = findViewById(R.id.infoPanel);
        metricsText = findViewById(R.id.metricsText);

        lensButton = findViewById(R.id.lensButton);
        flashButton = findViewById(R.id.flashButton);
        gridButton = findViewById(R.id.gridButton);
        settingsButton = findViewById(R.id.settingsButton);
        recIsland = findViewById(R.id.recIsland);
        recDot = findViewById(R.id.recDot);
        recIslandTimer = findViewById(R.id.recIslandTimer);
        recIslandMeta = findViewById(R.id.recIslandMeta);

        proDrawer = findViewById(R.id.proDrawer);
        tabImg = findViewById(R.id.tabImg);
        tabExp = findViewById(R.id.tabExp);
        tabFoc = findViewById(R.id.tabFoc);
        tabLut = findViewById(R.id.tabLut);
        tabAud = findViewById(R.id.tabAud);
        panelImg = findViewById(R.id.panelImg);
        panelExp = findViewById(R.id.panelExp);
        panelFoc = findViewById(R.id.panelFoc);
        panelLut = findViewById(R.id.panelLut);
        panelAud = findViewById(R.id.panelAud);

        fpsButton = findViewById(R.id.fpsButton);
        codecButton = findViewById(R.id.codecButton);
        edgeButton = findViewById(R.id.edgeButton);
        colorButton = findViewById(R.id.colorButton);
        rotButton = findViewById(R.id.rotButton);
        rawButton = findViewById(R.id.rawButton);
        histToggleButton = findViewById(R.id.histToggleButton);
        horizonToggleButton = findViewById(R.id.horizonToggleButton);

        evRow = findViewById(R.id.evRow);
        evLabel = findViewById(R.id.evLabel);
        evSeekBar = findViewById(R.id.evSeekBar);
        evSeekBar.setCenterOrigin(true);
        aeLockButton = findViewById(R.id.aeLockButton);

        isoRow = findViewById(R.id.isoRow);
        isoLabel = findViewById(R.id.isoLabel);
        isoSeekBar = findViewById(R.id.isoSeekBar);
        isoAutoButton = findViewById(R.id.isoAutoButton);

        shutterRow = findViewById(R.id.shutterRow);
        shutterLabel = findViewById(R.id.shutterLabel);
        shutterSeekBar = findViewById(R.id.shutterSeekBar);
        shutter180Button = findViewById(R.id.shutter180Button);
        shutterAutoButton = findViewById(R.id.shutterAutoButton);

        mfRow = findViewById(R.id.mfRow);
        mfLabel = findViewById(R.id.mfLabel);
        mfSeekBar = findViewById(R.id.mfSeekBar);
        afLockButton = findViewById(R.id.afLockButton);

        zoomRow = findViewById(R.id.zoomRow);
        zoomLabel = findViewById(R.id.zoomLabel);
        zoomSeekBar = findViewById(R.id.zoomSeekBar);

        wbButton = findViewById(R.id.wbButton);
        zebraButton = findViewById(R.id.zebraButton);
        peakButton = findViewById(R.id.peakButton);

        lutStrip = findViewById(R.id.lutStrip);
        lutStrengthLabel = findViewById(R.id.lutStrengthLabel);
        lutStrengthSeekBar = findViewById(R.id.lutStrengthSeekBar);
        lutStrengthSeekBar.setMax(100);
        lutBakeButton = findViewById(R.id.lutBakeButton);
        lutDeleteButton = findViewById(R.id.lutDeleteButton);

        audioSourceButton = findViewById(R.id.audioSourceButton);
        audioMuteButton = findViewById(R.id.audioMuteButton);
        audioPeakBar = findViewById(R.id.audioPeakBar);

        resButton = findViewById(R.id.resButton);
        resValueText = findViewById(R.id.resValueText);
        bitrateButton = findViewById(R.id.bitrateButton);
        bitrateValueText = findViewById(R.id.bitrateValueText);
        nrButton = findViewById(R.id.nrButton);
        nrValueText = findViewById(R.id.nrValueText);
        lutQuickButton = findViewById(R.id.lutQuickButton);
        lutValueText = findViewById(R.id.lutValueText);
        stabButton = findViewById(R.id.stabButton);
        stabValueText = findViewById(R.id.stabValueText);

        modeVideoPill = findViewById(R.id.modeVideoPill);
        modePhotoPill = findViewById(R.id.modePhotoPill);
        flipOrPauseButton = findViewById(R.id.flipOrPauseButton);
        recButton = findViewById(R.id.recButton);
        shutterCore = findViewById(R.id.shutterCore);
        timerButton = findViewById(R.id.timerButton);
        proButton = findViewById(R.id.proButton);
        ratioQuickButton = findViewById(R.id.ratioQuickButton);
    }

    private void wireListeners() {
        Button infoButton = findViewById(R.id.infoButton);
        infoButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                if (infoPanel.getVisibility() == View.VISIBLE) {
                    infoPanel.setVisibility(View.GONE);
                } else {
                    String base = videoInfo != null ? videoInfo.report : "Camera loading...";
                    infoText.setText(base + "\n" + glPipeline.getDiagnostics());
                    infoPanel.setVisibility(View.VISIBLE);
                }
            }
        });

        settingsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                showSettingsDialog();
            }
        });

        lensButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                cycleCamera(false);
            }
        });

        flashButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                if (videoInfo == null || !videoInfo.hasFlash) {
                    metricsText.setText("No flash on this lens");
                    return;
                }
                flashMode = (flashMode + 1) % 4;
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        gridButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                prefs.gridMode = (prefs.gridMode + 1) % 6;
                prefs.save();
                gridOverlay.setGridMode(prefs.gridMode);
                updateControlLabels();
                metricsText.setText("Grid: " + CamPrefs.gridLabel(prefs.gridMode));
            }
        });

        proButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                boolean open = proDrawer.getVisibility() != View.VISIBLE;
                proDrawer.setVisibility(open ? View.VISIBLE : View.GONE);
                proButton.setBackgroundResource(open ? R.drawable.bg_circle_amber : R.drawable.bg_circle_dark);
            }
        });

        ratioQuickButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning) return;
                haptic(v);
                prefs.aspectMode = (prefs.aspectMode + 1) % 3;
                prefs.save();
                updateControlLabels();
            }
        });

        tabImg.setOnClickListener(v -> selectProTab(0));
        tabExp.setOnClickListener(v -> selectProTab(1));
        tabFoc.setOnClickListener(v -> selectProTab(2));
        tabLut.setOnClickListener(v -> selectProTab(3));
        tabAud.setOnClickListener(v -> selectProTab(4));

        resButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning || videoInfo == null || videoInfo.supportedResolutions.size() <= 1) {
                    return;
                }
                haptic(v);
                resIndex = (resIndex + 1) % videoInfo.supportedResolutions.size();
                int[] cur = getCurrentResolution();
                prefs.resWidth = cur[0];
                prefs.resHeight = cur[1];
                prefs.save();
                updateControlLabels();
                adjustPreviewAspect();
                reconfigureStreamSize();
            }
        });

        fpsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning || videoInfo == null || videoInfo.supportedFps.length <= 1) {
                    return;
                }
                haptic(v);
                fpsIndex = (fpsIndex + 1) % videoInfo.supportedFps.length;
                prefs.fps = getCurrentFps();
                prefs.save();
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        codecButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning || videoInfo == null) {
                    return;
                }
                haptic(v);
                if (!prefs.useHevc && !videoInfo.supportsHevc()) {
                    metricsText.setText("HEVC encoder not available on this device");
                    return;
                }
                prefs.useHevc = !prefs.useHevc;
                rebuildBitrateLadder();
                prefs.save();
                updateControlLabels();
                metricsText.setText(prefs.useHevc
                        ? (videoInfo.supportsHevcHardware() ? "H.265/HEVC (HW)" : "H.265/HEVC (SW)")
                        : "H.264/AVC");
            }
        });

        bitrateButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning) {
                    return;
                }
                haptic(v);
                bitrateIndex = (bitrateIndex + 1) % bitrateLadder.length;
                prefs.bitrateMbps = bitrateLadder[bitrateIndex];
                prefs.save();
                updateControlLabels();
            }
        });

        nrButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                nrModeIndex = nextSupportedModeIndex(nrModeIndex, true);
                if (videoInfo != null && videoInfo.nrModes.length > 0) {
                    prefs.nrMode = videoInfo.nrModes[nrModeIndex];
                    prefs.save();
                }
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        edgeButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                edgeModeIndex = nextSupportedModeIndex(edgeModeIndex, false);
                if (videoInfo != null && videoInfo.edgeModes.length > 0) {
                    prefs.edgeMode = videoInfo.edgeModes[edgeModeIndex];
                    prefs.save();
                }
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        colorButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                int next = (indexOf(COLOR_MODES, prefs.colorMode) + 1) % COLOR_MODES.length;
                prefs.colorMode = COLOR_MODES[next];
                prefs.save();
                glPipeline.setColorMode(prefs.colorMode);
                updateControlLabels();
                if (!isRecording) {
                    if (prefs.colorMode == GlVideoPipeline.COLOR_LOG) {
                        metricsText.setText("LOG (tamed shadow lift — pair with NR:HIGH/FAST)");
                    } else if (prefs.colorMode == GlVideoPipeline.COLOR_FLAT) {
                        metricsText.setText("FLAT profile active (gentle contrast)");
                    } else {
                        metricsText.setText("STD (Rec.709) clean profile");
                    }
                }
            }
        });

        stabButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                int next = (indexOf(STAB_MODES, prefs.stabMode) + 1) % STAB_MODES.length;
                prefs.stabMode = STAB_MODES[next];
                prefs.save();
                glPipeline.setStabilizerMode(prefs.stabMode);
                updateControlLabels();
                pushRepeatingSettings();
                if (!isRecording && prefs.stabMode == OpticalStabilizer.MODE_OFF) {
                    metricsText.setText("Stabilizer OFF (full uncropped view)");
                }
            }
        });

        rotButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning) {
                    return;
                }
                haptic(v);
                prefs.aspectMode = (prefs.aspectMode + 1) % 3;
                prefs.save();
                updateControlLabels();
            }
        });

        rawButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning) {
                    return;
                }
                haptic(v);
                if (videoInfo == null || !videoInfo.supportsRaw) {
                    metricsText.setText("RAW/DNG not supported on this lens");
                    return;
                }
                prefs.saveRawDng = !prefs.saveRawDng;
                prefs.save();
                updateControlLabels();
                reconfigureStreamSize();
            }
        });

        histToggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                prefs.showHistogram = !prefs.showHistogram;
                prefs.save();
                gridOverlay.setShowHistogram(prefs.showHistogram);
                glPipeline.setShowHistogram(prefs.showHistogram);
                updateControlLabels();
            }
        });

        horizonToggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                prefs.showHorizon = !prefs.showHorizon;
                prefs.save();
                gridOverlay.setShowHorizon(prefs.showHorizon);
                updateControlLabels();
            }
        });

        lutQuickButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                if (lutEntries.isEmpty()) {
                    return;
                }
                int idx = findLutIndex(prefs.lutId);
                LutLoader.LutEntry next = lutEntries.get((idx + 1) % lutEntries.size());
                applyLutEntry(next);
            }
        });

        findViewById(R.id.importLutButton).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                try {
                    startActivityForResult(intent, REQ_IMPORT_LUT);
                } catch (RuntimeException e) {
                    metricsText.setText("No file picker available");
                }
            }
        });

        lutBakeButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                prefs.lutBake = !prefs.lutBake;
                prefs.save();
                glPipeline.setLutBake(prefs.lutBake);
                updateControlLabels();
                metricsText.setText(prefs.lutBake ? "LUT baked into saved photo/video" : "LUT preview-only (clean save)");
            }
        });

        lutDeleteButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (prefs.lutId == null || !prefs.lutId.startsWith("file:")) {
                    return;
                }
                haptic(v);
                LutLoader.deleteImported(MainActivity.this, prefs.lutId);
                refreshLutListAndApply(LutLoader.ID_OFF);
                metricsText.setText("Deleted custom LUT");
            }
        });

        lutStrengthSeekBar.setProgress(prefs.lutStrengthPct);
        lutStrengthSeekBar.setOnProgressChangeListener(new TickRulerView.OnProgressChangeListener() {
            @Override
            public void onProgressChanged(TickRulerView ruler, int progress, boolean fromUser) {
                if (!fromUser) return;
                prefs.lutStrengthPct = progress;
                glPipeline.setLutStrength(progress / 100f);
                lutStrengthLabel.setText("STR " + progress + "%");
            }

            @Override
            public void onStopTrackingTouch(TickRulerView ruler) {
                prefs.save();
            }
        });

        aeLockButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (videoInfo == null || !videoInfo.supportsAeLock) {
                    metricsText.setText("AE Lock not supported");
                    return;
                }
                haptic(v);
                aeLocked = !aeLocked;
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        afLockButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                if (manualFocus) {
                    manualFocus = false;
                    afLocked = false;
                } else {
                    afLocked = !afLocked;
                }
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        evSeekBar.setOnProgressChangeListener(new TickRulerView.OnProgressChangeListener() {
            @Override
            public void onProgressChanged(TickRulerView ruler, int progress, boolean fromUser) {
                if (!fromUser || videoInfo == null || videoInfo.evRange == null) return;
                evIndex = videoInfo.evRange.getLower() + progress;
                updateEvLabel();
                pushRepeatingSettings();
            }

            @Override
            public void onStopTrackingTouch(TickRulerView ruler) {}
        });

        isoAutoButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                manualIso = !manualIso;
                if (manualIso && videoInfo != null && videoInfo.isoRange != null) {
                    manualIsoValue = clampInt(lastMeteredIso, videoInfo.isoRange.getLower(), videoInfo.isoRange.getUpper());
                    if (!manualShutter) {
                        manualShutter = true;
                        manualExposureNs = clampLong(lastMeteredExposureNs,
                                videoInfo.exposureTimeRangeNs.getLower(), videoInfo.exposureTimeRangeNs.getUpper());
                    }
                    syncManualSlidersToValues();
                } else if (!manualIso) {
                    manualShutter = false;
                }
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        isoSeekBar.setOnProgressChangeListener(new TickRulerView.OnProgressChangeListener() {
            @Override
            public void onProgressChanged(TickRulerView ruler, int progress, boolean fromUser) {
                if (!fromUser || videoInfo == null || videoInfo.isoRange == null) return;
                if (!manualIso) {
                    manualIso = true;
                    if (!manualShutter && videoInfo.exposureTimeRangeNs != null) {
                        manualShutter = true;
                        manualExposureNs = clampLong(lastMeteredExposureNs,
                                videoInfo.exposureTimeRangeNs.getLower(), videoInfo.exposureTimeRangeNs.getUpper());
                    }
                }
                double frac = progress / 1000.0;
                double lo = Math.max(25.0, videoInfo.isoRange.getLower());
                double hi = Math.max(lo + 1.0, videoInfo.isoRange.getUpper());
                manualIsoValue = clampInt((int) Math.round(lo * Math.pow(hi / lo, frac)),
                        videoInfo.isoRange.getLower(), videoInfo.isoRange.getUpper());
                updateControlLabels();
                pushRepeatingSettings();
            }

            @Override
            public void onStopTrackingTouch(TickRulerView ruler) {}
        });

        shutterAutoButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                manualShutter = !manualShutter;
                if (manualShutter && videoInfo != null && videoInfo.exposureTimeRangeNs != null) {
                    manualExposureNs = clampLong(lastMeteredExposureNs,
                            videoInfo.exposureTimeRangeNs.getLower(), videoInfo.exposureTimeRangeNs.getUpper());
                    if (!manualIso && videoInfo.isoRange != null) {
                        manualIso = true;
                        manualIsoValue = clampInt(lastMeteredIso, videoInfo.isoRange.getLower(), videoInfo.isoRange.getUpper());
                    }
                    syncManualSlidersToValues();
                } else if (!manualShutter) {
                    manualIso = false;
                }
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        shutter180Button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (videoInfo == null || !videoInfo.supportsManualSensor) return;
                haptic(v);
                int fps = getCurrentFps();
                long targetNs = 1_000_000_000L / Math.max(1, fps * 2);
                manualShutter = true;
                manualExposureNs = clampLong(targetNs,
                        videoInfo.exposureTimeRangeNs.getLower(), videoInfo.exposureTimeRangeNs.getUpper());
                if (!manualIso) {
                    manualIso = true;
                    manualIsoValue = clampInt(lastMeteredIso, videoInfo.isoRange.getLower(), videoInfo.isoRange.getUpper());
                }
                syncManualSlidersToValues();
                updateControlLabels();
                pushRepeatingSettings();
                metricsText.setText("180° rule: " + CameraVideoInfo.formatExposureNs(manualExposureNs) + " for " + fps + "fps");
            }
        });

        shutterSeekBar.setOnProgressChangeListener(new TickRulerView.OnProgressChangeListener() {
            @Override
            public void onProgressChanged(TickRulerView ruler, int progress, boolean fromUser) {
                if (!fromUser || videoInfo == null || videoInfo.exposureTimeRangeNs == null) return;
                if (!manualShutter) {
                    manualShutter = true;
                    if (!manualIso && videoInfo.isoRange != null) {
                        manualIso = true;
                        manualIsoValue = clampInt(lastMeteredIso, videoInfo.isoRange.getLower(), videoInfo.isoRange.getUpper());
                    }
                }
                double frac = progress / 1000.0;
                double lo = Math.max(100_000.0, videoInfo.exposureTimeRangeNs.getLower());
                double hi = Math.min(500_000_000.0, videoInfo.exposureTimeRangeNs.getUpper());
                if (hi <= lo) hi = videoInfo.exposureTimeRangeNs.getUpper();
                manualExposureNs = clampLong(Math.round(lo * Math.pow(hi / lo, frac)),
                        videoInfo.exposureTimeRangeNs.getLower(), videoInfo.exposureTimeRangeNs.getUpper());
                updateControlLabels();
                pushRepeatingSettings();
            }

            @Override
            public void onStopTrackingTouch(TickRulerView ruler) {}
        });

        mfSeekBar.setOnProgressChangeListener(new TickRulerView.OnProgressChangeListener() {
            @Override
            public void onProgressChanged(TickRulerView ruler, int progress, boolean fromUser) {
                if (!fromUser || videoInfo == null || !videoInfo.supportsManualFocus) return;
                manualFocus = true;
                afLocked = false;
                manualFocusDiopters = (progress / 1000f) * videoInfo.minFocusDistance;
                updateControlLabels();
                pushRepeatingSettings();
            }

            @Override
            public void onStopTrackingTouch(TickRulerView ruler) {}
        });

        zoomSeekBar.setOnProgressChangeListener(new TickRulerView.OnProgressChangeListener() {
            @Override
            public void onProgressChanged(TickRulerView ruler, int progress, boolean fromUser) {
                if (!fromUser || videoInfo == null) return;
                float range = Math.max(0.01f, videoInfo.maxZoom - videoInfo.minZoom);
                setZoom(videoInfo.minZoom + (progress / 1000f) * range);
            }

            @Override
            public void onStopTrackingTouch(TickRulerView ruler) {}
        });

        wbButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                awbModeIndex = nextSupportedAwbIndex(awbModeIndex);
                updateControlLabels();
                pushRepeatingSettings();
            }
        });

        zebraButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                prefs.showZebras = !prefs.showZebras;
                prefs.save();
                glPipeline.setShowZebras(prefs.showZebras);
                updateControlLabels();
            }
        });

        peakButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                prefs.showPeaking = !prefs.showPeaking;
                prefs.save();
                glPipeline.setShowPeaking(prefs.showPeaking);
                updateControlLabels();
            }
        });

        audioSourceButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                int max = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) ? 3 : 2;
                prefs.audioSource = (prefs.audioSource + 1) % max;
                prefs.save();
                updateControlLabels();
            }
        });

        audioMuteButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                prefs.audioMuted = !prefs.audioMuted;
                prefs.save();
                synchronized (recorderLock) {
                    if (recorder != null) {
                        recorder.setAudioMuted(prefs.audioMuted);
                    }
                }
                updateControlLabels();
            }
        });

        modeVideoPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning || activeCountdown > 0 || !prefs.captureModePhoto) return;
                haptic(v);
                prefs.captureModePhoto = false;
                prefs.save();
                updateControlLabels();
                metricsText.setText("VIDEO mode");
            }
        });

        modePhotoPill.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || isTransitioning || activeCountdown > 0 || prefs.captureModePhoto) return;
                haptic(v);
                prefs.captureModePhoto = true;
                prefs.save();
                updateControlLabels();
                metricsText.setText("PHOTO mode (JPEG" + (prefs.saveRawDng ? " + RAW" : "") + ")");
            }
        });

        flipOrPauseButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                if (isRecording) {
                    togglePauseRecording();
                } else {
                    cycleCamera(true);
                }
            }
        });

        timerButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isRecording || activeCountdown > 0) return;
                haptic(v);
                int idx = indexOf(TIMER_OPTIONS, prefs.timerSeconds);
                prefs.timerSeconds = TIMER_OPTIONS[(idx + 1) % TIMER_OPTIONS.length];
                prefs.save();
                updateControlLabels();
            }
        });

        recButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                haptic(v);
                if (activeCountdown > 0) {
                    cancelCountdown();
                    return;
                }
                if (isRecording) {
                    if (!isTransitioning && bgHandler != null) {
                        bgHandler.post(MainActivity.this::endRecording);
                    }
                    return;
                }
                if (prefs.timerSeconds > 0) {
                    startCountdown(prefs.timerSeconds);
                } else {
                    triggerShutterActionNow();
                }
            }
        });
    }

    private void selectProTab(int idx) {
        activeProTab = idx;
        panelImg.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        panelExp.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        panelFoc.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        panelLut.setVisibility(idx == 3 ? View.VISIBLE : View.GONE);
        panelAud.setVisibility(idx == 4 ? View.VISIBLE : View.GONE);

        TextView[] tabs = {tabImg, tabExp, tabFoc, tabLut, tabAud};
        for (int i = 0; i < tabs.length; i++) {
            tabs[i].setTextColor(i == idx ? 0xFFF7C631 : 0xFF71717A);
        }
    }

    private void triggerShutterActionNow() {
        if (isTransitioning || bgHandler == null) {
            return;
        }
        if (prefs.captureModePhoto) {
            bgHandler.post(this::captureStillPhoto);
        } else {
            bgHandler.post(this::beginRecording);
        }
    }

    private void startCountdown(int seconds) {
        activeCountdown = seconds;
        metricsText.setText("Timer active · tap shutter to cancel");
        uiHandler.post(countdownRunnable);
    }

    private void cancelCountdown() {
        uiHandler.removeCallbacks(countdownRunnable);
        activeCountdown = 0;
        gridOverlay.setCountdownSeconds(0);
        updateControlLabels();
        metricsText.setText("Timer cancelled");
    }

    private void togglePauseRecording() {
        synchronized (recorderLock) {
            if (!isRecording || recorder == null) {
                return;
            }
            if (!isPaused) {
                isPaused = true;
                recActiveAccumMs += Math.max(0L, SystemClock.elapsedRealtime() - recSegmentStartMs);
                recorder.setPaused(true);
                glPipeline.setEncoderPaused(true);
                flipOrPauseButton.setText("RUN");
                flipOrPauseButton.setBackgroundResource(R.drawable.bg_circle_emerald);
            } else {
                isPaused = false;
                recSegmentStartMs = SystemClock.elapsedRealtime();
                recorder.setPaused(false);
                glPipeline.setEncoderPaused(false);
                flipOrPauseButton.setText("II");
                flipOrPauseButton.setBackgroundResource(R.drawable.bg_circle_amber);
            }
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyDown(keyCode, event);
        }
        if (prefs.volumeKeyAction == CamPrefs.VOL_SYSTEM) {
            return super.onKeyDown(keyCode, event);
        }
        if (prefs.volumeKeyAction == CamPrefs.VOL_SHUTTER) {
            if (event.getRepeatCount() == 0) {
                recButton.performClick();
            }
            return true;
        }
        if (prefs.volumeKeyAction == CamPrefs.VOL_ZOOM && videoInfo != null) {
            float delta = (keyCode == KeyEvent.KEYCODE_VOLUME_UP) ? 0.25f : -0.25f;
            setZoom(currentZoom + delta);
            return true;
        }
        if (prefs.volumeKeyAction == CamPrefs.VOL_EV && videoInfo != null && videoInfo.evRange != null) {
            int delta = (keyCode == KeyEvent.KEYCODE_VOLUME_UP) ? 1 : -1;
            evIndex = clampInt(evIndex + delta, videoInfo.evRange.getLower(), videoInfo.evRange.getUpper());
            evSeekBar.setProgress(evIndex - videoInfo.evRange.getLower());
            updateEvLabel();
            pushRepeatingSettings();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT_LUT && resultCode == RESULT_OK && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            final String name = queryDisplayName(uri);
            if (bgHandler != null) {
                bgHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            final LutLoader.LutEntry entry = LutLoader.importCubeUri(MainActivity.this, uri, name);
                            uiHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    refreshLutListAndApply(entry.id);
                                    metricsText.setText("Imported LUT: " + entry.label);
                                }
                            });
                        } catch (final IOException e) {
                            uiHandler.post(new Runnable() {
                                @Override
                                public void run() {
                                    metricsText.setText("LUT error: " + e.getMessage());
                                }
                            });
                        }
                    }
                });
            }
        }
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (RuntimeException ignored) {
        }
        return "custom_lut.cube";
    }

    private void refreshLutListAndApply(String selectId) {
        lutEntries.clear();
        lutEntries.addAll(LutLoader.listAvailable(this));
        lutStrip.removeAllViews();

        int foundIdx = 0;
        for (int i = 0; i < lutEntries.size(); i++) {
            final LutLoader.LutEntry entry = lutEntries.get(i);
            if (entry.id.equals(selectId)) {
                foundIdx = i;
            }
            Button chip = new Button(this);
            chip.setText(entry.label);
            chip.setTextSize(9f);
            chip.setTextColor(entry.id.equals(selectId) ? 0xFFF7C631 : 0xFFE4E4E7);
            chip.setPadding(6, 0, 6, 0);
            chip.setAllCaps(true);
            chip.setMinWidth(0);
            chip.setMinimumWidth(0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    dpToPx(58), dpToPx(44));
            lp.setMarginEnd(dpToPx(6));
            chip.setLayoutParams(lp);
            chip.setStateListAnimator(null);
            chip.setBackgroundResource(entry.id.equals(selectId) ? R.drawable.bg_lut_card_active : R.drawable.bg_lut_card_idle);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    haptic(v);
                    applyLutEntry(entry);
                }
            });
            lutStrip.addView(chip);
        }

        if (!lutEntries.isEmpty()) {
            applyLutEntry(lutEntries.get(foundIdx));
        }
    }

    private void applyLutEntry(final LutLoader.LutEntry entry) {
        prefs.lutId = entry.id;
        prefs.save();

        // Highlight active Halide-style gold ring card
        for (int i = 0; i < lutStrip.getChildCount() && i < lutEntries.size(); i++) {
            View child = lutStrip.getChildAt(i);
            boolean active = lutEntries.get(i).id.equals(entry.id);
            child.setBackgroundResource(active
                    ? R.drawable.bg_lut_card_active
                    : R.drawable.bg_lut_card_idle);
            if (child instanceof Button) {
                ((Button) child).setTextColor(active ? 0xFFF7C631 : 0xFFE4E4E7);
            }
        }
        lutDeleteButton.setVisibility(entry.builtIn ? View.GONE : View.VISIBLE);
        updateControlLabels();

        if (LutLoader.ID_OFF.equals(entry.id)) {
            activeLutData = null;
            glPipeline.setLut(null);
            return;
        }
        Runnable loadTask = new Runnable() {
            @Override
            public void run() {
                LutLoader.LutData data = LutLoader.loadById(MainActivity.this, entry.id);
                activeLutData = data;
                glPipeline.setLut(data);
            }
        };
        if (bgHandler != null) {
            bgHandler.post(loadTask);
        } else {
            loadTask.run();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (orientationListener != null && orientationListener.canDetectOrientation()) {
            orientationListener.enable();
        }
        if (sensorManager != null && accelSensor != null) {
            sensorManager.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_UI);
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
        if (sensorManager != null) {
            sensorManager.unregisterListener(this);
        }
        uiHandler.removeCallbacks(recTimerRunnable);
        uiHandler.removeCallbacks(countdownRunnable);
        activeCountdown = 0;
        closeCamera();
        stopBackgroundThread();
        endRecordingSync();
        closeImageReaders();
        glPipeline.release();
        glInputSurface = null;
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (actionSound != null) {
            actionSound.release();
            actionSound = null;
        }
        super.onDestroy();
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_ACCELEROMETER) {
            return;
        }
        float ax = event.values[0];
        float ay = event.values[1];
        if (ax * ax + ay * ay < 4.0f) {
            return; // phone nearly flat on table
        }
        float rawDeg = (float) Math.toDegrees(Math.atan2(ax, ay));
        smoothedRoll = smoothedRoll + (rawDeg - smoothedRoll) * 0.2f;
        gridOverlay.updateRollDegrees(smoothedRoll);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void initGlAndOpenIfReady() {
        if (glInputSurface == null) {
            try {
                glInputSurface = glPipeline.start(prefs.resWidth, prefs.resHeight);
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
        if (bgThread != null) return;
        bgThread = new HandlerThread("J7VideoBg");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
    }

    private void stopBackgroundThread() {
        if (bgThread == null) return;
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

    private void cycleCamera(boolean toggleFrontBack) {
        if (isRecording || isTransitioning || cameraEntries.size() <= 1) {
            return;
        }
        int nextIdx = (currentCameraIdx + 1) % cameraEntries.size();
        if (toggleFrontBack) {
            boolean currentlyFront = cameraEntries.get(currentCameraIdx).isFront();
            for (int step = 1; step < cameraEntries.size(); step++) {
                int cand = (currentCameraIdx + step) % cameraEntries.size();
                if (cameraEntries.get(cand).isFront() != currentlyFront) {
                    nextIdx = cand;
                    break;
                }
            }
        }
        currentCameraIdx = nextIdx;
        manualIso = false;
        manualShutter = false;
        manualFocus = false;
        aeLocked = false;
        afLocked = false;
        flashMode = FLASH_OFF;
        currentZoom = 1.0f;

        if (bgHandler != null) {
            bgHandler.post(new Runnable() {
                @Override
                public void run() {
                    closeCamera();
                    closeImageReaders();
                    tryOpenCamera();
                }
            });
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
            if (cameraEntries.isEmpty()) {
                cameraEntries.addAll(CameraVideoInfo.listCameras(cameraManager));
            }
            if (cameraEntries.isEmpty()) {
                updateStatus("No camera found");
                return;
            }
            if (currentCameraIdx >= cameraEntries.size()) {
                currentCameraIdx = 0;
            }
            String cameraId = cameraEntries.get(currentCameraIdx).id;
            CameraCharacteristics chars = cameraManager.getCameraCharacteristics(cameraId);
            videoInfo = CameraVideoInfo.inspect(this, cameraId, chars);
            glPipeline.setPreviewRotation(0);
            glPipeline.resetDiagnostics();
            glPipeline.setMirrorPreview(videoInfo.isFront);

            // Restore or auto-pick resolution
            resIndex = findPreferredResIndex(prefs.resWidth, prefs.resHeight);
            fpsIndex = findPreferredFpsIndex(prefs.fps);
            if (prefs.useHevc && !videoInfo.supportsHevc()) {
                prefs.useHevc = false;
            }
            rebuildBitrateLadder();
            nrModeIndex = findPreferredNrIndex(prefs.nrMode);
            edgeModeIndex = findPreferredEdgeIndex(prefs.edgeMode);
            awbModeIndex = 0;
            currentZoom = Math.max(videoInfo.minZoom, 1.0f);

            int[] curRes = getCurrentResolution();
            glPipeline.updateCaptureSizeSync(curRes[0], curRes[1]);
            prepareImageReaders();

            final String report = videoInfo.report;
            uiHandler.post(new Runnable() {
                @Override
                public void run() {
                    infoText.setText(report + "\n" + glPipeline.getDiagnostics());
                    configureHardwareSliders();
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

    private void prepareImageReaders() {
        closeImageReaders();
        if (videoInfo == null) return;
        if (videoInfo.maxJpegSize != null) {
            jpegReader = ImageReader.newInstance(
                    videoInfo.maxJpegSize.getWidth(),
                    videoInfo.maxJpegSize.getHeight(),
                    ImageFormat.JPEG, 2
            );
            jpegReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader reader) {
                    Image img = reader.acquireLatestImage();
                    if (img != null) {
                        saveJpegImage(img);
                    }
                }
            }, bgHandler);
        }
        if (prefs.saveRawDng && videoInfo.supportsRaw && videoInfo.maxRawSize != null) {
            rawReader = ImageReader.newInstance(
                    videoInfo.maxRawSize.getWidth(),
                    videoInfo.maxRawSize.getHeight(),
                    ImageFormat.RAW_SENSOR, 2
            );
            rawReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader reader) {
                    Image img = reader.acquireLatestImage();
                    if (img == null) return;
                    synchronized (rawLock) {
                        if (pendingRawResult != null) {
                            TotalCaptureResult res = pendingRawResult;
                            pendingRawResult = null;
                            saveRawDng(img, res);
                        } else {
                            if (pendingRawImage != null) {
                                pendingRawImage.close();
                            }
                            pendingRawImage = img;
                        }
                    }
                }
            }, bgHandler);
        }
    }

    private void closeImageReaders() {
        synchronized (rawLock) {
            if (pendingRawImage != null) {
                pendingRawImage.close();
                pendingRawImage = null;
            }
            pendingRawResult = null;
        }
        if (jpegReader != null) {
            jpegReader.close();
            jpegReader = null;
        }
        if (rawReader != null) {
            rawReader.close();
            rawReader = null;
        }
    }

    private void reconfigureStreamSize() {
        if (bgHandler == null || cameraDevice == null) {
            return;
        }
        final int[] curRes = getCurrentResolution();
        bgHandler.post(new Runnable() {
            @Override
            public void run() {
                glPipeline.updateCaptureSizeSync(curRes[0], curRes[1]);
                prepareImageReaders();
                startCameraSession();
            }
        });
    }

    private void configureHardwareSliders() {
        if (videoInfo == null) return;

        // EV
        if (videoInfo.evRange != null && videoInfo.evRange.getUpper() > videoInfo.evRange.getLower()) {
            evRow.setVisibility(View.VISIBLE);
            evSeekBar.setMax(videoInfo.evRange.getUpper() - videoInfo.evRange.getLower());
            evIndex = clampInt(0, videoInfo.evRange.getLower(), videoInfo.evRange.getUpper());
            evSeekBar.setProgress(evIndex - videoInfo.evRange.getLower());
            updateEvLabel();
        } else {
            evRow.setVisibility(View.GONE);
        }

        // Manual ISO / Shutter (LEVEL_3 / FULL)
        int visManual = videoInfo.supportsManualSensor ? View.VISIBLE : View.GONE;
        isoRow.setVisibility(visManual);
        shutterRow.setVisibility(visManual);
        isoSeekBar.setMax(1000);
        shutterSeekBar.setMax(1000);

        // Manual Focus
        mfRow.setVisibility(videoInfo.supportsManualFocus ? View.VISIBLE : View.GONE);
        mfSeekBar.setMax(1000);
        mfSeekBar.setProgress(0);

        // Zoom
        boolean canZoom = videoInfo.maxZoom > videoInfo.minZoom + 0.05f;
        zoomRow.setVisibility(canZoom ? View.VISIBLE : View.GONE);
        zoomSeekBar.setMax(1000);
        zoomSeekBar.setProgress(0);

        // Flash & RAW buttons visibility
        flashButton.setVisibility(videoInfo.hasFlash ? View.VISIBLE : View.GONE);
        rawButton.setVisibility(videoInfo.supportsRaw ? View.VISIBLE : View.GONE);
        syncManualSlidersToValues();
    }

    private void syncManualSlidersToValues() {
        if (videoInfo == null) return;
        if (videoInfo.supportsManualSensor && videoInfo.isoRange != null) {
            double lo = Math.max(25.0, videoInfo.isoRange.getLower());
            double hi = Math.max(lo + 1.0, videoInfo.isoRange.getUpper());
            double f = Math.log(Math.max(lo, manualIsoValue) / lo) / Math.log(hi / lo);
            isoSeekBar.setProgress(clampInt((int) Math.round(f * 1000.0), 0, 1000));
        }
        if (videoInfo.supportsManualSensor && videoInfo.exposureTimeRangeNs != null) {
            double lo = Math.max(100_000.0, videoInfo.exposureTimeRangeNs.getLower());
            double hi = Math.min(500_000_000.0, videoInfo.exposureTimeRangeNs.getUpper());
            if (hi <= lo) hi = videoInfo.exposureTimeRangeNs.getUpper();
            double f = Math.log(Math.max(lo, Math.min(hi, manualExposureNs)) / lo) / Math.log(hi / lo);
            shutterSeekBar.setProgress(clampInt((int) Math.round(f * 1000.0), 0, 1000));
        }
        if (videoInfo.maxZoom > videoInfo.minZoom) {
            float f = (currentZoom - videoInfo.minZoom) / (videoInfo.maxZoom - videoInfo.minZoom);
            zoomSeekBar.setProgress(clampInt(Math.round(f * 1000f), 0, 1000));
        }
    }

    private void updateEvLabel() {
        if (videoInfo == null || videoInfo.evStep == null) {
            evLabel.setText("EV 0.0");
            return;
        }
        float evValue = evIndex * videoInfo.evStep.floatValue();
        evLabel.setText(String.format(Locale.US, "EV %+.1f", evValue));
    }

    private void setZoom(float z) {
        if (videoInfo == null) return;
        currentZoom = Math.max(videoInfo.minZoom, Math.min(videoInfo.maxZoom, z));
        zoomLabel.setText(String.format(Locale.US, "ZOOM %.1fx", currentZoom));
        float f = (currentZoom - videoInfo.minZoom) / Math.max(0.01f, videoInfo.maxZoom - videoInfo.minZoom);
        zoomSeekBar.setProgress(clampInt(Math.round(f * 1000f), 0, 1000));
        pushRepeatingSettings();
    }

    private void adjustPreviewAspect() {
        View parent = (View) previewSurface.getParent();
        int parentW = parent.getWidth();
        int parentH = parent.getHeight();
        if (parentW <= 0 || parentH <= 0) return;

        int[] curRes = getCurrentResolution();
        int contentW = curRes[1];
        int contentH = curRes[0];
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
        FrameLayout.LayoutParams glp = (FrameLayout.LayoutParams) gridOverlay.getLayoutParams();
        if (glp.width != targetW || glp.height != targetH) {
            glp.width = targetW;
            glp.height = targetH;
            glp.gravity = Gravity.CENTER;
            gridOverlay.setLayoutParams(glp);
        }
    }

    private void startCameraSession() {
        startCameraSessionWithFallback(true, true);
    }

    private void startCameraSessionWithFallback(final boolean includeJpeg, final boolean includeRaw) {
        if (cameraDevice == null || glInputSurface == null || bgHandler == null) return;
        closeCaptureSession();
        try {
            List<Surface> targets = new ArrayList<>();
            targets.add(glInputSurface);
            if (includeJpeg && jpegReader != null) {
                targets.add(jpegReader.getSurface());
            }
            if (includeRaw && rawReader != null) {
                targets.add(rawReader.getSurface());
            }

            activeRequestBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            activeRequestBuilder.addTarget(glInputSurface);
            applyTuningToBuilder(activeRequestBuilder, false);

            cameraDevice.createCaptureSession(targets,
                    new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession session) {
                            if (cameraDevice == null) return;
                            captureSession = session;
                            pushRepeatingSettings();
                            updateStatus(buildStatusLine());
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession session) {
                            if (includeRaw && rawReader != null) {
                                startCameraSessionWithFallback(includeJpeg, false);
                            } else if (includeJpeg && jpegReader != null) {
                                startCameraSessionWithFallback(false, false);
                                uiHandler.post(() -> metricsText.setText("Preview-only mode (JPEG stream rejected)"));
                            } else {
                                updateStatus("Camera session failed");
                                uiHandler.post(() -> metricsText.setText("Camera session configure failed"));
                            }
                        }
                    }, bgHandler);
        } catch (CameraAccessException | IllegalArgumentException e) {
            if (includeRaw && rawReader != null) {
                startCameraSessionWithFallback(includeJpeg, false);
            } else if (includeJpeg && jpegReader != null) {
                startCameraSessionWithFallback(false, false);
            } else {
                updateStatus("Session error: " + e.getMessage());
                uiHandler.post(() -> metricsText.setText("Session error: " + e.getMessage()));
            }
        }
    }

    private void captureStillPhoto() {
        if (cameraDevice == null || captureSession == null || jpegReader == null || isPhotoBusy) {
            return;
        }
        isPhotoBusy = true;
        if (prefs.shutterSound && actionSound != null) {
            try {
                actionSound.play(MediaActionSound.SHUTTER_CLICK);
            } catch (RuntimeException ignored) {
            }
        }
        setUiTransitionState(true, "Capturing photo...");
        try {
            CaptureRequest.Builder still = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            still.addTarget(jpegReader.getSurface());
            boolean wantRaw = prefs.saveRawDng && rawReader != null && videoInfo != null && videoInfo.supportsRaw;
            if (wantRaw) {
                still.addTarget(rawReader.getSurface());
            }
            applyTuningToBuilder(still, true);
            lastPhotoOrientationDeg = computeJpegOrientation();
            still.set(CaptureRequest.JPEG_QUALITY, (byte) 96);
            still.set(CaptureRequest.JPEG_ORIENTATION, lastPhotoOrientationDeg);

            captureSession.capture(still.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(
                        CameraCaptureSession session,
                        CaptureRequest request,
                        TotalCaptureResult result
                ) {
                    if (wantRaw) {
                        synchronized (rawLock) {
                            if (pendingRawImage != null) {
                                Image img = pendingRawImage;
                                pendingRawImage = null;
                                saveRawDng(img, result);
                            } else {
                                pendingRawResult = result;
                            }
                        }
                    }
                }
            }, bgHandler);
        } catch (CameraAccessException | IllegalStateException e) {
            isPhotoBusy = false;
            setUiTransitionState(false, "Photo failed: " + e.getMessage());
        }
    }

    private void saveJpegImage(Image image) {
        try {
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);

            boolean needLut = prefs.lutBake && activeLutData != null && prefs.lutStrengthPct > 0;
            boolean needMirror = videoInfo != null && videoInfo.isFront && prefs.selfieMirrorSave;
            if (needLut || needMirror) {
                Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (bmp != null) {
                    Matrix m = new Matrix();
                    int rot = (lastPhotoOrientationDeg + 360) % 360;
                    if (rot != 0) {
                        m.postRotate(rot);
                    }
                    if (needMirror) {
                        m.postScale(-1f, 1f);
                    }
                    if (rot != 0 || needMirror) {
                        Bitmap xformed = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                        if (xformed != bmp) bmp.recycle();
                        bmp = xformed;
                    }
                    if (needLut) {
                        bmp = LutLoader.applyLutToBitmap(bmp, activeLutData, prefs.lutStrengthPct / 100f);
                    }
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 96, bos);
                    bytes = bos.toByteArray();
                    bmp.recycle();
                }
            }

            String name = prefs.filePrefix + "_"
                    + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
            String path = writeMediaBytes(name, "image/jpeg", bytes, false);
            isPhotoBusy = false;
            setUiTransitionState(false, "Saved " + path + (prefs.saveRawDng && rawReader != null ? " (+DNG)" : ""));
        } catch (IOException | RuntimeException e) {
            isPhotoBusy = false;
            setUiTransitionState(false, "Photo save failed: " + e.getMessage());
        } finally {
            image.close();
        }
    }

    private void saveRawDng(Image rawImage, TotalCaptureResult result) {
        try {
            CameraCharacteristics chars = cameraManager.getCameraCharacteristics(videoInfo.cameraId);
            String name = prefs.filePrefix + "_"
                    + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".dng";
            DngCreator dng = new DngCreator(chars, result);
            int orient = computeDngExifOrientation(computeJpegOrientation());
            dng.setOrientation(orient);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentResolver cr = getContentResolver();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                cv.put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng");
                cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/J7LiteCam");
                cv.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    try (OutputStream os = cr.openOutputStream(uri)) {
                        if (os != null) dng.writeImage(os, rawImage);
                    }
                    cv.clear();
                    cv.put(MediaStore.Images.Media.IS_PENDING, 0);
                    cr.update(uri, cv, null, null);
                }
            } else {
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "J7LiteCam");
                if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                File f = new File(dir, name);
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    dng.writeImage(fos, rawImage);
                }
                MediaScannerConnection.scanFile(this, new String[]{f.getAbsolutePath()}, new String[]{"image/x-adobe-dng"}, null);
            }
            dng.close();
        } catch (CameraAccessException | IOException | RuntimeException ignored) {
        } finally {
            rawImage.close();
        }
    }

    private String writeMediaBytes(String name, String mime, byte[] bytes, boolean isVideo) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver cr = getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/J7LiteCam");
            cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri collection = isVideo ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            Uri uri = cr.insert(collection, cv);
            if (uri == null) {
                throw new IOException("MediaStore insert returned null");
            }
            try (OutputStream os = cr.openOutputStream(uri)) {
                if (os == null) throw new IOException("Null output stream");
                os.write(bytes);
            }
            cv.clear();
            cv.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, cv, null, null);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "J7LiteCam");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("Cannot create " + dir.getAbsolutePath());
            }
            File f = new File(dir, name);
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(bytes);
            }
            MediaScannerConnection.scanFile(this, new String[]{f.getAbsolutePath()}, new String[]{mime}, null);
        }
        return "DCIM/J7LiteCam/" + name;
    }

    private void beginRecording() {
        if (cameraDevice == null || glInputSurface == null || isRecording || isTransitioning) {
            return;
        }
        isTransitioning = true;
        setUiTransitionState(true, "Starting encoder...");

        int[] curRes = getCurrentResolution();
        int w = curRes[0];
        int h = curRes[1];
        int fps = getCurrentFps();
        int bitrateMbps = bitrateLadder[Math.min(bitrateIndex, bitrateLadder.length - 1)];
        int bitrateBps = bitrateMbps * 1_000_000;
        if (videoInfo != null) {
            CameraVideoInfo.EncoderInfo enc = videoInfo.getEncoder(prefs.useHevc);
            if (enc != null && enc.bitrateRange != null) {
                bitrateBps = Math.min(bitrateBps, enc.bitrateRange.getUpper());
            }
        }
        boolean isFront = videoInfo != null && videoInfo.isFront;
        int effectiveDeg = getEffectiveOrientationDeg();
        int encRot = computeEncoderRotationDeg(effectiveDeg, isFront);
        int hint = computeMuxerOrientationHint(effectiveDeg, isFront);
        boolean mirrorSave = isFront && prefs.selfieMirrorSave;
        boolean withAudio = hasAudioPermission();

        VideoRecorder newRecorder = new VideoRecorder(
                this, w, h, fps, bitrateBps, hint, withAudio,
                prefs.useHevc, prefs.audioSource, prefs.audioMuted, prefs.filePrefix
        );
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
        glPipeline.attachEncoderSurface(recSurface, w, h, encRot, hint, mirrorSave);

        isRecording = true;
        isPaused = false;
        isTransitioning = false;
        recActiveAccumMs = 0L;
        recSegmentStartMs = SystemClock.elapsedRealtime();

        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                setShutterVisual(true, false);
                flipOrPauseButton.setText("II");
                flipOrPauseButton.setBackgroundResource(R.drawable.bg_circle_amber);
                recIsland.setVisibility(View.VISIBLE);
                recIslandTimer.setText("00:00");
                recIslandMeta.setText("0.0MB");
                setLockableControlsEnabled(false);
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
        isPaused = false;
        isTransitioning = false;

        final String msg = err != null
                ? "Error: " + err
                : String.format(Locale.US, "Saved %s (%.1f MB, %d fr)", savedPath, mb, mbFrames);
        uiHandler.post(new Runnable() {
            @Override
            public void run() {
                setShutterVisual(false, prefs.captureModePhoto);
                recIsland.setVisibility(View.GONE);
                flipOrPauseButton.setText("FLIP");
                flipOrPauseButton.setBackgroundResource(R.drawable.bg_circle_dark);
                audioPeakBar.reset();
                setLockableControlsEnabled(true);
                recButton.setEnabled(true);
                metricsText.setText(msg);
                checkStorageSpace();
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
        isPaused = false;
        isTransitioning = false;
    }

    private void setLockableControlsEnabled(boolean enabled) {
        float alpha = enabled ? 1.0f : 0.4f;
        View[] views = {resButton, bitrateButton, fpsButton, codecButton, rotButton, ratioQuickButton, lensButton, modeVideoPill, modePhotoPill, timerButton, rawButton};
        for (View v : views) {
            v.setEnabled(enabled);
            v.setAlpha(alpha);
        }
    }

    private void applyTuningToBuilder(CaptureRequest.Builder builder, boolean isStillCapture) {
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);

        boolean useManualAe = videoInfo != null && videoInfo.supportsManualSensor && (manualIso || manualShutter);
        if (useManualAe) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, manualIsoValue);
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualExposureNs);
        } else {
            int aeMode = CaptureRequest.CONTROL_AE_MODE_ON;
            if (videoInfo != null && videoInfo.hasFlash && isStillCapture) {
                if (flashMode == FLASH_AUTO) aeMode = CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH;
                else if (flashMode == FLASH_ON) aeMode = CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH;
            }
            builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode);
            if (videoInfo != null && videoInfo.evRange != null) {
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        clampInt(evIndex, videoInfo.evRange.getLower(), videoInfo.evRange.getUpper()));
            }
        }

        if (videoInfo != null && videoInfo.hasFlash) {
            if (flashMode == FLASH_TORCH) {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
            } else if (isStillCapture && flashMode == FLASH_ON) {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE);
            } else {
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
            }
        }

        if (videoInfo != null) {
            if (!isStillCapture) {
                Range<Integer> fpsRange = videoInfo.chooseBestFpsRange(getCurrentFps());
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
            }
            if (videoInfo.supportsAeLock && !useManualAe) {
                builder.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked);
            }
            if (videoInfo.nrModes.length > 0) {
                int nrMode = videoInfo.nrModes[Math.min(nrModeIndex, videoInfo.nrModes.length - 1)];
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, nrMode);
            }
            if (videoInfo.edgeModes.length > 0) {
                int edgeMode = videoInfo.edgeModes[Math.min(edgeModeIndex, videoInfo.edgeModes.length - 1)];
                builder.set(CaptureRequest.EDGE_MODE, edgeMode);
            }
            if (videoInfo.awbModes.length > 0) {
                int awb = AWB_CANDIDATES[awbModeIndex % AWB_CANDIDATES.length];
                if (videoInfo.supportsAwbMode(awb)) {
                    builder.set(CaptureRequest.CONTROL_AWB_MODE, awb);
                }
            }
            if (videoInfo.supportsEis) {
                boolean halEis = prefs.stabMode != OpticalStabilizer.MODE_OFF;
                builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        halEis ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            }

            // Zoom (API 30+ ratio API, else crop region fallback)
            if (videoInfo.maxZoom > videoInfo.minZoom + 0.05f) {
                if (videoInfo.usesZoomRatioApi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom);
                } else if (videoInfo.activeArray != null && currentZoom > 1.001f) {
                    Rect a = videoInfo.activeArray;
                    int cw = Math.round(a.width() / currentZoom);
                    int ch = Math.round(a.height() / currentZoom);
                    int left = a.left + (a.width() - cw) / 2;
                    int top = a.top + (a.height() - ch) / 2;
                    builder.set(CaptureRequest.SCALER_CROP_REGION, new Rect(left, top, left + cw, top + ch));
                } else if (videoInfo.activeArray != null) {
                    builder.set(CaptureRequest.SCALER_CROP_REGION, videoInfo.activeArray);
                }
            }
        }

        if (manualFocus && videoInfo != null && videoInfo.supportsManualFocus) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDiopters);
        } else if (afLocked) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE,
                    isStillCapture ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                            : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        }
    }

    private void pushRepeatingSettings() {
        if (bgHandler == null) return;
        bgHandler.post(new Runnable() {
            @Override
            public void run() {
                if (captureSession == null || activeRequestBuilder == null) return;
                applyTuningToBuilder(activeRequestBuilder, false);
                try {
                    captureSession.setRepeatingRequest(activeRequestBuilder.build(), previewMetaCallback, bgHandler);
                } catch (CameraAccessException | IllegalStateException ignored) {
                }
            }
        });
    }

    private void handleTapToFocus(final float x, final float y, final int viewW, final int viewH) {
        if (videoInfo == null || videoInfo.activeArray == null || bgHandler == null) return;
        if (viewW <= 0 || viewH <= 0) return;

        gridOverlay.showFocusReticle(x, y);
        if (videoInfo.maxAfRegions <= 0 && videoInfo.maxAeRegions <= 0) return;

        final Rect sensor = videoInfo.activeArray;
        float normX = y / (float) viewH;
        float normY = videoInfo.isFront ? (x / (float) viewW) : (1.0f - (x / (float) viewW));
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

        manualFocus = false;
        afLocked = false;
        updateControlLabels();

        bgHandler.post(new Runnable() {
            @Override
            public void run() {
                if (captureSession == null || activeRequestBuilder == null) return;
                try {
                    if (videoInfo.maxAfRegions > 0) {
                        activeRequestBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, new MeteringRectangle[]{rect});
                    }
                    if (videoInfo.maxAeRegions > 0) {
                        activeRequestBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, new MeteringRectangle[]{rect});
                    }
                    activeRequestBuilder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                    activeRequestBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                    captureSession.capture(activeRequestBuilder.build(), previewMetaCallback, bgHandler);

                    activeRequestBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    captureSession.setRepeatingRequest(activeRequestBuilder.build(), previewMetaCallback, bgHandler);
                } catch (CameraAccessException | IllegalStateException ignored) {
                }
            }
        });
    }

    private void showSettingsDialog() {
        AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert);
        b.setTitle("Settings & Presets");

        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dpToPx(14);
        root.setPadding(pad, dpToPx(8), pad, dpToPx(8));
        sv.addView(root);

        // One-tap Presets
        TextView presetTitle = new TextView(this);
        presetTitle.setText("One-Tap Presets");
        presetTitle.setTextColor(0xFFFFD54F);
        presetTitle.setTextSize(12f);
        root.addView(presetTitle);

        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setPadding(0, dpToPx(6), 0, dpToPx(10));
        final AlertDialog[] dlgRef = new AlertDialog[1];
        String[] presetNames = {"Clean Indoor", "Daylight Film", "Night Low-Noise"};
        for (int i = 0; i < presetNames.length; i++) {
            final int p = i;
            Button pb = new Button(this);
            pb.setText(presetNames[i]);
            pb.setTextSize(9.5f);
            pb.setPadding(6, 0, 6, 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dpToPx(36), 1f);
            if (i < 2) lp.setMarginEnd(dpToPx(4));
            pb.setLayoutParams(lp);
            pb.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    applyScenePreset(p);
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                }
            });
            presetRow.addView(pb);
        }
        root.addView(presetRow);

        // Grid picker
        final Button gridPick = makeDialogCycleButton(root, "Grid: " + CamPrefs.gridLabel(prefs.gridMode));
        gridPick.setOnClickListener(v -> {
            prefs.gridMode = (prefs.gridMode + 1) % 6;
            gridOverlay.setGridMode(prefs.gridMode);
            gridPick.setText("Grid: " + CamPrefs.gridLabel(prefs.gridMode));
            prefs.save();
            updateControlLabels();
        });

        // Aspect frame guide picker
        final Button guidePick = makeDialogCycleButton(root, "Frame Guide: " + CamPrefs.guideLabel(prefs.frameGuide));
        guidePick.setOnClickListener(v -> {
            prefs.frameGuide = (prefs.frameGuide + 1) % 6;
            gridOverlay.setFrameGuide(prefs.frameGuide);
            guidePick.setText("Frame Guide: " + CamPrefs.guideLabel(prefs.frameGuide));
            prefs.save();
        });

        // Volume key action
        final Button volPick = makeDialogCycleButton(root, "Volume Keys: " + CamPrefs.volumeActionLabel(prefs.volumeKeyAction));
        volPick.setOnClickListener(v -> {
            prefs.volumeKeyAction = (prefs.volumeKeyAction + 1) % 4;
            volPick.setText("Volume Keys: " + CamPrefs.volumeActionLabel(prefs.volumeKeyAction));
            prefs.save();
        });

        final CheckBox cbHorizon = makeDialogCheck(root, "Horizon level (accelerometer)", prefs.showHorizon);
        final CheckBox cbHist = makeDialogCheck(root, "Live mini histogram", prefs.showHistogram);
        final CheckBox cbZebra = makeDialogCheck(root, "Zebras 95% clip (preview only)", prefs.showZebras);
        final CheckBox cbPeak = makeDialogCheck(root, "Focus peaking (preview only)", prefs.showPeaking);
        final CheckBox cbMirror = makeDialogCheck(root, "Mirror saved selfie photo/video", prefs.selfieMirrorSave);
        final CheckBox cbShutterSnd = makeDialogCheck(root, "Shutter click sound", prefs.shutterSound);
        final CheckBox cbHaptic = makeDialogCheck(root, "Haptic button tick", prefs.hapticTick);
        final CheckBox cbRemember = makeDialogCheck(root, "Remember last settings on launch", prefs.rememberSettings);

        TextView pfxLabel = new TextView(this);
        pfxLabel.setText("File name prefix");
        pfxLabel.setTextColor(0xFFCCCCCC);
        pfxLabel.setTextSize(11f);
        pfxLabel.setPadding(0, dpToPx(8), 0, 0);
        root.addView(pfxLabel);

        final EditText prefixEdit = new EditText(this);
        prefixEdit.setSingleLine(true);
        prefixEdit.setText(prefs.filePrefix);
        root.addView(prefixEdit);

        b.setView(sv);
        b.setPositiveButton("SAVE", new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                prefs.showHorizon = cbHorizon.isChecked();
                prefs.showHistogram = cbHist.isChecked();
                prefs.showZebras = cbZebra.isChecked();
                prefs.showPeaking = cbPeak.isChecked();
                prefs.selfieMirrorSave = cbMirror.isChecked();
                prefs.shutterSound = cbShutterSnd.isChecked();
                prefs.hapticTick = cbHaptic.isChecked();
                prefs.rememberSettings = cbRemember.isChecked();
                prefs.filePrefix = CamPrefs.sanitizePrefix(prefixEdit.getText().toString());
                prefs.save();

                gridOverlay.setShowHorizon(prefs.showHorizon);
                gridOverlay.setShowHistogram(prefs.showHistogram);
                glPipeline.setShowHistogram(prefs.showHistogram);
                glPipeline.setShowZebras(prefs.showZebras);
                glPipeline.setShowPeaking(prefs.showPeaking);
                updateControlLabels();
            }
        });
        b.setNegativeButton("CLOSE", null);
        dlgRef[0] = b.create();
        dlgRef[0].show();
    }

    private void applyScenePreset(int preset) {
        if (preset == 0) { // Clean Indoor
            prefs.nrMode = CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY;
            prefs.edgeMode = CameraMetadata.EDGE_MODE_OFF;
            prefs.colorMode = GlVideoPipeline.COLOR_STD;
            prefs.lutId = LutLoader.ID_OFF;
            bitrateIndex = bitrateLadder.length - 1;
            prefs.bitrateMbps = bitrateLadder[bitrateIndex];
            metricsText.setText("Preset: Clean Indoor (NR:HIGH, STD, max bitrate)");
        } else if (preset == 1) { // Daylight Film
            prefs.nrMode = CameraMetadata.NOISE_REDUCTION_MODE_FAST;
            prefs.edgeMode = CameraMetadata.EDGE_MODE_OFF;
            prefs.colorMode = GlVideoPipeline.COLOR_FLAT;
            prefs.lutId = LutLoader.ID_FILM;
            prefs.lutStrengthPct = 85;
            bitrateIndex = bitrateLadder.length - 1;
            prefs.bitrateMbps = bitrateLadder[bitrateIndex];
            metricsText.setText("Preset: Daylight Film (FLAT + FILM LUT 85%)");
        } else { // Night Low-Noise
            prefs.nrMode = CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY;
            prefs.edgeMode = CameraMetadata.EDGE_MODE_OFF;
            prefs.colorMode = GlVideoPipeline.COLOR_STD;
            prefs.lutId = LutLoader.ID_OFF;
            fpsIndex = findPreferredFpsIndex(24);
            prefs.fps = getCurrentFps();
            bitrateIndex = bitrateLadder.length - 1;
            prefs.bitrateMbps = bitrateLadder[bitrateIndex];
            metricsText.setText("Preset: Night Low-Noise (NR:HIGH, 24fps, STD)");
        }
        nrModeIndex = findPreferredNrIndex(prefs.nrMode);
        edgeModeIndex = findPreferredEdgeIndex(prefs.edgeMode);
        glPipeline.setColorMode(prefs.colorMode);
        glPipeline.setLutStrength(prefs.lutStrengthPct / 100f);
        lutStrengthSeekBar.setProgress(prefs.lutStrengthPct);
        refreshLutListAndApply(prefs.lutId);
        prefs.save();
        updateControlLabels();
        pushRepeatingSettings();
    }

    private Button makeDialogCycleButton(LinearLayout parent, String text) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setTextSize(11f);
        btn.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dpToPx(38));
        lp.bottomMargin = dpToPx(4);
        btn.setLayoutParams(lp);
        parent.addView(btn);
        return btn;
    }

    private CheckBox makeDialogCheck(LinearLayout parent, String label, boolean checked) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setChecked(checked);
        cb.setTextColor(0xFFEEEEEE);
        cb.setTextSize(12f);
        parent.addView(cb);
        return cb;
    }

    private void rebuildBitrateLadder() {
        if (videoInfo != null) {
            bitrateLadder = videoInfo.bitrateLadderMbps(prefs.useHevc);
        } else {
            bitrateLadder = new int[]{17, 25, 30, 40};
        }
        // Pick saved bitrate if valid, otherwise default to ~75-85% of hardware max (sweet spot!)
        int match = -1;
        if (prefs.bitrateMbps > 0) {
            for (int i = 0; i < bitrateLadder.length; i++) {
                if (bitrateLadder[i] == prefs.bitrateMbps) {
                    match = i;
                    break;
                }
            }
        }
        if (match >= 0) {
            bitrateIndex = match;
        } else {
            bitrateIndex = Math.max(0, bitrateLadder.length - 1);
            prefs.bitrateMbps = bitrateLadder[bitrateIndex];
        }
    }

    private int[] getCurrentResolution() {
        if (videoInfo != null && !videoInfo.supportedResolutions.isEmpty()) {
            int i = Math.max(0, Math.min(resIndex, videoInfo.supportedResolutions.size() - 1));
            return videoInfo.supportedResolutions.get(i);
        }
        return new int[]{1920, 1080};
    }

    private int getCurrentFps() {
        if (videoInfo != null && videoInfo.supportedFps.length > 0) {
            int i = Math.max(0, Math.min(fpsIndex, videoInfo.supportedFps.length - 1));
            return videoInfo.supportedFps[i];
        }
        return 30;
    }

    private int findPreferredResIndex(int targetW, int targetH) {
        if (videoInfo == null) return 0;
        for (int i = 0; i < videoInfo.supportedResolutions.size(); i++) {
            int[] r = videoInfo.supportedResolutions.get(i);
            if (r[0] == targetW && r[1] == targetH) return i;
        }
        // Default to 1080p if available
        for (int i = 0; i < videoInfo.supportedResolutions.size(); i++) {
            if (videoInfo.supportedResolutions.get(i)[1] == 1080) return i;
        }
        return 0;
    }

    private int findPreferredFpsIndex(int targetFps) {
        if (videoInfo == null) return 0;
        for (int i = 0; i < videoInfo.supportedFps.length; i++) {
            if (videoInfo.supportedFps[i] == targetFps) return i;
        }
        for (int i = 0; i < videoInfo.supportedFps.length; i++) {
            if (videoInfo.supportedFps[i] == 30) return i;
        }
        return 0;
    }

    /**
     * Smart grain-free NR default: prefers saved mode, otherwise HIGH -> FAST -> OFF.
     */
    private int findPreferredNrIndex(int desiredMode) {
        if (videoInfo == null || videoInfo.nrModes.length == 0) return 0;
        if (desiredMode >= 0) {
            for (int i = 0; i < videoInfo.nrModes.length; i++) {
                if (videoInfo.nrModes[i] == desiredMode) return i;
            }
        }
        int[] preference = {
                CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                CameraMetadata.NOISE_REDUCTION_MODE_FAST,
                CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG,
                CameraMetadata.NOISE_REDUCTION_MODE_OFF
        };
        for (int pref : preference) {
            for (int i = 0; i < videoInfo.nrModes.length; i++) {
                if (videoInfo.nrModes[i] == pref) return i;
            }
        }
        return 0;
    }

    private int findPreferredEdgeIndex(int desiredMode) {
        if (videoInfo == null || videoInfo.edgeModes.length == 0) return 0;
        for (int i = 0; i < videoInfo.edgeModes.length; i++) {
            if (videoInfo.edgeModes[i] == desiredMode) return i;
        }
        for (int i = 0; i < videoInfo.edgeModes.length; i++) {
            if (videoInfo.edgeModes[i] == CameraMetadata.EDGE_MODE_OFF) return i;
        }
        return 0;
    }

    private int nextSupportedModeIndex(int current, boolean isNr) {
        if (videoInfo == null) return current;
        int[] modes = isNr ? videoInfo.nrModes : videoInfo.edgeModes;
        if (modes.length == 0) return 0;
        return (current + 1) % modes.length;
    }

    private int nextSupportedAwbIndex(int current) {
        if (videoInfo == null || videoInfo.awbModes.length == 0) return 0;
        for (int step = 1; step <= AWB_CANDIDATES.length; step++) {
            int cand = (current + step) % AWB_CANDIDATES.length;
            if (videoInfo.supportsAwbMode(AWB_CANDIDATES[cand])) {
                return cand;
            }
        }
        return current;
    }

    private int findLutIndex(String id) {
        for (int i = 0; i < lutEntries.size(); i++) {
            if (lutEntries.get(i).id.equals(id)) return i;
        }
        return 0;
    }

    private String getActiveLutLabel() {
        int i = findLutIndex(prefs.lutId);
        return (!lutEntries.isEmpty() && i < lutEntries.size()) ? lutEntries.get(i).label : "OFF";
    }

    private void setShutterVisual(boolean recording, boolean photoMode) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) shutterCore.getLayoutParams();
        if (recording) {
            recButton.setBackgroundResource(R.drawable.bg_shutter_ring_rec);
            shutterCore.setBackgroundResource(R.drawable.bg_shutter_core_rec);
            lp.width = dpToPx(26);
            lp.height = dpToPx(26);
        } else if (photoMode) {
            recButton.setBackgroundResource(R.drawable.bg_shutter_ring);
            shutterCore.setBackgroundResource(R.drawable.bg_shutter_core_photo);
            lp.width = dpToPx(56);
            lp.height = dpToPx(56);
        } else {
            recButton.setBackgroundResource(R.drawable.bg_shutter_ring);
            shutterCore.setBackgroundResource(R.drawable.bg_shutter_core_video);
            lp.width = dpToPx(56);
            lp.height = dpToPx(56);
        }
        shutterCore.setLayoutParams(lp);
    }

    private void updateControlLabels() {
        int[] curRes = getCurrentResolution();
        int curFps = getCurrentFps();
        int curMbps = bitrateLadder[Math.min(bitrateIndex, bitrateLadder.length - 1)];

        String resShort = curRes[1] >= 2160 ? "4K" : (curRes[1] + "p");
        resValueText.setText(resShort + "·" + curFps);
        fpsButton.setText(curFps + " FPS");
        codecButton.setText(prefs.useHevc ? "HEVC" : "H264");
        codecButton.setBackgroundResource(prefs.useHevc ? R.drawable.bg_chip_cyan : R.drawable.bg_chip_idle);
        bitrateValueText.setText(curMbps + "M" + (prefs.useHevc ? "·H5" : ""));

        String nrLbl = (videoInfo != null && videoInfo.nrModes.length > 0)
                ? CameraVideoInfo.formatProcessingMode(videoInfo.nrModes[Math.min(nrModeIndex, videoInfo.nrModes.length - 1)])
                : "AUTO";
        String shLbl = (videoInfo != null && videoInfo.edgeModes.length > 0)
                ? CameraVideoInfo.formatProcessingMode(videoInfo.edgeModes[Math.min(edgeModeIndex, videoInfo.edgeModes.length - 1)])
                : "AUTO";
        nrValueText.setText(nrLbl);
        nrValueText.setTextColor("OFF".equals(nrLbl) ? 0xFFA1A1AA : 0xFF34D399);
        edgeButton.setText("SH:" + shLbl);

        String lutLbl = getActiveLutLabel();
        boolean lutOn = !LutLoader.ID_OFF.equals(prefs.lutId);
        lutValueText.setText(lutLbl);
        lutValueText.setTextColor(lutOn ? 0xFFF7C631 : 0xFFA1A1AA);
        lutStrengthLabel.setText("STR " + prefs.lutStrengthPct + "%");
        lutBakeButton.setText(prefs.lutBake ? "BAKE:ON" : "PREV ONLY");
        lutBakeButton.setBackgroundResource(prefs.lutBake ? R.drawable.bg_chip_emerald : R.drawable.bg_chip_amber);

        String stabLbl = glPipeline.getStabilizerLabel();
        stabValueText.setText(stabLbl);
        stabValueText.setTextColor(prefs.stabMode == OpticalStabilizer.MODE_MAX
                ? 0xFF22D3EE
                : (prefs.stabMode == OpticalStabilizer.MODE_SOFT ? 0xFF34D399 : 0xFFA1A1AA));

        String aspectBadge = getAspectBadgeText();
        rotButton.setText(aspectBadge);
        ratioQuickButton.setText(aspectBadge.replace("A·", ""));
        int rotBgRes = (prefs.aspectMode == ASPECT_AUTO && isCurrentOrientationLandscape())
                ? R.drawable.bg_chip_cyan
                : (prefs.aspectMode == ASPECT_16_9 ? R.drawable.bg_chip_cyan
                : (prefs.aspectMode == ASPECT_9_16 ? R.drawable.bg_chip_purple : R.drawable.bg_chip_idle));
        rotButton.setBackgroundResource(rotBgRes);
        ratioQuickButton.setBackgroundResource(prefs.aspectMode == ASPECT_AUTO ? R.drawable.bg_circle_dark : R.drawable.bg_circle_amber);

        colorButton.setText(GlVideoPipeline.colorModeLabel(prefs.colorMode));
        int colorBgRes = prefs.colorMode == GlVideoPipeline.COLOR_LOG
                ? R.drawable.bg_chip_purple
                : (prefs.colorMode == GlVideoPipeline.COLOR_FLAT ? R.drawable.bg_chip_cyan : R.drawable.bg_chip_idle);
        colorButton.setBackgroundResource(colorBgRes);

        rawButton.setText(prefs.saveRawDng ? "RAW:ON" : "RAW:OFF");
        rawButton.setBackgroundResource(prefs.saveRawDng ? R.drawable.bg_chip_amber : R.drawable.bg_chip_idle);

        histToggleButton.setText(prefs.showHistogram ? "HIST:ON" : "HIST:OFF");
        histToggleButton.setBackgroundResource(prefs.showHistogram ? R.drawable.bg_chip_emerald : R.drawable.bg_chip_idle);

        horizonToggleButton.setText(prefs.showHorizon ? "LVL:ON" : "LVL:OFF");
        horizonToggleButton.setBackgroundResource(prefs.showHorizon ? R.drawable.bg_chip_emerald : R.drawable.bg_chip_idle);

        gridButton.setText(prefs.gridMode == CamPrefs.GRID_OFF ? "GRD" : CamPrefs.gridLabel(prefs.gridMode));
        gridButton.setBackgroundResource(prefs.gridMode == CamPrefs.GRID_OFF ? R.drawable.bg_circle_glass : R.drawable.bg_circle_emerald);

        if (!cameraEntries.isEmpty() && currentCameraIdx < cameraEntries.size()) {
            lensButton.setText(cameraEntries.get(currentCameraIdx).label);
        }

        String flLbl = flashMode == FLASH_AUTO ? "FL·A" : (flashMode == FLASH_ON ? "ON" : (flashMode == FLASH_TORCH ? "LED" : "FL"));
        flashButton.setText(flLbl);
        flashButton.setBackgroundResource(flashMode == FLASH_OFF ? R.drawable.bg_circle_glass : R.drawable.bg_circle_amber);

        aeLockButton.setText(aeLocked ? "AE:LOCK" : "AE:AUTO");
        aeLockButton.setBackgroundResource(aeLocked ? R.drawable.bg_chip_amber : R.drawable.bg_chip_idle);

        isoLabel.setText(manualIso ? ("ISO " + manualIsoValue) : "ISO AUTO");
        isoAutoButton.setBackgroundResource(manualIso ? R.drawable.bg_chip_idle : R.drawable.bg_chip_emerald);

        shutterLabel.setText(manualShutter ? ("SS " + CameraVideoInfo.formatExposureNs(manualExposureNs)) : "SS AUTO");
        shutterAutoButton.setBackgroundResource(manualShutter ? R.drawable.bg_chip_idle : R.drawable.bg_chip_emerald);

        mfLabel.setText(manualFocus ? String.format(Locale.US, "MF %.1fD", manualFocusDiopters) : "MF AUTO");
        afLockButton.setText(manualFocus ? "AF:AUTO" : (afLocked ? "AF:LOCK" : "AF:CONT"));
        afLockButton.setBackgroundResource((afLocked || manualFocus) ? R.drawable.bg_chip_amber : R.drawable.bg_chip_idle);

        zoomLabel.setText(String.format(Locale.US, "ZOOM %.1fx", currentZoom));
        wbButton.setText("WB:" + awbLabel(AWB_CANDIDATES[awbModeIndex % AWB_CANDIDATES.length]));
        zebraButton.setText(prefs.showZebras ? "ZEBRA:ON" : "ZEBRA:OFF");
        zebraButton.setBackgroundResource(prefs.showZebras ? R.drawable.bg_chip_red : R.drawable.bg_chip_idle);
        peakButton.setText(prefs.showPeaking ? "PEAK:ON" : "PEAK:OFF");
        peakButton.setBackgroundResource(prefs.showPeaking ? R.drawable.bg_chip_emerald : R.drawable.bg_chip_idle);

        audioSourceButton.setText("MIC:" + CamPrefs.audioSourceLabel(prefs.audioSource));
        audioMuteButton.setText(prefs.audioMuted ? "MUTE:ON" : "MUTE:OFF");
        audioMuteButton.setBackgroundResource(prefs.audioMuted ? R.drawable.bg_chip_red : R.drawable.bg_chip_idle);

        if (prefs.captureModePhoto) {
            modePhotoPill.setBackgroundResource(R.drawable.bg_mode_pill_active);
            modePhotoPill.setTextColor(0xFFF4F4F5);
            modeVideoPill.setBackground(null);
            modeVideoPill.setTextColor(0xFF71717A);
        } else {
            modeVideoPill.setBackgroundResource(R.drawable.bg_mode_pill_active);
            modeVideoPill.setTextColor(0xFFF4F4F5);
            modePhotoPill.setBackground(null);
            modePhotoPill.setTextColor(0xFF71717A);
        }

        timerButton.setText(prefs.timerSeconds + "s");
        timerButton.setBackgroundResource(prefs.timerSeconds > 0 ? R.drawable.bg_circle_amber : R.drawable.bg_circle_dark);

        if (!isRecording && activeCountdown == 0) {
            setShutterVisual(false, prefs.captureModePhoto);
            recIsland.setVisibility(View.GONE);
            flipOrPauseButton.setText("FLIP");
            flipOrPauseButton.setBackgroundResource(R.drawable.bg_circle_dark);
        }

        statusText.setText(buildStatusLine());
    }

    private String buildStatusLine() {
        return String.format(
                Locale.US,
                "%s · %s · %s",
                prefs.useHevc ? "HEVC" : "H264",
                GlVideoPipeline.colorModeLabel(prefs.colorMode),
                getAspectBadgeText()
        );
    }

    private static String awbLabel(int mode) {
        switch (mode) {
            case CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT:
                return "DAY";
            case CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT:
                return "CLDY";
            case CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT:
                return "TUNG";
            case CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT:
                return "FLUO";
            case CaptureRequest.CONTROL_AWB_MODE_SHADE:
                return "SHDE";
            default:
                return "AUTO";
        }
    }

    private boolean isCurrentOrientationLandscape() {
        return deviceOrientDeg == 90 || deviceOrientDeg == 270;
    }

    private String getAspectBadgeText() {
        if (prefs.aspectMode == ASPECT_16_9) return "16:9";
        if (prefs.aspectMode == ASPECT_9_16) return "9:16";
        return isCurrentOrientationLandscape() ? "A·16:9" : "A·9:16";
    }

    private int getEffectiveOrientationDeg() {
        if (prefs.aspectMode == ASPECT_16_9) {
            return (deviceOrientDeg == 90) ? 90 : 270;
        }
        if (prefs.aspectMode == ASPECT_9_16) {
            return (deviceOrientDeg == 180) ? 180 : 0;
        }
        return deviceOrientDeg;
    }

    private static int computeEncoderRotationDeg(int effectiveDeg, boolean isFront) {
        if (isFront) {
            return (effectiveDeg == 90) ? 90 : -90;
        }
        return (effectiveDeg == 270) ? 90 : -90;
    }

    private static int computeMuxerOrientationHint(int effectiveDeg, boolean isFront) {
        if (isFront) {
            switch (effectiveDeg) {
                case 0:
                    return 90;
                case 180:
                    return 270;
                default:
                    return 0;
            }
        }
        switch (effectiveDeg) {
            case 0:
                return 270;
            case 180:
                return 90;
            default:
                return 0;
        }
    }

    private int computeJpegOrientation() {
        if (videoInfo == null) return 90;
        int sensor = videoInfo.sensorOrientation;
        int d = deviceOrientDeg;
        if (videoInfo.isFront) {
            return (sensor + d) % 360;
        }
        return (sensor - d + 360) % 360;
    }

    private static int computeDngExifOrientation(int degrees) {
        switch ((degrees + 360) % 360) {
            case 90:
                return android.media.ExifInterface.ORIENTATION_ROTATE_90;
            case 180:
                return android.media.ExifInterface.ORIENTATION_ROTATE_180;
            case 270:
                return android.media.ExifInterface.ORIENTATION_ROTATE_270;
            default:
                return android.media.ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private void checkStorageSpace() {
        try {
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
            StatFs sf = new StatFs(dir.exists() ? dir.getPath() : Environment.getDataDirectory().getPath());
            long avail = sf.getAvailableBytes();
            if (avail < LOW_STORAGE_WARN_BYTES && !isRecording) {
                metricsText.setText(String.format(Locale.US, "LOW STORAGE: %.0f MB free", avail / (1024.0 * 1024.0)));
            }
        } catch (RuntimeException ignored) {
        }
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
        uiHandler.post(() -> statusText.setText(text));
    }

    private void setUiTransitionState(final boolean busy, final String msg) {
        uiHandler.post(() -> {
            recButton.setEnabled(!busy);
            metricsText.setText(msg);
        });
    }

    private void haptic(View v) {
        if (prefs.hapticTick && v != null) {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    private int dpToPx(int dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

    private static int indexOf(int[] arr, int value) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == value) return i;
        }
        return 0;
    }

    private static int clampInt(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static long clampLong(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
