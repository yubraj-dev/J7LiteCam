package com.j7lite.cam;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java 3D LUT (.cube) loader, procedural preset generator, and 2D atlas packer
 * for universal OpenGL ES 2.0 playback (no sampler3D extension required).
 *
 * Atlas layout: width = size * size, height = size, RGBA_8888.
 * Pixel (b * size + r, g) stores RGB for lattice index (r, g, b).
 * Cubes larger than 33 (e.g. 64^3) are cleanly downsampled to 32^3 to stay well inside
 * Mali-T830 / older GPU texture limits and keep memory tiny (~128 KB).
 */
final class LutLoader {
    static final String ID_OFF = "builtin:off";
    static final String ID_FILM = "builtin:film";
    static final String ID_TEAL_ORANGE = "builtin:teal_orange";
    static final String ID_WARM = "builtin:warm";
    static final String ID_MONO = "builtin:mono";

    private static final int MAX_ATLAS_DIM = 33;
    private static final int BUILTIN_SIZE = 17;

    static final class LutEntry {
        final String id;
        final String label;
        final boolean builtIn;

        LutEntry(String id, String label, boolean builtIn) {
            this.id = id;
            this.label = label;
            this.builtIn = builtIn;
        }
    }

    static final class LutData {
        final String id;
        final String label;
        final int size;
        final float[] rgb;          // size * size * size * 3, indexed by ((b * size + g) * size + r) * 3
        final ByteBuffer atlasRgba; // (size * size) * size * 4 bytes

        LutData(String id, String label, int size, float[] rgb, ByteBuffer atlasRgba) {
            this.id = id;
            this.label = label;
            this.size = size;
            this.rgb = rgb;
            this.atlasRgba = atlasRgba;
        }

        int atlasWidth() {
            return size * size;
        }

        int atlasHeight() {
            return size;
        }
    }

