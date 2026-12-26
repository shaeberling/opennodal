# Working in this repository

OpenNodal: guided 360° capture and on-device stitching. A C++ core, a Kotlin Multiplatform
module holding the whole app, and two thin hosts. `shared/commonMain` is where nearly everything
in the app lives — if a change can go there, it should.

| Where | What |
| --- | --- |
| `core/` | the C++17 stitching core and its C API (`core/include/opennodal/opennodal.h`), desktop CLI and tests — see `docs/CORE.md` |
| `shared/commonMain` | the app: every screen, capture guidance, sessions, the stitch job — see `docs/APP.md` |
| `shared/androidMain`, `shared/iosMain` | only what a platform alone can answer: camera, sensors, files, gallery, background work |
| `app/` | the Android host: an Application, one activity, and the CMake that builds the core + JNI |
| `iosApp/` | the iOS host: a window and `MainViewController()` |
| `docs/SESSION-FORMAT.md` | the contract between capture and stitching: frames, conventions, session.json, report.json |

## First-time setup

```sh
scripts/fetch-deps.sh                 # Eigen (header-only, not checked in)
scripts/build-opencv.sh all           # OpenCV static libs: android-arm64-v8a, ios-arm64, iossim-arm64
scripts/fetch-testdata.sh             # CC0 test panoramas, incl. the simulated camera's scene
```

The desktop core links Homebrew's `opencv@4`. Android is arm64-v8a only because that is the only
Android OpenCV built; add `android-x86_64` to the script and to `abiFilters` together. The script skips
a target that has a `.done` marker: after changing its module list (`video` was added for optical
flow), delete `third_party/opencv/*/.done` and run it again.

## The version number

Set it in `gradle.properties` (`opennodalVersionName`, `opennodalVersionCode`) and nowhere
else. Android's manifest reads it, `:shared:generateBuildVersion` writes `BuildVersion.kt` (with
the git commit, `+` when the tree has changes: `APP_VERSION` is "0.1.3 (da2b32b)"), the core's
CMake reads it for `os_version()`, and an Xcode build phase stamps a copy of
`iosApp/OpenNodal/Info.plist` from it. Until launch every build handed out bumps the patch
number (0.1.X). Captures record `APP_VERSION` as `app_version`; stitches as `software`.

## Building and checking

The core's CI (unit tests, the synthetic suite, metadata, and the real-capture regressions in
`testdata/regression/`, about 2 minutes): `scripts/ci-core.sh`. A capture that stitched or showed
wrongly on a phone becomes a case there with `scripts/add-regression-session.py`.

The fast loop:

```sh
./gradlew :shared:iosSimulatorArm64Test :shared:compileAndroidMain
```

`commonTest` runs on the iOS simulator only (no JVM host tests are configured), so keep the
Android framework out of it. `iosTest/CoreBindingTest` calls the real core through cinterop.

Android, end to end on the emulator:

```sh
./gradlew :app:assembleDebug
~/Library/Android/sdk/emulator/emulator -avd yolo_test -memory 4096 -camera-back virtualscene -gpu host &
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -S -n com.saschah.opennodal.dev/com.saschah.opennodal.MainActivity --ez autopilot true
adb exec-out screencap -p > shot.png
adb shell run-as com.saschah.opennodal.dev ls files/sessions
```

iOS, end to end on the simulator:

```sh
xcodebuild -project iosApp/OpenNodal.xcodeproj -scheme OpenNodal \
  -destination 'platform=iOS Simulator,name=iPhone Duo' -derivedDataPath build/ios-dd build
xcrun simctl install booted build/ios-dd/Build/Products/Debug-iphonesimulator/OpenNodal.app
xcrun simctl privacy booted grant photos-add com.saschah.opennodal
xcrun simctl launch --terminate-running-process booted com.saschah.opennodal --autopilot
xcrun simctl io booted screenshot --display=1 shot.png
xcrun simctl get_app_container booted com.saschah.opennodal data   # sessions are in Documents/sessions
```

The autopilot run takes about 40 s on either: 30 simulated frames, a 2048-wide preview stitch,
the 8192-wide stitch, the viewer, and a save to the gallery.

## Things that are easy to lose and hard to diagnose

- **`core/src/features.h` vs Bionic.** libc++'s `<__config>` includes `<features.h>`; with
  `core/src` on the `-I` path the core's own header wins and every C++ header in the Android
  build fails with `unknown type name '_LIBCPP_BEGIN_NAMESPACE_STD'`.
  `app/src/main/cpp/CMakeLists.txt` moves `core/src` to `-iquote`. Desktop and iOS never see it.
