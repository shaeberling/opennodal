# The stitching core

`core/` is one C++17 library, `opensphere_core`, that both apps link (Android through JNI, iOS
through cinterop) and the desktop CLI drives directly. Its whole surface is the C API in
`core/include/opensphere/opensphere.h`; the session format and every coordinate convention are
in [SESSION-FORMAT.md](SESSION-FORMAT.md).

## Building

```sh
scripts/fetch-deps.sh                 # Eigen 3.4 (header-only, MPL-2.0)
brew install opencv@4 exiftool        # desktop OpenCV 4.13 for the CLI; exiftool for checks
cmake -S core -B build/core -G Ninja && cmake --build build/core
build/core/opensphere_tests           # unit + end-to-end tests (needs testdata, below)

scripts/build-opencv.sh all           # OpenCV subset for Android arm64, iOS, iOS simulator
```

The mobile OpenCV is built from the same 4.13.0 source with only `core imgproc imgcodecs
features2d flann photo video` (`video` for DIS optical flow), JPEG via the bundled libjpeg-turbo, and no OpenCL/IPP/video. It installs to
`third_party/opencv/<target>` (≈30 MB per iOS target; the Android archives carry debug info and
strip at link time). For iOS, CMake also merges the core and those archives into
`libopensphere_all.a`, the single archive cinterop links.

## Test data

```sh
scripts/fetch-testdata.sh             # 5 CC0 HDRIs from Poly Haven -> testdata/scenes (170 MB)
```