    static File getLutsDir(Context context) {
        File dir = new File(context.getFilesDir(), "luts");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    static List<LutEntry> listAvailable(Context context) {
        List<LutEntry> entries = new ArrayList<>();
        entries.add(new LutEntry(ID_OFF, "OFF", true));
        entries.add(new LutEntry(ID_FILM, "FILM", true));
        entries.add(new LutEntry(ID_TEAL_ORANGE, "TEAL-O", true));
        entries.add(new LutEntry(ID_WARM, "WARM", true));
        entries.add(new LutEntry(ID_MONO, "MONO", true));

        File dir = getLutsDir(context);
        File[] files = dir.listFiles();
        if (files != null) {
            Arrays.sort(files, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            for (File f : files) {
                if (f.isFile() && f.getName().toLowerCase(Locale.US).endsWith(".cube")) {
                    String base = f.getName();
                    int dot = base.lastIndexOf('.');
                    String title = dot > 0 ? base.substring(0, dot) : base;
                    if (title.length() > 14) {
                        title = title.substring(0, 14);
                    }
                    entries.add(new LutEntry("file:" + f.getName(), title, false));
                }
            }
        }
        return entries;
    }

    static LutData loadById(Context context, String id) {
        if (id == null || ID_OFF.equals(id)) {
            return null;
        }
        if (ID_FILM.equals(id)) {
            return buildPreset(ID_FILM, "FILM", 1);
        }
        if (ID_TEAL_ORANGE.equals(id)) {
            return buildPreset(ID_TEAL_ORANGE, "TEAL-O", 2);
        }
        if (ID_WARM.equals(id)) {
            return buildPreset(ID_WARM, "WARM", 3);
        }
        if (ID_MONO.equals(id)) {
            return buildPreset(ID_MONO, "MONO", 4);
        }
        if (id.startsWith("file:")) {
            String name = id.substring("file:".length());
            // Prevent path traversal
            if (name.contains("/") || name.contains("\\") || name.contains("..")) {
                return null;
            }
            File f = new File(getLutsDir(context), name);
            if (!f.exists() || !f.isFile()) {
                return null;
            }
            try (FileInputStream fis = new FileInputStream(f)) {
                String label = name.endsWith(".cube") ? name.substring(0, name.length() - 5) : name;
                return parseCube(id, label, fis);
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    static LutEntry importCubeUri(Context context, Uri uri, String displayName) throws IOException {
        ContentResolver cr = context.getContentResolver();
        String safe = sanitizeFileName(displayName);
        if (!safe.toLowerCase(Locale.US).endsWith(".cube")) {
            safe = safe + ".cube";
        }
        File dest = new File(getLutsDir(context), safe);
        // Copy first to a temp file and validate by parsing
        File tmp = new File(getLutsDir(context), ".import_tmp.cube");
        try (InputStream in = cr.openInputStream(uri);
             FileOutputStream out = new FileOutputStream(tmp)) {
            if (in == null) {
                throw new IOException("Cannot open selected LUT file");
            }
            byte[] buf = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > 20L * 1024L * 1024L) {
                    throw new IOException("LUT file too large (>20 MB)");
                }
                out.write(buf, 0, n);
            }
        }

        // Validate .cube syntax before moving into place
        try (FileInputStream check = new FileInputStream(tmp)) {
            LutData parsed = parseCube("file:" + safe, safe, check);
            if (parsed == null) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("Invalid or unsupported .cube LUT");
            }
        } catch (IOException | RuntimeException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException(e.getMessage());
        }

        if (dest.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dest.delete();
        }
        if (!tmp.renameTo(dest)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Could not save imported LUT");
        }
        String label = safe.substring(0, safe.length() - 5);
        if (label.length() > 14) {
            label = label.substring(0, 14);
        }
        return new LutEntry("file:" + safe, label, false);
    }

    static boolean deleteImported(Context context, String id) {
        if (id == null || !id.startsWith("file:")) {
            return false;
        }
        String name = id.substring("file:".length());
        if (name.contains("/") || name.contains("\\") || name.contains("..")) {
            return false;
        }
        File f = new File(getLutsDir(context), name);
        return f.exists() && f.delete();
    }

    static LutData parseCube(String id, String label, InputStream in) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        int size = -1;
        float minR = 0f, minG = 0f, minB = 0f;
        float maxR = 1f, maxG = 1f, maxB = 1f;
        float[] raw = null;
        int cursor = 0;
        String parsedTitle = label;

        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("TITLE")) {
                int q1 = trimmed.indexOf('"');
                int q2 = trimmed.lastIndexOf('"');
                if (q1 >= 0 && q2 > q1) {
                    String t = trimmed.substring(q1 + 1, q2).trim();
                    if (!t.isEmpty()) {
                        parsedTitle = t.length() > 14 ? t.substring(0, 14) : t;
                    }
                }
                continue;
            }
            if (trimmed.startsWith("LUT_1D_SIZE")) {
                throw new IOException("1D .cube LUTs are not supported (use 3D LUT)");
            }
            if (trimmed.startsWith("LUT_3D_SIZE")) {
                String[] parts = trimmed.split("\\s+");
                if (parts.length >= 2) {
                    size = Integer.parseInt(parts[1]);
                    if (size < 2 || size > 65) {
                        throw new IOException("Unsupported LUT size: " + size);
                    }
                    raw = new float[size * size * size * 3];
                }
                continue;
            }
            if (trimmed.startsWith("DOMAIN_MIN")) {
                String[] parts = trimmed.split("\\s+");
                if (parts.length >= 4) {
                    minR = Float.parseFloat(parts[1]);
                    minG = Float.parseFloat(parts[2]);
                    minB = Float.parseFloat(parts[3]);
                }
                continue;
            }
            if (trimmed.startsWith("DOMAIN_MAX")) {
                String[] parts = trimmed.split("\\s+");
                if (parts.length >= 4) {
                    maxR = Float.parseFloat(parts[1]);
                    maxG = Float.parseFloat(parts[2]);
                    maxB = Float.parseFloat(parts[3]);
                }
                continue;
            }
            // Data row: r g b
            char first = trimmed.charAt(0);
            if ((first >= '0' && first <= '9') || first == '-' || first == '.' || first == '+') {
                if (raw == null) {
                    continue;
                }
                String[] parts = trimmed.split("\\s+");
                if (parts.length >= 3 && cursor + 3 <= raw.length) {
                    float r = normalize(Float.parseFloat(parts[0]), minR, maxR);
                    float g = normalize(Float.parseFloat(parts[1]), minG, maxG);
                    float b = normalize(Float.parseFloat(parts[2]), minB, maxB);
                    raw[cursor++] = r;
                    raw[cursor++] = g;
                    raw[cursor++] = b;
                }
            }
        }

        if (size < 2 || raw == null || cursor < raw.length) {
            throw new IOException("Incomplete 3D .cube data");
        }

