#include "rotation_solver.h"

#include <Eigen/SVD>
#include <algorithm>
#include <cmath>
#include <random>

namespace os {

Mat3 kabsch(const std::vector<Vec3>& a, const std::vector<Vec3>& b, const std::vector<int>& idx) {
  Mat3 H = Mat3::Zero();
  for (int k : idx) H += a[k] * b[k].transpose();
  Eigen::JacobiSVD<Mat3> svd(H, Eigen::ComputeFullU | Eigen::ComputeFullV);
  Mat3 U = svd.matrixU(), V = svd.matrixV();
  Mat3 D = Mat3::Identity();
  D(2, 2) = (V * U.transpose()).determinant() < 0 ? -1 : 1;
  return V * D * U.transpose();
}

RotationRansacResult ransacRotation(const std::vector<Vec3>& a, const std::vector<Vec3>& b,
                                    double thr, double confidence, int maxIterations, uint64_t seed) {
  RotationRansacResult res;
  const int n = (int)a.size();
  if (n < 2) return res;
  std::mt19937_64 rng(seed);
  std::uniform_int_distribution<int> pick(0, n - 1);
  const double thr2 = thr * thr;
  double bestCost = std::numeric_limits<double>::max();
  Mat3 best = Mat3::Identity();
  int needed = maxIterations;
  int it = 0;
  for (; it < std::min(needed, maxIterations); ++it) {
    int i0 = pick(rng), i1 = pick(rng);
    if (i0 == i1) continue;
    // Degenerate if the two rays are nearly parallel.
    if (a[i0].cross(a[i1]).norm() < 1e-3 || b[i0].cross(b[i1]).norm() < 1e-3) continue;
    Mat3 R = kabsch(a, b, {i0, i1});
    double cost = 0;
    int nin = 0;
    for (int k = 0; k < n; ++k) {
      double e2 = (R * a[k] - b[k]).squaredNorm();
      if (e2 < thr2) {
        cost += e2;
        ++nin;
      } else {
        cost += thr2;
      }
    }
    if (cost < bestCost) {
      bestCost = cost;
      best = R;
      double w = (double)nin / n;
      double p2 = std::max(1e-9, w * w);
      if (p2 >= 1.0) needed = it + 1;
      else needed = (int)std::ceil(std::log(1 - confidence) / std::log(1 - p2));
    }
  }
  res.iterations = it;
  // Refine: Kabsch on inliers, a few rounds.
  Mat3 R = best;
  std::vector<int> in;
  for (int round = 0; round < 4; ++round) {
    in.clear();
    for (int k = 0; k < n; ++k)
      if ((R * a[k] - b[k]).squaredNorm() < thr2) in.push_back(k);
    if (in.size() < 2) break;
    Mat3 Rn = kabsch(a, b, in);
    if (angleBetween(Rn, R) < 1e-9) {
      R = Rn;
      break;
    }
    R = Rn;
  }
  in.clear();
  for (int k = 0; k < n; ++k)
    if ((R * a[k] - b[k]).squaredNorm() < thr2) in.push_back(k);
  res.R = R;
  res.inliers = in;
  return res;
}

}  // namespace os
