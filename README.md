# J7LiteCam

Ultra-lightweight **Java + C++ (NDK, ARM NEON)** Camera2 starter project tuned for older, low-RAM devices like the **Samsung Galaxy J7 Prime** (Exynos 7870, 8× Cortex-A53, Mali-T830 MP1, 3 GB RAM, Android 6.0–8.1).

## Why this architecture stays fast & lag-free
- **Zero AndroidX / AppCompat / Compose dependencies:** pure framework `android.app.Activity` + XML layouts + `SurfaceView` (hardware overlay preview).
- **Zero-STL native C++ (`-DANDROID_STL=none`):** tiny `.so` library using `-O3 -fno-exceptions -fno-rtti -ffast-math`.
- **ARM NEON acceleration (`armeabi-v7a` + `arm64-v8a`):** `uint16_t` accumulators halve memory vs `uint32_t` and process 16 luma pixels per loop iteration via `vaddw_u8` / `vrshrn_n_u16`.
- **Zero-GC hot path:** pre-allocated native accumulators + reused NV21 output buffer + direct `ByteBuffer` access (zero copy from `ImageReader`).
- **Built-in Camera2 capability probe:** tap **INFO** inside the app to check your device's ABI (`armeabi-v7a` vs `arm64-v8a`), hardware level (`LEGACY` / `LIMITED` / `FULL`), `RAW_SENSOR` support, manual ISO/shutter ranges, and max resolutions.

## Features
- Live low-latency `SurfaceView` viewfinder
- Real-time capability badge (`LEVEL | RAW:YES/NO | WxH | NEON`)
- Collapsible hardware diagnostics panel (**INFO**)
- **2x / 4x / 8x** YUV burst stacking (temporal denoising) saved directly to `DCIM/J7LiteCam/`
- On-screen timing breakdown: native accumulate ms, finalize ms, JPEG encode/save ms, and total capture ms

## How to build & install
1. Install **Android Studio** (with **SDK Platform 34**, **NDK**, and **CMake 3.22.1** via *SDK Manager → SDK Tools*).
2. Open the `J7LiteCam` folder in Android Studio. Let Gradle sync (it will automatically download/configure the Gradle wrapper if needed).
3. On your Galaxy J7 Prime: enable **Developer options → USB debugging** and connect via USB.
4. Select the **`release`** build variant in *Build Variants* (always test speed on release builds with R8 enabled—debug builds are much slower on Cortex-A53).
5. Click **Run** (or run `gradlew assembleRelease` once the wrapper is generated and install the APK from `app/build/outputs/apk/release/`).

## Suggested next steps after testing on your J7 Prime
- **If `INFO` shows `RAW: SUPPORTED`:** add a `RAW_SENSOR` `ImageReader` + DNG writer (`DngCreator`) path alongside YUV stacking.
- **If `INFO` shows `RAW: NOT supported`:** stay on the YUV path and add lightweight block-matching frame alignment (pyramid SAD in NEON) before stacking for sharp handheld night photos.
- **GPU effects / real-time preview filters:** add an **OpenGL ES 3.0** shader stage (avoid Vulkan on Mali-T830 MP1).
