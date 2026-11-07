#!/usr/bin/env bash
# Builds the OpenCV subset the stitching core needs, as static libraries, for
# the mobile targets. The desktop CLI links Homebrew's opencv@4 instead (same
# 4.13 line), so this script is only needed for Android and iOS.
#
#   scripts/build-opencv.sh android-arm64-v8a | android-x86_64 | ios-arm64 | iossim-arm64 | all
#
# Output: third_party/opencv/<target>/{include,lib}. Build trees are deleted
# afterwards to keep disk use small (~40 MB per installed target).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VERSION=4.13.0
SRC="$ROOT/third_party/src/opencv-$VERSION"
OUT_BASE="$ROOT/third_party/opencv"
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/28.2.13676358}"
ANDROID_API=26
IOS_MIN=16.0

if [[ ! -d "$SRC" ]]; then
  mkdir -p "$ROOT/third_party/src"
  curl -sSL -o "$ROOT/third_party/src/opencv-$VERSION.tar.gz" \
    "https://github.com/opencv/opencv/archive/refs/tags/$VERSION.tar.gz"
  tar -C "$ROOT/third_party/src" -xzf "$ROOT/third_party/src/opencv-$VERSION.tar.gz"
fi

COMMON=(
  -G Ninja
  -DCMAKE_BUILD_TYPE=Release
  -DBUILD_SHARED_LIBS=OFF
  -DBUILD_LIST=core,imgproc,imgcodecs,features2d,flann,photo,video
  -DBUILD_TESTS=OFF -DBUILD_PERF_TESTS=OFF -DBUILD_EXAMPLES=OFF -DBUILD_DOCS=OFF
  -DBUILD_opencv_apps=OFF -DBUILD_JAVA=OFF -DBUILD_opencv_java=OFF
  -DBUILD_opencv_python3=OFF -DBUILD_opencv_objc=OFF -DBUILD_ANDROID_PROJECTS=OFF
  -DBUILD_ANDROID_EXAMPLES=OFF -DBUILD_FAT_JAVA_LIB=OFF -DAPPLE_FRAMEWORK=OFF
  -DWITH_JPEG=ON -DBUILD_JPEG=ON
  -DWITH_PNG=OFF -DWITH_TIFF=OFF -DWITH_WEBP=OFF -DWITH_OPENJPEG=OFF -DWITH_JASPER=OFF
  -DWITH_OPENEXR=OFF -DWITH_AVIF=OFF -DWITH_JPEGXL=OFF -DWITH_IMGCODEC_HDR=OFF
  -DWITH_IMGCODEC_SUNRASTER=OFF -DWITH_IMGCODEC_PXM=ON -DWITH_IMGCODEC_PFM=OFF -DWITH_IMGCODEC_GIF=OFF
  -DWITH_OPENCL=OFF -DWITH_IPP=OFF -DWITH_ITT=OFF -DWITH_EIGEN=OFF -DWITH_LAPACK=OFF
  -DWITH_PROTOBUF=OFF -DWITH_ADE=OFF -DWITH_FFMPEG=OFF -DWITH_GSTREAMER=OFF
  -DWITH_V4L=OFF -DWITH_AVFOUNDATION=OFF -DWITH_KLEIDICV=OFF -DWITH_OBSENSOR=OFF
  -DWITH_VA=OFF -DWITH_VA_INTEL=OFF -DWITH_FLATBUFFERS=OFF -DWITH_QUIRC=OFF
  -DOPENCV_GENERATE_PKGCONFIG=OFF -DCV_TRACE=OFF
)

build_one() {
  local target="$1"; shift
  local build="$ROOT/third_party/build/opencv-$target"
  local out="$OUT_BASE/$target"
  if [[ -f "$out/.done" ]]; then echo "== $target already built"; return; fi
  echo "== configuring $target"
  rm -rf "$build" "$out"
  cmake -S "$SRC" -B "$build" "${COMMON[@]}" -DCMAKE_INSTALL_PREFIX="$out" "$@" > "$ROOT/third_party/build/opencv-$target.log" 2>&1 \
    || { tail -50 "$ROOT/third_party/build/opencv-$target.log"; exit 1; }
  echo "== building $target"
  cmake --build "$build" --parallel >> "$ROOT/third_party/build/opencv-$target.log" 2>&1 \
    || { tail -80 "$ROOT/third_party/build/opencv-$target.log"; exit 1; }
  cmake --install "$build" >> "$ROOT/third_party/build/opencv-$target.log" 2>&1
  rm -rf "$build"
  touch "$out/.done"
  echo "== $target done: $(du -sh "$out" | cut -f1)"
}

android() {
  local abi="$1"
  build_one "android-$abi" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM="android-$ANDROID_API" \
    -DANDROID_STL=c++_static -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON
}

ios() {
  local name="$1" sdk="$2"
  build_one "$name" \
    -DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_SYSROOT="$sdk" -DCMAKE_OSX_ARCHITECTURES=arm64 \
    -DCMAKE_OSX_DEPLOYMENT_TARGET="$IOS_MIN" -DIOS=ON -DCMAKE_SYSTEM_PROCESSOR=arm64 \
    -DBUILD_ZLIB=ON
}

mkdir -p "$ROOT/third_party/build"
case "${1:-all}" in
  android-arm64-v8a) android arm64-v8a ;;
  android-x86_64) android x86_64 ;;
  ios-arm64) ios ios-arm64 iphoneos ;;
  iossim-arm64) ios iossim-arm64 iphonesimulator ;;
  all)
    android arm64-v8a
    ios ios-arm64 iphoneos
    ios iossim-arm64 iphonesimulator
    ;;
  *) echo "unknown target $1"; exit 2 ;;
esac
