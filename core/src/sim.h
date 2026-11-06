// A virtual camera inside an equirectangular scene: synthetic test captures and
// the simulated-camera mode of the app (emulator, simulator, demos).
#pragma once

#include <opencv2/core.hpp>
#include <string>
#include <vector>

#include "geometry.h"

namespace os {

struct SimRenderParams {
  Intrinsics K;                 // at the output size
  cv::Size size;
  double exposure = 1.0;        // linear gain
  double vignette_a = 0.0;      // V(r) = 1 + a r^2 + b r^4, r = 1 at the image corner
  double vignette_b = 0.0;
  Vec3 translation = Vec3::Zero();  // camera centre offset in world units (metres)
  double scene_distance = 0.0;  // 0 = scene at infinity (no parallax); else a sphere of this radius
  double noise_sigma = 0.0;     // 8-bit units
  bool cubic = true;
  uint64_t seed = 1;
};

class SimScene {
 public:
  // Loads 8-bit JPEG/PNG (sRGB) or Radiance .hdr (linear). Returns false on failure.
  bool load(const std::string& path);
  bool loadFromMat(const cv::Mat& img);  // CV_8UC3 sRGB or CV_32FC3 linear
  bool isLinear() const { return linear_; }
  cv::Size size() const { return {W_, H_}; }

  // Renders world_from_camera R_wc with the given params; returns CV_8UC3 BGR (sRGB).
  cv::Mat render(const Mat3& R_wc, const SimRenderParams& p) const;

 private:
  std::vector<cv::Mat> levels_;  // padded pyramid; level 0 = full size
  int W_ = 0, H_ = 0;
  bool linear_ = false;
  static constexpr int kPad = 4;
};

}  // namespace os
