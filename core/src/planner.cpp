#include "planner.h"

#include <algorithm>
#include <cmath>

#include "geometry.h"

namespace os {

std::vector<Target> planTargets(double hfov_deg, double vfov_deg, double overlap,
                                int zenith_shots, int nadir_shots) {
  std::vector<Target> out;
  overlap = std::clamp(overlap, 0.0, 0.8);
  hfov_deg = std::clamp(hfov_deg, 5.0, 170.0);
  vfov_deg = std::clamp(vfov_deg, 5.0, 170.0);
  zenith_shots = std::clamp(zenith_shots, 0, 2);
  nadir_shots = std::clamp(nadir_shots, 0, 2);

  double rowStep = vfov_deg * (1.0 - overlap);
  int steps = std::max(1, (int)std::ceil(90.0 / rowStep - 1e-9));
  double pitchStep = 90.0 / steps;

  int row = 0;
  auto addPole = [&](double pitch, int shots) {
    for (int k = 0; k < shots; ++k) out.push_back({k * 90.0, pitch, row, k});
    if (shots > 0) ++row;
  };
  addPole(90.0, zenith_shots);
  for (int s = steps - 1; s >= -(steps - 1); --s) {
    double pitch = s * pitchStep;
    double eff = hfov_deg / std::cos(deg2rad(pitch)) * (1.0 - overlap);
    int n = eff >= 360.0 ? 1 : (int)std::ceil(360.0 / eff - 1e-9);
    n = std::max(n, 1);
    for (int k = 0; k < n; ++k) {
      double yaw = -180.0 + 360.0 * k / n + (n > 1 ? 180.0 / n : 0.0);
      // Keep yaw 0 in the horizon row's first shot so the default view faces it.
      if (s == 0) yaw = 360.0 * k / n;
      if (yaw >= 180.0) yaw -= 360.0;
      out.push_back({yaw, pitch, row, k});
    }
    ++row;
  }
  addPole(-90.0, nadir_shots);
  return out;
}

}  // namespace os
