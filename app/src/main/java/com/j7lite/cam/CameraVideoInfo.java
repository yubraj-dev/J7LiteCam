package com.j7lite.cam;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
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

import java.util.Arrays;

/**
 * Probes Camera2 video tuning controls and the hardware H.264 MediaCodec encoder.
 */
final class CameraVideoInfo {
    final String cameraId;
    final String hardwareLevel;
    final int sensorOrientation;
    final Rect activeArray;
    final int maxAfRegions;
    final int maxAeRegions;

    final int[] nrModes;
    final int[] edgeModes;
    final boolean supportsEis;
    final boolean supportsAeLock;
    final Range<Integer> evRange;
    final Rational evStep;
    final Range<Integer>[] fpsRanges;
    final Size[] mediaCodecSizes;

    final String encoderName;
    final Range<Integer> encoderBitrateRange;
    final String report;

    private CameraVideoInfo(
            String cameraId,
            String hardwareLevel,
            int sensorOrientation,
            Rect activeArray,
            int maxAfRegions,
            int maxAeRegions,
            int[] nrModes,
            int[] edgeModes,
            boolean supportsEis,
            boolean supportsAeLock,
            Range<Integer> evRange,
            Rational evStep,
            Range<Integer>[] fpsRanges,
            Size[] mediaCodecSizes,
            String encoderName,
            Range<Integer> encoderBitrateRange,
            String report
    ) {
        this.cameraId = cameraId;
        this.hardwareLevel = hardwareLevel;
        this.sensorOrientation = sensorOrientation;
        this.activeArray = activeArray;
        this.maxAfRegions = maxAfRegions;
        this.maxAeRegions = maxAeRegions;
        this.nrModes = nrModes;
        this.edgeModes = edgeModes;
        this.supportsEis = supportsEis;
        this.supportsAeLock = supportsAeLock;
        this.evRange = evRange;
        this.evStep = evStep;
        this.fpsRanges = fpsRanges;
        this.mediaCodecSizes = mediaCodecSizes;
        this.encoderName = encoderName;
        this.encoderBitrateRange = encoderBitrateRange;
        this.report = report;
    }

    static CameraVideoInfo inspect(Context context, String cameraId, CameraCharacteristics chars) {
        SensorManager sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        boolean hasGyro = sm != null && sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null;
        boolean hasAccel = sm != null && sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null;

        Integer hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        String hwName = formatHardwareLevel(hwLevel);

        Integer orientObj = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int orient = orientObj != null ? orientObj : 90;

        Rect active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Integer afRegObj = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Integer aeRegObj = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        int afReg = afRegObj != null ? afRegObj : 0;
        int aeReg = aeRegObj != null ? aeRegObj : 0;

        int[] nrModes = nonNull(chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES));
        int[] edgeModes = nonNull(chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES));
        int[] eisModes = nonNull(chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES));
        boolean supportsEis = contains(eisModes, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON);

        Boolean aeLockObj = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE);
        boolean supportsAeLock = aeLockObj != null && aeLockObj;

        Range<Integer> evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        Range<Integer>[] fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);

        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] codecSizes = map != null ? map.getOutputSizes(MediaCodec.class) : new Size[0];

        // Inspect hardware H.264 encoder limits
        String encName = "unknown";
        Range<Integer> bitrateRange = null;
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (!info.isEncoder()) {
                continue;
            }
            for (String type : info.getSupportedTypes()) {
                if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) {
                    boolean isSw = info.getName().startsWith("OMX.google.")
                            || info.getName().startsWith("c2.android.");
                    if ("unknown".equals(encName) || !isSw) {
                        encName = info.getName();
                        try {
                            MediaCodecInfo.VideoCapabilities vc =
                                    info.getCapabilitiesForType(type).getVideoCapabilities();
                            if (vc != null) {
                                bitrateRange = vc.getBitrateRange();
                            }
                        } catch (IllegalArgumentException ignored) {
                            // Keep going
                        }
                        if (!isSw) {
                            break;
                        }
                    }
                }
            }
        }

        StringBuilder sb = new StringBuilder(512);
        sb.append("Device  : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("Android : ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("Camera  : ID ").append(cameraId).append(" | Level: ").append(hwName).append('\n');
        sb.append("Encoder : ").append(encName).append('\n');
        if (bitrateRange != null) {
            sb.append("MaxRate : ").append(bitrateRange.getUpper() / 1_000_000f).append(" Mbps\n");
        }
        sb.append("NR Modes: ").append(formatProcessingModes(nrModes)).append('\n');
        sb.append("EdgeMode: ").append(formatProcessingModes(edgeModes)).append('\n');
        sb.append("EIS     : ").append(supportsEis ? "YES" : "NO")
                .append(" | AE Lock: ").append(supportsAeLock ? "YES" : "NO").append('\n');
        sb.append("Sensors : Gyro:").append(hasGyro ? "YES" : "NO")
                .append(" | Accel:").append(hasAccel ? "YES" : "NO").append('\n');
        sb.append("StabEng : Optical GPU EIS (no gyro needed)\n");
        sb.append("Touch AF: ").append(afReg > 0 ? "YES" : "NO")
                .append(" | AE Reg: ").append(aeReg > 0 ? "YES" : "NO").append('\n');
        if (evRange != null && evStep != null) {
            sb.append("EV Range: ").append(evRange.getLower()).append("..").append(evRange.getUpper())
                    .append(" (step ").append(evStep).append(")\n");
        }
        if (fpsRanges != null) {
            sb.append("FPS     : ").append(Arrays.toString(fpsRanges));
        }

        return new CameraVideoInfo(
                cameraId, hwName, orient, active, afReg, aeReg,
                nrModes, edgeModes, supportsEis, supportsAeLock,
                evRange, evStep, fpsRanges, codecSizes != null ? codecSizes : new Size[0],
                encName, bitrateRange, sb.toString()
        );
    }

    boolean supportsNrMode(int mode) {
        return contains(nrModes, mode);
    }

    boolean supportsEdgeMode(int mode) {
        return contains(edgeModes, mode);
    }

    boolean supportsMediaCodecSize(int width, int height) {
        for (Size s : mediaCodecSizes) {
            if (s.getWidth() == width && s.getHeight() == height) {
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

    private static String formatProcessingModes(int[] modes) {
        if (modes.length == 0) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < modes.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            switch (modes[i]) {
                case 0:
                    sb.append("OFF");
                    break;
                case 1:
                    sb.append("FAST");
                    break;
                case 2:
                    sb.append("HIGH");
                    break;
                case 3:
                    sb.append("ZERO_LAG");
                    break;
                default:
                    sb.append(modes[i]);
                    break;
            }
        }
        return sb.toString();
    }
}
