#pragma once

#include <utility>
#include <vector>

#include "pipeline.h"

namespace os {

// Fraction of frame a's area that lands inside frame b, given b_from_a.
double predictedOverlap(const Intrinsics& K, cv::Size size, const Mat3& R_ba);

// Matches a's keypoints to b's, searching only within windowRad of where the
// rotation R_ba (camera b from camera a) predicts each one lands. Ratio test
// among those candidates, then a mutual check.
std::vector<std::pair<int, int>> matchGuided(const RegFrame& a, const RegFrame& b, const Mat3& R_ba,
                                             const Intrinsics& K, double windowRad, double ratio);

// Unguided mutual nearest neighbours with a ratio test.
std::vector<std::pair<int, int>> matchGlobal(const RegFrame& a, const RegFrame& b, double ratio);

}  // namespace os
