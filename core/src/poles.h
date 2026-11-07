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
// cap canvas of the given kind), cross-fading over fadeDeg. Where `covered`
// (the equirect's own coverage, CV_8U) is 0 the cap is taken as it is, and the
// pixel counts as covered from then on.
void compositeCap(cv::Mat& equirect, cv::Mat& covered, const cv::Mat& cap, const cv::Mat& capCovered, bool top,
                  double capTan, double fromDeg, double fadeDeg);

// Inpaints holes in the coverage that are enclosed and small (corners where
// neighbouring frames do not quite meet): components of uncovered pixels with
// at most maxArea pixels that touch neither the top nor the bottom row. Returns
// the number of filled pixels; covered is updated.
int fillSmallHoles(cv::Mat& img, cv::Mat& covered, int maxArea);

}  // namespace os
