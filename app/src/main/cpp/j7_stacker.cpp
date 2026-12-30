#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define J7_HAS_NEON 1
#else
#define J7_HAS_NEON 0
#endif

#define LOG_TAG "J7Stacker"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// Max burst frames supported with uint16_t accumulators: 64 * 255 = 16320 <= 65535.
// Using uint16_t halves RAM vs uint32_t and doubles Cortex-A53 NEON throughput.
static constexpr int32_t MAX_STACK_FRAMES = 64;

struct StackerState {
    int32_t width;
    int32_t height;
    int32_t uvWidth;
    int32_t uvHeight;
    int32_t frameCount;

    uint16_t* accY;
    uint16_t* accU;
    uint16_t* accV;
};

static StackerState gState = {0, 0, 0, 0, 0, nullptr, nullptr, nullptr};

static void freeBuffers() {
    if (gState.accY) {
        free(gState.accY);
        gState.accY = nullptr;
    }
    if (gState.accU) {
        free(gState.accU);
        gState.accU = nullptr;
    }
    if (gState.accV) {
        free(gState.accV);
        gState.accV = nullptr;
    }
    gState.width = 0;
    gState.height = 0;
    gState.uvWidth = 0;
    gState.uvHeight = 0;
    gState.frameCount = 0;
}

static inline bool checkPlaneBounds(
    const uint8_t* basePtr,
    jlong capacity,
    jint offset,
    int32_t w,
    int32_t h,
    int32_t rowStride,
    int32_t pixelStride
) {
    if (!basePtr || capacity <= 0 || offset < 0 || w <= 0 || h <= 0 || rowStride <= 0 || pixelStride <= 0) {
        return false;
    }
    if ((uint64_t)offset >= (uint64_t)capacity) {
        return false;
    }
    const uint64_t available = (uint64_t)capacity - (uint64_t)offset;
    const uint64_t required =
        (uint64_t)(h - 1) * (uint64_t)rowStride +
        (uint64_t)(w - 1) * (uint64_t)pixelStride + 1ULL;
    return available >= required;
}

static void accumulateContiguousY(
    uint16_t* __restrict dst,
    const uint8_t* __restrict src,
    int32_t width,
    int32_t height,
    int32_t rowStride
) {
    for (int32_t y = 0; y < height; ++y) {
        uint16_t* dstRow = dst + (size_t)y * (size_t)width;
        const uint8_t* srcRow = src + (size_t)y * (size_t)rowStride;
        int32_t x = 0;
#if J7_HAS_NEON
        for (; x + 16 <= width; x += 16) {
            const uint8x16_t s = vld1q_u8(srcRow + x);
            uint16x8_t lo = vld1q_u16(dstRow + x);
            uint16x8_t hi = vld1q_u16(dstRow + x + 8);
            lo = vaddw_u8(lo, vget_low_u8(s));
            hi = vaddw_u8(hi, vget_high_u8(s));
            vst1q_u16(dstRow + x, lo);
            vst1q_u16(dstRow + x + 8, hi);
        }
#endif
        for (; x < width; ++x) {
            dstRow[x] = (uint16_t)(dstRow[x] + srcRow[x]);
        }
    }
}

static void accumulateStridedPlane(
    uint16_t* __restrict dst,
    const uint8_t* __restrict src,
    int32_t width,
    int32_t height,
    int32_t rowStride,
    int32_t pixelStride
) {
    if (pixelStride == 1) {
        accumulateContiguousY(dst, src, width, height, rowStride);
        return;
    }
    for (int32_t y = 0; y < height; ++y) {
        uint16_t* dstRow = dst + (size_t)y * (size_t)width;
        const uint8_t* srcRow = src + (size_t)y * (size_t)rowStride;
        for (int32_t x = 0; x < width; ++x) {
            dstRow[x] = (uint16_t)(dstRow[x] + srcRow[(size_t)x * (size_t)pixelStride]);
        }
    }
}

