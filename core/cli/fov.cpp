// opennodal fov: the reported field of view checked (os_measure_focal) on a
// recorded session, for tuning what the app measures before a capture.
#include <algorithm>
#include <cstdio>
#include <string>
#include <vector>

#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "geometry.h"
#include "opennodal/opennodal.h"
#include "session.h"

using namespace os;

int cmdFov(int argc, char** argv) {
  if (argc < 1) {
    fprintf(stderr, "usage: opennodal fov <session_dir>\n");
    return 2;
  }
  Session s;
  std::string err;
  if (!loadSession(argv[0], s, err)) {
    fprintf(stderr, "%s\n", err.c_str());
    return 1;
  }
  const int h = 640, w = (int)std::lround((double)h * s.width / s.height);
  const double f = s.focal_px * h / s.height;
  std::vector<cv::Mat> gray;
  for (const auto& fr : s.frames) {
    cv::Mat im = cv::imread(s.dir + "/" + fr.file, cv::IMREAD_GRAYSCALE), g;
    if (im.empty()) return 1;
    cv::resize(im, g, cv::Size(w, h), 0, 0, cv::INTER_AREA);
    gray.push_back(g);
  }
  std::vector<double> scales;
  int tried = 0;
  for (size_t b = 1; b < gray.size(); ++b)
    for (size_t a = b < 3 ? 0 : b - 3; a < b; ++a) {
      const auto &qa = s.frames[a].q, &qb = s.frames[b].q;
      const double sep = rad2deg(angleBetween(Vec3(worldFromCamera(qa).col(2)), Vec3(worldFromCamera(qb).col(2))));
      if (sep < 5 || sep > 45) continue;
      ++tried;
      const double A[4] = {qa.w(), qa.x(), qa.y(), qa.z()}, B[4] = {qb.w(), qb.x(), qb.y(), qb.z()};
      double scale;
      const int n = os_measure_focal(gray[a].data, A, gray[b].data, B, w, h, f, &scale);
      if (n <= 0) continue;
      scales.push_back(scale);
      printf("%2zu vs %2zu  turned %4.1f deg  scale %.3f  (%d matches)\n", b + 1, a + 1, sep, scale, n);
    }
  if (scales.empty()) {
    printf("no pair could tell\n");
    return 1;
  }
  std::sort(scales.begin(), scales.end());
  auto at = [&](double p) { return scales[(size_t)(p * (scales.size() - 1) + 0.5)]; };
  const double hf = 2 * rad2deg(std::atan(w / 2.0 / f)), hm = 2 * rad2deg(std::atan(w / 2.0 / (f * at(0.5))));
  printf("scale %.3f (quartiles %.3f to %.3f, %zu of %d pairs): reported %.1f deg wide, measured %.1f\n", at(0.5), at(0.25),
         at(0.75), scales.size(), tried, hf, hm);
  return 0;
}
