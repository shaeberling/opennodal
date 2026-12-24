# Capture sessions and conventions

A session is a directory. The capture app writes it; the stitching core reads it. It can
be re-stitched at any time and resumed by appending frames.

```
<session>/
  session.json        what was captured, and how
  frames/0001.jpg     full-resolution frames, upright portrait
  frames/0002.jpg
  frames/0001.jpg.feat  registration features, written by os_prepare_frame / os_stitch (a cache)
  pano.jpg            the stitched result (written by the app after os_stitch)
  preview.jpg         the fast preview stitch
  report.json         the last stitch report
  report-preview.json the preview stitch's report (the full stitch overwrites report.json)
  report-failed.json  the report of the last stitch that failed
  alignment.json      written by os_stitch: rotations, intrinsics, gains for these frames
  log.txt             the app's log of this session: camera spec, every frame, drift, stitch stages
  sensors.csv         raw motion sensors during capture (Android): sensor,t_ns,v0..v5,accuracy;
                      `fused` rows are the app's own orientation (w,x,y,z), `game` the platform's, for comparison;
                      a continued capture writes sensors-<first new frame>.csv
  view/               the viewer's cube faces (full_px.jpg …, preview_px.jpg …) and `version`;
                      faces of another version are deleted and made again
```

Once there is a `pano.jpg`, the user can delete the original photos to make room (*Photos*, the red
bin): `frames/`, `sensors*.csv` and `alignment.json` go, everything else stays. `session.json` still
lists the frames. A session without `frames/` can be looked at but not stitched again or exported.
Nothing is ever deleted by itself.

A partial sphere is cropped to what was covered: a capture all the way round keeps the rows that are
(nearly) fully covered, so pole holes are cut off; one that covers part of the circle keeps the bounding
box of everything covered (`partial_circle: true` in the report), black where no frame reached. Its GPano `CroppedArea*` / `FullPano*` tags say
where the crop sits. `os_equirect_to_cube` reads them and places the crop on the cube, leaving the
rest black — it never stretches a crop over the whole sphere.

