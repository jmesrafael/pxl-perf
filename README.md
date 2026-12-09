# PixelPerfect

Pxlperf - Project about image optimization

Offline Android photo optimizer: crop, resize for social media, and compress with a **quality guard** (SSIM) instead of one fixed JPEG quality. No network permission, no accounts, no analytics. Originals are never changed or deleted; finished photos are saved straight to the gallery.

* Debug APK: [`dist/PixelPerfect-debug.apk`](dist/PixelPerfect-debug.apk) (v1.2, minSdk 26 / Android 8.0, targetSdk 35). The same single file is overwritten on every change; it keeps the package id and debug signature, so installing it simply updates the app on the phone.
* Benchmark data: [`docs/benchmark-emulator.csv`](docs/benchmark-emulator.csv)

## Build & install

Requirements: JDK 17, Android SDK platform 35 + build-tools 35 (Android Studio has both).

```
# Windows                                  # macOS / Linux
gradlew.bat :app:assembleDebug             ./gradlew :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
Set `sdk.dir` in `local.properties` (or `ANDROID_HOME`). Do **not** build from a UNC/network path on Windows – copy the project to a local drive first.

Tests: `gradlew :app:testDebugUnitTest` (JVM) and `gradlew :app:connectedDebugAndroidTest` (needs a device/emulator).
Benchmark: put extra `.jpg` files in `/data/local/tmp/pp-bench/` on the device, then
`gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.pixelperfect.BenchmarkTest`
and read `adb logcat -s PPBench`.

## Features (implemented and exercised)

| Area | Status |
|---|---|
| Photo Picker multi-select, add more, remove, thumbnails, per-file + total size, unsupported/corrupt files flagged | done |
| Crop: Original / Free / 1:1 / 4:5 / 5:4 / 3:4 / 4:3 / 16:9 / 9:16, move, corner resize, pinch zoom, rotate 90°, reset, "apply ratio to all" | done |
| Resize presets Instagram 1080, Facebook/X 2048, WhatsApp 1600, Original, Custom (never upscales) | done |
| Compression modes shown as *Smallest file* (default) / *Balanced* / *Best quality* (enum names Maximum / Balanced / High); JPEG, WebP, Auto (JPEG vs WebP vs lossless WebP, smallest passing) | done |
| Optional target file size with honest "not reachable" reporting | done |
| EXIF orientation applied before crop/resize; output orientation normalised; GPS stripped by default; safe camera tags kept | done |
| sRGB conversion; Ultra HDR / wide-gamut sources detected and reported as converted to SDR | done (HDR detection untested on a real Ultra HDR file) |
| Durable batch: WorkManager + Room, foreground notification, 2-way concurrency (huge images take both slots), cancel, retry failed, duplicate-job coalescing, restart recovery | done |
| Results: before/after thumbs, sizes, saved %, dimensions, format, SSIM, notes; Save all/one (MediaStore `Pictures/PixelPerfect`); Share one/many (FileProvider); before/after slider with shared pinch-zoom/pan | done |
| DataStore-persisted default settings | done |
| **Share target**: PixelPerfect appears in the Android Share sheet for photos (Gallery, Lightroom, Snapseed, Files…); shared photos open straight in the selection screen | done (emulator not yet re-tested after v1.2 changes) |
| **Instagram preset** (based on a community test guide): limits *width* to 1080 px (portraits keep 1080 px), keeps JPEG quality ≥ 92 because Instagram re-compresses everything, warns about photos outside 1.91:1–3:4 with a one-tap crop, optional **3:4 profile-grid padding** (blurred background, no scaling of the photo) | done, unit-tested; not yet run on a device |
| **Keep details & dates**: all EXIF (camera, exposure, lens, capture date, ...) is kept by default; capture time and file modified time are restored on the saved copy (GPS still opt-in) | done |
| **Auto-save to gallery**: each photo is written to the gallery as soon as it is processed (`Pictures/PixelPerfect`, or the original's own folder when *Same folder as the original* is chosen and the folder is under Pictures/ or DCIM/; otherwise it falls back to PixelPerfect). Per-photo **Save** button (results list and compare screen) plus **Save all / Save selected** retry any that were not saved | done, not yet run on a device |
| **7-day retention**: the app's private copies and the history entries are removed after 7 days (gallery copies stay) so there is time to change your mind | done, not yet run on a device |
| **Size estimate** before starting ("about X MB" per compression choice and in total), **file-name pattern** (`_pp` / original name / date) | done (estimate is a heuristic) |
| **Undo**: remove this batch's saved copies from the gallery (originals untouched); **Redo at best quality** for a single photo from Compare | done, not yet run on a device |
| **Already small**: photos with no crop/rotation/resize that would save < 5 % are not added to the gallery ("Save anyway" available) | done |
| **Finished notification** ("12 photos saved · 340 MB freed"), tap opens the results | done, not yet run on a device |
| **Auto-optimize new camera photos** (opt-in in Default settings; needs photo-library permission; watches DCIM via WorkManager content trigger; skips its own outputs; never touches the existing library) | done, not yet run on a device |
| **Free up space**: optional delete of originals through Android's own confirmation (Android 11+; only photos whose identity can be verified; cloud/unverifiable photos are skipped) | done, needs device testing; may skip many picker photos |
| **HEIC output** (Android 9+ phones with a hardware encoder; falls back to JPEG with a note; no EXIF written; fixed quality per mode, SSIM check only if the phone can decode HEIC back) | done, needs device testing |
| Dark theme, bottom bars sit above the system navigation bar (edge-to-edge) | done |

## Not done / known limits

* **Replace / delete originals was removed**: it needed Android's per-photo confirmation and could not work for cloud-only (Google Photos) or app-private photos. Originals are never touched.
* **Same-folder saving** needs the original's folder, which Android only reveals for some picker URIs; when unknown (or outside Pictures/ and DCIM/) the copy goes to `Pictures/PixelPerfect`. On Android 9 and older the PixelPerfect folder is always used. Shared photos are read through the sender's temporary grant, so process them promptly.
* The folder (bulk) picker was removed in v1.2: the system Photo Picker already offers albums.

* **HEIC/HEIF**: handled through the device decoder (Android 9+), but no real HEIC fixture was available, so only the graceful-failure path is tested. AVIF input works only where the device decoder supports it (Android 12+). HEIC output only where the phone has an encoder; no AVIF output; HDR / Ultra HDR is still exported as SDR.
* **HDR**: Ultra HDR / HDR sources are exported as SDR and the user is told; HDR is not preserved. Detection is a header scan (`hdrgm:` XMP) + colour-space check.
* **SSIM is a proxy** (see below); it does not guarantee visually lossless output.
* **Picker access after process death**: Photo Picker grants are temporary. Work continues while the app is backgrounded, but if the system revokes the grant before an item runs, that item fails with "select it again" (retry won't help until reselected).
* No RAW/DNG, no MozJPEG/AVIF encoders (the `QualityValidator` and `QualityEngine` seams are where they would plug in).
* Crop gestures were smoke-tested by hand (drag, ratio chips) on the emulator, not by automated UI tests. Pinch zoom in the crop view resizes the crop window (equivalent to zooming the image under a fixed frame).
* Only an x86_64 emulator was available; no physical phone was tested.

## Architecture

```
ui/ (Compose)  ──►  MainViewModel ──►  data/Repository ──► Room (jobs, items) + WorkManager
                                              │                         │
                                              │                 work/ProcessWorker (per-job, coroutines, 2 slots)
                                              ▼                         │
                                       DataStore Settings               ▼
                                                              engine/ImageProcessor   (no UI dependencies)
