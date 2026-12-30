# J7LiteCam (Pro Video + Optical Stabilizer)

Ultra-lightweight **Pro Video camera with built-in GPU Optical Stabilization** tuned specifically for the **Samsung Galaxy J7 Prime (`SM-G610F`, Android 8.1.0, Exynos 7870, no hardware gyroscope)**.

## Built-in Video Stabilizer (works WITHOUT a gyroscope!)
Because the Galaxy J7 Prime does **not** have a physical gyroscope, J7LiteCam includes a real-time **Optical Projection EIS** engine running directly on the GPU (**OpenGL ES 2.0**):
- Renders a tiny `64×36` grayscale thumbnail offscreen on Mali-T830 (<0.5 ms).
- Estimates horizontal & vertical frame displacement via **1D high-pass gradient projections** + **parabolic sub-pixel refinement** (immune to global exposure flicker and dead-simple for Cortex-A53).
- Separates intentional pans from high-frequency hand shake using a smooth low-pass pan-follow filter + `tanh` soft clamp (zero hard edges, zero black borders).
- Applies the correction identically to **both** the live preview and the **zero-copy hardware `MediaCodec` H.264 encoder** surface—no CPU YUV copies, zero session restart glitch on REC/STOP.

## Controls
- **`1080p` / `720p`** — switch recording resolution (16:9).
- **`17M` / `30M` / `50M` / `70M`** — video bitrate (watch live `Mbps` while recording).
- **`NR`** — Noise Reduction (`OFF` removes Samsung's waxy watercolor smoothing).
- **`SH`** — Edge Sharpening (`OFF` removes harsh white edge halos).
- **`STAB`** — Built-in Optical Stabilizer:
  - **`STAB:OFF`** — full uncropped frame (1.00×)
  - **`STAB:SOFT`** *(default)* — gentle handheld stabilization (1.12× crop)
  - **`STAB:MAX`** — strong walking/shaky-hand stabilization (1.20× crop)
- **`EV` slider** — Exposure Compensation (`-2 EV .. +2 EV`).
- **`AE:AUTO` / `AE:LOCK`** — lock exposure mid-shot.
- **`AF:CONT` / `AF:LOCK`** — lock focus, or tap anywhere on preview to focus/meter.
- **`INFO`** — shows hardware encoder, bitrate limits, NR/Edge/EIS modes, `Gyro`/`Accel` sensor availability, EV range, and FPS ranges.

## Output location
Videos are saved to **`DCIM/J7LiteCam/J7VID_YYYYMMDD_HHMMSS.mp4`** and indexed automatically in Gallery.

## Building in the cloud
Push to GitHub and download **`J7LiteCam-APK`** from the **Actions** tab.
Uninstall the previous version on your phone before installing a new CI build.