        int finalSize = size;
        float[] finalRgb = raw;
        if (size > MAX_ATLAS_DIM) {
            finalSize = 32;
            finalRgb = downsample(raw, size, finalSize);
        }
        ByteBuffer atlas = packAtlas(finalRgb, finalSize);
        return new LutData(id, parsedTitle, finalSize, finalRgb, atlas);
    }

    private static LutData buildPreset(String id, String label, int type) {
        int n = BUILTIN_SIZE;
        float[] rgb = new float[n * n * n * 3];
        int p = 0;
        float inv = 1.0f / (n - 1);
        for (int b = 0; b < n; b++) {
            float fb = b * inv;
            for (int g = 0; g < n; g++) {
                float fg = g * inv;
                for (int r = 0; r < n; r++) {
                    float fr = r * inv;
                    float outR = fr;
                    float outG = fg;
                    float outB = fb;

                    switch (type) {
                        case 1: { // FILM: soft lifted shadows, gentle S-curve, subtle warm highlights
                            outR = sCurve(fr, 0.28f) * 0.96f + 0.03f;
                            outG = sCurve(fg, 0.24f) * 0.95f + 0.03f;
                            outB = sCurve(fb, 0.20f) * 0.92f + 0.045f;
                            float l = 0.2126f * outR + 0.7152f * outG + 0.0722f * outB;
                            outR = mix(l, outR, 0.92f) + 0.025f * l;
                            outG = mix(l, outG, 0.92f) + 0.01f * l;
                            outB = mix(l, outB, 0.90f) - 0.015f * l;
                            break;
                        }
                        case 2: { // TEAL-ORANGE: cool shadows, warm skin/highlights
                            float l = 0.2126f * fr + 0.7152f * fg + 0.0722f * fb;
                            float shad = Math.max(0f, 1f - l * 1.9f);
                            float high = Math.max(0f, (l - 0.35f) * 1.54f);
                            outR = sCurve(fr, 0.22f) - 0.07f * shad + 0.09f * high;
                            outG = sCurve(fg, 0.22f) + 0.02f * shad + 0.02f * high;
                            outB = sCurve(fb, 0.22f) + 0.09f * shad - 0.08f * high;
                            break;
                        }
                        case 3: { // WARM: golden daylight tone
                            outR = sCurve(fr, 0.16f) * 1.05f + 0.015f;
                            outG = sCurve(fg, 0.15f) * 1.01f + 0.005f;
                            outB = sCurve(fb, 0.14f) * 0.90f;
                            break;
                        }
                        case 4: { // MONO: crisp classic monochrome
                            float l = 0.299f * fr + 0.587f * fg + 0.114f * fb;
                            float m = sCurve(l, 0.34f);
                            outR = m;
                            outG = m;
                            outB = m;
                            break;
                        }
                        default:
                            break;
                    }

                    rgb[p++] = clamp01(outR);
                    rgb[p++] = clamp01(outG);
                    rgb[p++] = clamp01(outB);
                }
            }
        }
        return new LutData(id, label, n, rgb, packAtlas(rgb, n));
    }

    /**
     * Applies this 3D LUT directly to a Bitmap (used when baking LUTs onto saved JPEG photos).
     */
    static Bitmap applyLutToBitmap(Bitmap src, LutData lut, float strength) {
        if (src == null || lut == null || strength <= 0.001f) {
            return src;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        Bitmap out = src.isMutable() ? src : src.copy(Bitmap.Config.ARGB_8888, true);
        int[] row = new int[w];
        float s = clamp01(strength);
        float invS = 1f - s;
        int n = lut.size;
        int maxIdx = n - 1;
        float[] tbl = lut.rgb;

        for (int y = 0; y < h; y++) {
            out.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                int argb = row[x];
                int a = (argb >>> 24) & 0xFF;
                float r = ((argb >>> 16) & 0xFF) / 255f;
                float g = ((argb >>> 8) & 0xFF) / 255f;
                float b = (argb & 0xFF) / 255f;

                float rf = r * maxIdx;
                float gf = g * maxIdx;
                float bf = b * maxIdx;
                int r0 = (int) rf;
                int g0 = (int) gf;
                int b0 = (int) bf;
                int r1 = Math.min(r0 + 1, maxIdx);
                int g1 = Math.min(g0 + 1, maxIdx);
                int b1 = Math.min(b0 + 1, maxIdx);
                float dr = rf - r0;
                float dg = gf - g0;
                float db = bf - b0;

                int i000 = ((b0 * n + g0) * n + r0) * 3;
                int i100 = ((b0 * n + g0) * n + r1) * 3;
                int i010 = ((b0 * n + g1) * n + r0) * 3;
                int i110 = ((b0 * n + g1) * n + r1) * 3;
                int i001 = ((b1 * n + g0) * n + r0) * 3;
                int i101 = ((b1 * n + g0) * n + r1) * 3;
                int i011 = ((b1 * n + g1) * n + r0) * 3;
                int i111 = ((b1 * n + g1) * n + r1) * 3;

                float lr = trilerp(tbl, i000, i100, i010, i110, i001, i101, i011, i111, 0, dr, dg, db);
                float lg = trilerp(tbl, i000, i100, i010, i110, i001, i101, i011, i111, 1, dr, dg, db);
                float lb = trilerp(tbl, i000, i100, i010, i110, i001, i101, i011, i111, 2, dr, dg, db);

                int nr = clamp255((r * invS + lr * s) * 255f);
                int ng = clamp255((g * invS + lg * s) * 255f);
                int nb = clamp255((b * invS + lb * s) * 255f);
                row[x] = (a << 24) | (nr << 16) | (ng << 8) | nb;
            }
            out.setPixels(row, 0, w, 0, y, w, 1);
        }
        return out;
    }

    private static float[] downsample(float[] src, int srcN, int dstN) {
        float[] dst = new float[dstN * dstN * dstN * 3];
        int srcMax = srcN - 1;
        float scale = (float) srcMax / (dstN - 1);
        int p = 0;
        for (int b = 0; b < dstN; b++) {
            float bf = b * scale;
            int b0 = (int) bf;
            int b1 = Math.min(b0 + 1, srcMax);
            float db = bf - b0;
            for (int g = 0; g < dstN; g++) {
                float gf = g * scale;
                int g0 = (int) gf;
                int g1 = Math.min(g0 + 1, srcMax);
                float dg = gf - g0;
                for (int r = 0; r < dstN; r++) {
                    float rf = r * scale;
                    int r0 = (int) rf;
                    int r1 = Math.min(r0 + 1, srcMax);
                    float dr = rf - r0;
                    int i000 = ((b0 * srcN + g0) * srcN + r0) * 3;
                    int i100 = ((b0 * srcN + g0) * srcN + r1) * 3;
                    int i010 = ((b0 * srcN + g1) * srcN + r0) * 3;
                    int i110 = ((b0 * srcN + g1) * srcN + r1) * 3;
                    int i001 = ((b1 * srcN + g0) * srcN + r0) * 3;
                    int i101 = ((b1 * srcN + g0) * srcN + r1) * 3;
                    int i011 = ((b1 * srcN + g1) * srcN + r0) * 3;
                    int i111 = ((b1 * srcN + g1) * srcN + r1) * 3;
                    dst[p++] = trilerp(src, i000, i100, i010, i110, i001, i101, i011, i111, 0, dr, dg, db);
                    dst[p++] = trilerp(src, i000, i100, i010, i110, i001, i101, i011, i111, 1, dr, dg, db);
                    dst[p++] = trilerp(src, i000, i100, i010, i110, i001, i101, i011, i111, 2, dr, dg, db);
                }
            }
        }
        return dst;
    }

    private static ByteBuffer packAtlas(float[] rgb, int n) {
        int atlasW = n * n;
        ByteBuffer buf = ByteBuffer.allocateDirect(atlasW * n * 4).order(ByteOrder.nativeOrder());
        for (int g = 0; g < n; g++) {
            for (int b = 0; b < n; b++) {
                for (int r = 0; r < n; r++) {
                    int idx = ((b * n + g) * n + r) * 3;
                    buf.put((byte) clamp255(rgb[idx] * 255f));
                    buf.put((byte) clamp255(rgb[idx + 1] * 255f));
                    buf.put((byte) clamp255(rgb[idx + 2] * 255f));
                    buf.put((byte) 255);
                }
            }
        }
        buf.position(0);
        return buf;
    }

    private static float trilerp(
            float[] t,
            int i000, int i100, int i010, int i110,
            int i001, int i101, int i011, int i111,
            int ch, float dr, float dg, float db
    ) {
        float c00 = t[i000 + ch] + (t[i100 + ch] - t[i000 + ch]) * dr;
        float c10 = t[i010 + ch] + (t[i110 + ch] - t[i010 + ch]) * dr;
        float c01 = t[i001 + ch] + (t[i101 + ch] - t[i001 + ch]) * dr;
        float c11 = t[i011 + ch] + (t[i111 + ch] - t[i011 + ch]) * dr;
        float c0 = c00 + (c10 - c00) * dg;
        float c1 = c01 + (c11 - c01) * dg;
        return c0 + (c1 - c0) * db;
    }

    private static float sCurve(float x, float strength) {
        float smooth = x * x * (3f - 2f * x);
        return mix(x, smooth, strength);
    }

    private static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float normalize(float v, float lo, float hi) {
        if (hi <= lo) {
            return clamp01(v);
        }
        return clamp01((v - lo) / (hi - lo));
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static int clamp255(float v) {
        int i = Math.round(v);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "custom_lut.cube";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            } else if (c == ' ') {
                sb.append('_');
            }
        }
        String out = sb.toString();
        return out.isEmpty() ? "custom_lut.cube" : out;
    }
}
