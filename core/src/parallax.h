// Parallax between two shots, measured from their feature matches.
//
// A phone turned about the wrist or the body moves its lens, so near things
// shift against far ones and no rotation lines up both. Relative to the best
// rotation, the leftover motion of every match then runs along the epipolar
// line through the baseline's direction, by an amount that depends on how near
// the point is. This finds the one baseline (with a small rotation correction)
// that explains the most leftover motion, keeps the matches whose neighbours
// moved alike (parallax is smooth; wrong matches are not), and says how much
// their motion differs: the parallax a seam between the two shots would have
// to hide. A rotation that is merely off moves everything alike and shows none.
#pragma once

#include <cstdint>
#include <vector>

#include "geometry.h"

namespace os {

struct ParallaxEstimate {
  int matches = 0;           // matches looked at (within maxDisparity of the rotation)
  int moving = 0;            // explained by the baseline and clearly off the typical motion
  double magnitudeRad = 0;   // spread of the explained matches' motion along their epipolar lines (5th to 95th percentile)
  Vec3 baseline = Vec3::Zero();  // its direction in camera b (sign undetermined)
};

// a, b: unit rays of matched points in cameras a and b; R_ba: camera b from
// camera a, roughly (the rotation fit, or the IMU's); thresholdRad: the match
// noise (what the rotation fit used as its inlier distance).
ParallaxEstimate measureParallax(const std::vector<Vec3>& a, const std::vector<Vec3>& b, const Mat3& R_ba,
                                 double thresholdRad, double maxDisparityRad = 0.1, uint64_t seed = 99);

}  // namespace os
