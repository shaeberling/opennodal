// Global alignment: Levenberg-Marquardt over per-frame rotations, the shared
// focal length and radial distortion, minimising angular ray error with a
// Cauchy loss, plus a weak IMU prior per frame.
#pragma once

#include <vector>

#include "pipeline.h"

namespace os {

struct BundleOptions {
  bool useImuPrior = true;
  double imuSigmaRad = 0.035;   // ~2 deg
  double cauchyPx = 2.0;        // full-resolution pixels
  bool refineFocal = true;
  bool refineDistortion = true;
  bool refineExtrinsic = true;  // shared camera-to-IMU rotation
  int maxIterations = 50;
};

struct BundleResult {
  int iterations = 0;
  double initialCost = 0, finalCost = 0;
  std::vector<double> frameRmsRad;  // per frame, over its matches
  std::vector<int> frameMatches;
  Mat3 extrinsic = Mat3::Identity();  // R_i ≈ R_imu_i * extrinsic
};

BundleResult bundleAdjust(std::vector<RegFrame>& frames, std::vector<PairMatch>& pairs, Intrinsics& K,
                          const BundleOptions& opt);

}  // namespace os
