#include <random>

#include "geometry.h"
#include "opensphere/opensphere.h"
#include "planner.h"
#include "rotation_solver.h"
#include "test.h"
#include "warp.h"

using namespace os;

TEST(planner_default_is_26_shots) {
  auto t = planTargets(54, 69, 0.3, 1, 1);
  CHECK(t.size() == 26);
  int horizon = 0, upper = 0;
  for (auto& x : t) {
    horizon += x.pitch_deg == 0;
    upper += std::abs(x.pitch_deg - 45) < 1e-9;
  }
  CHECK(horizon == 10);
  CHECK(upper == 7);
}

TEST(planner_narrow_lens_gets_five_rows) {
  auto t = planTargets(45, 60, 0.3, 1, 1);
  std::vector<double> pitches;
  for (auto& x : t)
    if (std::find(pitches.begin(), pitches.end(), x.pitch_deg) == pitches.end()) pitches.push_back(x.pitch_deg);
  // 0, +-30, +-60 plus the two poles.
  CHECK(pitches.size() == 7);
}

TEST(c_api_plan_matches) {
  os_target buf[64];
  CHECK(os_plan_targets(54, 69, 0.3, 1, 1, buf, 64) == 26);
  CHECK(os_plan_targets(54, 69, 0.3, 1, 1, nullptr, 0) == 26);
}

TEST(camera_frames_round_trip) {
  for (double yaw : {-170.0, -30.0, 0.0, 90.0}) {
    for (double pitch : {-90.0, -45.0, 0.0, 30.0, 90.0}) {
      Mat3 R = cameraForYawPitch(deg2rad(yaw), deg2rad(pitch));
      CHECK_NEAR((R.transpose() * R - Mat3::Identity()).norm(), 0, 1e-12);
      CHECK_NEAR(R.determinant(), 1, 1e-12);
      Quat q = worldFromDevice(R);
      CHECK_NEAR((worldFromCamera(q) - R).norm(), 0, 1e-12);
      double y, p;
      yawPitchFromDir(R.col(2), y, p);
      CHECK_NEAR(rad2deg(p), pitch, 1e-9);
      if (std::abs(pitch) < 89) CHECK_NEAR(rad2deg(y), yaw, 1e-9);
    }
  }
  // Facing +Y at the horizon: image right is +X, image down is -Z.
  Mat3 R = cameraForYawPitch(0, 0);
  CHECK_NEAR((R.col(0) - Vec3(1, 0, 0)).norm(), 0, 1e-12);
  CHECK_NEAR((R.col(1) - Vec3(0, 0, -1)).norm(), 0, 1e-12);
  // The phone held upright facing +Y: device Y (top) is world up.
  Quat q = worldFromDevice(R);
  CHECK_NEAR((q * Vec3(0, 1, 0) - Vec3(0, 0, 1)).norm(), 0, 1e-12);
  CHECK_NEAR((q * Vec3(0, 0, -1) - Vec3(0, 1, 0)).norm(), 0, 1e-12);
}

TEST(intrinsics_project_unproject_with_distortion) {
  Intrinsics K;
  K.f = 1500;
  K.cx = 749.5;
  K.cy = 999.5;
  K.k1 = -0.05;
  K.k2 = 0.01;
  for (double u : {0.0, 300.0, 749.5, 1499.0})
    for (double v : {0.0, 500.0, 1999.0}) {
      double pu, pv;
      CHECK(K.project(K.unproject(u, v), pu, pv));
      CHECK_NEAR(pu, u, 1e-6);
      CHECK_NEAR(pv, v, 1e-6);
    }
}

TEST(rotation_ransac_recovers_rotation_with_outliers) {
  std::mt19937_64 rng(3);
  std::normal_distribution<double> n(0, 1);
  Mat3 R = expSO3(Vec3(0.1, -0.4, 0.25));
  std::vector<Vec3> a, b;
  for (int k = 0; k < 300; ++k) {
    Vec3 x = Vec3(n(rng) * 0.4, n(rng) * 0.4, 1).normalized();
    a.push_back(x);
    Vec3 y = R * x + Vec3(n(rng), n(rng), n(rng)) * 2e-4;
    if (k % 2 == 0) y = Vec3(n(rng), n(rng), 1).normalized();  // 50 % outliers
    b.push_back(y.normalized());
  }
  auto res = ransacRotation(a, b, 2e-3, 0.999, 1000, 1);
  CHECK(rad2deg(angleBetween(res.R, R)) < 0.02);
  CHECK(res.inliers.size() >= 140 && res.inliers.size() <= 160);
  CHECK(res.iterations < 100);
}

TEST(equirect_canvas_round_trip) {
  Canvas c = Canvas::equirect(4096);
  for (double x : {0.0, 100.5, 2047.0, 4095.0})
    for (double y : {1.0, 1024.0, 2046.0}) {
      double px, py;
      c.pix(c.dir(x, y), px, py);
      CHECK_NEAR(px, x, 1e-6);
      CHECK_NEAR(py, y, 1e-6);
    }
  // The image centre looks along +Y; x grows clockwise (towards +X).
  CHECK_NEAR((c.dir(2047.5, 1023.5) - Vec3(0, 1, 0)).norm(), 0, 1e-12);
  CHECK(c.dir(3072, 1024).x() > 0.99);
}

TEST(footprint_of_zenith_frame_is_full_width) {
  Canvas c = Canvas::equirect(2048);
  Intrinsics K;
  K.f = 1000;
  K.cx = 499.5;
  K.cy = 699.5;
  Footprint up = frameFootprint(c, cameraForYawPitch(0, kPi / 2), K, {1000, 1400});
  CHECK(up.fullWidth);
  CHECK(up.roi.y == 0);
  Footprint side = frameFootprint(c, cameraForYawPitch(kPi * 0.99, 0), K, {1000, 1400});
  CHECK(!side.fullWidth);
  CHECK(side.roi.x + side.roi.width > 2048);  // crosses +-180 deg, unwrapped
}
