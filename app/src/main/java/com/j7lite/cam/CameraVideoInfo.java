package com.j7lite.cam;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Range;
import android.util.Rational;
import android.util.Size;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Probes Camera2 capabilities (multi-camera, NR/Edge, manual ISO/shutter/MF/WB, RAW/DNG, zoom,
 * flash) and hardware H.264 / H.265 (HEVC) MediaCodec encoder limits.
 */
final class CameraVideoInfo {
    static final class CameraEntry {
        final String id;
        final int facing;
        final String label;
        final int sensorOrientation;

        CameraEntry(String id, int facing, String label, int sensorOrientation) {
            this.id = id;
            this.facing = facing;
            this.label = label;
            this.sensorOrientation = sensorOrientation;
        }

        boolean isFront() {
            return facing == CameraCharacteristics.LENS_FACING_FRONT;
        }
    }

    static final class EncoderInfo {
        final String mime;
        final String name;
        final boolean hardware;
        final Range<Integer> bitrateRange;
        final MediaCodecInfo.VideoCapabilities videoCaps;

        EncoderInfo(
                String mime,
                String name,
                boolean hardware,
                Range<Integer> bitrateRange,
                MediaCodecInfo.VideoCapabilities videoCaps
        ) {
            this.mime = mime;
            this.name = name;
            this.hardware = hardware;
            this.bitrateRange = bitrateRange;
            this.videoCaps = videoCaps;
        }

        int maxMbps() {
            if (bitrateRange == null || bitrateRange.getUpper() <= 0) {
                return 40;
            }
            return Math.max(8, bitrateRange.getUpper() / 1_000_000);
        }

