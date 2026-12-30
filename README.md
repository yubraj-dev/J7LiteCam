# J7LiteCam (Pro Video + Optical Stabilizer + Log Profiles)

Ultra-lightweight **Pro Video camera** tuned specifically for the **Samsung Galaxy J7 Prime (`SM-G610F`, Android 8.1.0, Exynos 7870, no hardware gyroscope, no `RAW_SENSOR`)**.

## Built-in Video Stabilizer (works WITHOUT a gyroscope!)
Because the Galaxy J7 Prime does **not** have a physical gyroscope, J7LiteCam runs a real-time **Optical Projection EIS** engine on the GPU (**OpenGL ES 2.0**):
- Renders a tiny `64×36` grayscale thumbnail offscreen on Mali-T830 (<0.5 ms).
- Estimates horizontal & vertical displacement via **1D high-pass gradient projections** + **parabolic sub-pixel refinement**.
- Separates intentional pans from high-frequency hand shake using a smooth pan-follow filter + `tanh` soft clamp (zero black borders).
- Applies stabilization identically to **both** preview and the **zero-copy hardware `MediaCodec` H.264 encoder** surface.

## Real-time GPU Color Profiles (`STD` / `FLAT` / `LOG`)
> **Note about RAW video:** Your `SM-G610F` reports **`RAW: NOT supported`** on stock Android 8.1 firmware, so true 10/12-bit sensor Bayer RAW video is hardware-blocked. Instead, J7LiteCam applies a **real-time GPU Log curve** on the Mali-T830 shader with zero lag—pair **`LOG`** with **`50M` or `70M`**, **`NR:OFF`**, and **`SH:OFF`** for the cleanest gradeable footage!

- **`STD`** — standard Rec.709 look.
- **`FLAT`** — gentle lifted shadows, softer highlights, `0.78×` saturation.
- **`LOG`** — strong logarithmic CineLog curve (`log(lin * 24 + 1) / log(25)`), raised black floor (`0.07`), soft highlight ceiling (`0.93`), `0.62×` saturation — ready for LUTs & color grading in DaVinci Resolve / CapCut / Premiere.

*(The optical stabilizer always analyzes the original high-contrast image even when recording in `LOG`!)*

## Controls
- **`STD` / `FLAT` / `LOG`** *(top bar)* — switch GPU color profile live.
- **`1080p` / `720p`** — switch recording resolution (16:9).
- **`17M` / `30M` / `50M` / `70M`** — video bitrate (watch live `Mbps` while recording).
- **`NR`** — Noise Reduction (`OFF` removes Samsung's waxy smoothing).
- **`SH`** — Edge Sharpening (`OFF` removes harsh white edge halos).
- **`STAB`** — Built-in Optical Stabilizer: `OFF` (1.00×) / `SOFT` (1.12×) / `MAX` (1.20×).
- **`EV` slider**, **`AE:LOCK`**, **`AF:LOCK`**, **tap-to-focus/meter**, and **`INFO`**.

## Output location
Videos save to **`DCIM/J7LiteCam/J7VID_YYYYMMDD_HHMMSS.mp4`**.

## Building in the cloud
Push to GitHub and download **`J7LiteCam-APK`** from the **Actions** tab.
Uninstall the previous version on your phone before installing a new CI build.
