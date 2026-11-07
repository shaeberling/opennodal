#pragma once
#include <opencv2/core.hpp>
#include <string>

#include "geometry.h"

namespace os {
// Face order px, nx, py, ny, pz, nz; directions as in docs/SESSION-FORMAT.md.
extern const char* const kCubeFaceNames[6];

// Direction of face pixel (s, t), both in [-1, 1].
Vec3 cubeFaceDir(int face, double s, double t);

// Where an equirectangular image sits in its full sphere, in the image's own
// pixels: a partial panorama (GPano CroppedArea*) covers [left, left + cols)
// x [top, top + rows) of a fullWidth x fullHeight sphere. The default is the
// whole sphere.
struct EquirectArea {
  double fullWidth = 0, fullHeight = 0, left = 0, top = 0;
  static EquirectArea whole(const cv::Mat& eq) { return {(double)eq.cols, (double)eq.rows, 0, 0}; }
};

// Directions outside the image's area come out black.
cv::Mat equirectToCubeFace(const cv::Mat& equirect, int face, int size, const EquirectArea& area);
inline cv::Mat equirectToCubeFace(const cv::Mat& equirect, int face, int size) {
  return equirectToCubeFace(equirect, face, size, EquirectArea::whole(equirect));
}
}  // namespace os
