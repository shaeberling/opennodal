// sRGB <-> linear light.
#pragma once

#include <opencv2/core.hpp>

namespace os {

float srgbToLinear(float v);  // v in [0, 1]
float linearToSrgb(float v);  // v in [0, 1], clamped

// 8-bit sRGB -> CV_32FC3 linear in [0, 1].
void srgb8ToLinear(const cv::Mat& src8, cv::Mat& dstLinear);
// CV_32FC3 linear -> 8-bit sRGB (clamped).
void linearToSrgb8(const cv::Mat& srcLinear, cv::Mat& dst8);
// Lookup table: 8-bit sRGB code -> linear.
const float* srgbToLinearLut();

}  // namespace os
