package com.j7lite.cam;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.ExifInterface;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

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
 * Minimal, zero-AndroidX Camera2 activity tuned for low-RAM Cortex-A53 devices
 * (e.g., Samsung Galaxy J7 Prime: Exynos 7870, Mali-T830, 3 GB RAM, Android 6.0–8.1).
 */
public final class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1001;
    private static final int JPEG_QUALITY = 92;
    private static final int[] BURST_OPTIONS = {2, 4, 8};

    private SurfaceView previewSurface;
    private TextView statusText;
    private TextView infoText;
    private ScrollView infoPanel;
    private TextView metricsText;
    private Button burstToggleButton;
    private Button captureButton;

    private CameraManager cameraManager;
    private CameraCapabilitiesInfo capabilities;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader yuvReader;
    private Size previewSize;
    private Size captureSize;
    private boolean hasNeon;

    private HandlerThread bgThread;
    private Handler bgHandler;
    private final Semaphore cameraOpenCloseLock = new Semaphore(1);

    private boolean surfaceReady = false;
    private int burstOptionIndex = 1; // default: 4x stack

    // Burst state accessed strictly on bgHandler (except UI mirror updates).
    private volatile boolean isCapturing = false;
    private int targetBurstFrames = 4;
    private int receivedBurstFrames = 0;
    private long burstStartMs = 0L;
    private long accumulateNanos = 0L;
    private byte[] reusableNv21;

    private final SurfaceHolder.Callback surfaceCallback = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            surfaceReady = true;
            tryOpenCamera();
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            if (previewSize != null) {
                adjustPreviewAspect(previewSize);
            }
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            surfaceReady = false;
        }
    };

    private final CameraDevice.StateCallback cameraStateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            cameraOpenCloseLock.release();
            cameraDevice = camera;
            createPreviewSession();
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

    private final ImageReader.OnImageAvailableListener yuvListener = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader reader) {
            Image image = null;
            try {
                image = reader.acquireNextImage();
                if (image == null || !isCapturing) {
                    return;
                }

                long t0 = SystemClock.elapsedRealtimeNanos();
                Image.Plane[] planes = image.getPlanes();
                ByteBuffer yBuf = planes[0].getBuffer();
                ByteBuffer uBuf = planes[1].getBuffer();
                ByteBuffer vBuf = planes[2].getBuffer();

                int count = NativeStacker.nativeAddYuvFrame(
                        yBuf, yBuf.position(), planes[0].getRowStride(), planes[0].getPixelStride(),
                        uBuf, uBuf.position(), planes[1].getRowStride(), planes[1].getPixelStride(),
                        vBuf, vBuf.position(), planes[2].getRowStride(), planes[2].getPixelStride()
                );
                accumulateNanos += (SystemClock.elapsedRealtimeNanos() - t0);

                if (count < 0) {
                    finishBurstWithError("Native stack error: " + count);
                    return;
                }

                receivedBurstFrames = count;
                if (receivedBurstFrames >= targetBurstFrames) {
                    finalizeAndSaveBurst();
                }
            } finally {
                if (image != null) {
                    image.close();
                }
            }
        }
    };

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
        burstToggleButton = findViewById(R.id.burstToggleButton);
        captureButton = findViewById(R.id.captureButton);
        Button infoButton = findViewById(R.id.infoButton);

        hasNeon = NativeStacker.nativeHasNeon();
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);

        previewSurface.getHolder().addCallback(surfaceCallback);

        infoButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                infoPanel.setVisibility(infoPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            }
        });

        burstToggleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isCapturing) {
                    return;
                }
                burstOptionIndex = (burstOptionIndex + 1) % BURST_OPTIONS.length;
                int n = BURST_OPTIONS[burstOptionIndex];
                burstToggleButton.setText(n + "x");
                captureButton.setText("STACK " + n);
            }
        });

        captureButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!isCapturing && bgHandler != null) {
                    bgHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            startBurstCapture();
                        }
                    });
                }
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        startBackgroundThread();
        if (hasRequiredPermissions()) {
            if (surfaceReady) {
                tryOpenCamera();
            }
        } else {
            requestRequiredPermissions();
        }
    }

    @Override
    protected void onPause() {
        closeCamera();
        stopBackgroundThread();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        NativeStacker.nativeRelease();
        reusableNv21 = null;
        super.onDestroy();
    }

    private boolean hasRequiredPermissions() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestRequiredPermissions() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            requestPermissions(new String[]{
                    Manifest.permission.CAMERA,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_PERMISSIONS);
        } else {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode == REQ_PERMISSIONS) {
            if (hasRequiredPermissions()) {
                if (surfaceReady) {
                    tryOpenCamera();
                }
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
        bgThread = new HandlerThread("J7CamBg");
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
        if (cameraManager == null || !hasRequiredPermissions() || !surfaceReady || bgHandler == null) {
            return;
        }
        if (cameraDevice != null) {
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
            capabilities = CameraCapabilitiesInfo.inspect(cameraId, chars, hasNeon);

            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                updateStatus("No stream configuration available");
                return;
            }

            Size[] yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888);
            captureSize = chooseBestEvenSize(yuvSizes, 4160, 3120, 0f);
            if (captureSize == null) {
                updateStatus("No YUV_420_888 output supported");
                return;
            }

            float targetAspect = (float) captureSize.getWidth() / (float) captureSize.getHeight();
            Size[] previewSizes = map.getOutputSizes(SurfaceHolder.class);
            previewSize = chooseBestEvenSize(previewSizes, 1280, 960, targetAspect);
            if (previewSize == null) {
                previewSize = captureSize;
            }

            final String summary = capabilities.hardwareLevel
                    + " | RAW:" + (capabilities.supportsRaw ? "YES" : "NO")
                    + " | " + captureSize.getWidth() + "x" + captureSize.getHeight()
                    + (hasNeon ? " | NEON" : "");
            final String fullReport = capabilities.report;

            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    statusText.setText(summary);
                    infoText.setText(fullReport);
                    previewSurface.getHolder().setFixedSize(previewSize.getWidth(), previewSize.getHeight());
                    adjustPreviewAspect(previewSize);
                }
            });

            // Keep maxImages small (3) to avoid bloating RAM on 3 GB devices.
            if (yuvReader != null) {
                yuvReader.close();
            }
            yuvReader = ImageReader.newInstance(
                    captureSize.getWidth(), captureSize.getHeight(), ImageFormat.YUV_420_888, 3);
            yuvReader.setOnImageAvailableListener(yuvListener, bgHandler);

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

    private void createPreviewSession() {
        if (cameraDevice == null || yuvReader == null || !surfaceReady || bgHandler == null) {
            return;
        }
        try {
            Surface preview = previewSurface.getHolder().getSurface();
            final CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(preview);
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);

            List<Surface> outputs = Arrays.asList(preview, yuvReader.getSurface());
            cameraDevice.createCaptureSession(outputs, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession session) {
                    if (cameraDevice == null) {
                        return;
                    }
                    captureSession = session;
                    try {
                        session.setRepeatingRequest(builder.build(), null, bgHandler);
                    } catch (CameraAccessException e) {
                        updateStatus("Preview start failed: " + e.getMessage());
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession session) {
                    updateStatus("Camera session configuration failed");
                }
            }, bgHandler);
        } catch (CameraAccessException e) {
            updateStatus("Session error: " + e.getMessage());
        }
    }

    private void startBurstCapture() {
        if (cameraDevice == null || captureSession == null || yuvReader == null || captureSize == null) {
            return;
        }

        targetBurstFrames = BURST_OPTIONS[burstOptionIndex];
        receivedBurstFrames = 0;
        accumulateNanos = 0L;

        if (!NativeStacker.nativeBeginStack(captureSize.getWidth(), captureSize.getHeight())) {
            finishBurstWithError("Failed to allocate native stack buffers");
            return;
        }

        int nv21Size = captureSize.getWidth() * captureSize.getHeight()
                + 2 * (captureSize.getWidth() / 2) * (captureSize.getHeight() / 2);
        if (reusableNv21 == null || reusableNv21.length != nv21Size) {
            reusableNv21 = new byte[nv21Size];
        }

        isCapturing = true;
        burstStartMs = SystemClock.elapsedRealtime();
        setCaptureUiBusy(true, "Capturing " + targetBurstFrames + "x YUV burst...");

        try {
            List<CaptureRequest> requests = new ArrayList<>(targetBurstFrames);
            for (int i = 0; i < targetBurstFrames; i++) {
                CaptureRequest.Builder req = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                req.addTarget(yuvReader.getSurface());
                req.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                req.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
                req.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST);
                requests.add(req.build());
            }
            captureSession.captureBurst(requests, new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureSequenceAborted(CameraCaptureSession session, int sequenceId) {
                    if (isCapturing) {
                        if (receivedBurstFrames > 0) {
                            targetBurstFrames = receivedBurstFrames;
                            finalizeAndSaveBurst();
                        } else {
                            finishBurstWithError("Burst aborted by camera HAL");
                        }
                    }
                }
            }, bgHandler);
        } catch (CameraAccessException e) {
            finishBurstWithError("Burst capture failed: " + e.getMessage());
        }
    }

    private void finalizeAndSaveBurst() {
        long tFin0 = SystemClock.elapsedRealtimeNanos();
        boolean ok = NativeStacker.nativeFinalizeToNv21(reusableNv21);
        long finalizeMs = (SystemClock.elapsedRealtimeNanos() - tFin0) / 1_000_000L;
        long accumMs = accumulateNanos / 1_000_000L;

        if (!ok) {
            finishBurstWithError("Native finalize failed");
            return;
        }

        long tSave0 = SystemClock.elapsedRealtime();
        int jpegOrient = computeJpegOrientation();
        String savedLabel;
        try {
            savedLabel = saveNv21AsJpeg(reusableNv21, captureSize.getWidth(), captureSize.getHeight(), jpegOrient);
        } catch (IOException e) {
            finishBurstWithError("Save failed: " + e.getMessage());
            return;
        }
        long saveMs = SystemClock.elapsedRealtime() - tSave0;
        long totalMs = SystemClock.elapsedRealtime() - burstStartMs;

        isCapturing = false;
        final String msg = String.format(
                Locale.US,
                "Stacked %dx | native:%dms (+fin:%dms) | jpg:%dms | total:%dms | %s",
                targetBurstFrames, accumMs, finalizeMs, saveMs, totalMs, savedLabel
        );
        setCaptureUiBusy(false, msg);
    }

    private void finishBurstWithError(final String error) {
        isCapturing = false;
        setCaptureUiBusy(false, error);
    }

    private String saveNv21AsJpeg(byte[] nv21, int width, int height, int jpegOrientation) throws IOException {
        String name = "J7STACK_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".jpg";
        YuvImage yuvImage = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
        Rect rect = new Rect(0, 0, width, height);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/J7LiteCam");
            values.put(MediaStore.Images.Media.ORIENTATION, jpegOrientation);
            values.put(MediaStore.Images.Media.IS_PENDING, 1);

            Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("MediaStore insert returned null");
            }
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null || !yuvImage.compressToJpeg(rect, JPEG_QUALITY, out)) {
                    throw new IOException("JPEG compression failed");
                }
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            return "DCIM/J7LiteCam/" + name;
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "J7LiteCam");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("Could not create " + dir.getAbsolutePath());
            }
            File outFile = new File(dir, name);
            try (FileOutputStream out = new FileOutputStream(outFile)) {
                if (!yuvImage.compressToJpeg(rect, JPEG_QUALITY, out)) {
                    throw new IOException("JPEG compression failed");
                }
            }
            try {
                ExifInterface exif = new ExifInterface(outFile.getAbsolutePath());
                exif.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(degreesToExif(jpegOrientation)));
                exif.saveAttributes();
            } catch (IOException ignored) {
                // Non-fatal metadata write failure.
            }
            MediaScannerConnection.scanFile(this, new String[]{outFile.getAbsolutePath()}, new String[]{"image/jpeg"}, null);
            return "DCIM/J7LiteCam/" + name;
        }
    }

    private int computeJpegOrientation() {
        int sensorOrient = capabilities != null ? capabilities.sensorOrientation : 90;
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        int deviceDegrees = 0;
        switch (rotation) {
            case Surface.ROTATION_90:
                deviceDegrees = 90;
                break;
            case Surface.ROTATION_180:
                deviceDegrees = 180;
                break;
            case Surface.ROTATION_270:
                deviceDegrees = 270;
                break;
            default:
                deviceDegrees = 0;
                break;
        }
        return (sensorOrient - deviceDegrees + 360) % 360;
    }

    private static int degreesToExif(int degrees) {
        switch (degrees) {
            case 90:
                return ExifInterface.ORIENTATION_ROTATE_90;
            case 180:
                return ExifInterface.ORIENTATION_ROTATE_180;
            case 270:
                return ExifInterface.ORIENTATION_ROTATE_270;
            default:
                return ExifInterface.ORIENTATION_NORMAL;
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

    private static Size chooseBestEvenSize(Size[] sizes, int maxW, int maxH, float targetAspect) {
        if (sizes == null || sizes.length == 0) {
            return null;
        }
        Size best = null;
        long bestScore = -1;
        long maxArea = (long) maxW * (long) maxH;

        for (Size s : sizes) {
            int w = s.getWidth();
            int h = s.getHeight();
            if ((w & 1) != 0 || (h & 1) != 0) {
                continue;
            }
            long area = (long) w * (long) h;
            if (area > maxArea) {
                continue;
            }
            if (targetAspect > 0f) {
                float aspect = (float) w / (float) h;
                if (Math.abs(aspect - targetAspect) > 0.05f) {
                    continue;
                }
            }
            if (area > bestScore) {
                bestScore = area;
                best = s;
            }
        }
        if (best != null) {
            return best;
        }
        // Fallback: largest even size without aspect constraint.
        for (Size s : sizes) {
            int w = s.getWidth();
            int h = s.getHeight();
            if ((w & 1) != 0 || (h & 1) != 0) {
                continue;
            }
            long area = (long) w * (long) h;
            if (area > bestScore) {
                bestScore = area;
                best = s;
            }
        }
        return best;
    }

    private void adjustPreviewAspect(Size size) {
        View parent = (View) previewSurface.getParent();
        int parentW = parent.getWidth();
        int parentH = parent.getHeight();
        if (parentW <= 0 || parentH <= 0 || size == null) {
            return;
        }
        // Activity is locked portrait; camera sensor buffers are typically landscape (w > h).
        int contentW = size.getHeight();
        int contentH = size.getWidth();
        float scale = Math.min((float) parentW / contentW, (float) parentH / contentH);
        int targetW = Math.round(contentW * scale);
        int targetH = Math.round(contentH * scale);

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) previewSurface.getLayoutParams();
        lp.width = targetW;
        lp.height = targetH;
        lp.gravity = Gravity.CENTER;
        previewSurface.setLayoutParams(lp);
    }

    private void closeCamera() {
        isCapturing = false;
        try {
            cameraOpenCloseLock.acquire();
            if (captureSession != null) {
                captureSession.close();
                captureSession = null;
            }
            if (cameraDevice != null) {
                cameraDevice.close();
                cameraDevice = null;
            }
            if (yuvReader != null) {
                yuvReader.close();
                yuvReader = null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            cameraOpenCloseLock.release();
        }
    }

    private void updateStatus(final String text) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                statusText.setText(text);
            }
        });
    }

    private void setCaptureUiBusy(final boolean busy, final String message) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                captureButton.setEnabled(!busy);
                burstToggleButton.setEnabled(!busy);
                captureButton.setAlpha(busy ? 0.5f : 1.0f);
                metricsText.setText(message);
            }
        });
    }
}
