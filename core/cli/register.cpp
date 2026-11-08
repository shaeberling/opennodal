// opensphere register: the capture-time registration (os_register_pair_ex) on a
// recorded session, for tuning what the app measures while it captures.
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

#include <opencv2/imgcodecs.hpp>

#include "geometry.h"
#include "opensphere/opensphere.h"
#include "session.h"

using namespace os;

static void one(const Session& s, int a, int b, double window) {
  const auto& fa = s.frames[a];
  const auto& fb = s.frames[b];
  double qa[4] = {fa.q.w(), fa.q.x(), fa.q.y(), fa.q.z()};
  double qb[4] = {fb.q.w(), fb.q.x(), fb.q.y(), fb.q.z()};
  os_registration r;
  // Regression sessions keep their frames smaller than session.json says.
  static int w = 0, h = 0;
  static double f = 0;
  if (w == 0) {
    cv::Mat im = cv::imread(s.dir + "/" + fa.file);
    w = s.width, h = s.height, f = s.focal_px;
    if (!im.empty()) {
      int iw = std::min(im.cols, im.rows), ih = std::max(im.cols, im.rows);
      if (iw != w) {
        f *= (double)iw / w;
        w = iw;
        h = ih;
      }
    }
  }
  int n = os_register_pair_ex((s.dir + "/" + fa.file).c_str(), qa, (s.dir + "/" + fb.file).c_str(), qb, w, h, f, window,
                              &r);
  double sep = rad2deg(angleBetween(Vec3(worldFromCamera(fa.q).col(2)), Vec3(worldFromCamera(fb.q).col(2))));
  double off = 0;
  if (n > 0) off = rad2deg(angleBetween(worldFromCamera(fb.q), worldFromCamera(Quat(r.q_b[0], r.q_b[1], r.q_b[2], r.q_b[3]))));
  printf("%2d vs %2d  sep %5.1f  matches %4d  inliers %4d  imu off %5.2f  parallax %5.2f deg (%d matches)\n", b + 1, a + 1,
         sep, r.matches, n, off, r.parallax_deg, r.parallax_matches);
}

int cmdRegister(int argc, char** argv) {
  if (argc < 1) {
    fprintf(stderr, "usage: opensphere register <session_dir> [a b] [--window deg]\n");
    return 2;
  }
  Session s;
  std::string err;
  if (!loadSession(argv[0], s, err)) {
    fprintf(stderr, "%s\n", err.c_str());
    return 1;
  }
  double window = 10;
  std::vector<int> nums;
  for (int i = 1; i < argc; ++i) {
    std::string a = argv[i];
    if (a == "--window" && i + 1 < argc) window = atof(argv[++i]);
    else nums.push_back(atoi(argv[i]) - 1);
  }
  const int N = (int)s.frames.size();
  if (nums.size() == 2) {
    if (nums[0] < 0 || nums[1] < 0 || nums[0] >= N || nums[1] >= N) return 2;
    one(s, nums[0], nums[1], window);
    return 0;
  }
  // Every frame against its nearest earlier one, as the app does.
  for (int b = 1; b < N; ++b) {
    int best = -1;
    double bestSep = 1e9;
    for (int a = 0; a < b; ++a) {
      double sep = angleBetween(Vec3(worldFromCamera(s.frames[a].q).col(2)), Vec3(worldFromCamera(s.frames[b].q).col(2)));
      if (sep < bestSep) {
        bestSep = sep;
        best = a;
      }
    }
    one(s, best, b, window);
  }
  return 0;
}