Real photographs come from the [PASSTA datasets](https://cvl.isy.liu.se/research/datasets/passta/)
(Linköping University; cite Meneghetti et al., SCIA 2015) — tripod sequences at 5° steps with
calibrations. `scripts/passta-to-session.py` turns one into a session, with an "IMU" built from the
nominal steps plus noise so the IMU-guided path runs on real images:

```sh
curl -O https://cvl.isy.liu.se/research/datasets/passta/LunchRoomBlue.zip   # 278 MB, portrait 1280x1920
python3 scripts/passta-to-session.py testdata/passta/LunchRoomBlue testdata/sessions/lunchroomblue --every 7
```

## The CLI

```sh
opensphere plan [hfov vfov overlap]                     # the capture plan (30 shots by default)
opensphere synth <equirect> <session> [options]         # render a virtual handheld capture
opensphere stitch <session> <out.jpg> [--width 8192] [--preview] [--no-imu] [--voronoi]
                  [--no-photometric] [--no-poles] [--no-nadir] [--keep-yaw] [--debug DIR]
opensphere eval <session> <report.json> --pano out.jpg --source equirect.jpg
opensphere register <session> [a b] [--window deg]     # the capture-time registration and its parallax, per pair
opensphere cube <equirect.jpg> <face_size> <out_prefix>   # honours a GPano crop
```

`synth` imitates a phone: pointing jitter and roll around each target, IMU noise (0.5° per shot)
plus drift (0.3° random walk per shot), vignetting, noise, and optionally exposure steps
(`--exposure-ev`), focus breathing (`--breathing`), lens distortion (`--k1`), and lens translation
against a scene at a finite distance (`--translation --distance`) for parallax. Its session carries
the true orientations, so `stitch` reports the rotation error and `eval` scores the panorama against
the source (PSNR/SSIM within ±75° latitude, after aligning the two by phase correlation).

`scripts/synthetic-suite.py` runs the standard scenarios; `--only <name>` runs one.

Real phone captures that once went wrong live in `testdata/regression/` (tracked, frames at
1600 px) with what a correct result must satisfy; `scripts/real-sessions.py` stitches and checks
them, and `scripts/add-regression-session.py` adds one. See `testdata/regression/README.md`.
`scripts/ci-core.sh` runs the unit tests, both suites and the metadata checks.

## Pipeline

| Stage | What it does | Where |
| --- | --- | --- |
| Register | Decode at ~1.2 MP (JPEG DCT scaling), SIFT with RootSIFT descriptors; frames with < 400 keypoints are re-detected at a lower contrast threshold. Two frames at a time: SIFT upsamples 2x internally. Cached per frame as `<frame>.feat`; the app fills that cache with `os_prepare_frame` during capture | `stitcher.cpp`, `features.cpp` |
| Match | Pairs whose IMU-predicted overlap is > 10 %; guided matching within 8° of the IMU prediction (ratio test among those candidates, mutual check); 2-point rotation RANSAC with MSAC scoring, Kabsch refinement; a looser retry for parallax; unguided fallback rejected if > 15° from the IMU. Once the IMU's drift is measured, pairs that failed are tried again (up to 3 times) against the corrected prediction within 4° | `matching.cpp`, `rotation_solver.cpp` |
| Align | Levenberg–Marquardt over rotations, focal, k1, k2, principal point, per-frame focal scale (1 % prior, absorbs focus breathing) and a camera-to-IMU rotation; angular residuals with a Cauchy loss, first 16× wider (so matches degrees away still pull) then normal; tilt prior from gravity plus relative priors between consecutive shots (σ 0.5°), so frames with no matches stay where their neighbours put them | `bundle.cpp` |
| Dense alignment | Every overlap warped to a 2048-wide canvas as aligned so far; DIS optical flow on detail (low frequencies removed: vignetting is not motion), both ways; trusted where both frames have corners and the two directions agree; up to 150 correspondences per pair, kept if one rotation explains them within 1°, for pairs features tied with < 40 matches. One more bundle; what it cannot reconcile (> 1°) is dropped and it settles again. Ties the ground seen from two heights, foliage, blank-ish walls | `deghost.cpp`, `stitcher.cpp` |
| Level, orient | Rotate so IMU gravity points down; yaw so the first horizon frame is the image centre; heading from `north_heading_of_y_deg` | `stitcher.cpp` |
| Quality | Per-frame RMS residual over feature matches; `parallax` flag above 2.5 px at registration scale and twice the median (or 1.5 px and three times); `unmatched` for frames placed by the IMU alone | `stitcher.cpp` |
| Photometric | In linear light on a 1024-wide equirect: shared vignetting V(r) = 1 + a r² + b r⁴ + c r⁶ and per-frame per-channel gains, prior towards exposure × ISO | `photometric.cpp` |
| Seams | 2048-wide canvas: most-interior frame wins, then a graph cut on every boundary (colour + gradient difference, superlinear in disagreement), wrapping at ±180° | `seams.cpp` |
| Parallax | A handheld phone turns about the wrist or body, not the lens, so near things shift against far ones and no rotation lines both up. On the seam canvas (and each cap's), flow between every two overlapping frames (trusted where there is an edge and both directions agree; the rest filled from trusted neighbours, fading to zero) becomes one displacement per frame, u_a = −Σ_b w_b f_ab with w the seam labels blurred by 4° and faded towards each frame's border: at a seam both move halfway, inside a frame's own region it stays put. The blend warps each frame through it. *High quality* (`high_quality`, `--hq`; full stitch only, about 2 s more at 8K on an M4): flow over repeating texture (siding, fences: a patch that matches itself a few pixels across its edges) is moved to the repeat its unambiguous surroundings agree with, since a parallax near one period lines up the wrong stripes and bends the edge above them; untrusted flow takes the nearest trusted at 1°, 4° or 12° instead of fading; each frame holds half the flow along every seam and spreads it across the whole frame (Laplace's equation, free at its border), so a straight edge with a few degrees of parallax tilts gently instead of kinking at the seam; then the frames are warped through that, the flow measured again at the same seams (small now, so repeats cannot fool it) and corrected on top. Recutting the seams on the corrected frames was tried and made new breaks: the first correction aligns frames only at the seams it was made for | `deghost.cpp`, `warp.cpp` |
| Blend | Multi-band, int16 pyramids in an sRGB-like encoding, ROI per frame, push-pull fill beyond each frame, horizontal wrap; normalised from one coverage mask | `blend.cpp` |
| Caps | Beyond ±50° re-warped, re-seamed and re-blended in a gnomonic projection, cross-faded in over 55–65° | `poles.cpp`, `stitcher.cpp` |
| Holes | A pole hole confined beyond 60° is inpainted (Telea, in the polar projection); so are enclosed holes up to ~3° across (corners where neighbouring frames do not quite meet); anything larger is cropped as a partial sphere: rows nearly fully covered when the capture goes all the way round, else the bounding box of the coverage; uncovered pixels are black | `poles.cpp`, `stitcher.cpp` |
| Write | JPEG q92, EXIF (incl. GPS) and GPano XMP as APP1 segments; `exiftool -validate` is clean | `metadata.cpp` |

## Measured

Synthetic suite, 30 frames of 1500x2000 (54° × 67° portrait, plan version 2), 4096-wide output,
on an Apple M4 while other builds were running:

| Scenario | Max rot. err (°) | Matched max (°) | IMU max (°) | PSNR (dB) | SSIM | Pairs | Flagged |
| --- | --- | --- | --- | --- | --- | --- | --- |
| urban baseline | 0.032 | 0.032 | 4.9 | 36.7 | 0.954 | 125 | 0 |
| indoor studio | 0.022 | 0.022 | 4.9 | 39.1 | 0.982 | 120 | 0 |
| indoor high contrast | 0.027 | 0.027 | 4.9 | 42.3 | 0.982 | 124 | 0 |
| nature | 0.055 | 0.055 | 4.9 | 33.5 | 0.951 | 111 | 0 |
| pure sky | 3.610 | 0.032 | 4.9 | 45.4 | 0.990 | 79 | 0 |
| exposure steps 1 EV | 0.052 | 0.052 | 4.9 | 27.7 | 0.944 | 123 | 0 |
| IMU pessimistic (2° iid) | 0.046 | 0.046 | 5.7 | 33.6 | 0.952 | 108 | 0 |
| IMU 5° + drift | 0.031 | 0.031 | 17.6 | 36.7 | 0.955 | 123 | 0 |
| gyro bias: yaw drift 4°/s | 0.019 | 0.019 | 178.3 | 39.3 | 0.982 | 120 | 0 |
| two rows, yaw drift 4°/s | 0.015 | 0.015 | 178.3 | 37.2 | 0.976 | 56 | 0 |
| no IMU (images only) | 0.033 | 0.033 | 4.9 | 36.6 | 0.954 | 127 | 0 |
| parallax 3 cm @ 1.5 m | 3.696 | 3.696 | 4.9 | 23.2 | 0.786 | 110 | 3 |
| parallax 3 cm @ 1.5 m, high quality | 3.696 | 3.696 | 4.9 | 23.4 | 0.790 | 110 | 3 |
| focus breathing 1 % | 0.059 | 0.059 | 4.9 | 33.6 | 0.952 | 110 | 0 |
| lens distortion k1 −0.05 | 0.021 | 0.021 | 4.9 | 36.5 | 0.953 | 121 | 0 |
| no nadir shot | 0.043 | 0.043 | 4.9 | 33.5 | 0.951 | 102 | 0 |
| Voronoi seams | 0.032 | 0.032 | 4.9 | 36.7 | 0.954 | 125 | 0 |

- **M0 gate, rotation error < 0.1°:** met for every frame that has matches. Frames with nothing to
  match (a pure sky, a blank floor) sit at the IMU's accuracy and are reported `unmatched`.
- **Exposure steps:** the lower PSNR is the global brightness (the output is normalised to the
  mean exposure, the source to one); SSIM is unaffected.
- **Parallax:** rotation error against ground truth is not meaningful when the lens moved; the
  panorama still has no visible ghosting at 4096 wide, and the worst frames are flagged.
- **Real photographs (PASSTA):** Lunch Room Blue (11 frames, 52° portrait, dim) and Lunch Room
  (8 frames, 10 mm lens, ~105°) stitch without visible seams; the wide-angle focal length comes
  out within 0.1 % of the published calibration.
- **Preview then full:** with features prepared during capture, the 2048-wide preview takes ~1.2 s;
  the full stitch then reuses `alignment.json` and only warps, seams and blends (~4 s at 8K).
- **8192 x 4096:** ~7 s on an idle M4 from scratch. Live heap peaks at ~580 MB, while the frames that contain a
  pole are blended (the target is < 700 MB); macOS reports ~1 GB resident because its allocator
  keeps freed pages.