- **JNI progress comes from worker threads.** The core may call the progress callback from a
  thread other than the one in `os_stitch`; `jni.cpp` keeps a global ref to the sink and attaches
  the thread for the call. Using the caller's `JNIEnv` there aborts the VM ("making JNI calls
  without being attached").
- **NSLog and Kotlin varargs.** `NSLog("%@", kotlinString)` segfaults: Kotlin strings are not
  bridged through C varargs. `Platform.log` passes the escaped message as the format.
- **Lens distortion folds far rays back in.** `Intrinsics::project` inverts k1/k2 by Newton; far
  outside the frame the polynomial is not monotonic and Newton lands inside the image, so rays from
  behind a frame's edge drew ghost rings of it across the polar caps (which warp their whole
  canvas). `project` now refuses a solution that did not converge or sits where the polynomial
  turns back.
- **Homographies keep w positive.** The renderer clips w < 0. `homographyMatrix` scales by a
  positive number only; dividing by h22 (negative for the up cube face) made a whole face vanish.
- **The Android preview is drawn by the app** (`SyncedPreview`), each frame with its sensor timestamp,
  and the overlay uses the orientation of that time. `PreviewView` does not say which frame is on
  the screen; with the newest orientation the targets ran 40-70 ms ahead of the picture, up to 5° in
  a fast pan. Before Android 10 it falls back to `PreviewView` in PERFORMANCE mode (a SurfaceView;
  COMPATIBLE stayed black on the emulator).
- **Optical stabilisation must be off** (`LENS_OPTICAL_STABILIZATION_MODE`, preview and stills), not
  only video stabilisation: it holds the picture still through small shakes, so targets drawn from
  the (correct) gyro seem to overshoot, 3-5 times too far at 3-6 Hz. No filter can fix that.
- **Motion on the emulator:** `adb emu automation play
  ~/Library/Android/sdk/emulator/resources/macros/Track_vertical_plane` moves its gyro and virtual
  camera together (start the app with `--ez simulated false`); `Reset_position` puts it back.
- **Foreground service type.** targetSdk 36 refuses a typeless foreground service; `StitchService`
  starts as `mediaProcessing` (API 35+) or `dataSync`, both declared in the manifest.
- **"iPhone Duo" has two displays.** `simctl io screenshot` without `--display=1` saves black.
- **The emulator's pose cannot be set from the console.** `adb emu sensor set` overrides one
  sensor's value without moving the physical model, so the gyro stays still; the
  simulated camera (or the *Shoot* button) is how to capture there.
- **Android's GAME_ROTATION_VECTOR is not used, on purpose.** On Pixels it is AOSP's software fusion:
  it integrates the uncalibrated gyro without estimating the bias (yaw drifts at the raw bias), and
  whenever anything has the magnetometer on, compass readings leak into it, so its yaw slides 30–46°
  in the first seconds on a still phone. `PoseFilter` integrates the calibrated `TYPE_GYROSCOPE`
  (0.01° in 111 s on the same phone) and levels with the accelerometer. `sensors.csv` logs both.
- **Static camera intrinsics are not the frames'.** `LENS_INTRINSIC_CALIBRATION` from the
  characteristics was 2–14 % short of the per-frame capture-result value, which follows focus; a
  wrong focal biases every live registration and makes the overlay swim. Use the capture result.
- **iOS needs `NSMotionUsageDescription`** or the system ends the app on the first CoreMotion
  reading, and `CADisableMinimumFrameDurationOnPhone` or Compose throws at start-up. The window is
  made by `SceneDelegate` (iOS 27 SDK traps without scene lifecycle).
- **Skia and OpenCV each bring libjpeg-turbo and zlib,** and in one iOS binary the linker keeps one
  copy per name, a different one in debug and release. With Skia's, `cv::imread` fails on every photo
  ("could not read frames/0001.jpg"). So `core/CMakeLists.txt` links the core and OpenCV into one
  object that exports only `os_*`; check with `nm -gU libopennodal_all.a`. Test release builds too.
- **The iOS privacy manifest goes in two bundles.** The App Store wants `PrivacyInfo.xcprivacy` in the
  app and in `Shared.framework`, whose code calls `stat` (file timestamps). There is one source,
  `iosApp/OpenNodal/PrivacyInfo.xcprivacy`; `shared/build.gradle` copies it into the framework. If the
  app starts using another listed API (user defaults, free disk space, uptime), add it there.
- **iOS image bitmaps must be immutable.** Compose wraps a Skia bitmap in a new Image on every
  draw call; a mutable one is copied and uploaded to the GPU each time. The viewer draws 6 × 64
  cells, so that was 50–120 ms of copying per frame and a memory kill. `skiaBitmap` in
  `Platform.ios.kt` calls `setImmutable()`; nothing may write into such a bitmap afterwards.
