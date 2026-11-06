// Capture targets from the camera's real field of view.
#pragma once

#include <vector>

namespace os {

struct Target {
  double yaw_deg, pitch_deg;
  int row, index_in_row;
};

// Rows spaced at vfov * (1 - overlap), rounded so they divide 90 deg evenly;
// n = ceil(360 / (hfov / cos(pitch) * (1 - overlap))) shots per row.
std::vector<Target> planTargets(double hfov_deg, double vfov_deg, double overlap,
                                int zenith_shots, int nadir_shots);

}  // namespace os