```

`engine/` pipeline per image (`ImageProcessor.process`):

1. **Probe** – sniff real format from magic bytes, bounds-only decode, EXIF orientation, Ultra-HDR/wide-gamut flags. (`probe`)
2. **Geometry** (pure Kotlin, unit-tested) – one affine maps raw pixels → upright image (EXIF + user rotation). The crop rect (normalised on the upright image) is mapped back to a raw-pixel rect, so crop is exact for all 8 EXIF orientations.
3. **Decode** – only the crop region (`BitmapRegionDecoder`) with the largest power-of-two `inSampleSize` that stays ≥ target size, decoded straight into sRGB. Fallback: sampled full decode. A 50 MP photo is never decoded at full size unless the user asks for original dimensions.
4. **Resize** – separable **Lanczos-3** (kernel widens when downscaling; alpha-weighted), band-wise, one intermediate `IntArray`.
5. **Orientation** applied on the already-small bitmap; sRGB guard; transparency detection (JPEG output flattens onto white and says so).
6. **Encode + validate** (`QualityEngine`) – per format, binary-searches the encoder quality; each candidate is decoded back *tile-by-tile* (region decoder, 512 px tiles) and scored against the exact reference pixels that were encoded. A candidate passes when **mean SSIM ≥ threshold and worst tile ≥ floor**:

   | Mode | mean SSIM | worst tile | min quality |
   |---|---|---|---|
   | Balanced | 0.975 | 0.930 | 78 |
   | High ("Best quality") | 0.985 | 0.950 | 84 |
   | Maximum ("Smallest file", default) | 0.960 | 0.900 | 70 |

   If nothing passes up to quality 95 it tries up to 98; if it still fails the result is kept but flagged. **Target size**: if the quality-first result is too big, quality is lowered only down to a hard SSIM floor (High 0.970 / Balanced 0.955 / Maximum 0.940); beyond that the smallest *acceptable* file is returned with "target not reached".
7. **Metadata** – whitelisted EXIF tags only, orientation reset to 1, GPS dropped (verified on the file before delivery) unless the user opts in.
8. **Verify + save** – output bounds must match; written as `.part`, renamed atomically; size reported is `File.length()`.

**SSIM limitations** (`Ssim.kt`): luma only (chroma damage not scored); uniform 8×8 window, stride 4 (not Gaussian 11×11), so numbers differ from other tools; very large images are scored on ≤ 40 evenly spaced 512 px tiles (an estimate); and it is a proxy — it is lenient on high-contrast noise and strict on flat regions. Thresholds are engineering defaults, not perceptual guarantees.

## Test results

| Suite | Result |
|---|---|
| JVM unit tests (geometry for all 8 EXIF orientations × rotations, crop maths, aspect ratios, SSIM, quality search, options) | 34 / 34 pass |
| Instrumented engine tests on Android 14 x86_64 emulator (real decoders/encoders): JPEG/PNG/WebP input, transparency, EXIF orientation 1–8 pixel-checked, crop coordinates (with EXIF + rotation), aspect ratios, resize presets, GPS strip/keep, target size reached / unreachable, corrupt/empty/missing/fake-HEIC/invalid-crop, batch recovery, 48 MP image, SSIM on real encodes, wide-gamut input | 17 / 17 pass |
| Instrumented integration (Room + WorkManager worker + MediaStore export + FileProvider share): failure isolation in a batch, duplicate-job coalescing, retry, cancel, persistence, save/share | 5 / 5 pass |
| Manual UI smoke on emulator: picker → selection → crop → options → processing → results → compare | works |

Bugs the tests caught during development: bounds-only `decodeStream` returns `null` (every image was reported "missing"); stale build mirror (tooling only).

## Benchmarks

**Read with care**: measured on an Android 14 x86_64 emulator (WHPX, host CPU), so absolute times are *not* phone times. Memory = sampled peak of Java heap + native heap. Samples: 4 real scenic JPEG wallpapers (1920×1200 … 6400×4000, already compressed, no people/skin) plus synthetic photo/texture/gradient/screenshot images; synthetic noise is incompressible, so those sizes are pessimistic. Full table: [`docs/benchmark-emulator.csv`](docs/benchmark-emulator.csv). 62 runs, 0 failures, 5.3 MP/s source throughput including SSIM validation.

Selected rows (High mode unless noted; saved % vs source file):

| Sample | Config | Source → Output | Size | Saved | q | SSIM (worst tile) | Time | Peak mem |
|---|---|---|---|---|---|---|---|---|
| real 6400×4000 | Instagram 1080, JPEG | 1357 KB → 39 KB | 1080×675 | 97.1 % | 84 | 0.988 (0.982) | 0.46 s | 55 MB |
| real 6400×4000 | FB/X 2048, JPEG | 1357 KB → 111 KB | 2048×1280 | 91.8 % | 84 | 0.988 (0.974) | 1.4 s | 73 MB |
| real 6400×4000 | FB/X 2048, WebP | 1357 KB → 54 KB | 2048×1280 | 96.0 % | 84 | 0.985 (0.965) | 2.6 s | 73 MB |
| real 6400×4000 | **Original dims**, JPEG | 1357 KB → 949 KB | 6400×4000 | 30.0 % | 84 | 0.994 (0.975) | 5.1 s | 212 MB |
| real 3840×2160 | FB/X 2048, JPEG, High / Balanced / Maximum | 1009 KB → 90 / 75 / 61 KB | 2048×1152 | 91 / 92 / 94 % | 84 / 78 / 70 | 0.994 / 0.993 / 0.992 | 1.3–1.4 s | ~70 MB |
| synthetic 12 MP photo | FB/X 2048, JPEG | 2332 KB → 289 KB | 2048×1536 | 87.6 % | 85 | 0.985 | 2.0 s | 90 MB |
| synthetic 48 MP photo | Instagram 1080, JPEG | 6094 KB → 204 KB | 1080×810 | 96.6 % | 95 | 0.986 | 0.6 s | 50 MB |
| synthetic 48 MP photo | FB/X 2048, Auto | 6094 KB → 317 KB (JPEG won; WebP 627 KB) | 2048×1536 | 94.8 % | 84 | 0.987 | 8.2 s | 106 MB |
| screenshot 1920×1080 | JPEG vs **Auto** | 355 KB → 351 KB vs **31 KB** (lossless WebP) | 1920×1080 | 1 % vs 91 % | – | 0.994 vs 1.000 | 0.7 s vs 2.9 s | 58–62 MB |

Takeaways: (1) most of the saving comes from resizing and from re-encoding already-large camera files; recompressing a file that is already small at original size saves far less (30 % here) and can even be larger than the source — PixelPerfect flags that. (2) WebP was 40–55 % smaller than JPEG at the same SSIM gate on the real photos, but *larger* on the noisy synthetic photo; Auto picks per image. (3) Lossless WebP is the clear winner for screenshots/text. (4) Peak memory stays near 50–110 MB when resizing, even for 48 MP sources; only original-dimension exports of very large images reach ~200 MB. Phone-class timings still need to be measured on a real device.
