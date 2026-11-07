// Canvases (equirectangular, or a gnomonic polar cap) and warping frames onto them.
#pragma once

#include <opencv2/core.hpp>

#include "geometry.h"

namespace os {

struct Canvas {
  enum Kind { kEquirect, kCapTop, kCapBottom };
  Kind kind = kEquirect;
  int width = 0, height = 0;
  double capTan = 1.0;  // caps: half-width of the canvas in tangent-plane units

  static Canvas equirect(int w) { return Canvas{kEquirect, w, w / 2, 1.0}; }
  static Canvas cap(bool top, int size, double maxZenithRad) {
    return Canvas{top ? kCapTop : kCapBottom, size, size, std::tan(maxZenithRad)};
  }
  bool wrapX() const { return kind == kEquirect; }

  Vec3 dir(double x, double y) const {
    if (kind == kEquirect) {
      double yaw = (x + 0.5) / width * 2 * kPi - kPi;
      double pitch = kPi / 2 - (y + 0.5) / height * kPi;
      return dirFromYawPitch(yaw, pitch);
    }
    double s = ((x + 0.5) / width * 2 - 1) * capTan, t = ((y + 0.5) / height * 2 - 1) * capTan;
    return kind == kCapTop ? Vec3(s, t, 1).normalized() : Vec3(s, -t, -1).normalized();
  }
  // Canvas pixel of a direction; false if not representable (caps: wrong hemisphere).
  bool pix(const Vec3& d, double& x, double& y) const {
    if (kind == kEquirect) {
      double yaw, pitch;
      yawPitchFromDir(d, yaw, pitch);
      x = (yaw + kPi) / (2 * kPi) * width - 0.5;
      y = (kPi / 2 - pitch) / kPi * height - 0.5;
      return true;
    }
    double z = kind == kCapTop ? d.z() : -d.z();
    if (z <= 1e-6) return false;
    double s = d.x() / z, t = kind == kCapTop ? d.y() / z : -d.y() / z;
    x = (s / capTan + 1) / 2 * width - 0.5;
    y = (t / capTan + 1) / 2 * height - 0.5;
    return true;
  }
};

// Where frame (R = world_from_camera, K at the frame's resolution, size) lands
// on the canvas. For equirect canvases x may be negative or extend past the
// width (unwrapped); fullWidth means the frame contains a pole and wraps onto itself.
struct Footprint {
  cv::Rect roi;
  bool fullWidth = false;
  bool empty() const { return roi.width <= 0 || roi.height <= 0; }
};
Footprint frameFootprint(const Canvas& c, const Mat3& R, const Intrinsics& K, cv::Size size, int pad = 2);

struct WarpParams {
  Mat3 R;                 // world_from_camera
  Intrinsics K;           // at src resolution
  double gain[3] = {1, 1, 1};  // per-channel linear gain (BGR)
  double vig[3] = {0, 0, 0};   // V(r) = 1 + a r^2 + b r^4 + c r^6, r = 1 at the corner; divided out
  bool cubic = true;
  int edgeFeather = 0;    // pixels: mask erosion at the frame border
  // Parallax correction (deghost.h): the frame is sampled at canvas pixel p + shift(p).
  // shift is CV_32FC2 in pixels of the canvas it was computed on, over shiftRoi there
  // (unwrapped x, as a Footprint); shiftScale is that canvas's pixels per pixel of this one.
  const cv::Mat* shift = nullptr;
  cv::Rect shiftRoi;
  double shiftScale = 1;
};

struct Warped {
  Footprint fp;
  cv::Mat img;   // CV_32FC3, linear light, gain/vignetting corrected (CV_16SC3 blend encoding with kWarpEncode16)
  cv::Mat mask;  // CV_8U, 255 where the frame covers the canvas pixel
  cv::Mat edgeDist;  // CV_32F, distance (pixels, frame resolution) to the frame border; optional
  cv::Mat r2;        // CV_32F, normalised squared radius of the source pixel; optional
};

enum WarpExtras { kWarpEdgeDist = 1, kWarpR2 = 2, kWarpEncode16 = 4 };

// Warps an 8-bit sRGB frame onto its footprint. extras: WarpExtras bits.
Warped warpFrame(const cv::Mat& src8, const Canvas& c, const WarpParams& p, const Footprint& fp,
                 int extras = 0);

// Normalised squared radius map helper: r^2 of source pixel (u, v) with r = 1 at the corner.
inline double radius2(double u, double v, cv::Size s) {
  double dx = u + 0.5 - s.width / 2.0, dy = v + 0.5 - s.height / 2.0;
  return (dx * dx + dy * dy) / ((s.width * (double)s.width + s.height * (double)s.height) / 4.0);
}
inline double vignette(const double vig[3], double r2) {
  return 1 + vig[0] * r2 + vig[1] * r2 * r2 + vig[2] * r2 * r2 * r2;
}

}  // namespace os
