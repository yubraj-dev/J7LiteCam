# J7LiteCam (Pro Video)

Ultra-lightweight **Pro Video camera** tuned specifically for the **Samsung Galaxy J7 Prime (`SM-G610F`, Android 8.1.0, Exynos 7870, `LIMITED` Camera2, no RAW)**.

## Why it gives cleaner video than the stock Samsung camera app
- **Zero-copy hardware H.264 pipeline:** `Camera2` → `MediaCodec` (`OMX.Exynos.avc.enc` surface input) → `MediaMuxer` MP4. Encoding runs on dedicated Exynos silicon with virtually zero CPU lag or RAM pressure.
- **High bitrate:** `17M` (stock-like) / **`30M` (default)** / `50M` / `70M` Mbps with 1-second keyframes (GOP) and **128 kbps 48 kHz AAC** audio. Eliminates blocky shadows and compression mush during motion.
- **Turn off waxy smoothing & halo sharpening:** `NR:OFF` / `FAST` / `HIGH` and `SH:OFF` / `FAST` / `HIGH` (automatically limited to modes your HAL actually supports).
- **No exposure hunting or focus pumping:** dedicated **AE Lock**, **AF Lock**, **tap-to-focus/meter**, and live **EV slider**.
- **Built-in video diagnostics (`INFO`):** displays hardware encoder name, max bitrate, supported NR/Edge/EIS/AE modes, EV range, and FPS ranges.
- **Zero bloat:** pure framework `android.app.Activity` + `SurfaceView`, zero AndroidX/Compose dependencies, tiny APK.

## Controls
- **`1080p` / `720p`** — switch recording resolution (16:9, matching the SM-G610F sensor readout).
- **`17M` / `30M` / `50M` / `70M`** — video bitrate (watch the live `Mbps` readout while recording to confirm your storage keeps up!).
- **`NR`** — Noise Reduction (`OFF` = natural grain instead of watercolor smoothing).
- **`SH`** — Edge Sharpening (`OFF` = removes harsh white edge halos).
- **`EIS`** — Electronic Stabilization toggle (only active if supported by your device).
- **`EV` slider** — Exposure Compensation (works reliably even on `LIMITED` HALs).
- **`AE:AUTO` / `AE:LOCK`** — Lock brightness mid-shot.
- **`AF:CONT` / `AF:LOCK`** — Lock focus, or tap anywhere on the preview to focus/meter there.

## Output location
Videos are saved to **`DCIM/J7LiteCam/J7VID_YYYYMMDD_HHMMSS.mp4`** and indexed automatically in Gallery.

## Building in the cloud
Push to GitHub and download **`J7LiteCam-APK`** from the **Actions** tab.
Because the CI workflow uses a disposable signing key, **uninstall the previous version** on your phone before installing a new APK build.
