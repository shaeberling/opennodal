// The caps: gnomonic re-blending beyond +-60 deg, and filling uncovered holes
// (the nadir under the hand or tripod, a skipped zenith).
#pragma once

#include <opencv2/core.hpp>

namespace os {

// img: CV_8UC3 equirect; covered: CV_8U. Inpaints uncovered pixels above
// latitude topFromDeg and below -bottomFromDeg (pass > 90 to skip a cap) in a
// polar projection. Returns the number of filled pixels.
int fillPoleHoles(cv::Mat& img, cv::Mat& covered, double topFromDeg, double bottomFromDeg);

// Replaces |latitude| > fromDeg of `equirect` with `cap` (CV_8UC3, a gnomonic
// cap canvas of the given kind), cross-fading over fadeDeg.
void compositeCap(cv::Mat& equirect, const cv::Mat& cap, const cv::Mat& capCovered, bool top,
                  double capTan, double fromDeg, double fadeDeg);

}  // namespace os
