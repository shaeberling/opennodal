// The C API: thin wrappers over the C++ core.
#include "opennodal/opennodal.h"

#include <cstring>
#include <fstream>
#include <iterator>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/core/utility.hpp>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <cmath>
#include <string>
#include <vector>

#include "cube.h"
#include "feature_extractor.h"
#include "matching.h"
#include "parallax.h"
#include "metadata.h"
#include "pipeline.h"
#include "rotation_solver.h"
#include "planner.h"
#include "sim.h"
#include "stitcher.h"

using namespace os;

const char* os_version(void) { return OPENNODAL_VERSION; }

int os_plan_targets(double hfov_deg, double vfov_deg, double overlap, int zenith_shots,
                    int nadir_shots, os_target* out, int max_out) {
  return os_plan_targets_v(OS_PLAN_VERSION, hfov_deg, vfov_deg, overlap, zenith_shots, nadir_shots, out, max_out);
}

int os_plan_targets_v(int version, double hfov_deg, double vfov_deg, double overlap, int zenith_shots,
                      int nadir_shots, os_target* out, int max_out) {
  static_assert(OS_PLAN_VERSION == kPlanVersion, "the C API and the planner name the same version");
  auto t = planTargets(hfov_deg, vfov_deg, overlap, zenith_shots, nadir_shots, std::clamp(version, 1, kPlanVersion));
  for (int i = 0; i < (int)t.size() && i < max_out && out; ++i) {
    out[i].yaw_deg = t[i].yaw_deg;
    out[i].pitch_deg = t[i].pitch_deg;
    out[i].row = t[i].row;
    out[i].index_in_row = t[i].index_in_row;
  }
  return (int)t.size();
}

void os_default_stitch_options(os_stitch_options* o) {
  if (!o) return;
  std::memset(o, 0, sizeof(*o));
  o->output_width = 8192;
  o->preview = 0;
  o->recenter_yaw = 1;
  o->use_imu_prior = 1;
  o->seam_mode = 0;
  o->photometric = 1;
  o->blend_bands = 0;
  o->pole_blend = 1;
  o->fill_nadir = 1;
  o->jpeg_quality = 92;
  o->num_threads = 0;
  o->max_registration_pixels = 1200000;
  o->software = nullptr;
  o->debug_dir = nullptr;
  o->reuse_alignment = 1;
  o->deghost = 1;
  o->high_quality = 0;
}

int os_stitch(const char* session_dir, const char* output_path, const os_stitch_options* opts,
              os_progress_cb progress, void* user, char* report_json, int report_capacity) {
  os_stitch_options o;
  if (opts) o = *opts; else os_default_stitch_options(&o);
  std::string report;
  int rc = OS_ERR_ARGS;
  if (session_dir && output_path) {
    rc = stitchSession(session_dir, output_path, o, [&](double f, const char* stage) {
      return progress ? progress(user, f, stage) != 0 : false;
    }, report);
  } else {
    report = "{\"ok\":false,\"error\":\"missing session_dir or output_path\"}";
  }
  if (report_json && report_capacity > 0) {
    size_t n = std::min((size_t)report_capacity - 1, report.size());
    std::memcpy(report_json, report.data(), n);
    report_json[n] = 0;
  }
  return rc;
}

struct os_sim {
  SimScene scene;
  os_sim_options opts;
};

os_sim* os_sim_open(const char* path, const os_sim_options* opts) {
  if (!path || !opts || opts->width <= 0 || opts->height <= 0) return nullptr;
  auto* s = new os_sim();
  s->opts = *opts;
  if (!s->scene.load(path)) {
    delete s;
    return nullptr;
  }
  return s;
}

void os_sim_close(os_sim* s) { delete s; }

