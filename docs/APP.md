# The app

OpenNodal's app is one Kotlin Multiplatform module, `:shared`, with two thin hosts: `app/`
(Android) and `iosApp/` (iOS). Everything a person sees and every decision about capture lives in
`shared/src/commonMain`; the platforms answer only what only they can (camera, motion sensors,
files, the gallery, keeping a long job alive).

## File map

| Where | What |
| --- | --- |
| `shared/.../math/Geometry.kt` | vectors, quaternions, the frame conventions of SESSION-FORMAT.md, mirroring `core/src/geometry.h` |
| `shared/.../capture/PoseFilter.kt` | gyro + accelerometer Kalman filter (Android) |
| `shared/.../capture/OrientationBuffer.kt` | the last ~10 s of orientation; SLERP by sensor timestamp |
| `shared/.../capture/Guidance.kt` | target projection onto the viewfinder, the auto-shutter state machine |
| `shared/.../capture/CaptureSession.kt` | one capture: guidance loop, shutter, writing frames + session.json, retakes, manual shutter |
| `shared/.../capture/SimulatedRig.kt` | camera + IMU inside a panorama (os_sim_*), drag to look, the autopilot |
| `shared/.../core/StitchCore.kt` | the C core as Kotlin sees it; `platformStitchCore()` |
| `shared/.../session/` | session.json / report.json models (kotlinx.serialization), the on-disk store, `log.txt` (`SessionLog`), *Export* (`SessionExport`, a stored-only `ZipWriter`) |
| `shared/.../stitch/StitchJobs.kt` | preview stitch, then full resolution, then the viewer's cube faces |
| `shared/.../ui/` | Home, Capture, Viewer, Photos (`FramesScreen`), Settings; `Perspective.kt` draws images through homographies |
| `shared/src/androidMain` | JNI binding (`AndroidNativeCore`), CameraX, sensors, MediaStore, foreground service |
| `shared/src/iosMain` | cinterop binding, AVFoundation, CoreMotion, Photos, background task |
| `app/src/main/cpp` | `jni.cpp` and the CMake that builds `core/` into `libopennodal_jni.so` |
| `iosApp/` | the Xcode project: a window and `MainViewController()` |

## How a capture works

1. The camera reports its `CameraSpec` (upright portrait size, focal length in pixels: on Android
   the live `LENS_INTRINSIC_CALIBRATION` from the capture results, which follows focus). The
   planner (`os_plan_targets`) turns its FOV into targets: 30 for a 54° × 69° main camera, 36 for
   a Pixel's 43° × 70°. Tilted rows get enough shots to overlap where the horizon row stops
   covering, where a tilted frame is narrowest in yaw (plan version 2; session.json records the
   version, and a session keeps its plan so retakes name the same targets). The
   Android preview is bound at a fixed 60 fps where the phone allows it beside the full-size still
   stream (else 30 fps), so the image keeps up with the guide dots and a dim room cannot drop it to
   15 fps; `log.txt` records the preview's real rate and latency.
2. Orientation comes from `PoseFilter` on Android (a Kalman filter over tilt, gyro bias and velocity
   from the calibrated gyro + accelerometer, never the platform's game rotation vector; it tells a
   push from a tilt by a hand-held phone going nowhere) and CoreMotion on iOS. The overlay is not
   drawn with the newest orientation but with the one the preview frame on the screen was exposed at
   (`CameraController.previewTimeNs`): a frame is 50-100 ms old when it shows, several degrees in a
   fast pan. On Android `SyncedPreview` hands the app each frame with its timestamp, so the two match
   exactly; iOS's preview layer does not say which frame it shows, so there it can be a frame off. Every sample (≈200 Hz) goes into
   `OrientationBuffer` and through `AutoShutter`: a hold starts when the optical axis is within 2°
   of the nearest unfilled target, the angular rate is under the limit and the phone is within ±5°
   of portrait roll (no roll check within 10° of the poles); it keeps running while the axis stays
   within 3.5°, and fires when it is done. Before a run's first shot the hold is a 2 s countdown
   (under 3°/s) while the camera meters and focuses; once exposure, focus and white balance are
   locked it is 0.35 s plus 12 exposure times (at most 1.5 s), and the rate limit is what blurs
   the exposure by 2 px (between 1 and 3°/s): about 0.4 s in daylight. Around the next target the
   overlay shows the progress ring (with the seconds during the first countdown), and a ring with
   an arrow for which way and how far to turn the phone upright. The simulated camera holds 0.3 s.
   Right after a shot the app measures its motion blur from the orientations recorded during the
   exposure (`motionBlurPx`; `log.txt` has it per frame). Over 3 px of the full frame it takes the
   photo again as soon as the phone is still, at most twice, and keeps the sharpest. That is what
   stands in for optical stabilisation, which is off: it shifts the picture by an amount the phone
   does not report, so the targets would swim and the frames would not be where their tags say.
3. The first shot locks focus, white balance and (unless *Unlock exposure*) exposure, metered
   where the user is pointing — the horizon, in practice. *Undo* removes the run's last frame
   (from session.json, disk, the overlay and the drift filter, which is rebuilt from the others);
   undoing the run's first frame unlocks focus, exposure and white balance again (and brings back
   the long countdown). Frame file numbers are never reused within a session.
   Each frame is also checked for parallax against its nearest neighbour (`os_register_pair_ex`,
   with both IMU orientations): near things that moved against far ones mean the lens moved.
   From 1.5° in 15 or more matches the screen shows a tip on turning the phone around its lens
   rather than swinging it around the body, with *Retake* while that shot is still the last.
   A registration with 1° or more of parallax is not fed to the drift filter (its rotation fits
   the near things or the far ones, degrees apart) nor used as a reference for later frames.
