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
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-copy hardware H.264 + AAC MP4 recorder using MediaCodec Surface input and MediaMuxer.
 * Runs encoding completely on Exynos hardware silicon for zero UI/CPU lag on Galaxy J7 Prime.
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

    private MediaCodec videoEncoder;
    private Surface inputSurface;
    private MediaCodec audioEncoder;
    private AudioRecord audioRecord;
    private int audioSampleRate = 48_000;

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
    private volatile String fatalError = null;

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
            boolean recordAudio
    ) {
        this.context = context.getApplicationContext();
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.videoBitrateBps = videoBitrateBps;
        this.orientationDegrees = orientationDegrees;
        this.recordAudio = recordAudio;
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

    /**
     * Call AFTER Camera2 has stopped targeting getInputSurface().
     */
    String stopAndFinalize() {
        stopRequested = true;

        try {
            if (videoEncoder != null) {
                videoEncoder.signalEndOfInputStream();
            }
        } catch (IllegalStateException ignored) {
            // Encoder already stopped or errored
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
        MediaFormat baseFormat = buildVideoFormat(videoBitrateBps, true, true);
        try {
            videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            videoEncoder.configure(baseFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (IllegalArgumentException | MediaCodec.CodecException firstEx) {
            safeReleaseCodec(videoEncoder);
            try {
                // Retry without explicit High Profile (let Exynos MFC pick its optimal profile)
                videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                videoEncoder.configure(buildVideoFormat(videoBitrateBps, false, true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (IllegalArgumentException | MediaCodec.CodecException secondEx) {
                safeReleaseCodec(videoEncoder);
                try {
                    // Retry with default profile and bitrate mode
                    videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    videoEncoder.configure(buildVideoFormat(videoBitrateBps, false, false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (IllegalArgumentException | MediaCodec.CodecException thirdEx) {
                    safeReleaseCodec(videoEncoder);
                    // Final fallback: cap to 40 Mbps if the Exynos MFC driver strictly rejects >40 Mbps
                    int safeBitrate = Math.min(videoBitrateBps, 40_000_000);
                    videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    videoEncoder.configure(buildVideoFormat(safeBitrate, false, false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
            }
        }
        inputSurface = videoEncoder.createInputSurface();
    }

    private MediaFormat buildVideoFormat(int bitrateBps, boolean highProfile, boolean vbrMode) {
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VIDEO_IFRAME_INTERVAL_SEC);
        if (vbrMode) {
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        }
        if (highProfile) {
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
        }
        return format;
    }

    private boolean configureAudioPipeline() {
        int[] candidateRates = {48_000, 44_100};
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
                        MediaRecorder.AudioSource.CAMCORDER,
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
        return false;
    }

    private void prepareOutputMuxer() throws IOException {
        String name = "J7VID_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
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
                        if (firstPtsUs < 0) {
                            firstPtsUs = info.presentationTimeUs;
                        }
                        long normalizedPts = info.presentationTimeUs - firstPtsUs;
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
                            if (read > 0) {
                                inBuf.put(pcmBuf, 0, read);
                                long ptsUs = (totalSamplesRead * 1_000_000L) / audioSampleRate;
                                totalSamplesRead += (read / 2); // 16-bit mono = 2 bytes/sample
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
                    // Keep waiting briefly until EOS drains cleanly
                    if (!isRunning) {
                        break;
                    }
                }
            }
        } catch (Exception e) {
            if (fatalError == null) {
                fatalError = "Audio encoder error: " + e.getMessage();
            }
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
