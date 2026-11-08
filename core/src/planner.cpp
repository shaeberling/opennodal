#include "planner.h"

#include <algorithm>
#include <cmath>

#include "geometry.h"

namespace os {

double yawExtentDeg(double hfov_deg, double vfov_deg, double pitch_deg, double elev_deg) {
  const double th = std::tan(deg2rad(hfov_deg) / 2), tv = std::tan(deg2rad(vfov_deg) / 2);
  const double p = deg2rad(pitch_deg), e = deg2rad(elev_deg);
  // Camera axes in the world (x right, y ahead, z up): ahead f, up u, right (1, 0, 0).
  const Vec3 f(0, std::cos(p), std::sin(p)), u(0, -std::sin(p), std::cos(p));
  auto inside = [&](double yaw) {
    Vec3 d(std::cos(e) * std::sin(yaw), std::cos(e) * std::cos(yaw), std::sin(e));
    double z = d.dot(f);
    if (z <= 1e-9) return false;
    return std::abs(d.x() / z) <= th && std::abs(d.dot(u) / z) <= tv;
  };
  if (!inside(0)) return 0;
  // The frame is convex and symmetric about yaw 0: find where the circle leaves it.
  double lo = 0, hi = kPi;
  if (inside(hi)) return 360;
  for (int it = 0; it < 50; ++it) {
    double mid = (lo + hi) / 2;
    (inside(mid) ? lo : hi) = mid;
  }
  return 2 * rad2deg(lo);
}

std::vector<Target> planTargets(double hfov_deg, double vfov_deg, double overlap, int zenith_shots,
                                int nadir_shots, int version) {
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
    double width = hfov_deg / std::cos(deg2rad(pitch));
    if (version >= 2 && s != 0) {
      // The elevation where the next row towards the horizon stops covering:
      // its frames' corners, the lowest point of their far edge.
      double nearer = deg2rad(std::abs(pitch) - pitchStep);
      Vec3 corner = Vec3(std::tan(deg2rad(hfov_deg) / 2), std::tan(deg2rad(vfov_deg) / 2), 1).normalized();
      // Camera (right, up, ahead) to world elevation: up and ahead tilted by the pitch.
      double edge = rad2deg(std::asin(corner.y() * std::cos(nearer) + corner.z() * std::sin(nearer)));
      double w = yawExtentDeg(hfov_deg, vfov_deg, std::abs(pitch), std::min(edge, std::abs(pitch)));
      if (w > 0) width = std::min(width, w);
    }
    double eff = width * (1.0 - overlap);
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
