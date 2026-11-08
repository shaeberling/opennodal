// Capture targets from the camera's real field of view.
#pragma once

#include <vector>

namespace os {

struct Target {
  double yaw_deg, pitch_deg;
  int row, index_in_row;
};

// The plan version new sessions record (session.json plan.version). A session
// keeps the plan it was captured with, so its target indices (for retakes)
// keep meaning the same directions.
constexpr int kPlanVersion = 2;

// Rows spaced at vfov * (1 - overlap), rounded so they divide 90 deg evenly.
// Shots per row: enough for neighbours to overlap by the overlap fraction
//   version 1: at the row's centre, n = ceil(360 / (hfov / cos(pitch) * (1 - overlap)));
//   version 2: at the row's edge towards the horizon, where the row nearer the
//              horizon stops covering and this one has to do it alone. A tilted
//              frame is narrowest in yaw there: a 9:16 frame at 45 deg spans 61 deg
//              of yaw at its centre but 51 at 33 deg, where the horizon row ends.
std::vector<Target> planTargets(double hfov_deg, double vfov_deg, double overlap, int zenith_shots,
                                int nadir_shots, int version = kPlanVersion);

// How much yaw a frame aimed at pitch_deg (no roll) spans along the circle of
// elevation elev_deg; 0 when it does not reach that elevation. Degrees.
double yawExtentDeg(double hfov_deg, double vfov_deg, double pitch_deg, double elev_deg);

}  // namespace os
