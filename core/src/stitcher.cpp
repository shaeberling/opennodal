#include "stitcher.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <fstream>
#include <Eigen/Eigenvalues>
#include <Eigen/SVD>
#include <json.hpp>
#include <map>
#include <memory>
#include <mutex>
#include <numeric>
#include <set>
#include <opencv2/core/utility.hpp>
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>

#include "blend.h"
#include "bundle.h"
#include "color.h"
#include "feature_extractor.h"
#include "matching.h"
#include "memory.h"
#include "metadata.h"
#include "photometric.h"
#include "deghost.h"
#include "pipeline.h"
#include "poles.h"
#include "rotation_solver.h"
#include "seams.h"
#include "session.h"
#include "warp.h"

namespace os {

using nlohmann::json;

namespace {

using Clock = std::chrono::steady_clock;

struct Cancelled {};

class Progress {
 public:
  explicit Progress(const ProgressFn& fn) : fn_(fn) {}
  void operator()(double f, const char* stage) {
    if (fn_ && fn_(std::clamp(f, 0.0, 1.0), stage)) throw Cancelled();
  }

 private:
  const ProgressFn& fn_;
};

Intrinsics scaled(const Intrinsics& K, double s) {
  Intrinsics k = K;
  k.f = K.f * s;
  k.cx = (K.cx + 0.5) * s - 0.5;
  k.cy = (K.cy + 0.5) * s - 0.5;
  return k;
}

int reducedFlag(double scale, bool gray, int& factor) {
  factor = 1;
  if (scale <= 0.125) factor = 8;
  else if (scale <= 0.25) factor = 4;
  else if (scale <= 0.5) factor = 2;
  if (gray) return factor == 8 ? cv::IMREAD_REDUCED_GRAYSCALE_8
                     : factor == 4 ? cv::IMREAD_REDUCED_GRAYSCALE_4
                     : factor == 2 ? cv::IMREAD_REDUCED_GRAYSCALE_2
                                   : cv::IMREAD_GRAYSCALE;
  return factor == 8 ? cv::IMREAD_REDUCED_COLOR_8
       : factor == 4 ? cv::IMREAD_REDUCED_COLOR_4
       : factor == 2 ? cv::IMREAD_REDUCED_COLOR_2
                     : cv::IMREAD_COLOR;
}

// Loads frame `path` at roughly `scale` of the session's full size, returning
// the image at exactly round(full * scale).
cv::Mat loadScaled(const std::string& path, cv::Size full, double scale, bool gray) {
  int factor;
  cv::Mat img = cv::imread(path, reducedFlag(scale, gray, factor));
  if (img.empty()) return img;
  cv::Size want((int)std::lround(full.width * scale), (int)std::lround(full.height * scale));
  if (img.size() != want) {
    cv::Mat r;
    cv::resize(img, r, want, 0, 0, scale < 1.0 / factor ? cv::INTER_AREA : cv::INTER_LINEAR);
    img = r;
  }
  return img;
}

Mat3 rotationTaking(const Vec3& from, const Vec3& to) {
  return Quat::FromTwoVectors(from.normalized(), to.normalized()).toRotationMatrix();
}

std::string nowIso() {
  std::time_t t = std::time(nullptr);
  char buf[32];
  std::strftime(buf, sizeof buf, "%Y-%m-%dT%H:%M:%SZ", std::gmtime(&t));
  return buf;
}

// ---------------------------------------------------------------- alignment cache

json alignmentKey(const Session& S, const os_stitch_options& o) {
  json frames = json::array();
  for (const auto& f : S.frames) frames.push_back({f.file, f.q.w(), f.q.x(), f.q.y(), f.q.z()});
  // Bump "version" whenever registration or calibration changes: an alignment
  // from an older core is otherwise reused as is (v1: before drift modelling and
  // the focal-length guard; v2: before failed pairs were retried and flow joined
  // the bundle; v3: before a badly fitting frame could be held by gravity).
  return {{"version", 4}, {"width", S.width}, {"height", S.height}, {"focal_px", S.focal_px},
          {"cx", S.cx}, {"cy", S.cy}, {"imu", o.use_imu_prior != 0}, {"photometric", o.photometric != 0},
          {"deghost", o.deghost != 0},
          {"recenter_yaw", o.recenter_yaw != 0}, {"frames", frames}};
}

static json mat3Json(const Mat3& R) {
  json a = json::array();
  for (int r = 0; r < 3; ++r)
    for (int c = 0; c < 3; ++c) a.push_back(R(r, c));
  return a;
}
static Mat3 mat3From(const json& a) {
  Mat3 R;
  for (int r = 0; r < 3; ++r)
    for (int c = 0; c < 3; ++c) R(r, c) = a.at(3 * r + c).get<double>();
  return R;
}

void saveAlignment(const std::string& dir, const json& key, const std::vector<RegFrame>& frames, const Intrinsics& K,
                   const std::vector<std::array<double, 3>>& corr, const double vig[3], const std::vector<bool>& include,
                   const Mat3& worldFromImu, const json& rep) {
  json fr = json::array();
  for (size_t i = 0; i < frames.size(); ++i)
    fr.push_back({{"R", mat3Json(frames[i].R)}, {"focal_scale", frames[i].focalScale},
                  {"corr", {corr[i][0], corr[i][1], corr[i][2]}}, {"include", (bool)include[i]}});
  json j = {{"key", key},
            {"K", {K.f, K.cx, K.cy, K.k1, K.k2}},
            {"vig", {vig[0], vig[1], vig[2]}},
            {"world_from_imu", mat3Json(worldFromImu)},
            {"frames", fr},
            {"report", rep}};
  std::string tmp = dir + "/alignment.json.tmp";
  {
    std::ofstream f(tmp);
    if (!f) return;
    f << j.dump();
  }
  std::rename(tmp.c_str(), (dir + "/alignment.json").c_str());
}

static double keyFocal(const json& key) { return key.at("focal_px").get<double>(); }

bool loadAlignment(const std::string& dir, const json& key, std::vector<RegFrame>& frames, Intrinsics& K,
                   std::vector<std::array<double, 3>>& corr, double vig[3], std::vector<bool>& include,
                   Mat3& worldFromImu, json& rep) {
  std::ifstream f(dir + "/alignment.json");
  if (!f) return false;
  try {
    json j = json::parse(f);
    if (j.at("key") != key) return false;
    const json& fr = j.at("frames");
    if (fr.size() != frames.size()) return false;
    const json& k = j.at("K");
    const double f = k[0];
    if (!(std::isfinite(f) && f > 0.5 * keyFocal(key) && f < 2.0 * keyFocal(key))) return false;
    K.f = k[0];
    K.cx = k[1];
    K.cy = k[2];
    K.k1 = k[3];
    K.k2 = k[4];
    for (int c = 0; c < 3; ++c) vig[c] = j["vig"][c];
    worldFromImu = mat3From(j.at("world_from_imu"));
    for (size_t i = 0; i < frames.size(); ++i) {
      frames[i].R = mat3From(fr[i].at("R"));
      frames[i].focalScale = fr[i].at("focal_scale");
      for (int c = 0; c < 3; ++c) corr[i][c] = fr[i]["corr"][c];
      include[i] = fr[i].at("include");
    }
    for (auto& [name, v] : j.at("report").items())
      if (name != "ok" && name != "error") rep[name] = v;
    return true;
  } catch (...) {
    return false;
  }
}

}  // namespace

int stitchSession(const std::string& dir, const std::string& outputPath, const os_stitch_options& o,
                  const ProgressFn& progressFn, std::string& reportJson) {
  json rep;
  rep["ok"] = false;
  // What stitched this, in every report, failed ones included.
  const std::string software = o.software ? o.software : std::string("OpenNodal ") + OPENNODAL_VERSION;
  rep["software"] = software;
  rep["core_version"] = OPENNODAL_VERSION;
  rep["high_quality"] = o.high_quality != 0 && o.preview == 0;
  auto fail = [&](int code, const std::string& msg) {
    rep["error"] = msg;
    reportJson = rep.dump();
    return code;
  };
  Progress progress(progressFn);
  std::map<std::string, double> timings;
  std::map<std::string, double> memoryMb;
  auto t0 = Clock::now();
  auto lap = [&](const char* name) {
    auto t = Clock::now();
    timings[name] = std::chrono::duration<double, std::milli>(t - t0).count();
    memoryMb[name] = residentBytes() / 1048576.0;
    memoryMb[std::string(name) + "_peak"] = peakResidentBytes() / 1048576.0;
    t0 = t;
  };
  const int prevThreads = cv::getNumThreads();
  if (o.num_threads > 0) cv::setNumThreads(o.num_threads);
  struct RestoreThreads {
    int n;
    ~RestoreThreads() { cv::setNumThreads(n); }
  } restore{prevThreads};

  try {
    Session S;
    std::string err;
    if (!loadSession(dir, S, err)) return fail(OS_ERR_SESSION, err);
    const int N = (int)S.frames.size();
    if (N < 2) return fail(OS_ERR_TOO_FEW_FRAMES, "need at least 2 frames");
    // The session's size comes from the camera format; trust the first frame
    // instead. A uniform scale difference just rescales the intrinsics; a
    // different shape means the frames are not what session.json describes.
    {
      cv::Mat first = cv::imread(dir + "/" + S.frames[0].file, cv::IMREAD_GRAYSCALE);
      if (first.empty()) return fail(OS_ERR_IO, "could not read " + S.frames[0].file);
      if (first.cols != S.width || first.rows != S.height) {
        double sx = (double)first.cols / S.width, sy = (double)first.rows / S.height;
        if (std::abs(sx / sy - 1) > 0.01)
          return fail(OS_ERR_SESSION, S.frames[0].file + " is " + std::to_string(first.cols) + "x" +
                                          std::to_string(first.rows) + " (upright) but session.json says " +
                                          std::to_string(S.width) + "x" + std::to_string(S.height));
        if (S.cx >= 0) S.cx = (S.cx + 0.5) * sx - 0.5;
        if (S.cy >= 0) S.cy = (S.cy + 0.5) * sy - 0.5;
        S.focal_px *= std::sqrt(sx * sy);
        rep["size_corrected"] = {{"session", {S.width, S.height}}, {"frames", {first.cols, first.rows}}};
        S.width = first.cols;
        S.height = first.rows;
      }
    }
    const cv::Size fullSize(S.width, S.height);
    const bool useImu = o.use_imu_prior != 0;
    const bool deghostOn = o.deghost != 0 && !getenv("OS_NO_DEGHOST");
    const bool preview = o.preview != 0;
    const bool hq = o.high_quality != 0 && !preview;

    Intrinsics K;
    K.f = S.focal_px;
    K.cx = S.cx >= 0 ? S.cx : (S.width - 1) / 2.0;
    K.cy = S.cy >= 0 ? S.cy : (S.height - 1) / 2.0;

    // Small colour copies for the photometric and seam stages (~0.3 MP).
    const double smallScale = std::min(1.0, std::sqrt(300000.0 / ((double)S.width * S.height)));
    std::vector<RegFrame> frames(N);
    std::vector<cv::Mat> small(N);
    std::vector<bool> include(N, true);
    std::vector<std::array<double, 3>> corr(N, {1.0, 1.0, 1.0});
    double vig[3] = {0, 0, 0};
    Mat3 worldFromImu = Mat3::Identity();
    for (int i = 0; i < N; ++i) {
      frames[i].index = i;
      frames[i].fullSize = fullSize;
      frames[i].R_imu = worldFromCamera(S.frames[i].q);
      frames[i].R = frames[i].R_imu;
    }

    // Registration through photometric calibration depend only on the frames,
    // so a second stitch of the same session (full resolution after the
    // preview) reuses what the first one found.
    const json alignKey = alignmentKey(S, o);
    auto align = [&]() -> int {
      // ---------------------------------------------------------------- register
      progress(0.0, "register");
      const double maxRegPx = o.max_registration_pixels > 0 ? o.max_registration_pixels : 1200000;
      const double regScale = std::min(1.0, std::sqrt(maxRegPx / ((double)S.width * S.height)));
      std::atomic<int> done{0}, loadErrors{0};
      std::atomic<bool> cancelled{false};
      std::mutex progressMutex;
      // SIFT upsamples its input 2x internally (~300 MB at 1.2 MP), so only a
      // couple of frames are registered at once; each still uses several threads.
      const int regParallel = std::max(1, std::min(2, cv::getNumThreads()));
      cv::parallel_for_(cv::Range(0, N), [&](const cv::Range& r) {
        for (int i = r.start; i < r.end; ++i) {
          if (cancelled) return;
          RegFrame& F = frames[i];
          F.index = i;
          F.fullSize = fullSize;
          F.R_imu = worldFromCamera(S.frames[i].q);
          F.R = F.R_imu;
          const std::string path = dir + "/" + S.frames[i].file;
          FrameFeatures ff;
          if (!frameFeatures(path, fullSize, regScale, ff, o.reuse_alignment != 0)) {
            ++loadErrors;
            continue;
          }
          small[i] = loadScaled(path, fullSize, smallScale, false);
          if (small[i].empty()) {
            ++loadErrors;
            continue;
          }
          F.desc = ff.desc;
          F.pts.reserve(ff.pts.size());
          for (const auto& pt : ff.pts) F.pts.emplace_back(pt.x, pt.y);
          int d = ++done;
          std::lock_guard<std::mutex> lk(progressMutex);
          if (progressFn && progressFn(0.30 * d / N, "register")) cancelled = true;
        }
      }, regParallel);
      if (cancelled) throw Cancelled();
      progress(0.30, "register");
      if (loadErrors > 0) return fail(OS_ERR_IO, "could not read " + std::to_string(loadErrors.load()) + " frame(s)");
      lap("register");

      // ---------------------------------------------------------------- match
      auto updateRays = [&](const Intrinsics& Kc) {
        for (auto& F : frames) {
          F.rays.resize(F.pts.size());
          for (size_t k = 0; k < F.pts.size(); ++k) F.rays[k] = Kc.unproject(F.pts[k].x(), F.pts[k].y());
        }
      };
      updateRays(K);
      for (auto& F : frames) F.downCam = F.R_imu.transpose() * Vec3(0, 0, -1);

      // Capture order, and the time between two shots.
      std::vector<int> order(N), rank(N);
      std::iota(order.begin(), order.end(), 0);
      bool haveTime = true;
      for (auto& f : S.frames) haveTime &= f.t_ns != 0;
      if (haveTime)
        std::stable_sort(order.begin(), order.end(), [&](int a, int b) { return S.frames[a].t_ns < S.frames[b].t_ns; });
      for (int k = 0; k < N; ++k) rank[order[k]] = k;
      auto dtSec = [&](int a, int b) {
        return haveTime ? std::abs((double)(S.frames[a].t_ns - S.frames[b].t_ns)) * 1e-9 : 3.0 * std::abs(rank[a] - rank[b]);
      };
      // A phone's yaw can drift by degrees per second (an uncalibrated gyro bias),
      // so the IMU is trusted for gravity and for short spans of time, never for
      // absolute yaw. Until the drift is measured, assume it can be this fast.
      const double kDriftAllowance = deg2rad(6.0);  // per second

      const double fReg = K.f * regScale;
      const double thr = 2.5 / fReg;  // ~2.5 px at registration scale
      std::vector<PairMatch> pairs;
      std::map<std::pair<int, int>, int> tries;  // how often each pair was matched for
      // Matches a list of pairs; predict(i, j) gives the expected camera-j-from-camera-i
      // rotation, the guided search window and how far a solution may stray from it.
      struct Prediction {
        Mat3 R_ji;
        double window, gate;
      };
      auto matchPairs = [&](const std::vector<std::pair<int, int>>& list,
                            const std::function<Prediction(int, int)>& predict, uint64_t seedBase) {
        std::mutex pairsMutex;
        cv::parallel_for_(cv::Range(0, (int)list.size()), [&](const cv::Range& r) {
          for (int c = r.start; c < r.end; ++c) {
            auto [i, j] = list[c];
            const RegFrame& A = frames[i];
            const RegFrame& B = frames[j];
            PairMatch pm;
            pm.i = i;
            pm.j = j;
            RotationRansacResult rr;
            std::vector<std::pair<int, int>> m;
            Prediction pr = useImu ? predict(i, j) : Prediction{Mat3::Identity(), 0, 1e9};
            auto solve = [&](const std::vector<std::pair<int, int>>& mm, double t) {
              std::vector<Vec3> a(mm.size()), b(mm.size());
              for (size_t k = 0; k < mm.size(); ++k) {
                a[k] = A.rays[mm[k].first];
                b[k] = B.rays[mm[k].second];
              }
              return ransacRotation(a, b, t, 0.999, 1000, seedBase + c);
            };
            auto strong = [](const RotationRansacResult& x, size_t n) {
              return x.inliers.size() >= 20 && x.inliers.size() > 8 + 0.3 * n;
            };
            bool good = false;
            if (useImu && pr.window > 0) {
              m = matchGuided(A, B, pr.R_ji, K, pr.window, 0.85);
              if (m.size() >= 8) {
                rr = solve(m, thr);
                good = strong(rr, m.size());
                if (!good && m.size() >= 20) {
                  // Parallax (the lens moved between shots) spreads the inliers: retry
                  // looser, and let bundle adjustment's robust loss find the compromise.
                  auto loose = solve(m, thr * 3);
                  if (strong(loose, m.size()) && angleBetween(loose.R, pr.R_ji) < pr.window + deg2rad(2)) {
                    rr = loose;
                    good = true;
                  }
                }
              }
            }
            if (!good) {
              auto mg = matchGlobal(A, B, 0.8);
              if (mg.size() >= 8) {
                auto rg = solve(mg, thr);
                bool g2 = strong(rg, mg.size());
                // An unguided solution far from the prediction is a repetitive-texture trap;
                // where the prediction is weak, demand more evidence instead.
                double dev = useImu ? angleBetween(rg.R, pr.R_ji) : 0;
                if (g2 && dev > pr.gate) g2 = false;
                if (g2 && dev > deg2rad(25) && rg.inliers.size() < 40) g2 = false;
                if (g2) {
                  m = mg;
                  rr = rg;
                  good = true;
                  pm.guided = false;
                }
              }
            }
            if (getenv("OS_PAIR_LOG")) {
              std::lock_guard<std::mutex> lk(pairsMutex);
              fprintf(stderr, "[pair] %2d-%2d overlap %.2f guided %d inliers %d good %d%s\n", i, j,
                      std::max(predictedOverlap(K, fullSize, pr.R_ji), predictedOverlap(K, fullSize, pr.R_ji.transpose())),
                      (int)m.size(), (int)rr.inliers.size(), (int)good, pm.guided ? "" : " (global)");
            }
            if (good) {
              pm.R_ji = rr.R;
              pm.candidates = (int)m.size();
              for (int k : rr.inliers) pm.inliers.push_back(m[k]);
              std::lock_guard<std::mutex> lk(pairsMutex);
              pairs.push_back(std::move(pm));
            }
          }
        });
        for (auto& p : list) ++tries[p];
        std::sort(pairs.begin(), pairs.end(), [](auto& a, auto& b) { return a.i != b.i ? a.i < b.i : a.j < b.j; });
      };
      auto overlapOf = [&](const Mat3& Ri, const Mat3& Rj) {
        Mat3 Rji = Rj.transpose() * Ri;
        return std::max(predictedOverlap(K, fullSize, Rji), predictedOverlap(K, fullSize, Rji.transpose()));
      };

      // Round 1: pairs the IMU says overlap, plus neighbours in capture order
      // (which drift cannot hide: consecutive shots are seconds apart).
      std::vector<std::pair<int, int>> candidates;
      for (int i = 0; i < N; ++i)
        for (int j = i + 1; j < N; ++j) {
          if (!useImu || std::abs(rank[i] - rank[j]) <= 2 || overlapOf(frames[i].R_imu, frames[j].R_imu) > 0.10)
            candidates.push_back({i, j});
        }
      matchPairs(candidates, [&](int i, int j) {
        double drift = kDriftAllowance * dtSec(i, j);
        return Prediction{frames[j].R_imu.transpose() * frames[i].R_imu, deg2rad(8.0),
                          std::min(kPi, deg2rad(15.0) + drift)};
      }, 1234);
      progress(0.38, "match");

      // ---------------------------------------------------------------- align
      // Initialise by a maximum spanning tree over inlier counts. The root keeps
      // its IMU orientation (right tilt, arbitrary yaw); frames no match reaches
      // hang off their nearest neighbour in time through the IMU.
      {
        std::vector<bool> in(N, false);
        std::vector<int> degree(N, 0);
        for (auto& pm : pairs) {
          degree[pm.i] += (int)pm.inliers.size();
          degree[pm.j] += (int)pm.inliers.size();
        }
        int root = (int)(std::max_element(degree.begin(), degree.end()) - degree.begin());
        in[root] = true;
        frames[root].R = useImu ? frames[root].R_imu : Mat3::Identity();
        for (int added = 1; added < N; ++added) {
          const PairMatch* best = nullptr;
          for (auto& pm : pairs)
            if (in[pm.i] != in[pm.j] && (!best || pm.inliers.size() > best->inliers.size())) best = &pm;
          if (!best) break;
          if (in[best->i]) {
            // R_j = R_i * R_ji^T  (R_ji = R_j^T R_i)
            frames[best->j].R = frames[best->i].R * best->R_ji.transpose();
            in[best->j] = true;
          } else {
            frames[best->i].R = frames[best->j].R * best->R_ji;
            in[best->i] = true;
          }
        }
        int connected = (int)std::count(in.begin(), in.end(), true);
        if (connected < 2 && !useImu) return fail(OS_ERR_INTERNAL, "no overlapping frames could be matched");
        if (useImu) {
          for (int i = 0; i < N; ++i) {
            if (in[i]) continue;
            int best = -1;
            for (int j = 0; j < N; ++j)
              if (in[j] && (best < 0 || dtSec(i, j) < dtSec(i, best))) best = j;
            if (best < 0) best = root;
            // R_i = R_best * (R_imu_best^T R_imu_i)
            frames[i].R = frames[best].R * frames[best].R_imu.transpose() * frames[i].R_imu;
          }
        } else {
          // Images only: frames not connected keep identity and are dropped from the output.
          for (int i = 0; i < N; ++i) frames[i].matched = in[i];
        }
        for (auto& pm : pairs) frames[pm.i].matched = frames[pm.j].matched = true;
        if (!useImu)
          for (int i = 0; i < N; ++i) frames[i].matched = frames[i].matched && in[i];
      }

      BundleOptions bo;
      bo.useImuPrior = false;
      bo.tiltPrior = useImu;
      bo.gaugeFrame = 0;
      {
        int best = 0, bestN = -1;
        std::vector<int> cnt(N, 0);
        for (auto& pm : pairs) cnt[pm.i] += (int)pm.inliers.size(), cnt[pm.j] += (int)pm.inliers.size();
        for (int i = 0; i < N; ++i)
          if (cnt[i] > bestN) best = i, bestN = cnt[i];
        bo.gaugeFrame = best;
      }
      auto setSequence = [&](double driftRadPerS) {
        bo.sequence.clear();
        bo.sequenceSigmaRad.clear();
        if (!useImu) return;
        for (int k = 0; k + 1 < N; ++k) {
          int a = order[k], b = order[k + 1];
          bo.sequence.push_back({a, b});
          bo.sequenceSigmaRad.push_back(deg2rad(0.5) + 1.5 * driftRadPerS * dtSec(a, b));
        }
      };
      setSequence(kDriftAllowance);
      bo.cauchyPx = 2.0 / regScale;
      // Debug knobs for experiments.
      if (getenv("OS_NO_FRAME_FOCAL")) bo.refineFrameFocal = false;
      if (getenv("OS_FIX_FOCAL")) bo.refineFocal = false;
      bo.refinePrincipalPoint = pairs.size() >= 8 && !getenv("OS_NO_PP");

      // The intrinsics are observable only through rotation: frames that all
      // look the same way (a manual shutter pressed without turning, an emulator
      // camera that cannot move) leave the focal length free, and the bundle once
      // ran it off to 1e9 px and failed in cv::resize. Calibrate only when the
      // matched pairs span enough rotation, and keep the camera's intrinsics if
      // the solution leaves a plausible range anyway.
      const double fCamera = K.f;
      const double fovMin = 2 * std::atan(std::min(S.width, S.height) / (2.0 * fCamera));
      std::string intrinsicsKept;
      auto runBundle = [&]() {
        double spread = 0;
        for (auto& pm : pairs) spread = std::max(spread, angleBetween(frames[pm.i].R, frames[pm.j].R));
        BundleOptions b = bo;
        intrinsicsKept.clear();  // the last bundle decides
        auto fixIntrinsics = [&]() {
          b.refineFocal = b.refineDistortion = b.refinePrincipalPoint = b.refineFrameFocal = false;
        };
        const bool observable = spread >= std::max(deg2rad(5.0), 0.15 * fovMin);
        if (!observable) {
          fixIntrinsics();
          intrinsicsKept = "too little rotation between matched frames to calibrate";
        }
        const Intrinsics K0 = K;
        std::vector<Mat3> R0(N);
        std::vector<double> s0(N);
        for (int i = 0; i < N; ++i) R0[i] = frames[i].R, s0[i] = frames[i].focalScale;
        // Coarse to fine: the robust loss treats a match degrees away as an outlier,
        // so frames the IMU placed that far off (a whole row, with too few feature
        // matches to its neighbours) would stay there. A wide loss first lets every
        // verified match pull; the normal one then settles the details.
        if (!getenv("OS_NO_GNC")) {
          BundleOptions wide = b;
          wide.cauchyPx *= 16;
          bundleAdjust(frames, pairs, K, wide);
        }
        BundleResult r = bundleAdjust(frames, pairs, K, b);
        if (b.refineFocal && !(std::isfinite(K.f) && K.f > 0.5 * fCamera && K.f < 2.0 * fCamera)) {
          K = K0;
          for (int i = 0; i < N; ++i) frames[i].R = R0[i], frames[i].focalScale = s0[i];
          fixIntrinsics();
          r = bundleAdjust(frames, pairs, K, b);
          intrinsicsKept = "the calibrated focal length left the plausible range";
        }
        return r;
      };
      BundleResult br = runBundle();

      // The IMU's yaw drift, measured against the frames the images have tied
      // together, and taken out of every frame's IMU orientation: interpolated in
      // time between anchored frames, extrapolated at the median rate beyond them.
      // Frames no match reaches yet then move to where the corrected IMU puts them,
      // which is where the next round looks for their overlaps.
      auto tSec = [&](int i) { return haveTime ? (S.frames[i].t_ns - S.frames[order[0]].t_ns) * 1e-9 : 3.0 * rank[i]; };
      std::vector<bool> anchored(N, false);
      auto correctDrift = [&]() -> double {
        // Main component of the match graph (the one holding the gauge frame).
        std::vector<int> comp(N);
        std::iota(comp.begin(), comp.end(), 0);
        std::function<int(int)> find = [&](int x) { return comp[x] == x ? x : comp[x] = find(comp[x]); };
        for (auto& pm : pairs) comp[find(pm.i)] = find(pm.j);
        int mainRoot = find(bo.gaugeFrame);
        std::vector<double> at, ae;
        for (int k = 0; k < N; ++k) {
          int i = order[k];
          anchored[i] = find(i) == mainRoot && frames[i].matched;
          if (!anchored[i]) continue;
          Mat3 M = frames[i].R_imu * frames[i].R.transpose();
          double e = std::atan2(M(1, 0) - M(0, 1), M(0, 0) + M(1, 1));
          if (!ae.empty()) e = ae.back() + std::remainder(e - ae.back(), 2 * kPi);
          at.push_back(tSec(i));
          ae.push_back(e);
        }
        if (ae.size() < 2) return 0.0;
        std::vector<double> slopes;
        for (size_t k = 0; k + 1 < ae.size(); ++k)
          if (at[k + 1] - at[k] > 0.05) slopes.push_back((ae[k + 1] - ae[k]) / (at[k + 1] - at[k]));
        double rate = 0;
        if (!slopes.empty()) {
          std::nth_element(slopes.begin(), slopes.begin() + slopes.size() / 2, slopes.end());
          rate = slopes[slopes.size() / 2];
        }
        for (int i = 0; i < N; ++i) {
          double t = tSec(i), e;
          auto hi = std::lower_bound(at.begin(), at.end(), t);
          if (hi == at.begin()) e = ae.front() + rate * (t - at.front());
          else if (hi == at.end()) e = ae.back() + rate * (t - at.back());
          else {
            size_t k = hi - at.begin();
            double w = (t - at[k - 1]) / std::max(1e-9, at[k] - at[k - 1]);
            e = ae[k - 1] + w * (ae[k] - ae[k - 1]);
          }
          frames[i].R_imu = Eigen::AngleAxisd(-e, Vec3::UnitZ()).toRotationMatrix() * frames[i].R_imu;
          if (!anchored[i]) frames[i].R = frames[i].R_imu;
        }
        return std::abs(rate);
      };
      double driftRate = 0;
      if (useImu) {
        driftRate = correctDrift();
        rep["imu"] = {{"drift_deg_per_s", rad2deg(driftRate)}};
        size_t before = pairs.size();
        for (int round = 0; round < 4; ++round) {
          // With the drift taken out, consecutive shots agree with the IMU again.
          setSequence(deg2rad(0.3) / 3.0);
          updateRays(K);
          // Pairs not matched yet, including those that failed against the raw IMU:
          // the prediction is better now and the search window tighter.
          std::set<std::pair<int, int>> matchedPairs;
          for (auto& pm : pairs) matchedPairs.insert({pm.i, pm.j});
          std::vector<std::pair<int, int>> more;
          for (int i = 0; i < N; ++i)
            for (int j = i + 1; j < N; ++j)
              if (!matchedPairs.count({i, j}) && tries[{i, j}] < 3 && overlapOf(frames[i].R, frames[j].R) > 0.10)
                more.push_back({i, j});
          size_t had = pairs.size();
          if (!more.empty()) {
            matchPairs(more, [&](int i, int j) {
              bool tight = anchored[i] && anchored[j];
              return Prediction{frames[j].R.transpose() * frames[i].R, deg2rad(tight ? 4.0 : 10.0),
                                deg2rad(tight ? 8.0 : 20.0)};
            }, 9876 + round * 100);
            for (auto& pm : pairs) frames[pm.i].matched = frames[pm.j].matched = true;
          }
          br = runBundle();
          if (pairs.size() == had) break;
          correctDrift();
        }
        rep["pairs_found_after_alignment"] = pairs.size() - before;
      }
      progress(0.44, "match");
      lap("match");

      // Near things that moved by parallax can lean a frame over: a desk half a
      // metre away once rolled one by 9 degrees. Such a frame stands out twice,
      // in how badly it fits its neighbours and in how far it is from gravity.
      // Both are needed: well-matched frames know their tilt better than the IMU.
      if (useImu) {
        std::vector<double> sum(N, 0), rms(N, 0), lean(N, 0);
        std::vector<int> cnt(N, 0);
        for (auto& pm : pairs) {
          Intrinsics Ka = K, Kb = K;
          Ka.f *= frames[pm.i].focalScale;
          Kb.f *= frames[pm.j].focalScale;
          for (auto& m : pm.inliers) {
            const Vec2 &pa = frames[pm.i].pts[m.first], &pb = frames[pm.j].pts[m.second];
            const double e = angleBetween(Vec3(frames[pm.i].R * Ka.unproject(pa.x(), pa.y())),
                                          Vec3(frames[pm.j].R * Kb.unproject(pb.x(), pb.y())));
            for (int f : {pm.i, pm.j}) sum[f] += e * e, ++cnt[f];
          }
        }
        Vec3 down = Vec3::Zero();
        for (int i = 0; i < N; ++i) down += frames[i].R * frames[i].downCam;
        down.normalize();
        std::vector<double> rs, ls;
        for (int i = 0; i < N; ++i) {
          lean[i] = angleBetween(Vec3(frames[i].R * frames[i].downCam), down);
          if (cnt[i] == 0) continue;
          rms[i] = std::sqrt(sum[i] / cnt[i]);
          rs.push_back(rms[i]);
          ls.push_back(lean[i]);
        }
        std::sort(rs.begin(), rs.end());
        std::sort(ls.begin(), ls.end());
        for (int i = 0; i < N && getenv("OS_PAIR_LOG"); ++i)
          fprintf(stderr, "[lean] %2d matches %4d rms %.3f deg (x%.1f) lean %.2f deg (x%.1f)\n", i, cnt[i], rad2deg(rms[i]),
                  rms[i] / rs[rs.size() / 2], rad2deg(lean[i]), lean[i] / ls[ls.size() / 2]);
        std::vector<bool> leaning(N, false);
        json held = json::array();
        for (int i = 0; i < N && rs.size() >= 4; ++i) {
          leaning[i] = cnt[i] > 0 && lean[i] > deg2rad(3.0) && lean[i] > 3 * ls[ls.size() / 2] && rms[i] > 3 * rs[rs.size() / 2];
          if (leaning[i]) held.push_back(i);
        }
        if (!held.empty()) {
          bo.tiltLimited = leaning;
          bo.tiltDown = down;
          br = runBundle();
          rep["held_by_gravity"] = held;
        }
      }

      // Drop gross outliers and refine once more.
      {
        const double cut = 4.0 * bo.cauchyPx / K.f;
        size_t removed = 0;
        for (auto& pm : pairs) {
          auto& v = pm.inliers;
          size_t before = v.size();
          v.erase(std::remove_if(v.begin(), v.end(),
                                 [&](const std::pair<int, int>& m) {
                                   Intrinsics Ka = K, Kb = K;
                                   Ka.f *= frames[pm.i].focalScale;
                                   Kb.f *= frames[pm.j].focalScale;
                                   Vec3 wa = frames[pm.i].R * Ka.unproject(frames[pm.i].pts[m.first].x(),
                                                                           frames[pm.i].pts[m.first].y());
                                   Vec3 wb = frames[pm.j].R * Kb.unproject(frames[pm.j].pts[m.second].x(),
                                                                           frames[pm.j].pts[m.second].y());
                                   return (wa - wb).norm() > cut;
                                 }),
                  v.end());
          removed += before - v.size();
        }
        if (removed > 0) br = runBundle();
      }

      // Dense alignment. Where features tied two overlapping frames together
      // weakly or not at all (the ground seen from two heights, near things
      // shifted by parallax), optical flow between the frames as placed so far
      // still shows how their overlap lines up; its correspondences join the
      // features' for one more bundle.
      // Keypoints up to here come from features; flow correspondences follow.
      std::vector<size_t> featurePts(N);
      for (int i = 0; i < N; ++i) featurePts[i] = frames[i].pts.size();
      if (deghostOn && !getenv("OS_NO_FLOW_ALIGN")) {
        Canvas fc = Canvas::equirect(preview ? 1024 : 2048);
        std::vector<Warped> fw(N);
        cv::parallel_for_(cv::Range(0, N), [&](const cv::Range& r) {
          for (int i = r.start; i < r.end; ++i) {
            if (small[i].empty()) continue;
            WarpParams wp;
            wp.R = frames[i].R;
            // The small copy's own scale, rounding included: flow measures sub-pixel.
            wp.K = scaled(K, (double)small[i].cols / S.width);
            wp.K.f *= frames[i].focalScale;
            wp.cubic = false;
            fw[i] = warpFrame(small[i], fc, wp, frameFootprint(fc, wp.R, wp.K, small[i].size()));
          }
        });
        std::vector<const Warped*> fwp;
        std::vector<int> fIdx;
        for (int i = 0; i < N; ++i)
          if (!fw[i].fp.empty()) fwp.push_back(&fw[i]), fIdx.push_back(i);
        std::vector<FlowMatches> fms = flowCorrespondences(fwp, fc, 0.5, 150);
        fw.clear();
        std::map<std::pair<int, int>, size_t> pairIndex;
        for (size_t k = 0; k < pairs.size(); ++k) pairIndex[{pairs[k].i, pairs[k].j}] = k;
        int added = 0, newPairs = 0;
        for (const FlowMatches& fm : fms) {
          const int a = fIdx[fm.a], b = fIdx[fm.b];
          auto it = pairIndex.find({a, b});
          // Where features did well they are more precise than flow at this scale.
          if (it != pairIndex.end() && pairs[it->second].inliers.size() >= 40) continue;
          Intrinsics Ka = K, Kb = K;
          Ka.f *= frames[a].focalScale;
          Kb.f *= frames[b].focalScale;
          std::vector<Vec2> qa, qb;
          std::vector<Vec3> ra, rb;
          for (const auto& [pa, pb] : fm.pts) {
            double ua, va, ub, vb;
            if (!Ka.project(frames[a].R.transpose() * fc.dir(pa.x, pa.y), ua, va) ||
                !Kb.project(frames[b].R.transpose() * fc.dir(pb.x, pb.y), ub, vb))
              continue;
            if (ua < 0 || va < 0 || ub < 0 || vb < 0 || ua > S.width - 1 || va > S.height - 1 || ub > S.width - 1 ||
                vb > S.height - 1)
              continue;
            qa.emplace_back(ua, va);
            qb.emplace_back(ub, vb);
            ra.push_back(Ka.unproject(ua, va));
            rb.push_back(Kb.unproject(ub, vb));
          }
          if (qa.size() < 16) continue;
          // Flow can still be wrong with confidence (a cloud, repeated boards): keep
          // what one rotation explains within a degree, parallax included.
          RotationRansacResult rr = ransacRotation(ra, rb, deg2rad(1.0), 0.999, 500, 4321 + a * 64 + b);
          if (rr.inliers.size() < std::max<size_t>(12, qa.size() / 2)) continue;
          std::vector<std::pair<int, int>> got;
          for (int k : rr.inliers) {
            frames[a].pts.push_back(qa[k]);
            frames[b].pts.push_back(qb[k]);
            got.push_back({(int)frames[a].pts.size() - 1, (int)frames[b].pts.size() - 1});
          }
          added += (int)got.size();
          if (it == pairIndex.end()) {
            PairMatch pm;
            pm.i = a;
            pm.j = b;
            pm.R_ji = frames[b].R.transpose() * frames[a].R;
            pm.guided = false;
            pm.inliers = std::move(got);
            pairIndex[{a, b}] = pairs.size();
            pairs.push_back(std::move(pm));
            ++newPairs;
          } else {
            auto& v = pairs[it->second].inliers;
            v.insert(v.end(), got.begin(), got.end());
          }
        }
        int dropped = 0;
        if (added > 0) {
          updateRays(K);
          for (auto& pm : pairs) frames[pm.i].matched = frames[pm.j].matched = true;
          br = runBundle();
          // What the bundle could not reconcile (wrong flow, or parallax beyond a
          // degree) would only inflate the residuals: out, and settle once more.
          for (auto& pm : pairs) {
            Intrinsics Ka = K, Kb = K;
            Ka.f *= frames[pm.i].focalScale;
            Kb.f *= frames[pm.j].focalScale;
            auto& v = pm.inliers;
            size_t before = v.size();
            v.erase(std::remove_if(v.begin(), v.end(),
                                   [&](const std::pair<int, int>& m) {
                                     Vec3 wa = frames[pm.i].R * Ka.unproject(frames[pm.i].pts[m.first].x(), frames[pm.i].pts[m.first].y());
                                     Vec3 wb = frames[pm.j].R * Kb.unproject(frames[pm.j].pts[m.second].x(), frames[pm.j].pts[m.second].y());
                                     return angleBetween(wa, wb) > deg2rad(1.0);
                                   }),
                    v.end());
            dropped += (int)(before - v.size());
          }
          pairs.erase(std::remove_if(pairs.begin(), pairs.end(), [](const PairMatch& pm) { return pm.inliers.size() < 8; }),
                      pairs.end());
          if (dropped > 0) br = runBundle();
        }
        rep["flow_alignment"] = {{"correspondences", added}, {"new_pairs", newPairs}, {"pairs_measured", fms.size()},
                                 {"dropped", dropped}};
        if (getenv("OS_PAIR_LOG")) {
          for (auto& pm : pairs) {
            Intrinsics Ka = K, Kb = K;
            Ka.f *= frames[pm.i].focalScale;
            Kb.f *= frames[pm.j].focalScale;
            std::vector<double> e;
            for (auto& m : pm.inliers) {
              Vec3 wa = frames[pm.i].R * Ka.unproject(frames[pm.i].pts[m.first].x(), frames[pm.i].pts[m.first].y());
              Vec3 wb = frames[pm.j].R * Kb.unproject(frames[pm.j].pts[m.second].x(), frames[pm.j].pts[m.second].y());
              e.push_back(rad2deg(angleBetween(wa, wb)));
            }
            std::sort(e.begin(), e.end());
            fprintf(stderr, "[resid] %2d-%2d n %4zu median %.2f p90 %.2f%s\n", pm.i, pm.j, e.size(), e[e.size() / 2],
                    e[e.size() * 9 / 10], pm.guided ? "" : " flow/global");
          }
        }
        lap("flow_align");
      }
      progress(0.48, "align");
      lap("align");

      // ---------------------------------------------------------------- level and orient
      Mat3 G = Mat3::Identity();
      if (useImu) {
        Vec3 down = Vec3::Zero();
        for (int i = 0; i < N; ++i) {
          Mat3 Rimu = frames[i].R_imu * br.extrinsic;
          down += frames[i].R * (Rimu.transpose() * Vec3(0, 0, -1));
        }
        G = rotationTaking(down, Vec3(0, 0, -1));
      } else {
        // Brown-Lowe wave correction: "up" is perpendicular to the cameras' x axes.
        Mat3 C = Mat3::Zero();
        Vec3 ysum = Vec3::Zero();
        for (int i = 0; i < N; ++i) {
          if (!frames[i].matched) continue;
          C += frames[i].R.col(0) * frames[i].R.col(0).transpose();
          ysum += frames[i].R.col(1);
        }
        Eigen::SelfAdjointEigenSolver<Mat3> es(C);
        Vec3 up = es.eigenvectors().col(0);
        if (up.dot(-ysum) < 0) up = -up;
        G = rotationTaking(up, Vec3(0, 0, 1));
      }
      for (auto& F : frames) F.R = G * F.R;
      int ref = -1;
      for (int i = 0; i < N && ref < 0; ++i) {
        double yaw, pitch;
        yawPitchFromDir(frames[i].R.col(2), yaw, pitch);
        if (std::abs(pitch) < deg2rad(20) && (frames[i].matched || useImu)) ref = i;
      }
      if (ref < 0) ref = 0;
      Mat3 Gyaw = Mat3::Identity();
      if (o.recenter_yaw) {
        double yaw, pitch;
        yawPitchFromDir(frames[ref].R.col(2), yaw, pitch);
        Gyaw = Eigen::AngleAxisd(yaw, Vec3::UnitZ()).toRotationMatrix();
        for (auto& F : frames) F.R = Gyaw * F.R;
      }
      worldFromImu = Gyaw * G;  // output world from IMU world (when the IMU was used)

      // ---------------------------------------------------------------- quality
      // Residuals per frame from feature matches: flow correspondences tolerate a
      // degree of parallax by design and would flag every frame. A frame tied in
      // by flow alone is measured by its flow.
      std::vector<double> rmsPxReg(N, 0.0);
      std::vector<int> nf(N, 0), na(N, 0);  // feature / all matches per frame
      {
        std::vector<double> sf(N, 0), sa(N, 0);
        for (auto& pm : pairs) {
          Intrinsics Ka = K, Kb = K;
          Ka.f *= frames[pm.i].focalScale;
          Kb.f *= frames[pm.j].focalScale;
          for (auto& m : pm.inliers) {
            Vec3 wa = frames[pm.i].R * Ka.unproject(frames[pm.i].pts[m.first].x(), frames[pm.i].pts[m.first].y());
            Vec3 wb = frames[pm.j].R * Kb.unproject(frames[pm.j].pts[m.second].x(), frames[pm.j].pts[m.second].y());
            double e2 = std::pow(angleBetween(wa, wb), 2);
            bool feature = (size_t)m.first < featurePts[pm.i] && (size_t)m.second < featurePts[pm.j];
            for (int f : {pm.i, pm.j}) {
              sa[f] += e2, ++na[f];
              if (feature) sf[f] += e2, ++nf[f];
            }
          }
        }
        for (int i = 0; i < N; ++i) {
          double rad = nf[i] >= 8 ? std::sqrt(sf[i] / nf[i]) : na[i] > 0 ? std::sqrt(sa[i] / na[i]) : br.frameRmsRad[i];
          rmsPxReg[i] = rad * K.f * regScale;
          br.frameRmsRad[i] = rad;
        }
      }
      std::vector<double> sorted;
      for (int i = 0; i < N; ++i)
        if (nf[i] > 0) sorted.push_back(rmsPxReg[i]);
      std::sort(sorted.begin(), sorted.end());
      double med = sorted.empty() ? 0 : sorted[sorted.size() / 2];
      json jframes = json::array();
      for (int i = 0; i < N; ++i) include[i] = useImu || frames[i].matched;
      for (int i = 0; i < N; ++i) {
        std::string reason;
        // Placed by flow alone (a blank wall, the sky): neither measured nor flagged.
        if (na[i] == 0) reason = useImu ? "unmatched" : "dropped";
        // Parallax: a frame that disagrees with its neighbours clearly more than the
        // others do. A capture held off the lens throughout has parallax in every
        // frame, and retaking all of them would not help.
        else if (nf[i] > 0 && ((rmsPxReg[i] > 2.5 && rmsPxReg[i] > 2 * med) || (rmsPxReg[i] > 1.5 && rmsPxReg[i] > 3 * med)))
          reason = "parallax";
        json jf = {{"index", i}, {"target", S.frames[i].target}, {"matches", nf[i]}, {"flow_matches", na[i] - nf[i]},
                   {"focal_scale", frames[i].focalScale},
                   {"rms_deg", rad2deg(br.frameRmsRad[i])}, {"rms_px", rmsPxReg[i] / regScale},
                   {"flagged", !reason.empty()}, {"reason", reason}};
        Quat qo = worldFromDevice(frames[i].R);
        jf["q"] = {qo.w(), qo.x(), qo.y(), qo.z()};
        jframes.push_back(jf);
      }
      // Rotation error against ground truth (synthetic sessions), modulo one global rotation.
      {
        bool all = true;
        for (auto& f : S.frames) all &= f.has_gt;
        if (all) {
          // Best global alignment: average of R_est * R_gt^T, projected to SO(3).
          // Fit on matched frames: unmatched ones sit at the IMU's error and would bias it.
          Mat3 M = Mat3::Zero();
          for (int i = 0; i < N; ++i)
            if (nf[i] > 0) M += frames[i].R * worldFromCamera(S.frames[i].q_gt).transpose();
          Eigen::JacobiSVD<Mat3> svd(M, Eigen::ComputeFullU | Eigen::ComputeFullV);
          Mat3 D = Mat3::Identity();
          D(2, 2) = (svd.matrixU() * svd.matrixV().transpose()).determinant() < 0 ? -1 : 1;
          Mat3 A = svd.matrixU() * D * svd.matrixV().transpose();
          double maxE = 0, sumE = 0, maxMatched = 0;
          for (int i = 0; i < N; ++i) {
            double e = rad2deg(angleBetween(frames[i].R, A * worldFromCamera(S.frames[i].q_gt)));
            jframes[i]["gt_error_deg"] = e;
            maxE = std::max(maxE, e);
            if (nf[i] > 0) maxMatched = std::max(maxMatched, e);
            sumE += e;
          }
          double imuMax = 0;
          for (int i = 0; i < N; ++i)
            imuMax = std::max(imuMax, rad2deg(angleBetween(worldFromCamera(S.frames[i].q), worldFromCamera(S.frames[i].q_gt))));
          rep["ground_truth"] = {{"max_error_deg", maxE}, {"mean_error_deg", sumE / N}, {"imu_max_error_deg", imuMax},
                                 {"max_error_matched_deg", maxMatched}};
        }
      }
      rep["frames"] = jframes;
      rep["pairs"] = pairs.size();
      rep["candidate_pairs"] = candidates.size();
      rep["intrinsics"] = {{"focal_px", K.f}, {"focal_px_initial", S.focal_px}, {"k1", K.k1}, {"k2", K.k2},
                           {"cx", K.cx}, {"cy", K.cy}};
      if (!intrinsicsKept.empty()) rep["intrinsics"]["kept_camera"] = intrinsicsKept;
      rep["bundle"] = {{"iterations", br.iterations}, {"initial_cost", br.initialCost}, {"final_cost", br.finalCost},
                       {"extrinsic_deg", rad2deg(Eigen::AngleAxisd(br.extrinsic).angle())}};

      // ---------------------------------------------------------------- photometric
      const Intrinsics Ks = scaled(K, smallScale);
      if (o.photometric) {
        Canvas pc = Canvas::equirect(1024);
        std::vector<Warped> pw(N);
        std::vector<PhotometricInput> in;
        std::vector<int> idx;
        // Exposure prior: brightness is proportional to exposure time x ISO.
        std::vector<double> lg(N, 0.0);
        bool haveExposure = true;
        for (auto& f : S.frames) haveExposure &= f.exposure_s > 0 && f.iso > 0;
        if (haveExposure) {
          double mean = 0;
          for (int i = 0; i < N; ++i) mean += (lg[i] = std::log(S.frames[i].exposure_s * S.frames[i].iso));
          mean /= N;
          for (auto& v : lg) v -= mean;
        }
        cv::parallel_for_(cv::Range(0, N), [&](const cv::Range& r) {
          for (int i = r.start; i < r.end; ++i) {
            if (!include[i]) continue;
            WarpParams wp;
            wp.R = frames[i].R;
            wp.K = Ks;
            wp.K.f *= frames[i].focalScale;
            wp.cubic = false;
            pw[i] = warpFrame(small[i], pc, wp, frameFootprint(pc, wp.R, wp.K, small[i].size()), kWarpR2);
          }
        });
        for (int i = 0; i < N; ++i) {
          if (!include[i]) continue;
          in.push_back({&pw[i], lg[i]});
          idx.push_back(i);
        }
        PhotometricResult pr = solvePhotometric(in, pc.width, true, haveExposure ? 0.15 : 0.3);
        if (pr.ok) {
          for (size_t k = 0; k < idx.size(); ++k) corr[idx[k]] = pr.correction[k];
          std::copy(pr.vig, pr.vig + 3, vig);
        }
        json jg = json::array();
        for (int i = 0; i < N; ++i) jg.push_back({corr[i][2], corr[i][1], corr[i][0]});
        rep["photometric"] = {{"ok", pr.ok}, {"observations", pr.observations}, {"rms_before", pr.rmsBefore},
                              {"rms_after", pr.rmsAfter}, {"vignetting", {vig[0], vig[1], vig[2]}},
                              {"gains_rgb", jg}};
      }
      progress(0.55, "photometric");
      lap("photometric");
      saveAlignment(dir, alignKey, frames, K, corr, vig, include, worldFromImu, rep);
      return OS_OK;
    };
    bool reused = o.reuse_alignment && loadAlignment(dir, alignKey, frames, K, corr, vig, include, worldFromImu, rep);
    if (reused) {
      std::atomic<int> loadErrors{0};
      cv::parallel_for_(cv::Range(0, N), [&](const cv::Range& r) {
        for (int i = r.start; i < r.end; ++i) {
          small[i] = loadScaled(dir + "/" + S.frames[i].file, fullSize, smallScale, false);
          if (small[i].empty()) ++loadErrors;
        }
      });
      if (loadErrors > 0) return fail(OS_ERR_IO, "could not read " + std::to_string(loadErrors.load()) + " frame(s)");
      progress(0.55, "photometric");
      lap("reuse_alignment");
    } else {
      int rc = align();
      if (rc != OS_OK) return rc;
    }
    rep["alignment_reused"] = reused;
    const int W = std::max(512, (o.output_width > 0 ? o.output_width : 8192) / 256 * 256);
    const int H = W / 2;
    const Intrinsics Ks = scaled(K, smallScale);

    // ---------------------------------------------------------------- seams
    const int Ws = std::min(2048, std::max(256, W / 4)) / 32 * 32;
    Canvas sc = Canvas::equirect(Ws);
    std::vector<Warped> sw(N);
    cv::parallel_for_(cv::Range(0, N), [&](const cv::Range& r) {
      for (int i = r.start; i < r.end; ++i) {
        if (!include[i]) continue;
        WarpParams wp;
        wp.R = frames[i].R;
        wp.K = Ks;
        wp.K.f *= frames[i].focalScale;
        wp.cubic = false;
        for (int c = 0; c < 3; ++c) wp.gain[c] = corr[i][c];
        std::copy(vig, vig + 3, wp.vig);
        sw[i] = warpFrame(small[i], sc, wp, frameFootprint(sc, wp.R, wp.K, small[i].size()), kWarpEdgeDist);
      }
    });
    if (const char* dump = getenv("OS_DUMP_WARPS")) {  // experiments: each frame on the seam canvas
      for (int i = 0; i < N; ++i) {
        if (sw[i].fp.empty()) continue;
        cv::Mat g;
        cv::pow(cv::max(sw[i].img, 0.0f), 1 / 2.2, g);
        g.convertTo(g, CV_8UC3, 255);
        cv::Mat bgra;
        cv::cvtColor(g, bgra, cv::COLOR_BGR2BGRA);
        std::vector<cv::Mat> ch;
        cv::split(bgra, ch);
        ch[3] = sw[i].mask;
        cv::merge(ch, bgra);
        char name[512];
        snprintf(name, sizeof name, "%s/w%02d_%d_%d.png", dump, i, sw[i].fp.roi.x, sw[i].fp.roi.y);
        cv::imwrite(name, bgra);
      }
    }
    std::vector<const Warped*> swp;
    std::vector<int> swIdx;
    for (int i = 0; i < N; ++i) {
      if (!include[i]) continue;
      swp.push_back(&sw[i]);
      swIdx.push_back(i);
    }
    cv::Mat labelsLocal = findSeams(swp, sc, o.seam_mode == 0 && !preview);
    // Parallax: how far each frame must move to meet its neighbours at the seams.
    std::vector<cv::Mat> shiftMain(N);
    std::vector<cv::Rect> shiftMainRoi(N);
    auto deghostReport = [](const DeghostStats& ds, int canvasWidth) {
      return json{{"pairs", ds.pairs}, {"mean_flow_px", ds.meanFlowPx}, {"p95_flow_px", ds.p95FlowPx},
                  {"max_shift_px", ds.maxShiftPx}, {"canvas_width", canvasWidth}};
    };
    if (deghostOn) {
      DeghostStats ds;
      std::vector<cv::Mat> f = deghostFields(swp, sc, labelsLocal, &ds, hq);
      rep["deghost"] = {{"main", deghostReport(ds, Ws)}};
      if (hq) {
        // Second pass: the frames warped again through the first correction,
        // the seams cut again where the corrected frames agree, and what is
        // left of the parallax measured and corrected on top. What is left is
        // small, so repeating texture can no longer pull the flow a period off.
        std::vector<Warped> sw2(N);
        cv::parallel_for_(cv::Range(0, (int)swIdx.size()), [&](const cv::Range& r) {
          for (int k = r.start; k < r.end; ++k) {
            const int i = swIdx[k];
            WarpParams wp;
            wp.R = frames[i].R;
            wp.K = Ks;
            wp.K.f *= frames[i].focalScale;
            wp.cubic = false;
            for (int ch = 0; ch < 3; ++ch) wp.gain[ch] = corr[i][ch];
            std::copy(vig, vig + 3, wp.vig);
            if (!f[k].empty()) {
              wp.shift = &f[k];
              wp.shiftRoi = swp[k]->fp.roi;
              wp.shiftScale = 1;
            }
            sw2[i] = warpFrame(small[i], sc, wp, swp[k]->fp, kWarpEdgeDist);
          }
        });
        std::vector<const Warped*> swp2;
        for (int i : swIdx) swp2.push_back(&sw2[i]);
        // The first warps are done with: keep their footprints, free their pixels.
        for (int i : swIdx) {
          sw[i].img.release();
          sw[i].mask.release();
          sw[i].edgeDist.release();
          sw[i].r2.release();
        }
        // The seams stay where they are: cut again on the corrected frames they
        // wander to where the first correction did not align them (it aligns
        // only at the seams it was made for), and new breaks appear there.
        DeghostStats ds2;
        std::vector<cv::Mat> f2 = deghostFields(swp2, sc, labelsLocal, &ds2, true);
        for (size_t k = 0; k < f.size(); ++k) {
          if (f2[k].empty()) continue;
          if (f[k].empty()) f[k] = f2[k];
          else if (f[k].size() == f2[k].size()) f[k] += f2[k];
        }
        rep["deghost"]["main"]["high_quality"] = true;
        rep["deghost"]["main"]["residual"] = deghostReport(ds2, Ws);
      }
      for (size_t k = 0; k < swIdx.size(); ++k) {
        shiftMain[swIdx[k]] = f[k];
        shiftMainRoi[swIdx[k]] = swp[k]->fp.roi;
      }
      lap("deghost");
    }
    if (getenv("OS_SEAM_EVAL")) {
      // Experiments: how far apart the frames still are at the seams, as blended.
      std::vector<Warped> se(N);
      cv::parallel_for_(cv::Range(0, (int)swIdx.size()), [&](const cv::Range& r) {
        for (int k = r.start; k < r.end; ++k) {
          const int i = swIdx[k];
          WarpParams wp;
          wp.R = frames[i].R;
          wp.K = Ks;
          wp.K.f *= frames[i].focalScale;
          wp.cubic = false;
          for (int ch = 0; ch < 3; ++ch) wp.gain[ch] = corr[i][ch];
          std::copy(vig, vig + 3, wp.vig);
          if (!shiftMain[i].empty()) {
            wp.shift = &shiftMain[i];
            wp.shiftRoi = shiftMainRoi[i];
            wp.shiftScale = 1;
          }
          se[i] = warpFrame(small[i], sc, wp, frameFootprint(sc, wp.R, wp.K, small[i].size()));
        }
      });
      std::vector<const Warped*> sep;
      for (int i : swIdx) sep.push_back(&se[i]);
      SeamStats st = seamError(sep, sc, labelsLocal);
      json worst = json::array();
      for (auto& [p, v] : st.worst) {
        Vec3 d = sc.dir(p.x, p.y);
        double yaw, pitch;
        yawPitchFromDir(d, yaw, pitch);
        worst.push_back({{"x", p.x}, {"y", p.y}, {"yaw_deg", rad2deg(yaw)}, {"pitch_deg", rad2deg(pitch)}, {"px", v}});
      }
      rep["seam_error"] = {{"canvas_width", Ws}, {"pixels", st.pixels}, {"mean_px", st.meanPx}, {"p95_px", st.p95Px},
                           {"broken_frac", st.brokenFrac}, {"broken_px", st.brokenPx}, {"excess_px", st.excessPx},
                           {"worst", worst}};
    }
    // Map local labels back to frame indices.
    cv::Mat labels(labelsLocal.size(), CV_16U);
    for (int y = 0; y < labels.rows; ++y)
      for (int x = 0; x < labels.cols; ++x) {
        uint16_t l = labelsLocal.at<uint16_t>(y, x);
        labels.at<uint16_t>(y, x) = l == kNoLabel ? kNoLabel : (uint16_t)swIdx[l];
      }
    sw.clear();
    progress(0.62, "seams");
    lap("seams");
    if (o.debug_dir) {
      cv::Mat vis(labels.size(), CV_8UC3);
      for (int y = 0; y < labels.rows; ++y)
        for (int x = 0; x < labels.cols; ++x) {
          uint16_t l = labels.at<uint16_t>(y, x);
          vis.at<cv::Vec3b>(y, x) = l == kNoLabel ? cv::Vec3b(0, 0, 0)
                                                  : cv::Vec3b((l * 97) % 256, (l * 57 + 80) % 256, (l * 31 + 160) % 256);
        }
      cv::imwrite(std::string(o.debug_dir) + "/labels.png", vis);
      cv::imwrite(std::string(o.debug_dir) + "/labels16.png", labels);  // frame index per pixel, 65535 = none
    }

    // Polar caps: blended again in a gnomonic projection, where seams and
    // pyramid filters are not stretched the way equirect rows are near the poles.
    struct Cap {
      bool top;
      Canvas big, small;
      cv::Mat labels;
      std::unique_ptr<MultiBandBlender> blender;
      int fed = 0;
      std::vector<cv::Mat> shift;  // per frame, on `small`
      std::vector<cv::Rect> shiftRoi;
    };
    std::vector<Cap> caps;
    const double capZen = deg2rad(40.0);
    if (o.pole_blend && !preview) {
      int capLevels = std::max(3, autoBlendLevels(W) - 2);
      int align = 1 << capLevels;
      int S = (int)std::ceil(2 * std::tan(capZen) * W / (2 * kPi) / align) * align;
      int Ss = std::max(64, S / 4 / 8 * 8);
      for (int t = 0; t < 2; ++t) {
        Cap cap{t == 0, Canvas::cap(t == 0, S, capZen), Canvas::cap(t == 0, Ss, capZen), {}, nullptr, 0, {}, {}};
        std::vector<Warped> cw(N);
        std::vector<const Warped*> cwp;
        std::vector<int> cIdx;
        for (int i = 0; i < N; ++i) {
          if (!include[i]) continue;
          WarpParams wp;
          wp.R = frames[i].R;
          wp.K = Ks;
          wp.K.f *= frames[i].focalScale;
          wp.cubic = false;
          for (int c = 0; c < 3; ++c) wp.gain[c] = corr[i][c];
          std::copy(vig, vig + 3, wp.vig);
          Footprint fp = frameFootprint(cap.small, wp.R, wp.K, small[i].size());
          if (fp.empty()) continue;
          cw[i] = warpFrame(small[i], cap.small, wp, fp, kWarpEdgeDist);
          if (cv::countNonZero(cw[i].mask) == 0) continue;
          cwp.push_back(&cw[i]);
          cIdx.push_back(i);
        }
        if (cwp.empty()) continue;
        cv::Mat local = findSeams(cwp, cap.small, o.seam_mode == 0);
        cap.shift.resize(N);
        cap.shiftRoi.resize(N);
        if (deghostOn) {
          DeghostStats ds;
          std::vector<cv::Mat> f = deghostFields(cwp, cap.small, local, &ds, hq);
          for (size_t k = 0; k < cIdx.size(); ++k) {
            cap.shift[cIdx[k]] = f[k];
            cap.shiftRoi[cIdx[k]] = cwp[k]->fp.roi;
          }
          rep["deghost"][cap.top ? "cap_top" : "cap_bottom"] = deghostReport(ds, cap.small.width);
        }
        cap.labels = cv::Mat(local.size(), CV_16U);
        for (int y = 0; y < local.rows; ++y)
          for (int x = 0; x < local.cols; ++x) {
            uint16_t l = local.at<uint16_t>(y, x);
            cap.labels.at<uint16_t>(y, x) = l == kNoLabel ? kNoLabel : (uint16_t)cIdx[l];
          }
        cap.blender = std::make_unique<MultiBandBlender>(cap.big, capLevels);
        caps.push_back(std::move(cap));
      }
    }
    lap("cap_seams");

    // ---------------------------------------------------------------- blend
    Canvas canvas = Canvas::equirect(W);
    const int levels = o.blend_bands > 0 ? o.blend_bands : autoBlendLevels(W) - (preview ? 1 : 0);
    // Frame resolution needed for this output: angular resolution matched, never above full.
    const double outPxPerRad = W / (2 * kPi);
    const double frameScale = std::min(1.0, 1.25 * outPxPerRad / K.f);
    const Intrinsics Kb = scaled(K, frameScale);
    MultiBandBlender blender(canvas, levels);
    if (getenv("OS_MEMTRACE")) fprintf(stderr, "\n[mem] blender created: %.0f MB live\n", heapInUseBytes() / 1048576.0);
    int blended = 0;
    for (int i = 0; i < N; ++i) {
      if (!include[i]) continue;
      cv::Mat img = frameScale < 1.0 ? loadScaled(dir + "/" + S.frames[i].file, fullSize, frameScale, false)
                                     : cv::imread(dir + "/" + S.frames[i].file, cv::IMREAD_COLOR);
      if (img.empty()) return fail(OS_ERR_IO, "could not read " + S.frames[i].file);
      if (img.size() != cv::Size((int)std::lround(S.width * frameScale), (int)std::lround(S.height * frameScale))) {
        cv::resize(img, img, cv::Size((int)std::lround(S.width * frameScale), (int)std::lround(S.height * frameScale)));
      }
      WarpParams wp;
      wp.R = frames[i].R;
      wp.K = Kb;
      wp.K.f *= frames[i].focalScale;
      wp.cubic = true;
      for (int c = 0; c < 3; ++c) wp.gain[c] = corr[i][c];
      std::copy(vig, vig + 3, wp.vig);
      for (Cap& cap : caps) {
        Footprint cfp = frameFootprint(cap.big, wp.R, wp.K, img.size());
        if (cfp.empty()) continue;
        WarpParams cwp = wp;
        if (!cap.shift[i].empty()) {
          cwp.shift = &cap.shift[i];
          cwp.shiftRoi = cap.shiftRoi[i];
          cwp.shiftScale = (double)cap.small.width / cap.big.width;
        }
        Warped cw = warpFrame(img, cap.big, cwp, cfp, kWarpEncode16);
        cv::Mat cwt(cw.mask.size(), CV_8U, cv::Scalar(0));
        const double s2 = (double)cap.small.width / cap.big.width;
        int any = 0;
        for (int y = 0; y < cfp.roi.height; ++y) {
          int ly = std::min(cap.labels.rows - 1, (int)((cfp.roi.y + y + 0.5) * s2));
          const uint16_t* L = cap.labels.ptr<uint16_t>(ly);
          const uint8_t* m = cw.mask.ptr<uint8_t>(y);
          uint8_t* wt = cwt.ptr<uint8_t>(y);
          for (int x = 0; x < cfp.roi.width; ++x) {
            if (!m[x]) continue;
            int lx = std::min(cap.labels.cols - 1, (int)((cfp.roi.x + x + 0.5) * s2));
            if (L[lx] == i) {
              wt[x] = 255;
              any = 1;
            }
          }
        }
        if (any) {
          cap.blender->feed(cw.img, cw.mask, cwt, cfp);
          ++cap.fed;
        }
      }
      Footprint fp = frameFootprint(canvas, wp.R, wp.K, img.size());
      if (!shiftMain[i].empty()) {
        wp.shift = &shiftMain[i];
        wp.shiftRoi = shiftMainRoi[i];
        wp.shiftScale = (double)Ws / W;
      }
      Warped w = warpFrame(img, canvas, wp, fp, kWarpEncode16);
      img.release();
      cv::Mat weight(w.mask.size(), CV_8U, cv::Scalar(0));
      const double sx = (double)Ws / W, sy = (double)(Ws / 2) / H;
      for (int y = 0; y < fp.roi.height; ++y) {
        int ly = std::min(labels.rows - 1, (int)((fp.roi.y + y + 0.5) * sy));
        const uint16_t* L = labels.ptr<uint16_t>(ly);
        const uint8_t* m = w.mask.ptr<uint8_t>(y);
        uint8_t* wt = weight.ptr<uint8_t>(y);
        for (int x = 0; x < fp.roi.width; ++x) {
          if (!m[x]) continue;
          int cx = ((fp.roi.x + x) % W + W) % W;
          int lx = std::min(labels.cols - 1, (int)((cx + 0.5) * sx));
          if (L[lx] == i) wt[x] = 255;
        }
      }
      blender.feed(w.img, w.mask, weight, fp);
      if (getenv("OS_MEMTRACE"))
        fprintf(stderr, "[mem] after feed %d (roi %dx%d%s): %.0f MB\n", i, fp.roi.width, fp.roi.height,
                fp.fullWidth ? " full" : "", heapInUseBytes() / 1048576.0);
      ++blended;
      progress(0.62 + 0.30 * blended / std::max(1, (int)swIdx.size()), "blend");
    }
    lap("blend_feed");
    cv::Mat out16, covered;
    blender.finish(out16, covered);
    lap("blend");

    // ---------------------------------------------------------------- finish
    cv::Mat out8;
    out16.convertTo(out8, CV_8UC3, 255.0 / kBlendScale);
    out16.release();
    for (Cap& cap : caps) {
      if (!cap.fed) continue;
      cv::Mat c16, cCov, c8;
      cap.blender->finish(c16, cCov);
      c16.convertTo(c8, CV_8UC3, 255.0 / kBlendScale);
      if (o.debug_dir) cv::imwrite(std::string(o.debug_dir) + (cap.top ? "/cap_top.jpg" : "/cap_bottom.jpg"), c8);
      compositeCap(out8, covered, c8, cCov, cap.top, std::tan(capZen), 60.0, 10.0);
    }
    caps.clear();
    lap("caps");
    // Holes: a small one at a pole (under the hand or tripod, a skipped zenith)
    // is inpainted; anything bigger makes this a partial sphere, cropped below.
    auto rowFractions = [&]() {
      std::vector<double> f(H);
      for (int y = 0; y < H; ++y) f[y] = cv::countNonZero(covered.row(y)) / (double)W;
      return f;
    };
    auto latOf = [&](int y) { return 90.0 - (y + 0.5) / H * 180.0; };
    std::vector<double> rowFrac = rowFractions();
    int yt = H / 2, yb = H / 2 - 1;
    while (yt > 0 && rowFrac[yt - 1] >= 0.995) --yt;
    while (yb < H - 1 && rowFrac[yb + 1] >= 0.995) ++yb;
    const double kFillFromLat = 60.0;
    double topFrom = 91, bottomFrom = 91;
    if (o.fill_nadir && rowFrac[H / 2] >= 0.995) {
      if (yt > 0 && latOf(yt) >= kFillFromLat) topFrom = latOf(yt) - 1;
      if (yb < H - 1 && -latOf(yb) >= kFillFromLat) bottomFrom = -latOf(yb) - 1;
    }
    int filled = 0;
    if (topFrom < 91 || bottomFrom < 91) {
      filled = fillPoleHoles(out8, covered, topFrom, bottomFrom);
      rowFrac = rowFractions();
    }
    // Corners where neighbouring frames do not quite meet: up to ~3 deg across.
    {
      const int maxArea = std::max(16, (int)std::lround(std::pow(W / 360.0 * 3.0, 2)));
      int small = fillSmallHoles(out8, covered, maxArea);
      if (small > 0) rowFrac = rowFractions();
      rep["filled_small_holes_pixels"] = small;
      filled += small;
    }
    rep["filled_pixels"] = filled;
    progress(0.96, "write");

    // Nothing outside the coverage: the blend's low bands spill past its edge
    // as a blur, which a viewer would show as smears beside the photos.
    out8.setTo(cv::Scalar::all(0), covered == 0);

    // The largest run of uncovered columns (cyclic) over rows [y0, y1].
    auto largestColumnGap = [&](int y0, int y1, int& gapStart, int& gapLen) {
      cv::Mat colCov;
      cv::reduce(covered.rowRange(y0, y1 + 1), colCov, 0, cv::REDUCE_MAX);
      gapStart = 0;
      gapLen = 0;
      if (cv::countNonZero(colCov) == 0) {
        gapLen = W;
        return;
      }
      for (int s = 0; s < W; ++s) {
        if (colCov.at<uint8_t>(0, s) || colCov.at<uint8_t>(0, (s + W - 1) % W) == 0) continue;
        int len = 0;
        while (len < W && !colCov.at<uint8_t>(0, (s + len) % W)) ++len;
        if (len > gapLen) {
          gapLen = len;
          gapStart = s;
        }
      }
    };
    const double maxFrac = *std::max_element(rowFrac.begin(), rowFrac.end());
    if (maxFrac <= 0) return fail(OS_ERR_INTERNAL, "nothing was stitched");
    int gapStart, gapLen;
    largestColumnGap(0, H - 1, gapStart, gapLen);
    const bool fullCircle = gapLen <= W / 20;
    int top = 0, bottom = H - 1;
    if (fullCircle) {
      // All the way round: keep the rows (nearly) fully covered, which crops
      // off whatever holes the poles have.
      const double need = 0.9 * maxFrac;
      while (top < H && rowFrac[top] < need) ++top;
      while (bottom > top && rowFrac[bottom] < need) --bottom;
    } else {
      // Part of the way round: everything that was covered, in its bounding
      // box. A coverage threshold on rows would pick the band near a pole,
      // where upper-row frames stretch widest, and cut off the horizon.
      const double some = std::max(4.0, 0.002 * W) / W;
      while (top < H && rowFrac[top] < some) ++top;
      while (bottom > top && rowFrac[bottom] < some) --bottom;
    }
    if (top >= bottom) return fail(OS_ERR_INTERNAL, "nothing was stitched");
    rep["partial_circle"] = !fullCircle;
    int left = 0, right = W - 1;
    largestColumnGap(top, bottom, gapStart, gapLen);
    if (gapLen > W / 20 && gapLen < W && (gapStart + gapLen) % W <= gapStart) {
      left = (gapStart + gapLen) % W;
      right = gapStart - 1;
    }
    // A gap inside the image keeps the full width: viewers cannot wrap a crop.
    cv::Mat crop = out8(cv::Rect(left, top, right - left + 1, bottom - top + 1));

    std::vector<uint8_t> jpeg;
    int quality = o.jpeg_quality > 0 ? o.jpeg_quality : 92;
    cv::imencode(".jpg", crop, jpeg, {cv::IMWRITE_JPEG_QUALITY, quality});
    PanoMetadata md;
    md.fullWidth = W;
    md.fullHeight = H;
    md.croppedWidth = crop.cols;
    md.croppedHeight = crop.rows;
    md.croppedLeft = left;
    md.croppedTop = top;
    md.software = software;
    if (!S.app_version.empty()) md.captureSoftware = "OpenNodal " + S.app_version;
    md.sourcePhotos = (int)swIdx.size();
    md.exposureLockUsed = S.exposure_lock;
    if (useImu && S.has_heading) {
      Vec3 c = worldFromImu.transpose() * Vec3(0, 1, 0);
      md.hasHeading = true;
      md.poseHeadingDeg = S.north_heading_of_y_deg + rad2deg(std::atan2(c.x(), c.y()));
    }
    std::string first, last;
    for (auto& f : S.frames) {
      if (f.captured.empty()) continue;
      if (first.empty() || f.captured < first) first = f.captured;
      if (last.empty() || f.captured > last) last = f.captured;
    }
    if (first.empty()) first = last = S.created.empty() ? nowIso() : S.created;
    md.firstPhotoDate = first;
    md.lastPhotoDate = last;
    md.make = S.make;
    md.model = S.model;
    md.dateTimeOriginal = isoToExifDate(first);
    if (S.has_location) {
      md.hasGps = true;
      md.lat = S.lat;
      md.lon = S.lon;
      md.alt = S.alt;
    }
    if (!insertJpegMetadata(jpeg, buildExif(md), buildGPanoXmp(md))) return fail(OS_ERR_INTERNAL, "metadata");
    {
      std::ofstream f(outputPath, std::ios::binary);
      if (!f) return fail(OS_ERR_IO, "cannot write " + outputPath);
      f.write((const char*)jpeg.data(), (std::streamsize)jpeg.size());
      if (!f) return fail(OS_ERR_IO, "write failed: " + outputPath);
    }
    lap("write");
    rep["output"] = {{"path", outputPath}, {"width", W}, {"height", H}, {"cropped_left", left},
                     {"cropped_top", top}, {"cropped_width", crop.cols}, {"cropped_height", crop.rows},
                     {"bytes", jpeg.size()}};
    if (md.hasHeading) rep["output"]["pose_heading_deg"] = md.poseHeadingDeg;
    rep["timings_ms"] = timings;
    rep["memory_mb"] = memoryMb;
    rep["peak_memory_mb"] = peakResidentBytes() / 1048576.0;
    rep["ok"] = true;
    progress(1.0, "done");
    reportJson = rep.dump();
    return OS_OK;
  } catch (Cancelled&) {
    return fail(OS_ERR_CANCELLED, "cancelled");
  } catch (const cv::Exception& e) {
    return fail(OS_ERR_INTERNAL, std::string("opencv: ") + e.what());
  } catch (const std::exception& e) {
    return fail(OS_ERR_INTERNAL, e.what());
  }
}

}  // namespace os
