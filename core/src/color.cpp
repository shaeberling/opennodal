#include "color.h"

#include <algorithm>
#include <cmath>
#include <opencv2/core/utility.hpp>

namespace os {

float srgbToLinear(float v) {
  return v <= 0.04045f ? v / 12.92f : std::pow((v + 0.055f) / 1.055f, 2.4f);
}

float linearToSrgb(float v) {
  v = std::clamp(v, 0.0f, 1.0f);
  return v <= 0.0031308f ? v * 12.92f : 1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f;
}

const float* srgbToLinearLut() {
  static float lut[256];
  static bool init = [] {
    for (int i = 0; i < 256; ++i) lut[i] = srgbToLinear(i / 255.0f);
    return true;
  }();
  (void)init;
  return lut;
}

void srgb8ToLinear(const cv::Mat& src8, cv::Mat& dst) {
  CV_Assert(src8.type() == CV_8UC3);
  const float* lut = srgbToLinearLut();
  dst.create(src8.size(), CV_32FC3);
  cv::parallel_for_(cv::Range(0, src8.rows), [&](const cv::Range& r) {
    for (int y = r.start; y < r.end; ++y) {
      const uint8_t* s = src8.ptr<uint8_t>(y);
      float* d = dst.ptr<float>(y);
      for (int x = 0; x < src8.cols * 3; ++x) d[x] = lut[s[x]];
    }
  });
}

namespace {
// Linear [0,1] quantised to 4096 steps -> sRGB code. Fine enough for 8-bit output.
struct InvLut {
  uint8_t t[4097];
  InvLut() {
    for (int i = 0; i <= 4096; ++i) t[i] = (uint8_t)std::lround(linearToSrgb(i / 4096.0f) * 255.0f);
  }
};
const InvLut& invLut() {
  static InvLut l;
  return l;
}
}  // namespace

void linearToSrgb8(const cv::Mat& src, cv::Mat& dst8) {
  CV_Assert(src.type() == CV_32FC3);
  const InvLut& L = invLut();
  dst8.create(src.size(), CV_8UC3);
  cv::parallel_for_(cv::Range(0, src.rows), [&](const cv::Range& r) {
    for (int y = r.start; y < r.end; ++y) {
      const float* s = src.ptr<float>(y);
      uint8_t* d = dst8.ptr<uint8_t>(y);
      for (int x = 0; x < src.cols * 3; ++x) {
        float v = s[x];
        // Fine steps near black matter most; interpolate there.
        if (v <= 0.f) { d[x] = 0; continue; }
        if (v >= 1.f) { d[x] = 255; continue; }
        if (v < 0.01f) { d[x] = (uint8_t)std::lround(linearToSrgb(v) * 255.0f); continue; }
        d[x] = L.t[(int)(v * 4096.0f + 0.5f)];
      }
    }
  });
}

}  // namespace os
