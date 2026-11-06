# The app

OpenSphere's app is one Kotlin Multiplatform module, `:shared`, with two thin hosts: `app/`
(Android) and `iosApp/` (iOS). Everything a person sees and every decision about capture lives in
`shared/src/commonMain`; the platforms answer only what only they can (camera, motion sensors,
files, the gallery, keeping a long job alive).

## File map

| Where | What |
| --- | --- |
| `shared/.../math/Geometry.kt` | vectors, quaternions, the frame conventions of SESSION-FORMAT.md, mirroring `core/src/geometry.h` |
| `shared/.../capture/OrientationBuffer.kt` | the last ~10 s of orientation; SLERP by sensor timestamp |
| `shared/.../capture/Guidance.kt` | target projection onto the viewfinder, the auto-shutter state machine |
| `shared/.../capture/CaptureSession.kt` | one capture: guidance loop, shutter, writing frames + session.json, retakes, manual shutter |
| `shared/.../capture/SimulatedRig.kt` | camera + IMU inside a panorama (os_sim_*), drag to look, the autopilot |
| `shared/.../core/StitchCore.kt` | the C core as Kotlin sees it; `platformStitchCore()` |
| `shared/.../session/` | session.json / report.json models (kotlinx.serialization), the on-disk store, `log.txt` (`SessionLog`), *Export* (`SessionExport`, a stored-only `ZipWriter`) |
| `shared/.../stitch/StitchJobs.kt` | preview stitch, then full resolution, then the viewer's cube faces |
| `shared/.../ui/` | Home, Capture, Stitch, Viewer, Settings; `Perspective.kt` draws images through homographies |
| `shared/src/androidMain` | JNI binding (`AndroidNativeCore`), CameraX, sensors, MediaStore, foreground service |
| `shared/src/iosMain` | cinterop binding, AVFoundation, CoreMotion, Photos, background task |
| `app/src/main/cpp` | `jni.cpp` and the CMake that builds `core/` into `libopensphere_jni.so` |
| `iosApp/` | the Xcode project: a window and `MainViewController()` |

## How a capture works

1. The camera reports its `CameraSpec` (upright portrait size, focal length in pixels). The planner
   (`os_plan_targets`) turns its FOV into targets: 26 for a 54° × 69° main camera.
2. Every orientation sample (≈100–200 Hz) goes into `OrientationBuffer` and through `AutoShutter`:
   it fires when the optical axis is within 2° of the nearest unfilled target, the angular rate
   has stayed under 3°/s for 150 ms, and the phone is within ±5° of portrait roll (no roll check
   within 10° of the poles).
3. The first shot locks focus, white balance and (unless *Adaptive exposure*) exposure, metered
   where the user is pointing — the horizon, in practice.
4. The frame's timestamp is the exposure midpoint on the sensor clock (Android SENSOR_TIMESTAMP +
   exposure/2; iOS photo host time + exposure/2); its orientation is the buffer SLERPed there.
   The JPEG is written as the camera produced it (sensor-up with an EXIF Orientation tag is fine:
   the core applies it).
5. session.json is rewritten atomically after every frame, so a capture can be resumed
   (*Continue* on Home) and re-stitched at any time.

The overlay draws each captured frame's thumbnail through the homography
`view · K · R_curᵀ · R_frame · K⁻¹ · thumb→frame`, so the sphere visibly fills up without GL; the
viewer draws the six cube faces (`os_equirect_to_cube`) the same way, split into 8 × 8 cells so
cells behind the eye can be skipped.

## Simulated camera and the autopilot

On emulators and simulators (or when *Simulated camera* is on) the preview is rendered by the
core from a bundled 4096 × 2048 scene (`testdata/scenes/sim_scene_4k.jpg`, from
`scripts/fetch-testdata.sh`; packaged by `:app:gatherSimScene` and an Xcode build phase), and
orientation comes from drag gestures. The autopilot flies to each target in turn with a little
jitter and lets the normal auto-shutter fire; it then stitches, opens the viewer and saves the
result to the gallery, so the whole app runs with nobody touching the screen:

```sh
adb shell am start -S -n com.saschah.opensphere/.MainActivity --ez autopilot true
xcrun simctl launch --terminate-running-process booted com.saschah.opensphere --autopilot
```

`--ez preview_only true` / `--preview-only` stops after the preview stitch;
`--ez simulated false` / `--simulated=false` forces the real camera.

## Not yet done

- Location (EXIF GPS): the session field exists, nothing fills it yet.
- The iOS camera path (AVFoundation, CoreMotion convention check, compass) is compiled but has
  only run in the simulator, which has neither camera nor motion; see AGENTS.md.
- The capture overlay and viewer use Compose canvas homographies rather than the GL ES / Metal
  renderer the plan names; good enough so far, revisit if it stutters on low-end phones.
