// End-to-end on a synthetic capture (needs testdata/scenes from scripts/fetch-testdata.sh).
#include <filesystem>
#include <fstream>
#include <json.hpp>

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
