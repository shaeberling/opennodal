// The C API: thin wrappers over the C++ core.
#include "opensphere/opensphere.h"

#include <cstring>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/core/utility.hpp>
#include <opencv2/imgproc.hpp>
#include <algorithm>
#include <cmath>
#include <string>
#include <vector>

#include "cube.h"
#include "feature_extractor.h"
#include "planner.h"
#include "sim.h"
#include "stitcher.h"

using namespace os;

const char* os_version(void) { return OPENSPHERE_VERSION; }

int os_plan_targets(double hfov_deg, double vfov_deg, double overlap, int zenith_shots,
                    int nadir_shots, os_target* out, int max_out) {
  auto t = planTargets(hfov_deg, vfov_deg, overlap, zenith_shots, nadir_shots);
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
  cv::Mat eq = cv::imread(equirect_path, cv::IMREAD_COLOR);
  if (eq.empty()) return OS_ERR_IO;
  for (int f = 0; f < 6; ++f) {
    cv::Mat face = equirectToCubeFace(eq, f, face_size);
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
