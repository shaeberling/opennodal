# The Android native library: the stitching core plus its JNI binding.
cmake_minimum_required(VERSION 3.22)
project(opensphere_jni LANGUAGES C CXX)

if(NOT OPENSPHERE_ROOT_DIR)
  get_filename_component(OPENSPHERE_ROOT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
endif()
set(OPENSPHERE_OPENCV_DIR "${OPENSPHERE_ROOT_DIR}/third_party/opencv/android-${ANDROID_ABI}" CACHE PATH "" FORCE)
if(NOT EXISTS "${OPENSPHERE_OPENCV_DIR}/sdk")
  message(FATAL_ERROR "OpenCV for ${ANDROID_ABI} is missing: run scripts/build-opencv.sh android-${ANDROID_ABI}")
endif()

add_subdirectory("${OPENSPHERE_ROOT_DIR}/core" opensphere_core)

add_library(opensphere_jni SHARED jni.cpp)
target_link_libraries(opensphere_jni PRIVATE opensphere_core log android jnigraphics)
target_link_options(opensphere_jni PRIVATE "-Wl,--gc-sections" "-Wl,-z,max-page-size=16384")
