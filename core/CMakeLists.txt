# OpenSphere stitching core.
#
# One static library (opensphere_core) for every platform:
#   desktop  cmake -S core -B build/core -G Ninja            (links Homebrew opencv@4)
#   Android  add_subdirectory() from app/src/main/cpp with OPENSPHERE_OPENCV_DIR set
#   iOS      driven by :shared's buildIosCore* tasks; also produces libopensphere_all.a
#            (core + OpenCV + 3rd-party archives merged) for cinterop to link
#
# The desktop build adds the CLI (opensphere) and the tests (ctest).
cmake_minimum_required(VERSION 3.22)
project(opensphere_core LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
if(NOT CMAKE_BUILD_TYPE AND NOT CMAKE_CONFIGURATION_TYPES)
  set(CMAKE_BUILD_TYPE Release)
endif()

get_filename_component(OPENSPHERE_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/.." ABSOLUTE)
set(OPENSPHERE_OPENCV_DIR "" CACHE PATH "OpenCV install prefix, e.g. third_party/opencv/ios-arm64 (empty = system/Homebrew)")

if(ANDROID OR IOS OR CMAKE_SYSTEM_NAME STREQUAL "iOS")
  set(_mobile ON)
else()
  set(_mobile OFF)
endif()
option(OPENSPHERE_BUILD_TOOLS "Build the desktop CLI and tests" ${_mobile})
if(_mobile)
  set(OPENSPHERE_BUILD_TOOLS OFF)
else()
  set(OPENSPHERE_BUILD_TOOLS ON)
endif()

set(_cv_components core imgproc imgcodecs features2d flann photo video)
if(OPENSPHERE_OPENCV_DIR)
  if(ANDROID)
    set(OpenCV_DIR "${OPENSPHERE_OPENCV_DIR}/sdk/native/jni")
  else()
    set(OpenCV_DIR "${OPENSPHERE_OPENCV_DIR}/lib/cmake/opencv4")
  endif()
  find_package(OpenCV REQUIRED COMPONENTS ${_cv_components} PATHS "${OpenCV_DIR}" NO_DEFAULT_PATH
               NO_CMAKE_FIND_ROOT_PATH)
else()
  list(APPEND CMAKE_PREFIX_PATH /opt/homebrew/opt/opencv@4 /usr/local/opt/opencv@4)
  find_package(OpenCV 4 REQUIRED COMPONENTS ${_cv_components})
endif()
message(STATUS "OpenSphere: OpenCV ${OpenCV_VERSION} from ${OpenCV_DIR}")

add_library(opensphere_core STATIC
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
target_include_directories(opensphere_core
  PUBLIC include
  PRIVATE src ${OPENSPHERE_ROOT}/third_party/eigen ${OPENSPHERE_ROOT}/third_party/nlohmann)
target_link_libraries(opensphere_core PUBLIC ${OpenCV_LIBS})
# The version lives in gradle.properties alone (see AGENTS.md); the core says the same.
file(STRINGS "${OPENSPHERE_ROOT}/gradle.properties" _os_version REGEX "^opensphereVersionName=")
string(REGEX REPLACE "^opensphereVersionName=" "" _os_version "${_os_version}")
if(NOT _os_version)
  set(_os_version "0.0.0")
endif()
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${OPENSPHERE_ROOT}/gradle.properties")
target_compile_definitions(opensphere_core PRIVATE EIGEN_MPL2_ONLY OPENSPHERE_VERSION="${_os_version}")
if(NOT MSVC)
  target_compile_options(opensphere_core PRIVATE -Wall -Wextra -Wno-unused-parameter -Wno-deprecated-enum-enum-conversion)
endif()

# iOS: cinterop links one archive, so merge the core with OpenCV's archives.
if(APPLE AND _mobile)
  file(GLOB _ocv_archives "${OPENSPHERE_OPENCV_DIR}/lib/*.a" "${OPENSPHERE_OPENCV_DIR}/lib/opencv4/3rdparty/*.a")
  set(_merged "${CMAKE_BINARY_DIR}/libopensphere_all.a")
  add_custom_command(OUTPUT "${_merged}"
    COMMAND xcrun libtool -static -no_warning_for_no_symbols -o "${_merged}" $<TARGET_FILE:opensphere_core> ${_ocv_archives}
    DEPENDS opensphere_core ${_ocv_archives}
    COMMENT "Merging core and OpenCV into libopensphere_all.a")
  add_custom_target(opensphere_all ALL DEPENDS "${_merged}")
endif()

if(OPENSPHERE_BUILD_TOOLS)
  add_executable(opensphere cli/main.cpp cli/synth.cpp cli/eval.cpp cli/register.cpp)
  target_include_directories(opensphere PRIVATE src ${OPENSPHERE_ROOT}/third_party/eigen ${OPENSPHERE_ROOT}/third_party/nlohmann)
  target_compile_definitions(opensphere PRIVATE EIGEN_MPL2_ONLY)
  target_link_libraries(opensphere PRIVATE opensphere_core)

  enable_testing()
  add_executable(opensphere_tests tests/test_main.cpp tests/test_geometry.cpp tests/test_metadata.cpp
                 tests/test_pipeline.cpp cli/synth.cpp)
  target_include_directories(opensphere_tests PRIVATE src cli ${OPENSPHERE_ROOT}/third_party/eigen ${OPENSPHERE_ROOT}/third_party/nlohmann)
  target_compile_definitions(opensphere_tests PRIVATE EIGEN_MPL2_ONLY
    OPENSPHERE_TESTDATA="${OPENSPHERE_ROOT}/testdata")
  target_link_libraries(opensphere_tests PRIVATE opensphere_core)
  add_test(NAME core COMMAND opensphere_tests)
endif()
