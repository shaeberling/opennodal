#include <random>

#include "bundle.h"
#include "geometry.h"
#include "opennodal/opennodal.h"
#include "planner.h"
#include "rotation_solver.h"
#include "test.h"
#include "warp.h"

using namespace os;

TEST(planner_default_is_30_shots) {
  auto t = planTargets(54, 69, 0.3, 1, 1);
  CHECK(t.size() == 30);
  int horizon = 0, upper = 0;
  for (auto& x : t) {
    horizon += x.pitch_deg == 0;
    upper += std::abs(x.pitch_deg - 45) < 1e-9;
  }
  CHECK(horizon == 10);
  CHECK(upper == 9);
  // Version 1 sized the tilted rows at their centre: 7 shots each.
  CHECK(planTargets(54, 69, 0.3, 1, 1, 1).size() == 26);
}

TEST(planner_tilted_rows_overlap_where_the_horizon_row_ends) {
  // A Pixel's 9:16 frame: version 1 planned 9 shots at +-45 deg, 40 deg apart,
  // which overlapped by 11 deg where the horizon row stops covering.
  const double h = 42.91, v = 69.88;
  CHECK(std::abs(yawExtentDeg(h, v, 0, 0) - h) < 1e-6);
  CHECK(std::abs(yawExtentDeg(h, v, 45, 33) - 51.2) < 0.3);
  CHECK(yawExtentDeg(h, v, 45, 5) == 0);  // below the frame
  auto t = planTargets(h, v, 0.3, 1, 1);
  int upper = 0;
  for (auto& x : t) upper += std::abs(x.pitch_deg - 45) < 1e-9;
  CHECK(upper == 11);
  CHECK(t.size() == 36);
  // Neighbours in the tilted row now overlap by at least the plan's 30 % at the horizon row's edge.
  double w = yawExtentDeg(h, v, 45, 33.2);
  CHECK(w - 360.0 / upper >= 0.3 * w);
  CHECK(planTargets(h, v, 0.3, 1, 1, 1).size() == 32);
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
  CHECK(os_plan_targets(54, 69, 0.3, 1, 1, buf, 64) == 30);
  CHECK(os_plan_targets(54, 69, 0.3, 1, 1, nullptr, 0) == 30);
  CHECK(os_plan_targets_v(1, 54, 69, 0.3, 1, 1, nullptr, 0) == 26);
  CHECK(os_plan_targets_v(OS_PLAN_VERSION, 54, 69, 0.3, 1, 1, nullptr, 0) == 30);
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

// A desk half a metre from a lens that moved between two shots once rolled the
// second one by 9 degrees, and gravity was outvoted by the matches on it.
TEST(gravity_can_hold_a_frame_its_matches_lean_over) {
  for (bool limited : {false, true}) {
    const double lean = 9;
    std::vector<RegFrame> f(2);
    Intrinsics K;
    K.f = 1000, K.cx = 499.5, K.cy = 749.5;
    const Mat3 level = worldFromCamera(Quat(Eigen::AngleAxisd(kPi / 2, Vec3::UnitX())));
    const Mat3 turned = Eigen::AngleAxisd(deg2rad(20.0), Vec3::UnitZ()).toRotationMatrix() * level;
    // What the matches say about the second frame: rolled about its own axis.
    const Mat3 seen = turned * Eigen::AngleAxisd(deg2rad(lean), Vec3::UnitZ()).toRotationMatrix();
    f[0].R = f[0].R_imu = level;
    f[1].R_imu = turned;
    f[1].R = seen;
    PairMatch pm;
    pm.i = 0, pm.j = 1;
    for (int x = 0; x < 20; ++x)
      for (int y = 0; y < 20; ++y) {
        const double u = 25 + 50 * x, v = 37 + 75 * y;
        double ub, vb;
        if (!K.project(seen.transpose() * level * K.unproject(u, v), ub, vb)) continue;
        if (ub < 0 || vb < 0 || ub > 999 || vb > 1499) continue;
        f[0].pts.emplace_back(u, v);
        f[1].pts.emplace_back(ub, vb);
        pm.inliers.push_back({(int)f[0].pts.size() - 1, (int)f[1].pts.size() - 1});
      }
    CHECK(pm.inliers.size() > 100);
    for (auto& F : f) {
      F.fullSize = cv::Size(1000, 1500);
      F.downCam = F.R_imu.transpose() * Vec3(0, 0, -1);
      F.matched = true;
    }
    std::vector<PairMatch> pairs{pm};
    BundleOptions bo;
    bo.tiltPrior = true;
    if (limited) bo.tiltLimited = {false, true};
    bo.refineFocal = bo.refineDistortion = bo.refineFrameFocal = false;
    bundleAdjust(f, pairs, K, bo);
    const double tilt = rad2deg(angleBetween(Vec3(f[1].R * f[1].downCam), Vec3(0, 0, -1)));
    std::fprintf(stderr, "  %s: solved %.2f deg\n", limited ? "held by gravity" : "matches alone", tilt);
    if (limited) CHECK(tilt < 3);
    else CHECK(std::abs(tilt - lean) < 0.5);
  }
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
