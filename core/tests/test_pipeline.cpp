// End-to-end on a synthetic capture (needs testdata/scenes from scripts/fetch-testdata.sh).
#include <filesystem>
#include <fstream>
#include <set>
#include <json.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/core.hpp>

#include "geometry.h"
#include "opensphere/opensphere.h"
#include "test.h"

int synthesizeForTest(const std::string& scene, const std::string& out, int w, int h, double imuNoise,
                      double exposureEv, uint64_t seed);

TEST(synthetic_sphere_meets_m0_gate) {
  std::string scene = std::string(OPENSPHERE_TESTDATA) + "/scenes/canary_wharf.jpg";
  if (!std::filesystem::exists(scene)) {
    std::fprintf(stderr, "  skipped: %s missing (run scripts/fetch-testdata.sh)\n", scene.c_str());
    return;
  }
  std::string dir = std::filesystem::temp_directory_path().string() + "/opensphere_test_session";
  std::filesystem::remove_all(dir);
  CHECK(synthesizeForTest(scene, dir, 900, 1200, 2.0, 0.5, 11) == 0);
  os_stitch_options o;
  os_default_stitch_options(&o);
  o.output_width = 2048;
  std::string report(1 << 20, '\0');
  int rc = os_stitch(dir.c_str(), (dir + "/pano.jpg").c_str(), &o, nullptr, nullptr, report.data(), (int)report.size());
  CHECK(rc == OS_OK);
  auto j = nlohmann::json::parse(report.c_str());
  CHECK(j["ok"] == true);
  double maxErr = j["ground_truth"]["max_error_deg"];
  std::fprintf(stderr, "  max rotation error %.4f deg (IMU %.2f deg)\n", maxErr,
               (double)j["ground_truth"]["imu_max_error_deg"]);
  CHECK(maxErr < 0.1);
  CHECK(j["output"]["width"] == 2048);
  std::filesystem::remove_all(dir);
}

TEST(cancel_from_progress_callback) {
  std::string scene = std::string(OPENSPHERE_TESTDATA) + "/scenes/canary_wharf.jpg";
  if (!std::filesystem::exists(scene)) return;
  std::string dir = std::filesystem::temp_directory_path().string() + "/opensphere_test_cancel";
  std::filesystem::remove_all(dir);
  CHECK(synthesizeForTest(scene, dir, 450, 600, 2.0, 0.0, 5) == 0);
  os_stitch_options o;
  os_default_stitch_options(&o);
  o.output_width = 1024;
  int rc = os_stitch(dir.c_str(), (dir + "/pano.jpg").c_str(), &o,
                     [](void*, double f, const char*) { return f > 0.4 ? 1 : 0; }, nullptr, nullptr, 0);
  CHECK(rc == OS_ERR_CANCELLED);
  CHECK(!std::filesystem::exists(dir + "/pano.jpg"));
  std::filesystem::remove_all(dir);
}

TEST(missing_session_reports_error) {
  char report[256];
  int rc = os_stitch("/nonexistent/session", "/tmp/x.jpg", nullptr, nullptr, nullptr, report, sizeof report);
  CHECK(rc == OS_ERR_SESSION);
  CHECK(std::string(report).find("error") != std::string::npos);
}