static SimRenderParams simParams(const os_sim* s, int w, int h, double exposure, bool full) {
  SimRenderParams p;
  p.size = cv::Size(w, h);
  double hfov = deg2rad(s->opts.hfov_deg > 0 ? s->opts.hfov_deg : 54.0);
  p.K.f = (w / 2.0) / std::tan(hfov / 2);
  p.K.cx = w / 2.0 - 0.5;
  p.K.cy = h / 2.0 - 0.5;
  p.exposure = exposure > 0 ? exposure : 1.0;
  p.vignette_a = s->opts.vignetting;
  p.vignette_b = s->opts.vignetting * 0.5;
  p.noise_sigma = full ? s->opts.noise_sigma : 0.0;
  p.cubic = full;
  return p;
}

int os_sim_render_rgba(os_sim* s, const double q[4], double exposure, int width, int height,
                       uint8_t* rgba_out) {
  if (!s || !q || !rgba_out || width <= 0 || height <= 0) return OS_ERR_ARGS;
  Quat qq(q[0], q[1], q[2], q[3]);
  cv::Mat bgr = s->scene.render(worldFromCamera(qq), simParams(s, width, height, exposure, false));
  cv::Mat rgba(height, width, CV_8UC4, rgba_out);
  cv::cvtColor(bgr, rgba, cv::COLOR_BGR2RGBA);
  return OS_OK;
}

int os_sim_capture_jpeg(os_sim* s, const double q[4], double exposure, const char* jpeg_path) {
  if (!s || !q || !jpeg_path) return OS_ERR_ARGS;
  Quat qq(q[0], q[1], q[2], q[3]);
  cv::Mat bgr = s->scene.render(worldFromCamera(qq),
                                simParams(s, s->opts.width, s->opts.height, exposure, true));
  int quality = s->opts.jpeg_quality > 0 ? s->opts.jpeg_quality : 92;
  return cv::imwrite(jpeg_path, bgr, {cv::IMWRITE_JPEG_QUALITY, quality}) ? OS_OK : OS_ERR_IO;
}

int os_equirect_to_cube(const char* equirect_path, int face_size, const char* out_prefix) {
  if (!equirect_path || !out_prefix || face_size <= 0) return OS_ERR_ARGS;
  std::vector<uint8_t> bytes;
  {
    std::ifstream in(equirect_path, std::ios::binary);
    if (!in) return OS_ERR_IO;
    bytes.assign(std::istreambuf_iterator<char>(in), std::istreambuf_iterator<char>());
  }
  cv::Mat eq = cv::imdecode(bytes, cv::IMREAD_COLOR);
  if (eq.empty()) return OS_ERR_IO;
  // A partial sphere is placed where its GPano crop says, not stretched over
  // the whole sphere; the directions it does not cover stay black.
  EquirectArea area = EquirectArea::whole(eq);
  PanoMetadata crop;
  if (readGPanoCrop(bytes, crop)) {
    const double sx = eq.cols / (double)crop.croppedWidth, sy = eq.rows / (double)crop.croppedHeight;
    area = {crop.fullWidth * sx, crop.fullHeight * sy, crop.croppedLeft * sx, crop.croppedTop * sy};
  }
  for (int f = 0; f < 6; ++f) {
    cv::Mat face = equirectToCubeFace(eq, f, face_size, area);
    std::string p = std::string(out_prefix) + kCubeFaceNames[f] + ".jpg";
    if (!cv::imwrite(p, face, {cv::IMWRITE_JPEG_QUALITY, 88})) return OS_ERR_IO;
  }
  return OS_OK;
}

int os_prepare_frame(const char* frame_path, int width, int height, const os_stitch_options* opts) {
  if (!frame_path || width <= 0 || height <= 0) return OS_ERR_ARGS;
  os_stitch_options o;
  if (opts) o = *opts; else os_default_stitch_options(&o);
  const double maxRegPx = o.max_registration_pixels > 0 ? o.max_registration_pixels : 1200000;
  const double regScale = std::min(1.0, std::sqrt(maxRegPx / ((double)width * height)));
  FrameFeatures ff;
  const int prevThreads = cv::getNumThreads();
  if (o.num_threads > 0) cv::setNumThreads(o.num_threads);
  int rc;
  try {
    rc = frameFeatures(frame_path, cv::Size(width, height), regScale, ff, true) ? OS_OK : OS_ERR_IO;
  } catch (...) {
    rc = OS_ERR_INTERNAL;
  }
  if (o.num_threads > 0) cv::setNumThreads(prevThreads);
  return rc;
}