4. The frame's timestamp is the exposure midpoint on the sensor clock (Android SENSOR_TIMESTAMP +
   exposure/2; iOS photo host time + exposure/2); its orientation is the buffer SLERPed there.
   The JPEG is written as the camera produced it (sensor-up with an EXIF Orientation tag is fine:
   the core applies it).
5. session.json is rewritten atomically after every frame, so a capture survives the app being
   closed and can be re-stitched at any time. A finished sphere is not shot into again: *Done*
   ends the session and opens the viewer, which stitches it.

Every mark on the live view is drawn over its own dark halo (`marks` in `CaptureOverlay.kt`), so it shows
on a lamp or a white wall too. The screen is composed again only when a shot changes it: what follows
the phone's motion (200 samples a second) is read while drawing.

What a finger can move follows it exactly, from the first pixel, and carries on with its speed when let
go (`Drag.kt`): the capture drawer, where every part is a function of how far it is open and each token
becomes its control's chosen segment, and the sheets, which can be pulled away. The logo (`Logo.kt`)
is also the stitch's progress: its ring closes as the sphere does. `scripts/make-logo.py` makes the
app icons and `docs/logo.svg` from the same numbers.

In the gallery a panorama really curls up into its little planet and back (`Curl.kt`, a mesh drawn by
`Gallery.kt`): a planet is the strip bent round until its ends meet, with the middle of the panorama
at the top. For a switch the other layout is laid out unseen first, scrolled to the same spheres.

The overlay draws each captured frame's thumbnail through the homography
`view · K · R_curᵀ · R_frame · K⁻¹ · thumb→frame`, so the sphere visibly fills up without GL; the
viewer draws the six cube faces (`os_equirect_to_cube`) the same way, split into 8 × 8 cells so
cells behind the eye can be skipped.

A stitch belongs to a visit to the viewer from *Done* on the capture screen (`Screen.Viewer.stitchVisit`):
the viewer starts it once, so coming back from *Photos* shows the stitch instead of stitching again; a
sphere opened from Home is not restitched (its viewer offers *Stitch* when there is no result). With
*High quality* stitching on (Settings, or the capture drawer) the full
stitch passes `high_quality` (see CORE.md, Parallax): slower, straighter edges where the phone
moved between shots; the preview is unchanged, and the viewer's details say "high quality" beside its
software. *Photos* (Home's long-press menu, the viewer) shows the
session's frames as the camera took them, with the last stitch's misalignment flags, where each
looked (yaw, pitch) and its exposure; tap for full screen, swipe between them, pinch or double-tap
to zoom.

*Open in viewer* (Android) asks Google Play services' panorama API for its Photo Sphere viewer
intent first; Play services 25.26 answers `API_UNAVAILABLE` (the API is a stub now). It then saves
the panorama to the photo library (reusing the entry saved before) and opens that item in Google
Photos, which shows a library item with GPano metadata as a photo sphere (the 360° badge opens its
sphere viewer). The same file opened from the app's FileProvider shows flat.

## Simulated camera and the autopilot

On emulators and simulators (or when *Simulated camera* is on) the preview is rendered by the
core from a bundled 4096 × 2048 scene (`testdata/scenes/sim_scene_4k.jpg`, from
`scripts/fetch-testdata.sh`; packaged by `:app:gatherSimScene` and an Xcode build phase), and
orientation comes from drag gestures. The autopilot flies to each target in turn with a little
jitter and lets the normal auto-shutter fire; it then stitches, opens the viewer and saves the
result to the gallery, so the whole app runs with nobody touching the screen:

```sh
adb shell am start -S -n com.saschah.opennodal.dev/com.saschah.opennodal.MainActivity --ez autopilot true
xcrun simctl launch --terminate-running-process booted com.saschah.opennodal --autopilot
```

`--ez preview_only true` / `--preview-only` stops after the preview stitch;
`--ez simulated false` / `--simulated=false` forces the real camera.

## App IDs and releasing to Play

Debug builds, GitHub's APKs among them, are their own app, "OpenNodal Dev" (`com.saschah.opennodal.dev`).
`com.saschah.opennodal` is the release build: Play signs it with a key only Google has, so the two could
never be installed over each other. `./gradlew :app:bundleRelease` writes
`app/build/outputs/bundle/release/app-release.aab`, signed for upload when `~/.gradle/gradle.properties`
says where the key is. Neither the key nor that file ever goes in the repo:

```properties
opennodalUploadStore=/path/to/opennodal-upload.jks
opennodalUploadPassword=...
```

Settings > Open-source licenses shows `third_party/licenses` (`LicensesScreen.kt`): something new in the
app needs its line, and its text, there.

## Not yet done

- Location (EXIF GPS): the session field exists, nothing fills it yet.
- The iOS camera path has run on an iPhone 16e (exposure locked at 1/60 s, ISO fixed, the
  intrinsic matrix's focal within 3 % of the field of view's), but only for short captures so far;
  iOS reports neither the rolling-shutter readout nor focus in diopters.
- The capture overlay and viewer use Compose canvas homographies rather than the GL ES / Metal
  renderer the plan names; good enough so far, revisit if it stutters on low-end phones.