TEST(register_pair_recovers_rotation_through_imu_drift) {
  std::string scene = std::string(OPENSPHERE_TESTDATA) + "/scenes/canary_wharf.jpg";
  if (!std::filesystem::exists(scene)) return;
  std::string dir = std::filesystem::temp_directory_path().string() + "/opensphere_test_register";
  std::filesystem::remove_all(dir);
  CHECK(synthesizeForTest(scene, dir, 900, 1200, 0.0, 0.0, 3) == 0);
  // Frames 1 and 2 are neighbours on the horizon; read their true orientations.
  std::ifstream in(dir + "/session.json");
  auto j = nlohmann::json::parse(in);
  auto gt = j["ground_truth"]["q"];
  double qa[4], qbTrue[4];
  for (int k = 0; k < 4; ++k) {
    qa[k] = gt[0][k];
    qbTrue[k] = gt[1][k];
  }
  // A drifted prediction: 6 degrees of yaw error.
  os::Quat drift(Eigen::AngleAxisd(os::deg2rad(6.0), os::Vec3::UnitZ()));
  os::Quat pred = drift * os::Quat(qbTrue[0], qbTrue[1], qbTrue[2], qbTrue[3]);
  double qin[4] = {pred.w(), pred.x(), pred.y(), pred.z()}, qout[4];
  double f = j["camera"]["focal_px"];
  int n = os_register_pair((dir + "/frames/0001.jpg").c_str(), qa, (dir + "/frames/0002.jpg").c_str(), qin, 900, 1200,
                           f, 10.0, qout);
  CHECK(n >= 25);
  os::Quat got(qout[0], qout[1], qout[2], qout[3]), want(qbTrue[0], qbTrue[1], qbTrue[2], qbTrue[3]);
  double err = os::rad2deg(got.angularDistance(want));
  std::fprintf(stderr, "  %d inliers, error %.3f deg\n", n, err);
  CHECK(err < 0.1);
  std::filesystem::remove_all(dir);
}

// Three shots of the same view (a manual shutter pressed without turning, or an
// emulator whose camera cannot move): no rotation between frames leaves the focal
// length unobservable, and the bundle once ran it off to 8e9 px and failed in
// cv::resize. The stitch must keep the camera's focal and succeed.
TEST(frames_without_rotation_keep_the_focal_length) {
  std::string scene = std::string(OPENSPHERE_TESTDATA) + "/scenes/canary_wharf.jpg";
  if (!std::filesystem::exists(scene)) return;
  std::string dir = std::filesystem::temp_directory_path().string() + "/opensphere_test_still";
  std::filesystem::remove_all(dir);
  CHECK(synthesizeForTest(scene, dir, 450, 600, 0.0, 0.0, 7) == 0);
  nlohmann::json j;
  {
    std::ifstream in(dir + "/session.json");
    j = nlohmann::json::parse(in);
  }
  cv::Mat first = cv::imread(dir + "/frames/0001.jpg");
  cv::RNG rng(42);
  auto frames = nlohmann::json::array();
  for (int k = 0; k < 3; ++k) {
    nlohmann::json f = j["frames"][0];
    char name[32];
    std::snprintf(name, sizeof name, "frames/still%d.jpg", k + 1);
    cv::Mat noisy;
    first.convertTo(noisy, CV_16S);
    cv::Mat n(noisy.size(), noisy.type());
    rng.fill(n, cv::RNG::NORMAL, 0, 3);
    noisy += n;
    noisy.convertTo(noisy, CV_8U);
    cv::imwrite(dir + "/" + name, noisy);
    f["file"] = name;
    f["t_ns"] = (int64_t)f.value("t_ns", (int64_t)0) + k * 2000000000LL;
    frames.push_back(f);
  }
  j["frames"] = frames;
  j.erase("ground_truth");
  {
    std::ofstream out(dir + "/session.json");
    out << j.dump();
  }
  os_stitch_options o;
  os_default_stitch_options(&o);
  o.output_width = 1024;
  std::string report(1 << 20, '\0');
  int rc = os_stitch(dir.c_str(), (dir + "/pano.jpg").c_str(), &o, nullptr, nullptr, report.data(), (int)report.size());
  auto r = nlohmann::json::parse(report.c_str());
  std::fprintf(stderr, "  rc %d, focal %.1f (camera %.1f)\n", rc, (double)r["intrinsics"]["focal_px"],
               (double)r["intrinsics"]["focal_px_initial"]);
  CHECK(rc == OS_OK);
  CHECK(std::abs((double)r["intrinsics"]["focal_px"] / (double)r["intrinsics"]["focal_px_initial"] - 1) < 0.02);
  std::filesystem::remove_all(dir);
}

#include "seams.h"

