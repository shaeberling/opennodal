# OpenSphere

An Android + iOS app that guides a handheld capture of a full 360° × 180° sphere and stitches it
on the phone into an equirectangular JPEG with Photo Sphere (GPano) metadata, so Google Photos and
other 360° viewers open it as a sphere. Apache-2.0.

| Part | Where | Read |
| --- | --- | --- |
| Stitching core (C++17, OpenCV subset, Eigen) + desktop CLI | `core/` | [docs/CORE.md](docs/CORE.md) |
| Session format and coordinate conventions | — | [docs/SESSION-FORMAT.md](docs/SESSION-FORMAT.md) |
| App (Kotlin Multiplatform, Compose Multiplatform) | `shared/`, `app/`, `iosApp/` | [docs/APP.md](docs/APP.md), [AGENTS.md](AGENTS.md) |

## Quick start

```sh
scripts/fetch-deps.sh && scripts/fetch-testdata.sh   # Eigen; CC0 test panoramas
scripts/build-opencv.sh all                          # OpenCV for Android arm64, iOS, iOS simulator
scripts/ci-core.sh                                   # core: build, tests, synthetic suite, exiftool

./gradlew :app:assembleDebug                         # Android
xcodebuild -project iosApp/OpenSphere.xcodeproj -scheme OpenSphere \
  -destination 'platform=iOS Simulator,name=iPhone Duo' -derivedDataPath build/ios-dd build
```

On an emulator or simulator the app uses a simulated camera inside a test panorama; launch it with
`--ez autopilot true` (Android) or `--autopilot` (iOS) and it captures, stitches, shows and saves a
sphere on its own.

## Status

Verified here: the stitcher on synthetic captures (rotation error < 0.1° for every matched frame
across indoor, outdoor, sky, exposure-step, IMU-drift, focus-breathing and distortion scenarios)
and on real tripod photographs (PASSTA); the whole app flow on the Android emulator and the iOS
simulator, including the real CameraX path on the emulator's virtual camera; GPano/EXIF output
validated with exiftool and read by Photo Sphere Viewer.

Needs a real phone: the camera + IMU timing on hardware, the iOS camera and CoreMotion paths (the
simulator has neither), the auto-shutter feel, stitch time on mid-range phones, and Google Photos
recognising the result as a photo sphere. Not done yet: XFeat/learned features (SIFT for now),
EXIF GPS from the app, the GL ES / Metal sphere renderer (Compose canvas homographies instead), and
the v2 items (AR parallax guard, HDR brackets, GPU warping).
