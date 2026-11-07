#include "cube.h"

#include <cmath>
#include <opencv2/imgproc.hpp>

namespace os {

const char* const kCubeFaceNames[6] = {"px", "nx", "py", "ny", "pz", "nz"};

Vec3 cubeFaceDir(int face, double s, double t) {
  switch (face) {
    case 0: return {1, -s, -t};
    case 1: return {-1, s, -t};
    case 2: return {s, 1, -t};
    case 3: return {-s, -1, -t};
    case 4: return {s, t, 1};
    default: return {s, -t, -1};
  }
}

cv::Mat equirectToCubeFace(const cv::Mat& eq, int face, int N, const EquirectArea& a) {
  const int cols = eq.cols, rows = eq.rows;
  const double FW = a.fullWidth > 0 ? a.fullWidth : cols, FH = a.fullHeight > 0 ? a.fullHeight : rows;
  // A crop that spans the full width wraps at +-180 deg; any other edge is the
  // end of the coverage. Pad by 2 so bilinear taps at the edges stay inside.
  const bool wraps = cols >= FW - 0.5;
  const int pad = 2;
  cv::Mat padded;
  cv::copyMakeBorder(eq, padded, 0, 0, pad, pad, wraps ? cv::BORDER_WRAP : cv::BORDER_REPLICATE);
  cv::copyMakeBorder(padded, padded, pad, pad, 0, 0, cv::BORDER_REPLICATE);
  const float outside = -100.f;  // remap -> BORDER_CONSTANT (black)
  cv::Mat mx(N, N, CV_32F), my(N, N, CV_32F);
  for (int j = 0; j < N; ++j) {
    for (int i = 0; i < N; ++i) {
      double s = 2 * (i + 0.5) / N - 1, t = 2 * (j + 0.5) / N - 1;
      double yaw, pitch;
      yawPitchFromDir(cubeFaceDir(face, s, t), yaw, pitch);
      // Position in the full sphere, then in the image.
      double x = (yaw + kPi) / (2 * kPi) * FW - 0.5 - a.left;
      double y = (kPi / 2 - pitch) / kPi * FH - 0.5 - a.top;
      if (wraps) {
        x = std::fmod(x + 0.5, (double)cols);
        if (x < 0) x += cols;
        x -= 0.5;
      } else if (x < -0.5) {
        x += FW;  // a crop that runs past +180 deg continues at -180 deg
      }
      // Half a pixel past the first/last centre is still the image (the
      // sphere's own edges included); beyond that there is no coverage.
      const bool in = y >= -0.5 - 1e-6 && y <= rows - 0.5 + 1e-6 && x >= -0.5 - 1e-6 && x <= cols - 0.5 + 1e-6;
      mx.at<float>(j, i) = in ? (float)(x + pad) : outside;
      my.at<float>(j, i) = in ? (float)(y + pad) : outside;
    }
  }
  cv::Mat out;
  cv::remap(padded, out, mx, my, cv::INTER_LINEAR, cv::BORDER_CONSTANT, cv::Scalar::all(0));
  return out;
}

}  // namespace os
