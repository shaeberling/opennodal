// Multi-band (Laplacian pyramid) blending on a canvas, ROI by ROI, with int16
// pyramids. On equirectangular canvases the pyramids wrap horizontally at
// +-180 deg, so the panorama has no edge seam.
#pragma once

#include <functional>
#include <opencv2/core.hpp>
#include <vector>

#include "warp.h"

namespace os {

// Values are blended in an sRGB-like encoding, scaled so 1.0 (white) = 4080;
// linear values up to 4.0 keep their headroom.
constexpr float kBlendScale = 4080.f;
short encodeBlend(float linear);
float decodeBlendToLinear(short v);

class MultiBandBlender {
 public:
  MultiBandBlender(const Canvas& c, int levels);
  int levels() const { return levels_; }

  // img16: CV_16SC3 in the blend encoding over fp.roi (warpFrame with kWarpEncode16);
  // valid: CV_8U footprint; weight: CV_8U seam mask (subset of valid).
  void feed(const cv::Mat& img16, const cv::Mat& valid, const cv::Mat& weight, const Footprint& fp);

  // Collapses the pyramid. out: CV_16SC3 in the blend encoding; coverage: CV_8U.
  void finish(cv::Mat& out, cv::Mat& coverage);

 private:
  Canvas canvas_;
  int levels_;
  bool wrap_;
  std::vector<cv::Mat> lap_;  // CV_16SC3 per level
  cv::Mat covered_;           // CV_8U, union of the seam masks
};

// Pyramid helpers with explicit horizontal border handling.
void pyrDownBorder(const cv::Mat& src, cv::Mat& dst, bool wrapX);
void pyrUpBorder(const cv::Mat& src, cv::Mat& dst, cv::Size dstSize, bool wrapX);
// pyrUp to dstSize in horizontal strips; fn gets each strip of the result and its first row.
void pyrUpStrips(const cv::Mat& src, cv::Size dstSize, bool wrapX,
                 const std::function<void(const cv::Mat& up, int y0)>& fn);

int autoBlendLevels(int canvasWidth);

}  // namespace os