        boolean isSizeSupported(int w, int h) {
            if (videoCaps == null) {
                return true;
            }
            try {
                return videoCaps.isSizeSupported(w, h);
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
    }

    final String cameraId;
    final int lensFacing;
    final boolean isFront;
    final String hardwareLevel;
    final int sensorOrientation;
    final Rect activeArray;
    final int maxAfRegions;
    final int maxAeRegions;

    final int[] nrModes;
    final int[] edgeModes;
    final int[] awbModes;
    final boolean supportsEis;
    final boolean supportsAeLock;
    final boolean hasFlash;
    final boolean supportsRaw;
    final boolean supportsManualSensor;
    final boolean supportsManualFocus;

    final Range<Integer> evRange;
    final Rational evStep;
    final Range<Integer> isoRange;
    final Range<Long> exposureTimeRangeNs;
    final float minFocusDistance;
    final float minZoom;
    final float maxZoom;
    final boolean usesZoomRatioApi;

    final Range<Integer>[] fpsRanges;
    final Size[] mediaCodecSizes;
    final Size maxJpegSize;
    final Size maxRawSize;

    final List<int[]> supportedResolutions;
    final int[] supportedFps;

    final EncoderInfo avcEncoder;
    final EncoderInfo hevcEncoder;
    final String report;

    private CameraVideoInfo(
            String cameraId,
            int lensFacing,
            String hardwareLevel,
            int sensorOrientation,
            Rect activeArray,
            int maxAfRegions,
            int maxAeRegions,
            int[] nrModes,
            int[] edgeModes,
            int[] awbModes,
            boolean supportsEis,
            boolean supportsAeLock,
            boolean hasFlash,
            boolean supportsRaw,
            boolean supportsManualSensor,
            boolean supportsManualFocus,
            Range<Integer> evRange,
            Rational evStep,
            Range<Integer> isoRange,
            Range<Long> exposureTimeRangeNs,
            float minFocusDistance,
            float minZoom,
            float maxZoom,
            boolean usesZoomRatioApi,
            Range<Integer>[] fpsRanges,
            Size[] mediaCodecSizes,
            Size maxJpegSize,
            Size maxRawSize,
            List<int[]> supportedResolutions,
            int[] supportedFps,
            EncoderInfo avcEncoder,
            EncoderInfo hevcEncoder,
            String report
    ) {
        this.cameraId = cameraId;
        this.lensFacing = lensFacing;
        this.isFront = (lensFacing == CameraCharacteristics.LENS_FACING_FRONT);
        this.hardwareLevel = hardwareLevel;
        this.sensorOrientation = sensorOrientation;
        this.activeArray = activeArray;
        this.maxAfRegions = maxAfRegions;
        this.maxAeRegions = maxAeRegions;
        this.nrModes = nrModes;
        this.edgeModes = edgeModes;
        this.awbModes = awbModes;
        this.supportsEis = supportsEis;
        this.supportsAeLock = supportsAeLock;
        this.hasFlash = hasFlash;
        this.supportsRaw = supportsRaw;
        this.supportsManualSensor = supportsManualSensor;
        this.supportsManualFocus = supportsManualFocus;
        this.evRange = evRange;
        this.evStep = evStep;
        this.isoRange = isoRange;
        this.exposureTimeRangeNs = exposureTimeRangeNs;
        this.minFocusDistance = minFocusDistance;
        this.minZoom = minZoom;
        this.maxZoom = maxZoom;
        this.usesZoomRatioApi = usesZoomRatioApi;
        this.fpsRanges = fpsRanges;
        this.mediaCodecSizes = mediaCodecSizes;
        this.maxJpegSize = maxJpegSize;
        this.maxRawSize = maxRawSize;
        this.supportedResolutions = supportedResolutions;
        this.supportedFps = supportedFps;
        this.avcEncoder = avcEncoder;
        this.hevcEncoder = hevcEncoder;
        this.report = report;
    }

    static List<CameraEntry> listCameras(CameraManager manager) {
        List<CameraEntry> result = new ArrayList<>();
        if (manager == null) {
            return result;
        }
        try {
            String[] ids = manager.getCameraIdList();
            int backIdx = 0;
            int frontIdx = 0;
            int extIdx = 0;
            for (String id : ids) {
                try {
                    CameraCharacteristics chars = manager.getCameraCharacteristics(id);
                    Integer facingObj = chars.get(CameraCharacteristics.LENS_FACING);
                    int facing = facingObj != null ? facingObj : CameraCharacteristics.LENS_FACING_BACK;
                    Integer orientObj = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    int orient = orientObj != null ? orientObj : 90;
                    String label;
                    if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                        label = backIdx == 0 ? "BACK" : ("BACK" + (backIdx + 1));
                        // Try tagging ultra-wide by focal length if available
                        if (backIdx > 0) {
                            float[] focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                            if (focals != null && focals.length > 0) {
                                label = String.format(Locale.US, "%.0fmm", focals[0]);
                            }
                        }
                        backIdx++;
                    } else if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                        label = frontIdx == 0 ? "SELFIE" : ("FRONT" + (frontIdx + 1));
                        frontIdx++;
                    } else {
                        label = "EXT" + (++extIdx);
                    }
                    result.add(new CameraEntry(id, facing, label, orient));
                } catch (CameraAccessException | IllegalArgumentException ignored) {
                    // Skip broken/restricted camera ID
                }
            }
        } catch (CameraAccessException ignored) {
        }
        return result;
    }

