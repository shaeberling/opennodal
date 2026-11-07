// Rotations, directions and the frame conventions of docs/SESSION-FORMAT.md.
#pragma once

#include <Eigen/Core>
#include <Eigen/Geometry>
#include <cmath>

namespace os {

using Vec2 = Eigen::Vector2d;
using Vec3 = Eigen::Vector3d;
using Mat3 = Eigen::Matrix3d;
using Quat = Eigen::Quaterniond;

constexpr double kPi = 3.14159265358979323846;
inline double deg2rad(double d) { return d * kPi / 180.0; }
inline double rad2deg(double r) { return r * 180.0 / kPi; }

// camera_from_device == device_from_camera for the back camera: (X, -Y, -Z).
inline Mat3 deviceCameraFlip() { return Vec3(1, -1, -1).asDiagonal(); }

// world_from_camera from a world_from_device quaternion.
inline Mat3 worldFromCamera(const Quat& q_wd) { return q_wd.normalized().toRotationMatrix() * deviceCameraFlip(); }
inline Quat worldFromDevice(const Mat3& R_wc) { return Quat(R_wc * deviceCameraFlip()).normalized(); }

// yaw clockwise from +Y seen from above (+90 deg = +X), pitch up from the horizon.
inline Vec3 dirFromYawPitch(double yaw, double pitch) {
  return Vec3(std::cos(pitch) * std::sin(yaw), std::cos(pitch) * std::cos(yaw), std::sin(pitch));
}
inline void yawPitchFromDir(const Vec3& d, double& yaw, double& pitch) {
  Vec3 n = d.normalized();
  yaw = std::atan2(n.x(), n.y());
  pitch = std::asin(std::max(-1.0, std::min(1.0, n.z())));
}

// world_from_camera for a portrait camera aimed at (yaw, pitch) with no roll:
// its image "up" leans towards the zenith, and stays continuous through the poles.
inline Mat3 cameraForYawPitch(double yaw, double pitch, double roll = 0.0) {
  Vec3 z = dirFromYawPitch(yaw, pitch);
  Vec3 y(std::sin(pitch) * std::sin(yaw), std::sin(pitch) * std::cos(yaw), -std::cos(pitch));
  Vec3 x = y.cross(z);
  Mat3 R;
  R.col(0) = x;
  R.col(1) = y;
  R.col(2) = z;
  if (roll != 0.0) R = R * Eigen::AngleAxisd(roll, Vec3::UnitZ()).toRotationMatrix();
  return R;
}

inline Mat3 expSO3(const Vec3& w) {
  double th = w.norm();
  if (th < 1e-12) {
    Mat3 R = Mat3::Identity();
    R(0, 1) = -w.z(); R(0, 2) = w.y();
    R(1, 0) = w.z();  R(1, 2) = -w.x();
    R(2, 0) = -w.y(); R(2, 1) = w.x();
    return R;
  }
  return Eigen::AngleAxisd(th, w / th).toRotationMatrix();
}
inline Vec3 logSO3(const Mat3& R) {
  Eigen::AngleAxisd aa(R);
  return aa.axis() * aa.angle();
}
inline double angleBetween(const Mat3& A, const Mat3& B) {
  return Eigen::AngleAxisd(A.transpose() * B).angle();
}
inline double angleBetween(const Vec3& a, const Vec3& b) {
  return std::atan2(a.cross(b).norm(), a.dot(b));
}
inline Mat3 skew(const Vec3& v) {
  Mat3 S;
  S << 0, -v.z(), v.y(), v.z(), 0, -v.x(), -v.y(), v.x(), 0;
  return S;
}

// Pinhole camera with a radial *undistortion* model, so unprojection is closed form:
//   n = (p - c) / f,   n_u = n * (1 + k1 |n|^2 + k2 |n|^4),   ray = (n_u, 1).
// Projection inverts the radial polynomial with a few Newton steps.
struct Intrinsics {
  double f = 1000;
  double cx = 0, cy = 0;
  double k1 = 0, k2 = 0;

  Vec3 unproject(double u, double v) const {
    double nx = (u - cx) / f, ny = (v - cy) / f;
    double r2 = nx * nx + ny * ny;
    double s = 1 + k1 * r2 + k2 * r2 * r2;
    return Vec3(nx * s, ny * s, 1.0).normalized();
  }
  // Returns false behind the camera.
  bool project(const Vec3& ray, double& u, double& v) const {
    if (ray.z() <= 1e-9) return false;
    double ux = ray.x() / ray.z(), uy = ray.y() / ray.z();
    double ru = std::sqrt(ux * ux + uy * uy);
    double rd = ru;
    if ((k1 != 0 || k2 != 0) && ru > 1e-12) {
      for (int it = 0; it < 6; ++it) {
        double r2 = rd * rd;
        double g = rd * (1 + k1 * r2 + k2 * r2 * r2) - ru;
        double dg = 1 + 3 * k1 * r2 + 5 * k2 * r2 * r2;
        if (std::abs(dg) < 1e-9) break;
        rd -= g / dg;
      }
      // Far outside the frame the polynomial stops being monotonic and Newton
      // lands anywhere, folding rays from behind the frame's edge back into the
      // image: such a ray does not project.
      {
        double r2 = rd * rd;
        double g = rd * (1 + k1 * r2 + k2 * r2 * r2) - ru;
        double dg = 1 + 3 * k1 * r2 + 5 * k2 * r2 * r2;
        if (!(rd > 0) || dg <= 0 || std::abs(g) > 1e-6 * (1 + ru)) return false;
      }
      double sc = rd / ru;
      ux *= sc;
      uy *= sc;
    }
    u = cx + f * ux;
    v = cy + f * uy;
    return true;
  }
};

}  // namespace os