int os_register_pair(const char* frame_a, const double q_a[4], const char* frame_b, const double q_b_in[4],
                     int width, int height, double focal_px, double window_deg, double q_b_out[4]) {
  if (!q_b_out) return OS_ERR_ARGS;
  os_registration r;
  int n = os_register_pair_ex(frame_a, q_a, frame_b, q_b_in, width, height, focal_px, window_deg, &r);
  if (n > 0) std::copy(r.q_b, r.q_b + 4, q_b_out);
  return n;
}

int os_register_pair_ex(const char* frame_a, const double q_a[4], const char* frame_b, const double q_b_in[4],
                        int width, int height, double focal_px, double window_deg, os_registration* out) {
  if (!frame_a || !frame_b || !q_a || !q_b_in || !out || width <= 0 || height <= 0 || focal_px <= 0)
    return OS_ERR_ARGS;
  std::memset(out, 0, sizeof(*out));
  out->q_b[0] = 1;
  try {
    os_stitch_options o;
    os_default_stitch_options(&o);
    const cv::Size full(width, height);
    const double regScale = std::min(1.0, std::sqrt(o.max_registration_pixels / ((double)width * height)));
    Intrinsics K;
    K.f = focal_px;
    K.cx = (width - 1) / 2.0;
    K.cy = (height - 1) / 2.0;
    RegFrame A, B;
    for (auto [path, F] : {std::make_pair(frame_a, &A), std::make_pair(frame_b, &B)}) {
      FrameFeatures ff;
      if (!frameFeatures(path, full, regScale, ff, true)) return OS_ERR_IO;
      F->fullSize = full;
      F->desc = ff.desc;
      for (const auto& p : ff.pts) {
        F->pts.emplace_back(p.x, p.y);
        F->rays.push_back(K.unproject(p.x, p.y));
      }
    }
    const Mat3 Ra = worldFromCamera(Quat(q_a[0], q_a[1], q_a[2], q_a[3]));
    const Mat3 Rb = worldFromCamera(Quat(q_b_in[0], q_b_in[1], q_b_in[2], q_b_in[3]));
    const Mat3 pred = Rb.transpose() * Ra;  // camera b from camera a
    const double window = deg2rad(std::clamp(window_deg, 1.0, 60.0));
    const double thr = 2.5 / (K.f * regScale);
    auto solve = [&](const std::vector<std::pair<int, int>>& m) {
      std::vector<Vec3> a(m.size()), b(m.size());
      for (size_t k = 0; k < m.size(); ++k) {
        a[k] = A.rays[m[k].first];
        b[k] = B.rays[m[k].second];
      }
      return ransacRotation(a, b, thr, 0.999, 1000, 77);
    };
    auto strong = [](const RotationRansacResult& r, size_t n) {
      return r.inliers.size() >= 25 && r.inliers.size() > 8 + 0.3 * n;
    };
    RotationRansacResult best;
    auto m = matchGuided(A, B, pred, K, window, 0.85);
    bool ok = false;
    if (m.size() >= 8) {
      best = solve(m);
      ok = strong(best, m.size());
    }
    if (!ok) {
      auto mg = matchGlobal(A, B, 0.8);
      if (mg.size() >= 8) {
        auto rg = solve(mg);
        if (strong(rg, mg.size()) && angleBetween(rg.R, pred) < window + deg2rad(5)) {
          best = rg;
          m = std::move(mg);
          ok = true;
        }
      }
    }
    out->matches = (int)m.size();
    // Parallax shows as matches the rotation leaves behind, all along one
    // baseline's epipolar lines. With much of it the rotation alone may not
    // register the pair at all, so measure it whether or not it did.
    if (m.size() >= 20) {
      std::vector<Vec3> ra(m.size()), rb(m.size());
      for (size_t k = 0; k < m.size(); ++k) {
        ra[k] = A.rays[m[k].first];
        rb[k] = B.rays[m[k].second];
      }
      // Against the best rotation, or the prediction when no rotation explains much.
      const Mat3& ref = best.inliers.size() >= 8 ? best.R : pred;
      ParallaxEstimate p = measureParallax(ra, rb, ref, thr, std::min(window, deg2rad(8)));
      out->parallax_deg = rad2deg(p.magnitudeRad);
      out->parallax_matches = p.moving;
    }
    if (!ok) return 0;
    // R_b = R_a * R_ba^T, with R_ba = R_b^T R_a.
    Quat qb = worldFromDevice(Ra * best.R.transpose());
    out->q_b[0] = qb.w();
    out->q_b[1] = qb.x();
    out->q_b[2] = qb.y();
    out->q_b[3] = qb.z();
    out->inliers = (int)best.inliers.size();
    return out->inliers;
  } catch (...) {
    return OS_ERR_INTERNAL;
  }
}

