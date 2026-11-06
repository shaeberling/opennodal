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
  bool refinePrincipalPoint = false;
  bool refineExtrinsic = true;  // shared camera-to-IMU rotation
  bool refineFrameFocal = true;  // per-frame focal scale (focus breathing)
  double frameFocalSigma = 0.01; // prior: 1 %
  // Relative IMU priors between consecutive shots (capture order): a gyro is
  // accurate over the few seconds between two shots even when it has drifted
  // overall, so a frame with no matches stays where its neighbours put it.
  std::vector<std::pair<int, int>> sequence;  // (earlier, later) frame pairs
  double imuRelSigmaRad = 0.009;              // ~0.5 deg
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
