#include "matching.h"

#include <algorithm>
#include <cmath>
#include <limits>
#include <opencv2/features2d.hpp>
#include <unordered_map>

namespace os {

double predictedOverlap(const Intrinsics& K, cv::Size size, const Mat3& R_ba) {
  const int nx = 12, ny = 16;
  int inside = 0;
  for (int gy = 0; gy < ny; ++gy) {
    for (int gx = 0; gx < nx; ++gx) {
      double u = (gx + 0.5) * size.width / nx, v = (gy + 0.5) * size.height / ny;
      Vec3 r = R_ba * K.unproject(u, v);
      double pu, pv;
      if (K.project(r, pu, pv) && pu >= 0 && pv >= 0 && pu < size.width && pv < size.height) ++inside;
    }
  }
  return (double)inside / (nx * ny);
}

namespace {

inline float dist2(const float* a, const float* b, int n) {
  float s = 0;
  for (int k = 0; k < n; ++k) {
    float d = a[k] - b[k];
    s += d * d;
  }
  return s;
}

struct Grid {
  double cell;
  int cols, rows;
  std::vector<std::vector<int>> cells;
  Grid(const std::vector<Vec2>& pts, cv::Size size, double cellSize) : cell(cellSize) {
    cols = std::max(1, (int)std::ceil(size.width / cell));
    rows = std::max(1, (int)std::ceil(size.height / cell));
    cells.resize((size_t)cols * rows);
    for (int k = 0; k < (int)pts.size(); ++k) {
      int cx = std::clamp((int)(pts[k].x() / cell), 0, cols - 1);
      int cy = std::clamp((int)(pts[k].y() / cell), 0, rows - 1);
      cells[(size_t)cy * cols + cx].push_back(k);
    }
  }
};

// For each keypoint of a: best keypoint of b near its predicted position, or -1.
std::vector<int> oneWay(const RegFrame& a, const RegFrame& b, const Mat3& R_ba, const Intrinsics& K,
                        double windowRad, double ratio) {
  std::vector<int> best(a.pts.size(), -1);
  if (a.pts.empty() || b.pts.empty()) return best;
  const double rpx = K.f * std::tan(windowRad) + 1.0;
  Grid grid(b.pts, b.fullSize, std::max(8.0, rpx));
  const double cosWin = std::cos(windowRad);
  const int dim = a.desc.cols;
  const float ratio2 = (float)(ratio * ratio);
  for (int k = 0; k < (int)a.pts.size(); ++k) {
    Vec3 p = R_ba * a.rays[k];
    double u, v;
    if (!K.project(p, u, v)) continue;
    if (u < -rpx || v < -rpx || u > b.fullSize.width + rpx || v > b.fullSize.height + rpx) continue;
    int cx0 = std::clamp((int)((u - rpx) / grid.cell), 0, grid.cols - 1);
    int cx1 = std::clamp((int)((u + rpx) / grid.cell), 0, grid.cols - 1);
    int cy0 = std::clamp((int)((v - rpx) / grid.cell), 0, grid.rows - 1);
    int cy1 = std::clamp((int)((v + rpx) / grid.cell), 0, grid.rows - 1);
    float d1 = std::numeric_limits<float>::max(), d2 = d1;
    int i1 = -1;
    const float* da = a.desc.ptr<float>(k);
    for (int cy = cy0; cy <= cy1; ++cy) {
      for (int cx = cx0; cx <= cx1; ++cx) {
        for (int m : grid.cells[(size_t)cy * grid.cols + cx]) {
          if (b.rays[m].dot(p) < cosWin) continue;
          float d = dist2(da, b.desc.ptr<float>(m), dim);
          if (d < d1) {
            d2 = d1;
            d1 = d;
            i1 = m;
          } else if (d < d2) {
            d2 = d;
          }
        }
      }
    }
    if (i1 < 0) continue;
    // RootSIFT distances live in [0, 2]; a lone candidate must be close by itself.
    bool lone = d2 == std::numeric_limits<float>::max();
    if (lone ? d1 < 0.12f : d1 < ratio2 * d2) best[k] = i1;
  }
  return best;
}

}  // namespace

std::vector<std::pair<int, int>> matchGuided(const RegFrame& a, const RegFrame& b, const Mat3& R_ba,
                                             const Intrinsics& K, double windowRad, double ratio) {
  std::vector<int> ab = oneWay(a, b, R_ba, K, windowRad, ratio);
  std::vector<int> ba = oneWay(b, a, R_ba.transpose(), K, windowRad, ratio);
  std::vector<std::pair<int, int>> out;
  for (int k = 0; k < (int)ab.size(); ++k) {
    int m = ab[k];
    if (m >= 0 && ba[m] == k) out.emplace_back(k, m);
  }
  return out;
}

std::vector<std::pair<int, int>> matchGlobal(const RegFrame& a, const RegFrame& b, double ratio) {
  std::vector<std::pair<int, int>> out;
  if (a.desc.rows < 2 || b.desc.rows < 2) return out;
  cv::BFMatcher bf(cv::NORM_L2);
  std::vector<std::vector<cv::DMatch>> ab, ba;
  bf.knnMatch(a.desc, b.desc, ab, 2);
  bf.knnMatch(b.desc, a.desc, ba, 2);
  std::vector<int> back(b.desc.rows, -1);
  for (auto& m : ba)
    if (m.size() == 2 && m[0].distance < ratio * m[1].distance) back[m[0].queryIdx] = m[0].trainIdx;
  for (auto& m : ab) {
    if (m.size() < 2 || m[0].distance >= ratio * m[1].distance) continue;
    if (back[m[0].trainIdx] == m[0].queryIdx) out.emplace_back(m[0].queryIdx, m[0].trainIdx);
  }
  return out;
}

}  // namespace os
