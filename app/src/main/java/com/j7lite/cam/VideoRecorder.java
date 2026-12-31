package com.j7lite.cam;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-copy hardware H.264 / H.265 (HEVC) + AAC MP4 recorder using MediaCodec Surface input
 * and MediaMuxer. Supports pause/resume with continuous A/V sync, audio source selection,
 * live mute, peak meter readout, and custom file prefix.
 */
final class VideoRecorder {
    private static final int VIDEO_IFRAME_INTERVAL_SEC = 1;
    private static final int AUDIO_BITRATE_BPS = 128_000;
    private static final int DRAIN_TIMEOUT_US = 10_000;

    private final Context context;
    private final int width;
    private final int height;
    private final int fps;
    private final int videoBitrateBps;
    private final int orientationDegrees;
    private final boolean recordAudio;
    private final boolean useHevc;
    private final int audioSourcePref;
    private final String filePrefix;

    private MediaCodec videoEncoder;
    private Surface inputSurface;
    private MediaCodec audioEncoder;
    private AudioRecord audioRecord;
    private int audioSampleRate = 48_000;
    private String activeMime = MediaFormat.MIMETYPE_VIDEO_AVC;

    private MediaMuxer muxer;
    private File outputFile;
    private Uri outputUri;
    private ParcelFileDescriptor outputPfd;
    private String displayPath;

    private final Object muxerLock = new Object();
    private int videoTrackIndex = -1;
    private int audioTrackIndex = -1;
    private boolean muxerStarted = false;
    private int expectedTracks = 1;

    private volatile boolean isRunning = false;
    private volatile boolean stopRequested = false;
    private volatile boolean paused = false;
    private volatile boolean audioMuted = false;
    private volatile float audioPeak = 0f;
    private volatile String fatalError = null;

    // Video pause gap compensation inside drainVideoLoop (clock-source agnostic)
    private volatile boolean justResumedVideo = false;
    private volatile long pausedAccumUs = 0L;

    private Thread videoDrainThread;
    private Thread audioThread;

    private final AtomicLong totalBytesWritten = new AtomicLong(0);
    private final AtomicLong videoFramesWritten = new AtomicLong(0);

    VideoRecorder(
            Context context,
            int width,
            int height,
            int fps,
            int videoBitrateBps,
            int orientationDegrees,
            boolean recordAudio,
            boolean useHevc,
            int audioSourcePref,
            boolean audioMuted,
            String filePrefix
    ) {
        this.context = context.getApplicationContext();
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.videoBitrateBps = videoBitrateBps;
        this.orientationDegrees = orientationDegrees;
        this.recordAudio = recordAudio;
        this.useHevc = useHevc;
        this.audioSourcePref = audioSourcePref;
        this.audioMuted = audioMuted;
        this.filePrefix = CamPrefs.sanitizePrefix(filePrefix);
    }

    Surface prepare() throws IOException {
        configureVideoEncoder();
        boolean audioOk = false;
        if (recordAudio) {
            audioOk = configureAudioPipeline();
        }
        expectedTracks = audioOk ? 2 : 1;

        prepareOutputMuxer();
        muxer.setOrientationHint(orientationDegrees);

        videoEncoder.start();
        if (audioOk) {
            audioEncoder.start();
            audioRecord.startRecording();
        }

        return inputSurface;
    }

    void startDrainThreads() {
        isRunning = true;
        stopRequested = false;

        videoDrainThread = new Thread(this::drainVideoLoop, "J7VidDrain");
        videoDrainThread.start();

        if (audioEncoder != null && audioRecord != null) {
            audioThread = new Thread(this::audioCaptureAndDrainLoop, "J7AudEnc");
            audioThread.start();
        }
    }

    void setPaused(boolean shouldPause) {
        if (paused == shouldPause) {
            return;
        }
        if (shouldPause) {
            paused = true;
            audioPeak = 0f;
        } else {
            justResumedVideo = true;
            paused = false;
        }
    }

    boolean isPaused() {
        return paused;
    }

    void setAudioMuted(boolean muted) {
        this.audioMuted = muted;
        if (muted) {
            audioPeak = 0f;
        }
    }

    float getAudioPeak() {
        return audioPeak;
    }

    String getActiveCodecLabel() {
        return MediaFormat.MIMETYPE_VIDEO_HEVC.equals(activeMime) ? "HEVC" : "H264";
    }

