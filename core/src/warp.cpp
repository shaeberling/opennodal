#include "warp.h"

#include <algorithm>
#include <cmath>
#include <opencv2/imgproc.hpp>

#include "blend.h"
#include "color.h"

namespace os {

namespace {

// Bilinear sample of a CV_32FC2 field, clamped to its edges.
cv::Vec2f sampleShift(const cv::Mat& f, double x, double y) {
  x = std::clamp(x, 0.0, f.cols - 1.0);
  y = std::clamp(y, 0.0, f.rows - 1.0);
  const int x0 = (int)x, y0 = (int)y;
  const int x1 = std::min(x0 + 1, f.cols - 1), y1 = std::min(y0 + 1, f.rows - 1);
  float ax = (float)(x - x0), ay = (float)(y - y0);
  const cv::Vec2f a = f.at<cv::Vec2f>(y0, x0), b = f.at<cv::Vec2f>(y0, x1);
  const cv::Vec2f cc = f.at<cv::Vec2f>(y1, x0), d = f.at<cv::Vec2f>(y1, x1);
  return (a * (1 - ax) + b * ax) * (1 - ay) + (cc * (1 - ax) + d * ax) * ay;
}

}  // namespace

Footprint frameFootprint(const Canvas& c, const Mat3& R, const Intrinsics& K, cv::Size size, int pad) {
  Footprint fp;
  const int n = 24;
  double xmin = 1e18, xmax = -1e18, ymin = 1e18, ymax = -1e18;
  bool anyOff = false;
  if (c.kind == Canvas::kEquirect) {
    // Does the frame contain a pole?
    bool north = false, south = false;
    double u, v;
    if (K.project(R.transpose() * Vec3(0, 0, 1), u, v) && u >= 0 && v >= 0 && u < size.width && v < size.height)
      north = true;
    if (K.project(R.transpose() * Vec3(0, 0, -1), u, v) && u >= 0 && v >= 0 && u < size.width && v < size.height)
      south = true;
    double yawC, pitchC;
    yawPitchFromDir(R.col(2), yawC, pitchC);
    for (int gy = 0; gy <= n; ++gy) {
      for (int gx = 0; gx <= n; ++gx) {
        Vec3 d = R * K.unproject((double)gx / n * (size.width - 1), (double)gy / n * (size.height - 1));
        double yaw, pitch;
        yawPitchFromDir(d, yaw, pitch);
        double rel = std::remainder(yaw - yawC, 2 * kPi);
        double x = (yawC + rel + kPi) / (2 * kPi) * c.width - 0.5;
        double y = (kPi / 2 - pitch) / kPi * c.height - 0.5;
        xmin = std::min(xmin, x);
        xmax = std::max(xmax, x);
        ymin = std::min(ymin, y);
        ymax = std::max(ymax, y);
      }
    }
    if (north) ymin = 0;
    if (south) ymax = c.height - 1;
    if (north || south || xmax - xmin >= c.width * 0.98) {
      fp.fullWidth = true;
      xmin = 0;
      xmax = c.width - 1;
    }
    int x0 = (int)std::floor(xmin) - pad, x1 = (int)std::ceil(xmax) + pad + 1;
    if (fp.fullWidth) {
      x0 = 0;
      x1 = c.width;
    }
    int y0 = std::max(0, (int)std::floor(ymin) - pad), y1 = std::min(c.height, (int)std::ceil(ymax) + pad + 1);
    fp.roi = cv::Rect(x0, y0, x1 - x0, std::max(0, y1 - y0));
    return fp;
  }
  for (int gy = 0; gy <= n; ++gy) {
    for (int gx = 0; gx <= n; ++gx) {
      Vec3 d = R * K.unproject((double)gx / n * (size.width - 1), (double)gy / n * (size.height - 1));
      double x, y;
      if (!c.pix(d, x, y)) {
        anyOff = true;
        continue;
      }
      xmin = std::min(xmin, x);
      xmax = std::max(xmax, x);
      ymin = std::min(ymin, y);
      ymax = std::max(ymax, y);
    }
  }
  if (xmin > xmax) return fp;
  if (anyOff) {
    // Part of the frame is beyond the cap's horizon: it may reach any edge.
    xmin = std::min(xmin, 0.0);
    ymin = std::min(ymin, 0.0);
    xmax = std::max(xmax, (double)c.width);
    ymax = std::max(ymax, (double)c.height);
  }
  cv::Rect r((int)std::floor(xmin) - pad, (int)std::floor(ymin) - pad, 0, 0);
  r.width = (int)std::ceil(xmax) + pad + 1 - r.x;
  r.height = (int)std::ceil(ymax) + pad + 1 - r.y;
  fp.roi = r & cv::Rect(0, 0, c.width, c.height);
  return fp;
}

Warped warpFrame(const cv::Mat& src8, const Canvas& c, const WarpParams& p, const Footprint& fp,
                 int extras) {
  const bool withEdgeDist = extras & kWarpEdgeDist, withR2 = extras & kWarpR2, enc16 = extras & kWarpEncode16;
  Warped w;
  w.fp = fp;
  if (fp.empty()) return w;
  const cv::Rect roi = fp.roi;
  w.img.create(roi.size(), enc16 ? CV_16SC3 : CV_32FC3);
  w.mask.create(roi.size(), CV_8U);
  if (withEdgeDist) w.edgeDist.create(roi.size(), CV_32F);
  if (withR2) w.r2.create(roi.size(), CV_32F);
  const Mat3 Rt = p.R.transpose();
  const cv::Size ss = src8.size();
  const float* lut = srgbToLinearLut();
  const int T = 256;
  const int tilesX = (roi.width + T - 1) / T, tilesY = (roi.height + T - 1) / T;
  const bool vig = p.vig[0] != 0 || p.vig[1] != 0 || p.vig[2] != 0;
  const double margin = 0.5;
  cv::parallel_for_(cv::Range(0, tilesX * tilesY), [&](const cv::Range& range) {
    cv::Mat mx, my, out;
    for (int t = range.start; t < range.end; ++t) {
      int tx = t % tilesX, ty = t / tilesX;
      cv::Rect tr(tx * T, ty * T, std::min(T, roi.width - tx * T), std::min(T, roi.height - ty * T));
      mx.create(tr.size(), CV_32F);
      my.create(tr.size(), CV_32F);
      for (int y = 0; y < tr.height; ++y) {
        float* px = mx.ptr<float>(y);
        float* py = my.ptr<float>(y);
        uint8_t* m = w.mask.ptr<uint8_t>(tr.y + y) + tr.x;
        float* ed = withEdgeDist ? w.edgeDist.ptr<float>(tr.y + y) + tr.x : nullptr;
        // Exact projection every kStep pixels, linear in between: the mapping is
        // smooth at this scale (sub-0.01 px error) and this loop dominated the warp.
        const int kStep = 4;
        const int cy = roi.y + tr.y + y;
        auto exact = [&](int x, double& u, double& v) {
          double X = roi.x + tr.x + x, Y = cy;
          if (p.shift) {
            const double s = p.shiftScale;
            cv::Vec2f d = sampleShift(*p.shift, (X + 0.5) * s - 0.5 - p.shiftRoi.x, (Y + 0.5) * s - 0.5 - p.shiftRoi.y);
            X += d[0] / s;
            Y = std::clamp(Y + d[1] / s, -0.5, c.height - 0.5);
          }
          Vec3 d = c.dir(X, Y);
          return p.K.project(Rt * d, u, v);
        };
        double u0 = 0, v0 = 0, u1 = 0, v1 = 0;
        bool ok0 = exact(0, u0, v0), ok1 = false;
        for (int x0 = 0; x0 < tr.width; x0 += kStep) {
          int x1 = std::min(x0 + kStep, tr.width - 1);
          if (x1 > x0) ok1 = exact(x1, u1, v1);
          bool interp = ok0 && ok1 && x1 > x0 && std::abs(u1 - u0) < 4 * kStep * 8 && std::abs(v1 - v0) < 4 * kStep * 8;
          int xe = (x1 == tr.width - 1) ? x1 + 1 : x1;
          for (int x = x0; x < xe; ++x) {
            double u, v;
            bool ok;
            if (x == x0) {
              ok = ok0;
              u = u0;
              v = v0;
            } else if (interp) {
              double a = (double)(x - x0) / (x1 - x0);
              u = u0 + a * (u1 - u0);
              v = v0 + a * (v1 - v0);
              ok = true;
            } else {
              ok = exact(x, u, v);
            }
            ok = ok && u >= -margin && v >= -margin && u <= ss.width - 1 + margin && v <= ss.height - 1 + margin;
            if (!ok) {
              // Inside the image, so remap stays on its fast path; masked out below.
              px[x] = 1;
              py[x] = 1;
              m[x] = 0;
              if (ed) ed[x] = 0;
              continue;
            }
            px[x] = (float)u;
            py[x] = (float)v;
            double e = std::min(std::min(u + 0.5, ss.width - 0.5 - u), std::min(v + 0.5, ss.height - 0.5 - v));
            m[x] = e > p.edgeFeather ? 255 : 0;
            if (ed) ed[x] = (float)e;
          }
          u0 = u1;
          v0 = v1;
          ok0 = ok1;
        }
      }
      cv::remap(src8, out, mx, my, p.cubic ? cv::INTER_CUBIC : cv::INTER_LINEAR, cv::BORDER_REPLICATE);
      for (int y = 0; y < tr.height; ++y) {
        const uint8_t* s = out.ptr<uint8_t>(y);
        const float* px = mx.ptr<float>(y);
        const float* py = my.ptr<float>(y);
        float* d = enc16 ? nullptr : w.img.ptr<float>(tr.y + y) + 3 * tr.x;
        short* d16 = enc16 ? w.img.ptr<short>(tr.y + y) + 3 * tr.x : nullptr;
        float* rr = withR2 ? w.r2.ptr<float>(tr.y + y) + tr.x : nullptr;
        const uint8_t* mm = w.mask.ptr<uint8_t>(tr.y + y) + tr.x;
        for (int x = 0; x < tr.width; ++x) {
          if (!mm[x] && (px[x] == 1 && py[x] == 1)) {
            if (d) d[3 * x] = d[3 * x + 1] = d[3 * x + 2] = 0;
            else d16[3 * x] = d16[3 * x + 1] = d16[3 * x + 2] = 0;
            if (rr) rr[x] = 0;
            continue;
          }
          double inv = 1.0;
          double r2 = (vig || rr) ? radius2(px[x], py[x], ss) : 0.0;
          if (rr) rr[x] = (float)r2;
          if (vig) inv = 1.0 / std::max(0.2, vignette(p.vig, r2));
          float v0 = (float)(lut[s[3 * x]] * p.gain[0] * inv);
          float v1 = (float)(lut[s[3 * x + 1]] * p.gain[1] * inv);
          float v2 = (float)(lut[s[3 * x + 2]] * p.gain[2] * inv);
          if (d) {
            d[3 * x] = v0;
            d[3 * x + 1] = v1;
            d[3 * x + 2] = v2;
          } else {
            d16[3 * x] = encodeBlend(v0);
            d16[3 * x + 1] = encodeBlend(v1);
            d16[3 * x + 2] = encodeBlend(v2);
          }
        }
      }
    }
  });
  return w;
}

}  // namespace os