The app's *Export* (Home) zips the session directory, minus the `.feat` caches and the viewer's
cube faces, plus `export.json` and the platform's `device.txt` (sensors, cameras) and, on Android,
`logcat.txt` (the process's own log). *Small* re-encodes the frames upright at 1600 px on the long
side and leaves out `pano.jpg`; the core rescales the intrinsics to match, so an unzipped export
stitches with the desktop CLI either way.

`alignment.json` lets a second stitch of the same frames (the full-resolution pass after the
preview, or a re-stitch at another size) skip registration and calibration entirely. It is keyed on
the frame list, the recorded orientations and the options that change the alignment, so adding,
removing or retaking a frame invalidates it automatically; deleting it is always safe.

## Frames

The core opens every frame with EXIF orientation applied, so a frame may be stored sensor-side
up with an EXIF Orientation tag, or already rotated. After that rotation it must be **upright
portrait**: the top of the image is the top of the phone (device +Y). `camera.image_width` and
`camera.image_height` describe that upright image.

## Coordinate frames

| Frame | Axes | Notes |
| --- | --- | --- |
| World | X, Y horizontal, Z up; right-handed | yaw is arbitrary: Android our own gyro + accelerometer fusion (`PoseFilter`, yaw 0 where the camera pointed at start), iOS `.xArbitraryCorrectedZVertical`; gravity is −Z |
| Device | X right, Y up (top of phone), Z out of the screen | the Android and iOS sensor convention, natural portrait |
| Camera | x right, y down, z forward (OpenCV) | back camera: camera = device (X, −Y, −Z) |

Orientations are **world_from_device quaternions `[w, x, y, z]`**: `v_world = q · v_device · q⁻¹`.
A camera ray `r_cam = K⁻¹ [u, v, 1]ᵀ` points along `R_wd · diag(1, −1, −1) · r_cam` in the world.

Yaw and pitch of a direction `d`: `yaw = atan2(d.x, d.y)` (clockwise from +Y seen from above, so
+90° is +X — the same sense as a compass heading), `pitch = asin(d.z)`.

### Equirectangular output

Pixel `(u, v)` of a `W × W/2` image: `yaw = (u + 0.5) / W · 360° − 180°`,
`pitch = 90° − (v + 0.5) / H · 180°`. The image centre looks along world +Y; with
`recenter_yaw` the stitcher first rotates the world about Z so +Y is the first horizon frame's
optical axis. The stitcher also levels the sphere, so world Z is gravity-up in the output.

### Cube faces (viewer)

Face pixel `(i, j)` of an `N × N` face, `s = 2(i + 0.5)/N − 1`, `t = 2(j + 0.5)/N − 1`:

| Face | Direction (unnormalised) |
| --- | --- |
| `py` (front) | `( s,  1, −t)` |
| `px` (right) | `( 1, −s, −t)` |
| `ny` (back)  | `(−s, −1, −t)` |
| `nx` (left)  | `(−1,  s, −t)` |
| `pz` (up)    | `( s,  t,  1)` — its bottom edge meets the top of `py` |
| `nz` (down)  | `( s, −t, −1)` — its top edge meets the bottom of `py` |

## session.json

```json
{
  "version": 1,
  "id": "20261105-235000",
  "created": "2026-11-05T23:50:00Z",
  "device": { "platform": "android", "make": "Google", "model": "Pixel 9", "simulated": false },
  "app_version": "0.1.3 (da2b32b)",
  "camera": {
    "image_width": 3000, "image_height": 4000,
    "focal_px": 3105.2,
    "cx": 1500.0, "cy": 2000.0,
    "intrinsics_source": "capture_result",
    "focal_mm": 6.9, "focal_35mm": 26
  },
  "plan": { "hfov_deg": 54.0, "vfov_deg": 69.0, "overlap": 0.3, "zenith_shots": 1, "nadir_shots": 1, "version": 2 },
  "exposure_lock": true,
  "north_heading_of_y_deg": 123.4,
  "location": { "lat": 47.37, "lon": 8.54, "alt": 408.0 },
  "frames": [
    {
      "file": "frames/0001.jpg",
      "target": 12,
      "t_ns": 1234567890123,
      "q": [0.70710678, 0.70710678, 0.0, 0.0],
      "exposure_s": 0.008,
      "iso": 50,
      "captured": "2026-11-05T23:50:04Z"
    }
  ]
}
```

`camera.focal_px` on Android is the first frame's own `LENS_INTRINSIC_CALIBRATION` from its capture
result (`intrinsics_source: capture_result`), scaled to the frame: it follows focus, and on a Pixel 11
Pro XL the static characteristic (`lens_intrinsic_calibration`, 2857 px) was 2–14 % short of the
per-frame values (2920 px focused far, 3249 px at 12 cm). The static value is only the fallback.

Some phones report a wider view than their pictures show. Before the first capture the Android app
turns its preview against the gyro (`FocalMeter`, `os_measure_focal`); when the two are more than 15 %
apart, every reported focal length is multiplied by the measured factor (`intrinsics_source: measured`,
the factor is in log.txt).

| Field | Required | Meaning |
| --- | --- | --- |
| `camera.image_width/height` | yes | upright portrait frame size in pixels |
| `camera.focal_px` | yes | focal length in pixels at that size (best guess; bundle adjustment refines it) |
| `camera.cx/cy` | no | principal point; default is the image centre |
| `frames[].q` | yes | world_from_device at the exposure midpoint |
| `frames[].t_ns` | no | exposure-midpoint timestamp, sensor clock |
| `frames[].exposure_s`, `iso` | no | used as the prior for gain compensation (exposure × ISO) |
| `frames[].target` | no | index into the plan's target list, for retakes |
| `plan.version` | no | which planner made that list (`os_plan_targets_v`); missing means 1. Version 2 gives tilted rows more shots |
| `exposure_lock` | no | written to GPano `ExposureLockUsed` |
| `north_heading_of_y_deg` | no | compass heading of world +Y; gives GPano `PoseHeadingDegrees` |
| `location` | no | written to EXIF GPS when present |
| `ground_truth.q` | no | synthetic sessions only: the true world_from_device per frame, for scoring |

Frames may repeat a target (a retake); the stitcher uses every frame listed. To drop a frame,
remove it from `frames`.

## report.json

Written by `os_stitch` (also returned in its buffer):

```json
{
  "ok": true,
  "software": "OpenNodal 0.1.3 (da2b32b)", "core_version": "0.1.3", "high_quality": false,
  "output": { "width": 8192, "height": 4096, "cropped_top": 0, "cropped_height": 4096 },
  "intrinsics": { "focal_px": 3101.7, "k1": -0.012, "k2": 0.003 },
  "frames": [ { "index": 0, "target": 8, "matches": 812, "flow_matches": 140, "rms_deg": 0.04, "rms_px": 1.1,
                "focal_scale": 1.0003, "flagged": false, "reason": "", "q": [0.71, 0.70, 0.0, 0.0] } ],
  "alignment_reused": false,
  "pairs": 71,
  "flow_alignment": { "correspondences": 7346, "new_pairs": 58, "pairs_measured": 116, "dropped": 358 },
  "deghost": { "main": { "pairs": 120, "mean_flow_px": 1.9, "p95_flow_px": 8.8, "max_shift_px": 20.0,
                         "canvas_width": 2048 }, "cap_top": { ... }, "cap_bottom": { ... } },
  "filled_pixels": 12890, "filled_small_holes_pixels": 1994,
  "timings_ms": { "register": 2100, "align": 180, "photometric": 400, "seams": 900, "blend": 5200, "write": 700 }
}
```

`software` is what stitched it (the app's version and the commit it was built from, "+" for a
build with uncommitted changes); the panorama carries the same as EXIF `Software` and XMP
`GPano:StitchingSoftware`, and the app that took the photos (session.json `app_version`) as
`GPano:CaptureSoftware`. The app shows it in the viewer's details.

`matches` counts a frame's feature matches, `flow_matches` the optical-flow correspondences that
tied it to frames features could not (`rms_*` is from the features where there are any).
`flagged: true` with `reason` `parallax` means the frame's residual is high and clearly higher
than the capture's median (the lens moved more than in the other shots, or motion blur);
`unmatched` means neither features nor flow tied it to a neighbour (blank sky or wall), so it sits
where the IMU put it. `deghost.*.mean_flow_px` is how far apart overlapping frames still were
before the parallax correction, in pixels of that canvas: the stitch's alignment quality. A
`high_quality` stitch adds `deghost.main.residual`, the same measured again after the first
correction (at the same seams), and `high_quality: true` at the top; the app shows it beside the
software. The app offers a retake of its `target`. `q` is the frame's
final world_from_device in the output panorama's frame.
