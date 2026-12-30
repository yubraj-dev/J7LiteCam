package com.j7lite.cam;

import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.util.Range;
import android.util.Size;

import java.util.Arrays;

/**
 * Lightweight Camera2 capability probe designed for older devices like the Galaxy J7 Prime.
 */
final class CameraCapabilitiesInfo {
    final String cameraId;
    final String hardwareLevel;
    final boolean supportsRaw;
    final boolean supportsManualSensor;
    final boolean supportsBurst;
    final int sensorOrientation;
    final Size maxYuvSize;
    final Size maxRawSize;
    final Size maxJpegSize;
    final String report;

    private CameraCapabilitiesInfo(
            String cameraId,
            String hardwareLevel,
            boolean supportsRaw,
            boolean supportsManualSensor,
            boolean supportsBurst,
            int sensorOrientation,
            Size maxYuvSize,
            Size maxRawSize,
            Size maxJpegSize,
            String report
    ) {
        this.cameraId = cameraId;
        this.hardwareLevel = hardwareLevel;
        this.supportsRaw = supportsRaw;
        this.supportsManualSensor = supportsManualSensor;
        this.supportsBurst = supportsBurst;
        this.sensorOrientation = sensorOrientation;
        this.maxYuvSize = maxYuvSize;
        this.maxRawSize = maxRawSize;
        this.maxJpegSize = maxJpegSize;
        this.report = report;
    }

    static CameraCapabilitiesInfo inspect(String cameraId, CameraCharacteristics chars, boolean hasNeon) {
        Integer hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        String hwName = formatHardwareLevel(hwLevel);

        int[] caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        boolean raw = hasCapability(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW);
        boolean manual = hasCapability(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
        boolean burst = hasCapability(caps, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE);

        Integer orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        int sensorOrient = orientation != null ? orientation : 90;

        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size maxYuv = largestEvenSize(map != null ? map.getOutputSizes(ImageFormat.YUV_420_888) : null);
        Size maxRaw = (raw && map != null) ? largestEvenSize(map.getOutputSizes(ImageFormat.RAW_SENSOR)) : null;
        Size maxJpeg = largestEvenSize(map != null ? map.getOutputSizes(ImageFormat.JPEG) : null);

        Range<Integer> isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);

        StringBuilder sb = new StringBuilder(384);
        sb.append("Device : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABIs   : ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
        sb.append("NEON   : ").append(hasNeon ? "ENABLED (fast path)" : "disabled (scalar)").append('\n');
        sb.append("Camera : ID ").append(cameraId).append(" | Level: ").append(hwName).append('\n');
        sb.append("RAW    : ").append(raw ? "SUPPORTED" : "NOT supported (use YUV stack)").append('\n');
        sb.append("Manual : ").append(manual ? "YES" : "NO").append(" | Burst: ").append(burst ? "YES" : "NO").append('\n');
        sb.append("Orient : ").append(sensorOrient).append(" deg\n");
        sb.append("MaxYUV : ").append(maxYuv != null ? maxYuv.toString() : "none").append('\n');
        sb.append("MaxRAW : ").append(maxRaw != null ? maxRaw.toString() : "none").append('\n');
        sb.append("MaxJPG : ").append(maxJpeg != null ? maxJpeg.toString() : "none").append('\n');
        if (isoRange != null) {
            sb.append("ISO    : ").append(isoRange.getLower()).append("..").append(isoRange.getUpper()).append('\n');
        }
        if (expRange != null) {
            sb.append("Shutter: ").append(expRange.getLower() / 1_000_000f)
                    .append("..").append(expRange.getUpper() / 1_000_000f).append(" ms");
        }

        return new CameraCapabilitiesInfo(
                cameraId, hwName, raw, manual, burst, sensorOrient,
                maxYuv, maxRaw, maxJpeg, sb.toString()
        );
    }

    private static boolean hasCapability(int[] caps, int target) {
        if (caps == null) {
            return false;
        }
        for (int c : caps) {
            if (c == target) {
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

    private static Size largestEvenSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            return null;
        }
        Size best = null;
        long bestArea = 0;
        for (Size s : sizes) {
            if ((s.getWidth() & 1) != 0 || (s.getHeight() & 1) != 0) {
                continue;
            }
            long area = (long) s.getWidth() * (long) s.getHeight();
            if (area > bestArea) {
                bestArea = area;
                best = s;
            }
        }
        return best;
    }
}
