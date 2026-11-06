// Data shared between the stages of the stitcher.
#pragma once

#include <opencv2/core.hpp>
#include <utility>
#include <vector>

#include "geometry.h"

namespace os {

struct RegFrame {
  int index = 0;
  cv::Size fullSize;
  std::vector<Vec2> pts;   // keypoints, full-resolution pixel coordinates
  cv::Mat desc;            // CV_32F, one row per keypoint
  std::vector<Vec3> rays;  // unit camera rays of pts under the current intrinsics
  Mat3 R_imu = Mat3::Identity();  // world_from_camera from the IMU
  Vec3 downCam = Vec3(0, 1, 0);   // gravity in camera coordinates, from the IMU
  Mat3 R = Mat3::Identity();      // estimated world_from_camera
  double focalScale = 1.0;        // per-frame focal multiplier (focus breathing)
  bool matched = false;           // has at least one verified pair
};

struct PairMatch {
  int i = 0, j = 0;
  std::vector<std::pair<int, int>> inliers;  // keypoint indices (i, j)
  Mat3 R_ji = Mat3::Identity();              // camera j from camera i
  int candidates = 0;
  bool guided = true;
};

}  // namespace os