static void finalizeYPlane(uint8_t* __restrict dst, const uint16_t* __restrict acc, size_t count, int32_t frames) {
    size_t i = 0;
#if J7_HAS_NEON
    if (frames == 2) {
        for (; i + 8 <= count; i += 8) {
            vst1_u8(dst + i, vrshrn_n_u16(vld1q_u16(acc + i), 1));
        }
    } else if (frames == 4) {
        for (; i + 8 <= count; i += 8) {
            vst1_u8(dst + i, vrshrn_n_u16(vld1q_u16(acc + i), 2));
        }
    } else if (frames == 8) {
        for (; i + 8 <= count; i += 8) {
            vst1_u8(dst + i, vrshrn_n_u16(vld1q_u16(acc + i), 3));
        }
    }
#endif
    const uint32_t half = (uint32_t)(frames >> 1);
    const uint32_t denom = (uint32_t)frames;
    for (; i < count; ++i) {
        dst[i] = (uint8_t)(((uint32_t)acc[i] + half) / denom);
    }
}

static void finalizeNV21Chroma(
    uint8_t* __restrict dstVU,
    const uint16_t* __restrict accU,
    const uint16_t* __restrict accV,
    size_t uvCount,
    int32_t frames
) {
    if (frames == 2) {
        for (size_t i = 0; i < uvCount; ++i) {
            dstVU[i * 2]     = (uint8_t)((accV[i] + 1U) >> 1);
            dstVU[i * 2 + 1] = (uint8_t)((accU[i] + 1U) >> 1);
        }
    } else if (frames == 4) {
        for (size_t i = 0; i < uvCount; ++i) {
            dstVU[i * 2]     = (uint8_t)((accV[i] + 2U) >> 2);
            dstVU[i * 2 + 1] = (uint8_t)((accU[i] + 2U) >> 2);
        }
    } else if (frames == 8) {
        for (size_t i = 0; i < uvCount; ++i) {
            dstVU[i * 2]     = (uint8_t)((accV[i] + 4U) >> 3);
            dstVU[i * 2 + 1] = (uint8_t)((accU[i] + 4U) >> 3);
        }
    } else {
        const uint32_t half = (uint32_t)(frames >> 1);
        const uint32_t denom = (uint32_t)frames;
        for (size_t i = 0; i < uvCount; ++i) {
            dstVU[i * 2]     = (uint8_t)(((uint32_t)accV[i] + half) / denom);
            dstVU[i * 2 + 1] = (uint8_t)(((uint32_t)accU[i] + half) / denom);
        }
    }
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_j7lite_cam_NativeStacker_nativeHasNeon(JNIEnv*, jclass) {
    return J7_HAS_NEON ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_j7lite_cam_NativeStacker_nativeBeginStack(JNIEnv*, jclass, jint rawWidth, jint rawHeight) {
    // YUV_420_888 chroma planes require even dimensions.
    const int32_t w = rawWidth & ~1;
    const int32_t h = rawHeight & ~1;
    if (w <= 0 || h <= 0) {
        return JNI_FALSE;
    }

    const int32_t uw = w >> 1;
    const int32_t uh = h >> 1;
    const size_t yCount = (size_t)w * (size_t)h;
    const size_t uvCount = (size_t)uw * (size_t)uh;

    // Reuse pre-allocated buffers if resolution did not change (zero heap churn).
    if (gState.width != w || gState.height != h || !gState.accY || !gState.accU || !gState.accV) {
        freeBuffers();
        gState.accY = (uint16_t*)malloc(yCount * sizeof(uint16_t));
        gState.accU = (uint16_t*)malloc(uvCount * sizeof(uint16_t));
        gState.accV = (uint16_t*)malloc(uvCount * sizeof(uint16_t));
        if (!gState.accY || !gState.accU || !gState.accV) {
            LOGE("Out of memory allocating %dx%d accumulator buffers", w, h);
            freeBuffers();
            return JNI_FALSE;
        }
        gState.width = w;
        gState.height = h;
        gState.uvWidth = uw;
        gState.uvHeight = uh;
    }

    memset(gState.accY, 0, yCount * sizeof(uint16_t));
    memset(gState.accU, 0, uvCount * sizeof(uint16_t));
    memset(gState.accV, 0, uvCount * sizeof(uint16_t));
    gState.frameCount = 0;
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_com_j7lite_cam_NativeStacker_nativeAddYuvFrame(
    JNIEnv* env,
    jclass,
    jobject yBuf, jint yOffset, jint yRowStride, jint yPixelStride,
    jobject uBuf, jint uOffset, jint uRowStride, jint uPixelStride,
    jobject vBuf, jint vOffset, jint vRowStride, jint vPixelStride
) {
    if (!gState.accY || !gState.accU || !gState.accV) {
        return -1;
    }
    if (gState.frameCount >= MAX_STACK_FRAMES) {
        return -2;
    }
    if (!yBuf || !uBuf || !vBuf) {
        return -3;
    }

    const uint8_t* yBase = (const uint8_t*)env->GetDirectBufferAddress(yBuf);
    const jlong yCap = env->GetDirectBufferCapacity(yBuf);
    const uint8_t* uBase = (const uint8_t*)env->GetDirectBufferAddress(uBuf);
    const jlong uCap = env->GetDirectBufferCapacity(uBuf);
    const uint8_t* vBase = (const uint8_t*)env->GetDirectBufferAddress(vBuf);
    const jlong vCap = env->GetDirectBufferCapacity(vBuf);

    if (!checkPlaneBounds(yBase, yCap, yOffset, gState.width, gState.height, yRowStride, yPixelStride) ||
        !checkPlaneBounds(uBase, uCap, uOffset, gState.uvWidth, gState.uvHeight, uRowStride, uPixelStride) ||
        !checkPlaneBounds(vBase, vCap, vOffset, gState.uvWidth, gState.uvHeight, vRowStride, vPixelStride)) {
        LOGE("Invalid YUV plane pointer or buffer bounds");
        return -4;
    }

    accumulateStridedPlane(gState.accY, yBase + yOffset, gState.width, gState.height, yRowStride, yPixelStride);
    accumulateStridedPlane(gState.accU, uBase + uOffset, gState.uvWidth, gState.uvHeight, uRowStride, uPixelStride);
    accumulateStridedPlane(gState.accV, vBase + vOffset, gState.uvWidth, gState.uvHeight, vRowStride, vPixelStride);

    gState.frameCount += 1;
    return gState.frameCount;
}

JNIEXPORT jboolean JNICALL
Java_com_j7lite_cam_NativeStacker_nativeFinalizeToNv21(JNIEnv* env, jclass, jbyteArray outNv21) {
    if (!outNv21 || gState.frameCount <= 0 || !gState.accY || !gState.accU || !gState.accV) {
        return JNI_FALSE;
    }

    const size_t yCount = (size_t)gState.width * (size_t)gState.height;
    const size_t uvCount = (size_t)gState.uvWidth * (size_t)gState.uvHeight;
    const size_t requiredBytes = yCount + uvCount * 2;
    const jsize outLen = env->GetArrayLength(outNv21);
    if (outLen < 0 || (size_t)outLen < requiredBytes) {
        LOGE("Output NV21 buffer too small: %d < %zu", outLen, requiredBytes);
        return JNI_FALSE;
    }

    jbyte* dst = (jbyte*)env->GetPrimitiveArrayCritical(outNv21, nullptr);
    if (!dst) {
        return JNI_FALSE;
    }

    uint8_t* dstBytes = (uint8_t*)dst;
    finalizeYPlane(dstBytes, gState.accY, yCount, gState.frameCount);
    finalizeNV21Chroma(dstBytes + yCount, gState.accU, gState.accV, uvCount, gState.frameCount);

    env->ReleasePrimitiveArrayCritical(outNv21, dst, 0);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_j7lite_cam_NativeStacker_nativeRelease(JNIEnv*, jclass) {
    freeBuffers();
}

} // extern "C"