    String stopAndFinalize() {
        setPaused(false);
        stopRequested = true;

        try {
            if (videoEncoder != null) {
                videoEncoder.signalEndOfInputStream();
            }
        } catch (IllegalStateException ignored) {
        }

        if (videoDrainThread != null) {
            try {
                videoDrainThread.join(4000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        isRunning = false;

        if (audioThread != null) {
            try {
                audioThread.join(3000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        releaseCodecsAndAudio();
        finalizeMuxerAndScan();
        return fatalError;
    }

    void abort() {
        stopRequested = true;
        isRunning = false;
        releaseCodecsAndAudio();
        synchronized (muxerLock) {
            if (muxer != null) {
                try {
                    if (muxerStarted) {
                        muxer.stop();
                    }
                } catch (RuntimeException ignored) {
                }
                try {
                    muxer.release();
                } catch (RuntimeException ignored) {
                }
                muxer = null;
            }
        }
        closeOutputFd();
        if (outputFile != null && outputFile.exists() && totalBytesWritten.get() == 0) {
            //noinspection ResultOfMethodCallIgnored
            outputFile.delete();
        }
    }

    long getBytesWritten() {
        return totalBytesWritten.get();
    }

    long getVideoFramesWritten() {
        return videoFramesWritten.get();
    }

    String getDisplayPath() {
        return displayPath != null ? displayPath : "";
    }

    boolean hasAudio() {
        return expectedTracks == 2;
    }

    private void configureVideoEncoder() throws IOException {
        if (useHevc && tryConfigureCodec(MediaFormat.MIMETYPE_VIDEO_HEVC)) {
            activeMime = MediaFormat.MIMETYPE_VIDEO_HEVC;
            inputSurface = videoEncoder.createInputSurface();
            return;
        }
        if (!tryConfigureCodec(MediaFormat.MIMETYPE_VIDEO_AVC)) {
            throw new IOException("No compatible video encoder for " + width + "x" + height);
        }
        activeMime = MediaFormat.MIMETYPE_VIDEO_AVC;
        inputSurface = videoEncoder.createInputSurface();
    }

    private boolean tryConfigureCodec(String mime) {
        boolean isHevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime);
        int[][] attempts = {
                {1, 1}, // explicit profile + VBR
                {0, 1}, // default profile + VBR
                {0, 0}  // default profile + default bitrate mode
        };
        for (int[] a : attempts) {
            MediaCodec codec = null;
            try {
                codec = MediaCodec.createEncoderByType(mime);
                MediaFormat fmt = buildVideoFormat(mime, isHevc, a[0] == 1, a[1] == 1);
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                videoEncoder = codec;
                return true;
            } catch (Exception ignored) {
                safeReleaseCodec(codec);
            }
        }
        return false;
    }

    private MediaFormat buildVideoFormat(String mime, boolean isHevc, boolean explicitProfile, boolean vbrMode) {
        MediaFormat format = MediaFormat.createVideoFormat(mime, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrateBps);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VIDEO_IFRAME_INTERVAL_SEC);
        if (vbrMode) {
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        }
        if (explicitProfile) {
            if (isHevc) {
                format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
            } else {
                format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            }
        }
        return format;
    }

    private int resolveAudioSource() {
        if (audioSourcePref == CamPrefs.AUDIO_MIC) {
            return MediaRecorder.AudioSource.MIC;
        }
        if (audioSourcePref == CamPrefs.AUDIO_UNPROCESSED && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return MediaRecorder.AudioSource.UNPROCESSED;
        }
        return MediaRecorder.AudioSource.CAMCORDER;
    }

    private boolean configureAudioPipeline() {
        int[] sources = new int[]{resolveAudioSource(), MediaRecorder.AudioSource.CAMCORDER, MediaRecorder.AudioSource.MIC};
        int[] candidateRates = {48_000, 44_100};
        for (int src : sources) {
            for (int rate : candidateRates) {
                int minBuf = AudioRecord.getMinBufferSize(
                        rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (minBuf <= 0) {
                    continue;
                }
                AudioRecord ar = null;
                MediaCodec ac = null;
                try {
                    ar = new AudioRecord(
                            src,
                            rate,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            Math.max(minBuf * 2, 8192)
                    );
                    if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                        ar.release();
                        continue;
                    }

                    MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1);
                    af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                    af.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE_BPS);
                    af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(minBuf * 2, 16384));

                    ac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                    ac.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);

                    audioSampleRate = rate;
                    audioRecord = ar;
                    audioEncoder = ac;
                    return true;
                } catch (Exception ignored) {
                    if (ar != null) {
                        ar.release();
                    }
                    safeReleaseCodec(ac);
                }
            }
        }
        return false;
    }

