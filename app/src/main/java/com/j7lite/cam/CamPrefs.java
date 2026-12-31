package com.j7lite.cam;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Lightweight SharedPreferences wrapper persisting camera tuning, LUT choice,
 * overlays, photo/video options, and user preferences across app launches.
 */
final class CamPrefs {
    private static final String PREF_NAME = "j7litecam_prefs";

    static final int VOL_SHUTTER = 0;
    static final int VOL_ZOOM = 1;
    static final int VOL_EV = 2;
    static final int VOL_SYSTEM = 3;

    static final int AUDIO_CAMCORDER = 0;
    static final int AUDIO_MIC = 1;
    static final int AUDIO_UNPROCESSED = 2;

    static final int GRID_OFF = 0;
    static final int GRID_3X3 = 1;
    static final int GRID_4X4 = 2;
    static final int GRID_GOLDEN = 3;
    static final int GRID_DIAGONAL = 4;
    static final int GRID_CROSSHAIR = 5;

    static final int GUIDE_OFF = 0;
    static final int GUIDE_239 = 1;
    static final int GUIDE_16_9 = 2;
    static final int GUIDE_4_3 = 3;
    static final int GUIDE_1_1 = 4;
    static final int GUIDE_9_16 = 5;

    private final SharedPreferences sp;

    boolean rememberSettings;
    boolean captureModePhoto;
    int resWidth;
    int resHeight;
    int fps;
    int bitrateMbps;
    boolean useHevc;
    int nrMode;
    int edgeMode;
    int stabMode;
    int colorMode;
    int aspectMode;

    String lutId;
    int lutStrengthPct;
    boolean lutBake;

    int gridMode;
    boolean showHorizon;
    boolean showHistogram;
    boolean showZebras;
    boolean showPeaking;
    int frameGuide;

    boolean saveRawDng;
    boolean selfieMirrorSave;
    int audioSource;
    boolean audioMuted;
    int timerSeconds;
    String filePrefix;
    int volumeKeyAction;
    boolean shutterSound;
    boolean hapticTick;

    CamPrefs(Context context) {
        sp = context.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        load();
    }

    void load() {
        rememberSettings = sp.getBoolean("remember", true);
        if (!rememberSettings) {
            resetTuningToCleanDefaults();
        } else {
            captureModePhoto = sp.getBoolean("mode_photo", false);
            resWidth = sp.getInt("res_w", 1920);
            resHeight = sp.getInt("res_h", 1080);
            fps = sp.getInt("fps", 30);
            bitrateMbps = sp.getInt("bitrate_mbps", 0); // 0 = auto pick smart high default from encoder
            useHevc = sp.getBoolean("use_hevc", false);
            nrMode = sp.getInt("nr_mode", -1); // -1 = auto HIGH -> FAST -> OFF
            edgeMode = sp.getInt("edge_mode", 0); // OFF avoids sharpening halos
            stabMode = sp.getInt("stab_mode", OpticalStabilizer.MODE_SOFT);
            colorMode = sp.getInt("color_mode", GlVideoPipeline.COLOR_STD);
            aspectMode = sp.getInt("aspect_mode", 0);
            lutId = sp.getString("lut_id", LutLoader.ID_OFF);
            lutStrengthPct = clamp(sp.getInt("lut_strength", 100), 0, 100);
            lutBake = sp.getBoolean("lut_bake", true);
            gridMode = clamp(sp.getInt("grid_mode", GRID_OFF), GRID_OFF, GRID_CROSSHAIR);
            showHorizon = sp.getBoolean("show_horizon", false);
            showHistogram = sp.getBoolean("show_histogram", false);
            showZebras = sp.getBoolean("show_zebras", false);
            showPeaking = sp.getBoolean("show_peaking", false);
            frameGuide = clamp(sp.getInt("frame_guide", GUIDE_OFF), GUIDE_OFF, GUIDE_9_16);
            saveRawDng = sp.getBoolean("save_raw", false);
            audioSource = clamp(sp.getInt("audio_source", AUDIO_CAMCORDER), AUDIO_CAMCORDER, AUDIO_UNPROCESSED);
            audioMuted = sp.getBoolean("audio_muted", false);
            timerSeconds = sp.getInt("timer_sec", 0);
        }

        // Always load app-level preferences
        selfieMirrorSave = sp.getBoolean("selfie_mirror_save", true);
        filePrefix = sanitizePrefix(sp.getString("file_prefix", "J7VID"));
        volumeKeyAction = clamp(sp.getInt("vol_action", VOL_SHUTTER), VOL_SHUTTER, VOL_SYSTEM);
        shutterSound = sp.getBoolean("shutter_sound", true);
        hapticTick = sp.getBoolean("haptic_tick", true);
    }

