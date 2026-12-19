# The Android native library: the stitching core plus its JNI binding.
cmake_minimum_required(VERSION 3.22)
project(opennodal_jni LANGUAGES C CXX)

if(NOT OPENNODAL_ROOT_DIR)
  get_filename_component(OPENNODAL_ROOT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
endif()
set(OPENNODAL_OPENCV_DIR "${OPENNODAL_ROOT_DIR}/third_party/opencv/android-${ANDROID_ABI}" CACHE PATH "" FORCE)
if(NOT EXISTS "${OPENNODAL_OPENCV_DIR}/sdk")
  message(FATAL_ERROR "OpenCV for ${ANDROID_ABI} is missing: run scripts/build-opencv.sh android-${ANDROID_ABI}")
endif()

add_subdirectory("${OPENNODAL_ROOT_DIR}/core" opennodal_core)

add_library(opennodal_jni SHARED jni.cpp)
target_link_libraries(opennodal_jni PRIVATE opennodal_core log android jnigraphics)
target_link_options(opennodal_jni PRIVATE "-Wl,--gc-sections" "-Wl,-z,max-page-size=16384")