    private void prepareOutputMuxer() throws IOException {
        String name = filePrefix + "_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        displayPath = "DCIM/J7LiteCam/" + name;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/J7LiteCam");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);

            outputUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (outputUri == null) {
                throw new IOException("MediaStore video insert returned null");
            }
            outputPfd = resolver.openFileDescriptor(outputUri, "rw");
            if (outputPfd == null) {
                throw new IOException("Could not open MediaStore file descriptor");
            }
            muxer = new MediaMuxer(outputPfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "J7LiteCam");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("Could not create " + dir.getAbsolutePath());
            }
            outputFile = new File(dir, name);
            muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        }
    }

    private void drainVideoLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long firstPtsUs = -1L;
        long lastPtsUs = -1L;
        long lastRawPtsUs = -1L;
        long frameStepUs = 1_000_000L / Math.max(1, fps);

        try {
            while (true) {
                int status = videoEncoder.dequeueOutputBuffer(info, DRAIN_TIMEOUT_US);
                if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (stopRequested && !isRunning) {
                        break;
                    }
                } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    registerTrackFormat(true, videoEncoder.getOutputFormat());
                } else if (status >= 0) {
                    ByteBuffer outBuf = videoEncoder.getOutputBuffer(status);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        info.size = 0;
                    }

                    if (outBuf != null && info.size > 0 && isMuxerReady()) {
                        long rawPtsUs = info.presentationTimeUs;
                        if (firstPtsUs < 0) {
                            firstPtsUs = rawPtsUs;
                        } else if (justResumedVideo && lastRawPtsUs >= 0) {
                            long gapUs = rawPtsUs - lastRawPtsUs - frameStepUs;
                            if (gapUs > 0) {
                                pausedAccumUs += gapUs;
                            }
                            justResumedVideo = false;
                        }
                        lastRawPtsUs = rawPtsUs;

                        long normalizedPts = rawPtsUs - firstPtsUs - pausedAccumUs;
                        if (normalizedPts <= lastPtsUs) {
                            normalizedPts = lastPtsUs + 1;
                        }
                        lastPtsUs = normalizedPts;
                        info.presentationTimeUs = normalizedPts;

                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        synchronized (muxerLock) {
                            if (muxerStarted) {
                                muxer.writeSampleData(videoTrackIndex, outBuf, info);
                                totalBytesWritten.addAndGet(info.size);
                                videoFramesWritten.incrementAndGet();
                            }
                        }
                    }

                    videoEncoder.releaseOutputBuffer(status, false);

                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                }
            }
        } catch (Exception e) {
            fatalError = "Video encoder error: " + e.getMessage();
        }
    }

    private void audioCaptureAndDrainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] pcmBuf = new byte[4096];
        long totalSamplesRead = 0L;
        boolean eosQueued = false;
        long firstAudioPtsUs = -1L;
        long lastAudioPtsUs = -1L;

        try {
            while (true) {
                if (!eosQueued) {
                    int inIdx = audioEncoder.dequeueInputBuffer(DRAIN_TIMEOUT_US);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = audioEncoder.getInputBuffer(inIdx);
                        if (stopRequested) {
                            long ptsUs = (totalSamplesRead * 1_000_000L) / audioSampleRate;
                            audioEncoder.queueInputBuffer(
                                    inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosQueued = true;
                        } else if (inBuf != null) {
                            inBuf.clear();
                            int maxRead = Math.min(inBuf.remaining(), pcmBuf.length);
                            int read = audioRecord.read(pcmBuf, 0, maxRead);
                            if (paused) {
                                // Drain mic buffer without queuing so audio stays paused & synced
                                audioPeak = 0f;
                                audioEncoder.queueInputBuffer(
                                        inIdx, 0, 0, (totalSamplesRead * 1_000_000L) / audioSampleRate, 0);
                            } else if (read > 0) {
                                if (audioMuted) {
                                    Arrays.fill(pcmBuf, 0, read, (byte) 0);
                                    audioPeak = 0f;
                                } else {
                                    int peak = 0;
                                    for (int i = 0; i + 1 < read; i += 2) {
                                        short s = (short) ((pcmBuf[i] & 0xFF) | (pcmBuf[i + 1] << 8));
                                        int a = Math.abs(s);
                                        if (a > peak) peak = a;
                                    }
                                    audioPeak = Math.min(1f, peak / 32767f);
                                }
                                inBuf.put(pcmBuf, 0, read);
                                long ptsUs = (totalSamplesRead * 1_000_000L) / audioSampleRate;
                                totalSamplesRead += (read / 2);
                                audioEncoder.queueInputBuffer(inIdx, 0, read, ptsUs, 0);
                            } else {
                                audioEncoder.queueInputBuffer(
                                        inIdx, 0, 0, (totalSamplesRead * 1_000_000L) / audioSampleRate, 0);
                                if (read < 0) {
                                    Thread.sleep(5);
                                }
                            }
                        }
                    }
                }

                int outIdx = audioEncoder.dequeueOutputBuffer(info, DRAIN_TIMEOUT_US);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    registerTrackFormat(false, audioEncoder.getOutputFormat());
                } else if (outIdx >= 0) {
                    ByteBuffer outBuf = audioEncoder.getOutputBuffer(outIdx);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        info.size = 0;
                    }

                    if (outBuf != null && info.size > 0 && isMuxerReady()) {
                        if (firstAudioPtsUs < 0) {
                            firstAudioPtsUs = info.presentationTimeUs;
                        }
                        long pts = info.presentationTimeUs - firstAudioPtsUs;
                        if (pts <= lastAudioPtsUs) {
                            pts = lastAudioPtsUs + 1;
                        }
                        lastAudioPtsUs = pts;
                        info.presentationTimeUs = pts;

                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        synchronized (muxerLock) {
                            if (muxerStarted) {
                                muxer.writeSampleData(audioTrackIndex, outBuf, info);
                                totalBytesWritten.addAndGet(info.size);
                            }
                        }
                    }

                    audioEncoder.releaseOutputBuffer(outIdx, false);

                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break;
                    }
                } else if (eosQueued && outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!isRunning) {
                        break;
                    }
                }
            }
        } catch (Exception e) {
            if (fatalError == null) {
                fatalError = "Audio encoder error: " + e.getMessage();
            }
        } finally {
            audioPeak = 0f;
        }
    }

    private void registerTrackFormat(boolean isVideo, MediaFormat format) {
        synchronized (muxerLock) {
            if (muxer == null || muxerStarted) {
                return;
            }
            int idx = muxer.addTrack(format);
            if (isVideo) {
                videoTrackIndex = idx;
            } else {
                audioTrackIndex = idx;
            }
            int readyTracks = (videoTrackIndex >= 0 ? 1 : 0) + (audioTrackIndex >= 0 ? 1 : 0);
            if (readyTracks >= expectedTracks) {
                muxer.start();
                muxerStarted = true;
            }
        }
    }

    private boolean isMuxerReady() {
        synchronized (muxerLock) {
            return muxerStarted;
        }
    }

    private void releaseCodecsAndAudio() {
        if (audioRecord != null) {
            try {
                audioRecord.stop();
            } catch (IllegalStateException ignored) {
            }
            audioRecord.release();
            audioRecord = null;
        }
        safeReleaseCodec(audioEncoder);
        audioEncoder = null;

        safeReleaseCodec(videoEncoder);
        videoEncoder = null;

        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
    }

    private void finalizeMuxerAndScan() {
        synchronized (muxerLock) {
            if (muxer != null) {
                try {
                    if (muxerStarted) {
                        muxer.stop();
                    }
                } catch (RuntimeException e) {
                    if (fatalError == null) {
                        fatalError = "Muxer stop failed: " + e.getMessage();
                    }
                }
                try {
                    muxer.release();
                } catch (RuntimeException ignored) {
                }
                muxer = null;
            }
        }
        closeOutputFd();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && outputUri != null) {
            if (totalBytesWritten.get() == 0) {
                context.getContentResolver().delete(outputUri, null, null);
            } else {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                context.getContentResolver().update(outputUri, done, null, null);
            }
        } else if (outputFile != null && outputFile.exists()) {
            if (outputFile.length() == 0) {
                //noinspection ResultOfMethodCallIgnored
                outputFile.delete();
            } else {
                MediaScannerConnection.scanFile(
                        context,
                        new String[]{outputFile.getAbsolutePath()},
                        new String[]{"video/mp4"},
                        null
                );
            }
        }
    }

    private void closeOutputFd() {
        if (outputPfd != null) {
            try {
                outputPfd.close();
            } catch (IOException ignored) {
            }
            outputPfd = null;
        }
    }

    private static void safeReleaseCodec(MediaCodec codec) {
        if (codec == null) {
            return;
        }
        try {
            codec.stop();
        } catch (IllegalStateException ignored) {
        }
        try {
            codec.release();
        } catch (IllegalStateException ignored) {
        }
    }
}