    static CameraVideoInfo inspect(Context context, String cameraId, CameraCharacteristics chars) {
        SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        boolean hasGyro = sm != null && sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null;
        boolean hasAccel = sm != null && sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null;

        Integer facingObj = chars.get(CameraCharacteristics.LENS_FACING);
        int facing = facingObj != null ? facingObj : CameraCharacteristics.LENS_FACING_BACK;

        Integer hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        String hwName = formatHardwareLevel(hwLevel);

        Integer orientObj = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int orient = orientObj != null ? orientObj : (facing == CameraCharacteristics.LENS_FACING_FRONT ? 270 : 90);

        Rect active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Integer afRegObj = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Integer aeRegObj = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        int afReg = afRegObj != null ? afRegObj : 0;
        int aeReg = aeRegObj != null ? aeRegObj : 0;

        int[] nrModes = nonNull(chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES));
        int[] edgeModes = nonNull(chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES));
        int[] awbModes = nonNull(chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES));
        int[] eisModes = nonNull(chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES));
        int[] caps = nonNull(chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES));
        boolean supportsEis = contains(eisModes, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);

        Boolean aeLockObj = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE);
        boolean supportsAeLock = aeLockObj != null && aeLockObj;

        Boolean flashObj = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
        boolean hasFlash = flashObj != null && flashObj;

        boolean hasRawCap = contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW);
        boolean hasManualSensorCap = contains(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);

        Range<Integer> evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        Range<Integer> isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        boolean supportsManualSensor = hasManualSensorCap && isoRange != null && expRange != null;

        Float minFocusObj = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        float minFocusDist = minFocusObj != null ? minFocusObj : 0f;
        boolean supportsManualFocus = minFocusDist > 0.01f;

        float minZoom = 1.0f;
        float maxZoom = 1.0f;
        boolean usesZoomRatio = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Range<Float> zr = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (zr != null && zr.getUpper() > zr.getLower()) {
                minZoom = zr.getLower();
                maxZoom = zr.getUpper();
                usesZoomRatio = true;
            }
        }
        if (!usesZoomRatio) {
            Float dz = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            if (dz != null && dz > 1.0f) {
                maxZoom = dz;
            }
        }

        Range<Integer>[] fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] codecSizes = map != null ? map.getOutputSizes(MediaCodec.class) : new Size[0];
        if (codecSizes == null) {
            codecSizes = new Size[0];
        }

        Size maxJpeg = pickMaxSize(map != null ? map.getOutputSizes(ImageFormat.JPEG) : null, 1920, 1080);
        Size[] rawSizes = (hasRawCap && map != null) ? map.getOutputSizes(ImageFormat.RAW_SENSOR) : null;
        Size maxRaw = (rawSizes != null && rawSizes.length > 0) ? pickLargest(rawSizes) : null;
        boolean supportsRaw = hasRawCap && maxRaw != null;

        EncoderInfo avc = probeEncoder(MediaFormat.MIMETYPE_VIDEO_AVC);
        EncoderInfo hevc = probeEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC);

        // Build supported video resolutions (4K / 1440p / 1080p / 720p)
        int[][] candidates = {
                {3840, 2160},
                {2560, 1440},
                {1920, 1080},
                {1280, 720}
        };
        List<int[]> resList = new ArrayList<>();
        for (int[] c : candidates) {
            boolean camOk = containsSize(codecSizes, c[0], c[1]);
            boolean encOk = (avc != null && avc.isSizeSupported(c[0], c[1]))
                    || (hevc != null && hevc.isSizeSupported(c[0], c[1]));
            if (camOk && encOk) {
                resList.add(c);
            }
        }
        if (resList.isEmpty()) {
            if (containsSize(codecSizes, 1920, 1080)) {
                resList.add(new int[]{1920, 1080});
            }
            if (containsSize(codecSizes, 1280, 720)) {
                resList.add(new int[]{1280, 720});
            }
            if (resList.isEmpty() && codecSizes.length > 0) {
                Size best = pickMaxSize(codecSizes, 1920, 1080);
                resList.add(new int[]{best.getWidth(), best.getHeight()});
            }
            if (resList.isEmpty()) {
                resList.add(new int[]{1280, 720});
            }
        }

        // Build supported FPS targets (24 / 30 / 60)
        int[] fpsCandidates = {24, 30, 60};
        List<Integer> fpsList = new ArrayList<>();
        if (fpsRanges != null) {
            for (int target : fpsCandidates) {
                for (Range<Integer> r : fpsRanges) {
                    if (r.getUpper() == target || (target == 30 && r.getUpper() >= 28 && r.getUpper() <= 32)) {
                        fpsList.add(target);
                        break;
                    }
                }
            }
        }
        if (fpsList.isEmpty()) {
            fpsList.add(30);
        }
        int[] supportedFps = new int[fpsList.size()];
        for (int i = 0; i < fpsList.size(); i++) {
            supportedFps[i] = fpsList.get(i);
        }

        String facingStr = facing == CameraCharacteristics.LENS_FACING_FRONT ? "FRONT"
                : (facing == CameraCharacteristics.LENS_FACING_BACK ? "BACK" : "EXT");

        StringBuilder sb = new StringBuilder(640);
        sb.append("Device  : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("Android : ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("Camera  : ID ").append(cameraId).append(" (").append(facingStr)
                .append(", ").append(orient).append("°) | ").append(hwName).append('\n');
        if (avc != null) {
            sb.append("H.264   : ").append(avc.name).append(" | max ").append(avc.maxMbps()).append(" Mbps\n");
        }
        if (hevc != null) {
            sb.append("HEVC    : ").append(hevc.name).append(" | max ").append(hevc.maxMbps())
                    .append(" Mbps").append(hevc.hardware ? " (HW)" : " (SW)").append('\n');
        }
        sb.append("VideoRes: ");
        for (int i = 0; i < resList.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(resList.get(i)[1]).append('p');
        }
        sb.append(" | FPS: ").append(Arrays.toString(supportedFps)).append('\n');
        if (maxJpeg != null) {
            sb.append("Photo   : JPEG ").append(maxJpeg.getWidth()).append('x').append(maxJpeg.getHeight())
                    .append(supportsRaw ? (" + RAW/DNG " + maxRaw.getWidth() + "x" + maxRaw.getHeight()) : " (no RAW)")
                    .append('\n');
        }
        sb.append("NR Modes: ").append(formatProcessingModes(nrModes)).append('\n');
        sb.append("EdgeMode: ").append(formatProcessingModes(edgeModes)).append('\n');
        sb.append("Manual  : ISO/SS:").append(supportsManualSensor ? "YES" : "NO")
                .append(" | MF:").append(supportsManualFocus ? "YES" : "NO")
                .append(" | Flash:").append(hasFlash ? "YES" : "NO").append('\n');
        if (supportsManualSensor) {
            sb.append("ISO/Exp : ").append(isoRange.getLower()).append("..").append(isoRange.getUpper())
                    .append(" | ").append(formatExposureNs(expRange.getLower()))
                    .append("..").append(formatExposureNs(expRange.getUpper())).append('\n');
        }
        sb.append("Zoom    : ").append(String.format(Locale.US, "%.1fx..%.1fx", minZoom, maxZoom))
                .append(usesZoomRatio ? " (ratio)" : " (crop)").append('\n');
        sb.append("EIS     : ").append(supportsEis ? "YES" : "NO")
                .append(" | AE Lock: ").append(supportsAeLock ? "YES" : "NO").append('\n');
        sb.append("Sensors : Gyro:").append(hasGyro ? "YES" : "NO")
                .append(" | Accel:").append(hasAccel ? "YES" : "NO").append('\n');
        sb.append("Touch AF: ").append(afReg > 0 ? "YES" : "NO")
                .append(" | AE Reg: ").append(aeReg > 0 ? "YES" : "NO").append('\n');
        if (evRange != null && evStep != null) {
            sb.append("EV Range: ").append(evRange.getLower()).append("..").append(evRange.getUpper())
                    .append(" (step ").append(evStep).append(")\n");
        }
        if (fpsRanges != null) {
            sb.append("FPS Raw : ").append(Arrays.toString(fpsRanges));
        }

        return new CameraVideoInfo(
                cameraId, facing, hwName, orient, active, afReg, aeReg,
                nrModes, edgeModes, awbModes, supportsEis, supportsAeLock, hasFlash,
                supportsRaw, supportsManualSensor, supportsManualFocus,
                evRange, evStep, isoRange, expRange, minFocusDist,
                minZoom, maxZoom, usesZoomRatio,
                fpsRanges, codecSizes, maxJpeg, maxRaw, resList, supportedFps,
                avc, hevc, sb.toString()
        );
    }

    boolean supportsHevcHardware() {
        return hevcEncoder != null && hevcEncoder.hardware;
    }

    boolean supportsHevc() {
        return hevcEncoder != null;
    }

    EncoderInfo getEncoder(boolean hevc) {
        if (hevc && hevcEncoder != null) {
            return hevcEncoder;
        }
        return avcEncoder;
    }

    /**
     * Generates a curated bitrate ladder up to the encoder's true hardware upper limit.
     * Example: 40M -> [17, 25, 30, 40]; 60M -> [20, 30, 40, 50, 60]; 100M -> [25, 40, 60, 80, 100].
     */
    int[] bitrateLadderMbps(boolean hevc) {
        EncoderInfo enc = getEncoder(hevc);
        int maxMbps = enc != null ? enc.maxMbps() : 40;
        Set<Integer> rungs = new LinkedHashSet<>();
        if (maxMbps <= 40) {
            int[] base = {17, 25, 30, 40};
            for (int v : base) {
                if (v <= maxMbps) rungs.add(v);
            }
        } else {
            int[] base = {20, 30, 40, 50, 60, 80, 100, 120, 150, 200};
            for (int v : base) {
                if (v <= maxMbps) rungs.add(v);
            }
        }
        rungs.add(maxMbps);
        int[] out = new int[rungs.size()];
        int i = 0;
        for (Integer v : rungs) {
            out[i++] = v;
        }
        return out;
    }

    boolean supportsNrMode(int mode) {
        return contains(nrModes, mode);
    }

    boolean supportsEdgeMode(int mode) {
        return contains(edgeModes, mode);
    }

    boolean supportsAwbMode(int mode) {
        return contains(awbModes, mode);
    }

    boolean supportsMediaCodecSize(int width, int height) {
        return containsSize(mediaCodecSizes, width, height);
    }

    boolean supportsFps(int targetFps) {
        for (int f : supportedFps) {
            if (f == targetFps) {
                return true;
            }
        }
        return false;
    }

    Range<Integer> chooseBestFpsRange(int targetFps) {
        if (fpsRanges == null || fpsRanges.length == 0) {
            return new Range<>(targetFps, targetFps);
        }
        Range<Integer> bestFixed = null;
        Range<Integer> bestEndingAtTarget = null;
        for (Range<Integer> r : fpsRanges) {
            int lo = r.getLower();
            int hi = r.getUpper();
            if (lo == targetFps && hi == targetFps) {
                bestFixed = r;
                break;
            }
            if (hi == targetFps) {
                if (bestEndingAtTarget == null || lo > bestEndingAtTarget.getLower()) {
                    bestEndingAtTarget = r;
                }
            }
        }
        if (bestFixed != null) {
            return bestFixed;
        }
        if (bestEndingAtTarget != null) {
            return bestEndingAtTarget;
        }
        return fpsRanges[fpsRanges.length - 1];
    }

    private static EncoderInfo probeEncoder(String mime) {
        String bestName = null;
        boolean bestHw = false;
        Range<Integer> bestRange = null;
        MediaCodecInfo.VideoCapabilities bestCaps = null;

        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder()) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (!mime.equalsIgnoreCase(type)) {
                    continue;
                }
                String name = info.getName();
                boolean isSw = name.startsWith("OMX.google.")
                        || name.startsWith("c2.android.")
                        || name.toLowerCase(Locale.US).contains(".sw.");
                boolean isHw = !isSw;
                if (bestName == null || (isHw && !bestHw)) {
                    try {
                        MediaCodecInfo.VideoCapabilities vc =
                                info.getCapabilitiesForType(type).getVideoCapabilities();
                        Range<Integer> br = vc != null ? vc.getBitrateRange() : null;
                        bestName = name;
                        bestHw = isHw;
                        bestRange = br;
                        bestCaps = vc;
                    } catch (IllegalArgumentException ignored) {
                    }
                } else if (isHw && bestHw && bestRange != null) {
                    try {
                        MediaCodecInfo.VideoCapabilities vc =
                                info.getCapabilitiesForType(type).getVideoCapabilities();
                        Range<Integer> br = vc != null ? vc.getBitrateRange() : null;
                        if (br != null && br.getUpper() > bestRange.getUpper()) {
                            bestName = name;
                            bestRange = br;
                            bestCaps = vc;
                        }
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        }
        if (bestName == null) {
            return null;
        }
        return new EncoderInfo(mime, bestName, bestHw, bestRange, bestCaps);
    }

    private static boolean containsSize(Size[] sizes, int w, int h) {
        if (sizes == null) {
            return false;
        }
        for (Size s : sizes) {
            if (s.getWidth() == w && s.getHeight() == h) {
                return true;
            }
        }
        return false;
    }

    private static Size pickLargest(Size[] sizes) {
        Size best = sizes[0];
        long bestArea = (long) best.getWidth() * best.getHeight();
        for (Size s : sizes) {
            long a = (long) s.getWidth() * s.getHeight();
            if (a > bestArea) {
                bestArea = a;
                best = s;
            }
        }
        return best;
    }

    private static Size pickMaxSize(Size[] sizes, int fallbackW, int fallbackH) {
        if (sizes == null || sizes.length == 0) {
            return new Size(fallbackW, fallbackH);
        }
        // Prefer largest up to ~20MP to stay lightweight on memory/encoding speed
        long maxPixels = 20_000_000L;
        Size bestUnder = null;
        long bestUnderArea = 0;
        for (Size s : sizes) {
            long a = (long) s.getWidth() * s.getHeight();
            if (a <= maxPixels && a > bestUnderArea) {
                bestUnder = s;
                bestUnderArea = a;
            }
        }
        return bestUnder != null ? bestUnder : pickLargest(sizes);
    }

    private static int[] nonNull(int[] arr) {
        return arr != null ? arr : new int[0];
    }

    private static boolean contains(int[] arr, int value) {
        for (int v : arr) {
            if (v == value) {
                return true;
            }
        }
        return false;
    }

    private static String formatHardwareLevel(Integer level) {
        if (level == null) {
            return "UNKNOWN";
        }
        switch (level) {
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY:
                return "LEGACY";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED:
                return "LIMITED";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL:
                return "FULL";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3:
                return "LEVEL_3";
            default:
                return "LEVEL_" + level;
        }
    }

    static String formatProcessingMode(int mode) {
        switch (mode) {
            case CameraMetadata.NOISE_REDUCTION_MODE_OFF:
                return "OFF";
            case CameraMetadata.NOISE_REDUCTION_MODE_FAST:
                return "FAST";
            case CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY:
                return "HIGH";
            case CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG:
                return "ZSL";
            case CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL:
                return "MIN";
            default:
                return String.valueOf(mode);
        }
    }

    private static String formatProcessingModes(int[] modes) {
        if (modes.length == 0) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < modes.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(formatProcessingMode(modes[i]));
        }
        return sb.toString();
    }

    static String formatExposureNs(long ns) {
        if (ns <= 0) {
            return "AUTO";
        }
        if (ns >= 1_000_000_000L) {
            return String.format(Locale.US, "%.1fs", ns / 1_000_000_000.0);
        }
        double denom = 1_000_000_000.0 / ns;
        if (denom >= 1.5) {
            return "1/" + Math.round(denom);
        }
        return String.format(Locale.US, "%.2fs", ns / 1_000_000_000.0);
    }
}