    private void resetTuningToCleanDefaults() {
        captureModePhoto = false;
        resWidth = 1920;
        resHeight = 1080;
        fps = 30;
        bitrateMbps = 0;
        useHevc = false;
        nrMode = -1;
        edgeMode = 0;
        stabMode = OpticalStabilizer.MODE_SOFT;
        colorMode = GlVideoPipeline.COLOR_STD;
        aspectMode = 0;
        lutId = LutLoader.ID_OFF;
        lutStrengthPct = 100;
        lutBake = true;
        gridMode = GRID_OFF;
        showHorizon = false;
        showHistogram = false;
        showZebras = false;
        showPeaking = false;
        frameGuide = GUIDE_OFF;
        saveRawDng = false;
        audioSource = AUDIO_CAMCORDER;
        audioMuted = false;
        timerSeconds = 0;
    }

    void save() {
        sp.edit()
                .putBoolean("remember", rememberSettings)
                .putBoolean("mode_photo", captureModePhoto)
                .putInt("res_w", resWidth)
                .putInt("res_h", resHeight)
                .putInt("fps", fps)
                .putInt("bitrate_mbps", bitrateMbps)
                .putBoolean("use_hevc", useHevc)
                .putInt("nr_mode", nrMode)
                .putInt("edge_mode", edgeMode)
                .putInt("stab_mode", stabMode)
                .putInt("color_mode", colorMode)
                .putInt("aspect_mode", aspectMode)
                .putString("lut_id", lutId != null ? lutId : LutLoader.ID_OFF)
                .putInt("lut_strength", clamp(lutStrengthPct, 0, 100))
                .putBoolean("lut_bake", lutBake)
                .putInt("grid_mode", gridMode)
                .putBoolean("show_horizon", showHorizon)
                .putBoolean("show_histogram", showHistogram)
                .putBoolean("show_zebras", showZebras)
                .putBoolean("show_peaking", showPeaking)
                .putInt("frame_guide", frameGuide)
                .putBoolean("save_raw", saveRawDng)
                .putBoolean("selfie_mirror_save", selfieMirrorSave)
                .putInt("audio_source", audioSource)
                .putBoolean("audio_muted", audioMuted)
                .putInt("timer_sec", timerSeconds)
                .putString("file_prefix", sanitizePrefix(filePrefix))
                .putInt("vol_action", volumeKeyAction)
                .putBoolean("shutter_sound", shutterSound)
                .putBoolean("haptic_tick", hapticTick)
                .apply();
    }

    static String sanitizePrefix(String raw) {
        if (raw == null) {
            return "J7VID";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 16; i++) {
            char c = raw.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            }
        }
        return sb.length() > 0 ? sb.toString() : "J7VID";
    }

    static String gridLabel(int mode) {
        switch (mode) {
            case GRID_3X3:
                return "3x3";
            case GRID_4X4:
                return "4x4";
            case GRID_GOLDEN:
                return "PHI";
            case GRID_DIAGONAL:
                return "DIAG";
            case GRID_CROSSHAIR:
                return "CROSS";
            default:
                return "OFF";
        }
    }

    static String guideLabel(int guide) {
        switch (guide) {
            case GUIDE_239:
                return "2.39:1";
            case GUIDE_16_9:
                return "16:9";
            case GUIDE_4_3:
                return "4:3";
            case GUIDE_1_1:
                return "1:1";
            case GUIDE_9_16:
                return "9:16";
            default:
                return "OFF";
        }
    }

    static String audioSourceLabel(int src) {
        switch (src) {
            case AUDIO_MIC:
                return "MIC";
            case AUDIO_UNPROCESSED:
                return "RAW";
            default:
                return "CAM";
        }
    }

    static String volumeActionLabel(int act) {
        switch (act) {
            case VOL_ZOOM:
                return "Zoom";
            case VOL_EV:
                return "EV";
            case VOL_SYSTEM:
                return "System Volume";
            default:
                return "Shutter / REC";
        }
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