int os_measure_focal(const uint8_t* gray_a, const double q_a[4], const uint8_t* gray_b, const double q_b[4],
                     int width, int height, double focal_px, double* scale) {
  if (!gray_a || !gray_b || !q_a || !q_b || !scale || width <= 0 || height <= 0 || focal_px <= 0) return OS_ERR_ARGS;
  *scale = 1;
  try {
    const Vec2 c((width - 1) / 2.0, (height - 1) / 2.0);
    auto sift = createSiftExtractor(1500);
    RegFrame A, B;
    for (auto [gray, F] : {std::make_pair(gray_a, &A), std::make_pair(gray_b, &B)}) {
      std::vector<cv::KeyPoint> kps;
      sift->detect(cv::Mat(height, width, CV_8UC1, const_cast<uint8_t*>(gray)), kps, F->desc);
      F->fullSize = cv::Size(width, height);
      for (const auto& k : kps) F->pts.emplace_back(k.pt.x, k.pt.y);
    }
    if (A.pts.size() < 20 || B.pts.size() < 20) return 0;
    const auto m = matchGlobal(A, B, 0.75);
    if (m.size() < 20) return 0;
    const Mat3 Rba = worldFromCamera(Quat(q_b[0], q_b[1], q_b[2], q_b[3])).transpose() *
                     worldFromCamera(Quat(q_a[0], q_a[1], q_a[2], q_a[3]));
    // The focal length most matches agree on, each voting by how near the turn
    // puts it to its partner. Not a mean: wrong matches and near things that
    // moved by parallax then have no say.
    const double sigma = 0.004 * std::max(width, height);
    auto votes = [&](double f, int* close) {
      double sum = 0;
      if (close) *close = 0;
      for (auto [i, j] : m) {
        const Vec2 a = A.pts[i] - c, b = B.pts[j] - c;
        const Vec3 p = Rba * Vec3(a.x() / f, a.y() / f, 1);
        if (p.z() <= 0.1) continue;
        const double e2 = (Vec2(p.x() / p.z(), p.y() / p.z()) * f - b).squaredNorm() / (sigma * sigma);
        sum += std::exp(-0.5 * e2);
        if (close && e2 < 9) ++*close;
      }
      return sum;
    };
    const double lo = 0.6, hi = 1.9, step = 1.005;
    double best = 1, bestVotes = -1;
    for (double s = lo; s <= hi; s *= step) {
      const double v = votes(s * focal_px, nullptr);
      if (v > bestVotes) {
        bestVotes = v;
        best = s;
      }
    }
    // At the end of the range the real one lies beyond it, or there is none (no turn).
    if (best < lo * 1.03 || best > hi / 1.03) return 0;
    int close = 0;
    votes(best * focal_px, &close);
    if (close < 15 || close < 0.35 * m.size()) return 0;
    *scale = best;
    return close;
  } catch (...) {
    return OS_ERR_INTERNAL;
  }
}
