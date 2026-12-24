// Global alignment: Levenberg-Marquardt over per-frame rotations, the shared
// focal length and radial distortion, minimising angular ray error with a
// Cauchy loss, plus a weak IMU prior per frame.
#pragma once

#include <vector>

#include "pipeline.h"

namespace os {

struct BundleOptions {
  // Absolute IMU prior on every frame's full rotation. Off by default: a phone's
  // yaw can drift by degrees per second when its gyro bias is uncalibrated.
  bool useImuPrior = false;
  double imuSigmaRad = 0.035;   // ~2 deg
  // Tilt prior: where the IMU says gravity points in each frame (RegFrame::downCam).
  // The accelerometer keeps this honest even while the yaw drifts.
  bool tiltPrior = false;
  double tiltSigmaRad = 0.026;  // ~1.5 deg
  // The prior weighs about as much as one match. For the frames named here gravity
  // weighs as much as all their matches together once they lean past tiltLimitRad.
  std::vector<bool> tiltLimited;  // per frame; empty = none
  double tiltLimitRad = 0.044;    // ~2.5 deg
  Vec3 tiltDown = Vec3(0, 0, -1); // down in the frames' world, for that limit
  // Relative IMU priors between consecutive shots (capture order): a gyro is
  // accurate over the few seconds between two shots even when it has drifted
  // overall, so a frame with no matches stays where its neighbours put it.
  std::vector<std::pair<int, int>> sequence;  // (earlier, later) frame pairs
  std::vector<double> sequenceSigmaRad;       // per pair; empty = imuRelSigmaRad
  double imuRelSigmaRad = 0.009;              // ~0.5 deg
  // Without an absolute prior, this frame holds still (fixes the global rotation).
  int gaugeFrame = 0;
  double cauchyPx = 2.0;        // full-resolution pixels
  bool refineFocal = true;
  bool refineDistortion = true;
  bool refinePrincipalPoint = false;
  bool refineExtrinsic = false; // shared camera-to-IMU rotation (absolute prior only)
  bool refineFrameFocal = true;  // per-frame focal scale (focus breathing)
  double frameFocalSigma = 0.01; // prior: 1 %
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
