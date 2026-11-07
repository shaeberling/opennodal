#include "poles.h"

#include <algorithm>
#include <cmath>
#include <opencv2/imgproc.hpp>
#include <opencv2/photo.hpp>

#include "warp.h"

namespace os {

static void capMaps(const Canvas& cap, int W, int H, cv::Mat& mx, cv::Mat& my) {
  mx.create(cap.height, cap.width, CV_32F);
  my.create(cap.height, cap.width, CV_32F);
  Canvas eq = Canvas::equirect(W);
  for (int y = 0; y < cap.height; ++y)
    for (int x = 0; x < cap.width; ++x) {
      double ex, ey;
      eq.pix(cap.dir(x, y), ex, ey);
      mx.at<float>(y, x) = (float)ex;
      my.at<float>(y, x) = (float)std::clamp(ey, 0.0, H - 1.0);
    }
}

int fillPoleHoles(cv::Mat& img, cv::Mat& covered, double topFromDeg, double bottomFromDeg) {
  const int W = img.cols, H = img.rows;
  int filled = 0;
  for (int top = 0; top < 2; ++top) {
    const double minAbsLatDeg = top ? topFromDeg : bottomFromDeg;
    if (minAbsLatDeg > 90) continue;
    // Rows of this cap that have holes.
    int r0 = top ? 0 : (int)std::floor(H * (0.5 + minAbsLatDeg / 180.0));
    int r1 = top ? (int)std::ceil(H * (0.5 - minAbsLatDeg / 180.0)) : H;
    cv::Mat band = covered.rowRange(std::max(0, r0), std::min(H, r1));
    if (cv::countNonZero(band) == (int)band.total()) continue;
    // Gnomonic cap out to the hole's edge plus a margin.
    const double maxZen = deg2rad(90.0 - minAbsLatDeg + 8.0);
    const int S = std::clamp((int)(2 * std::tan(maxZen) * W / (2 * kPi) / 2), 64, 2048);  // half resolution
    Canvas cap = Canvas::cap(top, S, maxZen);
    cv::Mat mx, my, capImg, capCov;
    capMaps(cap, W, H, mx, my);
    cv::remap(img, capImg, mx, my, cv::INTER_LINEAR, cv::BORDER_WRAP);
    cv::remap(covered, capCov, mx, my, cv::INTER_NEAREST, cv::BORDER_WRAP);
    cv::Mat hole = capCov == 0;
    // Anything outside the latitude limit is not ours to fill.
    for (int y = 0; y < S; ++y)
      for (int x = 0; x < S; ++x) {
        Vec3 d = cap.dir(x, y);
        if (std::abs(rad2deg(std::asin(d.z()))) < minAbsLatDeg) hole.at<uint8_t>(y, x) = 0;
      }
    if (cv::countNonZero(hole) == 0) continue;
    // Big holes: inpaint at reduced size, then upsample (Telea is O(hole area)).
    cv::Mat filledCap;
    int down = 1;
    while (S / down > 512) down *= 2;
    if (down > 1) {
      cv::Mat si, sh;
      cv::resize(capImg, si, cv::Size(S / down, S / down), 0, 0, cv::INTER_AREA);
      cv::resize(hole, sh, si.size(), 0, 0, cv::INTER_NEAREST);
      cv::dilate(sh, sh, cv::Mat(), {-1, -1}, 1);
      cv::Mat sf;
      cv::inpaint(si, sh, sf, 5, cv::INPAINT_TELEA);
      cv::Mat up;
      cv::resize(sf, up, capImg.size(), 0, 0, cv::INTER_CUBIC);
      filledCap = capImg.clone();
      up.copyTo(filledCap, hole);
      cv::GaussianBlur(filledCap, filledCap, {0, 0}, 1.0);
      capImg.copyTo(filledCap, ~hole);
    } else {
      cv::inpaint(capImg, hole, filledCap, 5, cv::INPAINT_TELEA);
    }
    // Back into the equirect, only where it was uncovered.
    for (int y = std::max(0, r0); y < std::min(H, r1); ++y) {
      uint8_t* c = covered.ptr<uint8_t>(y);
      cv::Vec3b* p = img.ptr<cv::Vec3b>(y);
      for (int x = 0; x < W; ++x) {
        if (c[x]) continue;
        Vec3 d = Canvas::equirect(W).dir(x, y);
        double cx, cy;
        if (!cap.pix(d, cx, cy) || cx < 0 || cy < 0 || cx > S - 1 || cy > S - 1) continue;
        cv::Mat px;
        cv::getRectSubPix(filledCap, {1, 1}, cv::Point2f((float)cx, (float)cy), px);
        p[x] = px.at<cv::Vec3b>(0, 0);
        c[x] = 255;
        ++filled;
      }
    }
  }
  return filled;
}

void compositeCap(cv::Mat& eq, cv::Mat& covered, const cv::Mat& capImg, const cv::Mat& capCov, bool top,
                  double capTan, double fromDeg, double fadeDeg) {
  const int W = eq.cols, H = eq.rows;
  Canvas cap{top ? Canvas::kCapTop : Canvas::kCapBottom, capImg.cols, capImg.rows, capTan};
  Canvas e = Canvas::equirect(W);
  const double lo = fromDeg - fadeDeg / 2, hi = fromDeg + fadeDeg / 2;
  // Where the equirect has nothing of its own the cap is used only well inside
  // its coverage: blending leaves thin rings of coverage along frame borders.
  cv::Mat solid;
  cv::erode(capCov, solid, cv::Mat(), cv::Point(-1, -1), 3);
  int y0 = top ? 0 : (int)std::floor(H * (0.5 + lo / 180.0));
  int y1 = top ? (int)std::ceil(H * (0.5 - lo / 180.0)) : H;
  cv::parallel_for_(cv::Range(std::max(0, y0), std::min(H, y1)), [&](const cv::Range& r) {
    for (int y = r.start; y < r.end; ++y) {
      cv::Vec3b* p = eq.ptr<cv::Vec3b>(y);
      uint8_t* cov = covered.ptr<uint8_t>(y);
      for (int x = 0; x < W; ++x) {
        Vec3 d = e.dir(x, y);
        double lat = std::abs(rad2deg(std::asin(d.z())));
        if (lat < lo) continue;
        double a = std::clamp((lat - lo) / std::max(1e-6, hi - lo), 0.0, 1.0);
        double cx, cy;
        if (!cap.pix(d, cx, cy) || cx < 0 || cy < 0 || cx > cap.width - 1 || cy > cap.height - 1) continue;
        int ix = (int)cx, iy = (int)cy;
        if (!capCov.at<uint8_t>(iy, ix)) continue;
        // Nothing of the equirect's own to fade from: the cap alone.
        if (!cov[x]) {
          if (!solid.at<uint8_t>(iy, ix)) continue;
          a = 1;
          cov[x] = 255;
        }
        double fx = cx - ix, fy = cy - iy;
        int ix1 = std::min(ix + 1, cap.width - 1), iy1 = std::min(iy + 1, cap.height - 1);
        for (int ch = 0; ch < 3; ++ch) {
          double v = (1 - fy) * ((1 - fx) * capImg.at<cv::Vec3b>(iy, ix)[ch] + fx * capImg.at<cv::Vec3b>(iy, ix1)[ch]) +
                     fy * ((1 - fx) * capImg.at<cv::Vec3b>(iy1, ix)[ch] + fx * capImg.at<cv::Vec3b>(iy1, ix1)[ch]);
          p[x][ch] = (uint8_t)std::clamp(std::lround((1 - a) * p[x][ch] + a * v), 0L, 255L);
        }
      }
    }
  });
}

int fillSmallHoles(cv::Mat& img, cv::Mat& covered, int maxArea) {
  cv::Mat holes = covered == 0, labels, stats, centroids;
  int n = cv::connectedComponentsWithStats(holes, labels, stats, centroids, 8, CV_32S);
  int filled = 0;
  for (int k = 1; k < n; ++k) {
    const int x = stats.at<int>(k, cv::CC_STAT_LEFT), y = stats.at<int>(k, cv::CC_STAT_TOP);
    const int w = stats.at<int>(k, cv::CC_STAT_WIDTH), h = stats.at<int>(k, cv::CC_STAT_HEIGHT);
    const int area = stats.at<int>(k, cv::CC_STAT_AREA);
    if (area > maxArea || y == 0 || y + h >= img.rows) continue;
    // Inpaint a crop around the hole: the whole panorama would be copied otherwise.
    const int m = std::max(8, std::max(w, h) / 2);
    cv::Rect r = cv::Rect(x - m, y - m, w + 2 * m, h + 2 * m) & cv::Rect(0, 0, img.cols, img.rows);
    cv::Mat mask = labels(r) == k, out;
    cv::inpaint(img(r), mask, out, std::max(3.0, m / 2.0), cv::INPAINT_TELEA);
    out.copyTo(img(r), mask);
    covered(r).setTo(255, mask);
    filled += area;
  }
  return filled;
}

}  // namespace os
