#pragma once
#include <opencv2/core.hpp>
#include <string>

namespace os {
// Face order px, nx, py, ny, pz, nz; directions as in docs/SESSION-FORMAT.md.
extern const char* const kCubeFaceNames[6];
cv::Mat equirectToCubeFace(const cv::Mat& equirect, int face, int size);
}  // namespace os
