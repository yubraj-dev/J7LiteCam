package com.j7lite.cam;

import java.nio.ByteBuffer;

/**
 * Thin JNI wrapper around the zero-STL, zero-GC C++ NEON YUV frame stacker.
 */
final class NativeStacker {
    static {
        System.loadLibrary("j7litecam");
    }

    private NativeStacker() {
    }

    static native boolean nativeHasNeon();

    /**
     * Prepares (and reuses if dimensions match) native uint16_t accumulator buffers.
     */
    static native boolean nativeBeginStack(int width, int height);

    /**
     * Accumulates one YUV_420_888 frame directly from Image.Plane ByteBuffers (zero copy).
     * Returns new frame count (> 0) on success, or negative error code on failure.
     */
    static native int nativeAddYuvFrame(
            ByteBuffer yBuf, int yOffset, int yRowStride, int yPixelStride,
            ByteBuffer uBuf, int uOffset, int uRowStride, int uPixelStride,
            ByteBuffer vBuf, int vOffset, int vRowStride, int vPixelStride
    );

    /**
     * Writes the averaged result into a pre-allocated NV21 byte array (Y + interleaved VU).
     */
    static native boolean nativeFinalizeToNv21(byte[] outNv21);

    /**
     * Frees native accumulator buffers. Call from Activity.onDestroy().
     */
    static native void nativeRelease();
}
