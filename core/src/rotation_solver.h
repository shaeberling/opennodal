// Pairwise rotation between two cameras sharing a centre.
#pragma once

#include <cstdint>
#include <vector>

#include "geometry.h"

namespace os {

// Least-squares rotation R with b ≈ R a over the given indices (Kabsch).
Mat3 kabsch(const std::vector<Vec3>& a, const std::vector<Vec3>& b, const std::vector<int>& idx);

struct RotationRansacResult {
  Mat3 R = Mat3::Identity();
  std::vector<int> inliers;
  int iterations = 0;
};

// RANSAC over the two-point rotation solver with MSAC scoring, then Kabsch
// refinement on the inliers. thresholdRad is the inlier angle.
RotationRansacResult ransacRotation(const std::vector<Vec3>& a, const std::vector<Vec3>& b,
                                    double thresholdRad, double confidence, int maxIterations,
                                    uint64_t seed);

}  // namespace os
