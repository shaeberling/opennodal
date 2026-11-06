#include "cube.h"

#include <opencv2/imgproc.hpp>

#include "geometry.h"

namespace os {

const char* const kCubeFaceNames[6] = {"px", "nx", "py", "ny", "pz", "nz"};

static Vec3 faceDir(int face, double s, double t) {
  switch (face) {
    case 0: return {1, -s, -t};
    case 1: return {-1, s, -t};
    case 2: return {s, 1, -t};
    case 3: return {-s, -1, -t};
    case 4: return {s, t, 1};
    default: return {s, -t, -1};
  }
}

cv::Mat equirectToCubeFace(const cv::Mat& eq, int face, int N) {
  const int W = eq.cols, H = eq.rows;
  cv::Mat padded;
  cv::copyMakeBorder(eq, padded, 0, 0, 2, 2, cv::BORDER_WRAP);
  cv::copyMakeBorder(padded, padded, 2, 2, 0, 0, cv::BORDER_REPLICATE);
  cv::Mat mx(N, N, CV_32F), my(N, N, CV_32F);
  for (int j = 0; j < N; ++j) {
    for (int i = 0; i < N; ++i) {
      double s = 2 * (i + 0.5) / N - 1, t = 2 * (j + 0.5) / N - 1;
      double yaw, pitch;
      yawPitchFromDir(faceDir(face, s, t), yaw, pitch);
      mx.at<float>(j, i) = (float)((yaw + kPi) / (2 * kPi) * W - 0.5 + 2);
      my.at<float>(j, i) = (float)((kPi / 2 - pitch) / kPi * H - 0.5 + 2);
    }
  }
  cv::Mat out;
  cv::remap(padded, out, mx, my, cv::INTER_LINEAR, cv::BORDER_REPLICATE);
  return out;
}

}  // namespace os