// Two frames whose eroded footprints share a single canvas pixel: the
// graph-cut band is that pixel alone, with no edges between band pixels.
// OpenCV's GCGraph::maxFlow asserts on an edgeless graph (seen on a phone:
// "!edges.empty() in function 'maxFlow'").
TEST(seams_survive_a_one_pixel_overlap) {
  os::Canvas c = os::Canvas::cap(true, 64, 0.7);
  auto frame = [](cv::Rect roi, cv::Rect covered, float dist) {
    os::Warped w;
    w.fp.roi = roi;
    w.img = cv::Mat(roi.size(), CV_32FC3, cv::Scalar(0.3f, 0.4f, 0.5f));
    w.mask = cv::Mat::zeros(roi.size(), CV_8U);
    w.mask(covered - roi.tl()).setTo(255);
    w.edgeDist = cv::Mat(roi.size(), CV_32F, cv::Scalar(dist));
    return w;
  };
  // A: columns 0..32, every row. Eroded: columns 1..31.
  os::Warped a = frame({0, 0, 33, 64}, {0, 0, 33, 64}, 10.f);
  // B: columns 30..63, rows 10..12 only. Eroded: row 11, columns 31..62.
  os::Warped b = frame({30, 0, 34, 64}, {30, 10, 34, 3}, 5.f);
  cv::Mat labels = os::findSeams({&a, &b}, c, true);
  CHECK(labels.at<uint16_t>(11, 20) == 0);
  CHECK(labels.at<uint16_t>(11, 40) == 1);
  CHECK(labels.at<uint16_t>(11, 31) == 0 || labels.at<uint16_t>(11, 31) == 1);
}

// A capture that covers part of the circle (the Pixel session of 2026-11-07:
// five horizon frames, three above, one below). The crop used to keep rows
// covered at least 90 % as fully as the best row; near the zenith the upper
// frames stretch widest, so it kept a 316 px band of ceiling out of 4096.
TEST(partial_circle_keeps_everything_that_was_covered) {
  std::string scene = std::string(OPENSPHERE_TESTDATA) + "/scenes/canary_wharf.jpg";
  if (!std::filesystem::exists(scene)) return;
  std::string dir = std::filesystem::temp_directory_path().string() + "/opensphere_test_partial";
  std::filesystem::remove_all(dir);
  CHECK(synthesizeForTest(scene, dir, 450, 600, 0.5, 0.0, 5) == 0);
  nlohmann::json j;
  {
    std::ifstream in(dir + "/session.json");
    j = nlohmann::json::parse(in);
  }
  // Plan version 2 for 54 x 68 deg: up row 1-9 (40 deg apart), horizon 10-19 (36 deg), down row 20-28.
  // Keep yaw -40..40 above, -72..72 at the horizon, 0 below: about 200 deg of the circle.
  const std::set<int> keep = {4, 5, 6, 10, 11, 12, 18, 19, 24};
  auto frames = nlohmann::json::array();
  for (auto& f : j["frames"])
    if (f.contains("target") && keep.count((int)f["target"])) frames.push_back(f);
  CHECK(frames.size() == keep.size());
  j["frames"] = frames;
  j.erase("ground_truth");
  {
    std::ofstream out(dir + "/session.json");
    out << j.dump();
  }
  os_stitch_options o;
  os_default_stitch_options(&o);
  o.output_width = 2048;
  std::string report(1 << 20, '\0');
  int rc = os_stitch(dir.c_str(), (dir + "/pano.jpg").c_str(), &o, nullptr, nullptr, report.data(), (int)report.size());
  CHECK(rc == OS_OK);
  auto r = nlohmann::json::parse(report.c_str());
  const auto& out = r["output"];
  int H = out["height"], W = out["width"];
  int top = out["cropped_top"], h = out["cropped_height"], w = out["cropped_width"];
  std::fprintf(stderr, "  crop %dx%d at top %d of %dx%d\n", w, h, top, W, H);
  CHECK(r["partial_circle"] == true);
  CHECK(h > 0.75 * H);           // about +80 to -80 deg
  CHECK(w > 0.4 * W && w < 0.8 * W);  // about 150 to 250 deg of the circle
  // Outside the coverage the panorama is black, not the blend's blur.
  cv::Mat pano = cv::imread(dir + "/pano.jpg");
  CHECK(!pano.empty());
  if (!pano.empty()) {
    cv::Vec3b corner = pano.at<cv::Vec3b>(2, 2);
    CHECK(corner[0] + corner[1] + corner[2] < 20);
  }
  std::filesystem::remove_all(dir);
}
