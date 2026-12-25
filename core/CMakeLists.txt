# OpenNodal stitching core.
#
# One static library (opennodal_core) for every platform:
#   desktop  cmake -S core -B build/core -G Ninja            (links Homebrew opencv@4)
#   Android  add_subdirectory() from app/src/main/cpp with OPENNODAL_OPENCV_DIR set
#   iOS      driven by :shared's buildIosCore* tasks; also produces libopennodal_all.a
#            (core + OpenCV + 3rd-party archives merged) for cinterop to link
#
# The desktop build adds the CLI (opennodal) and the tests (ctest).
cmake_minimum_required(VERSION 3.22)
project(opennodal_core LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
  set(CMAKE_BUILD_TYPE Release)
endif()

get_filename_component(OPENNODAL_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/.." ABSOLUTE)
set(OPENNODAL_OPENCV_DIR "" CACHE PATH "OpenCV install prefix, e.g. third_party/opencv/ios-arm64 (empty = system/Homebrew)")

if(ANDROID OR IOS OR CMAKE_SYSTEM_NAME STREQUAL "iOS")
  set(_mobile ON)
else()
  set(_mobile OFF)
endif()
option(OPENNODAL_BUILD_TOOLS "Build the desktop CLI and tests" ${_mobile})
if(_mobile)
  set(OPENNODAL_BUILD_TOOLS OFF)
else()
  set(OPENNODAL_BUILD_TOOLS ON)
endif()

set(_cv_components core imgproc imgcodecs features2d flann photo video)
if(OPENNODAL_OPENCV_DIR)
  if(ANDROID)
    set(OpenCV_DIR "${OPENNODAL_OPENCV_DIR}/sdk/native/jni")
  else()
    set(OpenCV_DIR "${OPENNODAL_OPENCV_DIR}/lib/cmake/opencv4")
  endif()
  find_package(OpenCV REQUIRED COMPONENTS ${_cv_components} PATHS "${OpenCV_DIR}" NO_DEFAULT_PATH
               NO_CMAKE_FIND_ROOT_PATH)
else()
  list(APPEND CMAKE_PREFIX_PATH /opt/homebrew/opt/opencv@4 /usr/local/opt/opencv@4)
  find_package(OpenCV 4 REQUIRED COMPONENTS ${_cv_components})
endif()
message(STATUS "OpenNodal: OpenCV ${OpenCV_VERSION} from ${OpenCV_DIR}")

add_library(opennodal_core STATIC
  src/api.cpp
  src/blend.cpp
  src/bundle.cpp
  src/color.cpp
  src/cube.cpp
  src/deghost.cpp
  src/feature_extractor.cpp
  src/matching.cpp
  src/parallax.cpp
  src/memory.cpp
  src/metadata.cpp
  src/photometric.cpp
  src/planner.cpp
  src/poles.cpp
  src/report.cpp
  src/rotation_solver.cpp
  src/seams.cpp
  src/session.cpp
  src/sim.cpp
  src/stitcher.cpp
  src/warp.cpp
)
target_include_directories(opennodal_core
  PUBLIC include
  PRIVATE src ${OPENNODAL_ROOT}/third_party/eigen ${OPENNODAL_ROOT}/third_party/nlohmann)
target_link_libraries(opennodal_core PUBLIC ${OpenCV_LIBS})
# The version lives in gradle.properties alone (see AGENTS.md); the core says the same.
file(STRINGS "${OPENNODAL_ROOT}/gradle.properties" _os_version REGEX "^opennodalVersionName=")
string(REGEX REPLACE "^opennodalVersionName=" "" _os_version "${_os_version}")
if(NOT _os_version)
  set(_os_version "0.0.0")
endif()
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${OPENNODAL_ROOT}/gradle.properties")
target_compile_definitions(opennodal_core PRIVATE EIGEN_MPL2_ONLY OPENNODAL_VERSION="${_os_version}")
if(NOT MSVC)
  target_compile_options(opennodal_core PRIVATE -Wall -Wextra -Wno-unused-parameter -Wno-deprecated-enum-enum-conversion)
endif()

# iOS: cinterop links one archive, so merge the core with the parts of OpenCV it uses. One object
# that exports only the C API: the app also links Skia, which brings its own libjpeg-turbo and zlib
# under the same names, and of two the linker keeps one. With Skia's, OpenCV can read no photo.
if(APPLE AND _mobile)
  file(GLOB _ocv_archives "${OPENNODAL_OPENCV_DIR}/lib/*.a" "${OPENNODAL_OPENCV_DIR}/lib/opencv4/3rdparty/*.a")
  set(_merged "${CMAKE_BINARY_DIR}/libopennodal_all.a")
  set(_object "${CMAKE_BINARY_DIR}/opennodal_all.o")
  if(CMAKE_OSX_SYSROOT MATCHES "[Ss]imulator")
    set(_target "${CMAKE_OSX_ARCHITECTURES}-apple-ios${CMAKE_OSX_DEPLOYMENT_TARGET}-simulator")
  else()
    set(_target "${CMAKE_OSX_ARCHITECTURES}-apple-ios${CMAKE_OSX_DEPLOYMENT_TARGET}")
  endif()
  add_custom_command(OUTPUT "${_merged}"
    COMMAND ${CMAKE_CXX_COMPILER} -target ${_target} -isysroot "${CMAKE_OSX_SYSROOT}" -r -nostdlib -o "${_object}"
            "-Wl,-force_load,$<TARGET_FILE:opennodal_core>" ${_ocv_archives} "-Wl,-exported_symbol,_os_*"
    COMMAND ${CMAKE_COMMAND} -E rm -f "${_merged}"
    COMMAND xcrun libtool -static -o "${_merged}" "${_object}"
    DEPENDS opennodal_core ${_ocv_archives}
    COMMENT "Merging core and OpenCV into libopennodal_all.a"
    VERBATIM)
  add_custom_target(opennodal_all ALL DEPENDS "${_merged}")
endif()

if(OPENNODAL_BUILD_TOOLS)
  add_executable(opennodal cli/main.cpp cli/synth.cpp cli/eval.cpp cli/register.cpp cli/fov.cpp)
  target_include_directories(opennodal PRIVATE src ${OPENNODAL_ROOT}/third_party/eigen ${OPENNODAL_ROOT}/third_party/nlohmann)
  target_compile_definitions(opennodal PRIVATE EIGEN_MPL2_ONLY)
  target_link_libraries(opennodal PRIVATE opennodal_core)

  enable_testing()
  add_executable(opennodal_tests tests/test_main.cpp tests/test_geometry.cpp tests/test_metadata.cpp
                 tests/test_pipeline.cpp cli/synth.cpp)
  target_include_directories(opennodal_tests PRIVATE src cli ${OPENNODAL_ROOT}/third_party/eigen ${OPENNODAL_ROOT}/third_party/nlohmann)
  target_compile_definitions(opennodal_tests PRIVATE EIGEN_MPL2_ONLY
    OPENNODAL_TESTDATA="${OPENNODAL_ROOT}/testdata")
  target_link_libraries(opennodal_tests PRIVATE opennodal_core)
  add_test(NAME core COMMAND opennodal_tests)
endif()
