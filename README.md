<div align="center">

<img src="docs/logo.svg" width="128" alt="The OpenNodal logo: a sphere in an open ring, lit by a dot of light on the ring">

# OpenNodal

**Shoot a full 360° photo sphere with your phone, and stitch it right on the phone.**

[![Android](https://img.shields.io/badge/Android-supported-3DDC84?logo=android&logoColor=white)](#install)
[![iOS](https://img.shields.io/badge/iOS-supported-000000?logo=apple&logoColor=white)](#install)
[![CI](https://github.com/shaeberling/opennodal/actions/workflows/ci.yml/badge.svg)](https://github.com/shaeberling/opennodal/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/shaeberling/opennodal?include_prereleases)](https://github.com/shaeberling/opennodal/releases)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

<table>
  <tr>
    <td width="25%"><img src="docs/screenshots/capture.webp" alt="The capture screen: skyscrapers in the viewfinder, a crosshair, the next target beside it, and a map of the 30 shots with 13 taken"></td>
    <td width="25%"><img src="docs/screenshots/viewer.webp" alt="The viewer: looking around inside a finished sphere of a waterfront with skyscrapers"></td>
    <td width="25%"><img src="docs/screenshots/gallery.webp" alt="The gallery with flat panoramas: a city square, a studio, a meadow"></td>
    <td width="25%"><img src="docs/screenshots/planets.webp" alt="The same gallery with every sphere as a little planet"></td>
  </tr>
  <tr>
    <td align="center"><b>Capture</b><br>Aim at the targets; the photos take themselves</td>
    <td align="center"><b>Look around</b><br>Inside the finished sphere</td>
    <td align="center"><b>Panoramas</b><br>Your spheres, laid out flat</td>
    <td align="center"><b>Little planets</b><br>One tap curls them up</td>
  </tr>
</table>

</div>

**Runs on Android and iOS.** One app, written once in Kotlin and Compose Multiplatform over a shared
C++ stitching core, tested on a Pixel 11 Pro XL and an iPhone 16e.

OpenNodal guides a handheld capture of the whole sphere, 360° around and from straight up to
straight down, then stitches it on the device into an equirectangular JPEG with Photo Sphere
(GPano) metadata. Google Photos and other 360° viewers open the result as a sphere. No cloud and no
account: your photos never leave the phone.

The name comes from the *nodal point*: the centre of the lens. A sphere stitches cleanly when the
phone turns around its lens rather than around you, and the app is built around helping you do
exactly that.

<sub>The screenshots show the app's simulated camera inside [Poly Haven](https://polyhaven.com) panoramas
(CC0): Canary Wharf, Brown Photostudio 02, Lilienstein, Fireplace and Kloofendal 48d Partly Cloudy. Each
sphere was captured and stitched by the app.</sub>

## How it works

1. **Aim and hold.** Targets cover the sphere. Put the crosshair in a target's circle, keep the
   phone upright (the level on the crosshair shows you), and the shutter fires on its own. It
   waits only as long as the light needs: almost instantly in daylight, a bit longer indoors.
2. **One exposure for all.** The first shot meters, focuses and balances once, then locks it, so
   every frame matches and the seams don't show. The capture screen shows what it locked to.
3. **Stitched on the phone.** A C++ core registers the frames with SIFT features guided by the
   phone's gyroscope, solves every frame's rotation and the lens together, measures and corrects
   the gyro's drift, warns about parallax while you shoot, and blends along graph-cut seams.
4. **Ready to share.** The result is saved with GPano metadata, so it opens as a sphere in Google
   Photos, Photo Sphere Viewer and other 360° apps, and in the app's own viewer.

## Install

Android: download the APK from the [latest release](https://github.com/shaeberling/opennodal/releases)
and open it on the phone (you'll need to allow installs from your browser or file manager).
iOS: not on the App Store or TestFlight yet. Build it from source with Xcode and run it on your own
iPhone (see below). OpenNodal is pre-1.0 and changes quickly.

## Build from source

You need macOS with Xcode, the Android SDK and NDK `28.2.13676358`, a JDK 17+, and Homebrew's
`opencv@4 cmake ninja exiftool`.

```sh
scripts/fetch-deps.sh                     # Eigen (header-only)
scripts/build-opencv.sh android-arm64-v8a # OpenCV subset for the phone (or: all, adds iOS)
./gradlew :app:assembleDebug              # app/build/outputs/apk/debug/app-debug.apk
```

iOS:

```sh
scripts/build-opencv.sh all
xcodebuild -project iosApp/OpenNodal.xcodeproj -scheme OpenNodal \
  -destination 'platform=iOS Simulator,name=iPhone Duo' -derivedDataPath build/ios-dd build
```

On your own iPhone: open `iosApp/OpenNodal.xcodeproj` in Xcode, pick your team under *Signing &
Capabilities* (a free Apple ID works; its builds run for 7 days), choose the phone and press Run.

On an emulator or simulator the app uses a simulated camera inside a test panorama. Launch it with
`--ez autopilot true` (Android) or `--autopilot` (iOS) and it captures, stitches, shows and saves a
sphere by itself.

## Tests

```sh
scripts/ci-core.sh                                    # the stitching core, end to end
./gradlew :shared:iosSimulatorArm64Test               # the app's shared logic
```

`ci-core.sh` builds the core, runs its unit tests, and stitches a synthetic suite: captures
rendered from CC0 panoramas from [Poly Haven](https://polyhaven.com) (downloaded on first run,
never checked in) across indoor, outdoor, sky, exposure-step, gyro-drift, focus-breathing and
lens-distortion scenarios. It gates on rotation error (under 0.1° for every matched frame) and
validates the output's metadata with exiftool. GitHub Actions runs the same on every push.

Real captures that once stitched wrongly can be kept as regression cases in `testdata/regression/`,
but they're photos of real places, so they stay out of git (see its README).

## Project layout

| Part | Where | Read |
| --- | --- | --- |
| Stitching core: C++17, an OpenCV subset, Eigen; desktop CLI | `core/` | [docs/CORE.md](docs/CORE.md) |
| Session format and coordinate conventions | | [docs/SESSION-FORMAT.md](docs/SESSION-FORMAT.md) |
| The app: Kotlin Multiplatform + Compose Multiplatform | `shared/` | [docs/APP.md](docs/APP.md) |
| Android and iOS hosts | `app/`, `iosApp/` | [AGENTS.md](AGENTS.md) |

## Releases

The version lives in `gradle.properties`. To release, bump it, commit, and push a tag:

```sh
git tag v0.1.9 && git push origin v0.1.9
```

The release workflow builds the APK and publishes a GitHub release with it attached.

## License

[Apache-2.0](LICENSE). Third-party code: OpenCV (Apache-2.0), Eigen (MPL-2.0, fetched at build
time), nlohmann/json (MIT). Test panoramas: Poly Haven, CC0.
