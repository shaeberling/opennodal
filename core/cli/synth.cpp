// opensphere synth: renders a virtual capture of an equirectangular scene at the
// planner's targets, with the imperfections of a handheld phone, and writes a
// session (with ground truth) for the stitcher.
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <opencv2/imgcodecs.hpp>
#include <random>
#include <string>

#include "geometry.h"
#include "opensphere/opensphere.h"
#include "planner.h"
#include "session.h"
#include "sim.h"

using namespace os;

struct SynthOptions {
  int width = 1500, height = 2000;
  double hfov = 54, overlap = 0.3;
  // A phone's game rotation vector: small per-shot noise (sensor noise, sync)
  // plus slow drift that accumulates over the capture.
  double imuNoiseDeg = 0.5;     // iid per frame
  double imuDriftDeg = 0.3;     // random-walk step per frame
  double yawDriftDegPerS = 0.0; // a gyro with an uncalibrated bias: steady yaw drift
  double secondsPerShot = 3.0;
  double jitterDeg = 1.0;       // actual pose vs target (pointing error)
  double rollDeg = 2.0;
  double vignette = -0.3;
  double exposureSigmaEv = 0.0; // per-frame exposure steps (recorded exactly)
  double breathing = 0.0;       // per-frame focal-length sigma, fraction
  double translationM = 0.0;    // per-frame lens offset sigma, metres
  double distanceM = 0.0;       // scene distance for parallax (0 = infinity)
  double noise = 1.5;
  double k1 = 0.0;
  int zenith = 1, nadir = 1;
  int quality = 92;
  uint64_t seed = 1;
  int maxFrames = 0;
  bool hdr = false;
};

static Mat3 randomRotation(std::mt19937_64& rng, double sigmaRad) {
  std::normal_distribution<double> n(0, sigmaRad);
  return expSO3(Vec3(n(rng), n(rng), n(rng)));
}

int synthesize(const std::string& scenePath, const std::string& outDir, const SynthOptions& o, std::string& err) {
  SimScene scene;
  if (!scene.load(scenePath)) {
    err = "cannot load scene " + scenePath;
    return 1;
  }
  std::filesystem::create_directories(outDir + "/frames");
  const double hfov = deg2rad(o.hfov);
  const double f = (o.width / 2.0) / std::tan(hfov / 2);
  const double vfov = 2 * std::atan((o.height / 2.0) / f);
  auto targets = planTargets(o.hfov, rad2deg(vfov), o.overlap, o.zenith, o.nadir, kPlanVersion);
  std::mt19937_64 rng(o.seed);
  std::normal_distribution<double> unit(0, 1);
  Session s;
  s.id = std::filesystem::path(outDir).filename().string();
  s.created = "2026-11-05T12:00:00Z";
  s.platform = "synthetic";
  s.make = "OpenSphere";
  s.model = "Synthetic camera";
  s.simulated = true;
  s.app_version = std::string(os_version()) + " (synth)";
  s.width = o.width;
  s.height = o.height;
  s.focal_px = f;
  s.plan_hfov = o.hfov;
  s.plan_vfov = rad2deg(vfov);
  s.plan_overlap = o.overlap;
  s.plan_zenith = o.zenith;
  s.plan_nadir = o.nadir;
  s.plan_version = kPlanVersion;
  s.exposure_lock = o.exposureSigmaEv == 0;
  s.has_heading = true;
  s.north_heading_of_y_deg = 30.0;
  Mat3 drift = Mat3::Identity();
  int n = (int)targets.size();
  if (o.maxFrames > 0) n = std::min(n, o.maxFrames);
  // Capture order like a person would: horizon first, then up, then down.
  std::vector<int> order;
  for (int pass = 0; pass < 3; ++pass)
    for (int i = 0; i < (int)targets.size(); ++i) {
      double p = targets[i].pitch_deg;
      if ((pass == 0 && p == 0) || (pass == 1 && p > 0) || (pass == 2 && p < 0)) order.push_back(i);
    }
  for (int k = 0; k < n; ++k) {
    const Target& t = targets[order[k]];
    std::normal_distribution<double> jit(0, deg2rad(o.jitterDeg)), roll(0, deg2rad(o.rollDeg));
    Mat3 Rtrue = cameraForYawPitch(deg2rad(t.yaw_deg) + jit(rng) / std::max(0.2, std::cos(deg2rad(t.pitch_deg))),
                                   deg2rad(t.pitch_deg) + jit(rng), roll(rng));
    drift = randomRotation(rng, deg2rad(o.imuDriftDeg)) * drift;
    const double tSec = k * o.secondsPerShot;
    Mat3 yawDrift = Eigen::AngleAxisd(deg2rad(o.yawDriftDegPerS * tSec), Vec3::UnitZ()).toRotationMatrix();
    Mat3 Rimu = yawDrift * drift * randomRotation(rng, deg2rad(o.imuNoiseDeg)) * Rtrue;
    SimRenderParams p;
    p.size = cv::Size(o.width, o.height);
    p.K.f = f * (1 + o.breathing * unit(rng));
    p.K.cx = o.width / 2.0 - 0.5;
    p.K.cy = o.height / 2.0 - 0.5;
    p.K.k1 = o.k1;
    double ev = o.exposureSigmaEv * unit(rng);
    p.exposure = std::pow(2.0, ev);
    p.vignette_a = o.vignette;
    p.vignette_b = o.vignette * 0.5;
    p.translation = Vec3(unit(rng), unit(rng), unit(rng)) * o.translationM;
    p.scene_distance = o.distanceM;
    p.noise_sigma = o.noise;
    p.seed = o.seed * 1000 + k;
    cv::Mat img = scene.render(Rtrue, p);
    char name[64];
    std::snprintf(name, sizeof name, "frames/%04d.jpg", k + 1);
    if (!cv::imwrite(outDir + "/" + name, img, {cv::IMWRITE_JPEG_QUALITY, o.quality})) {
      err = std::string("cannot write ") + name;
      return 1;
    }
    FrameInfo fi;
    fi.file = name;
    fi.target = order[k];
    fi.t_ns = (int64_t)(k * o.secondsPerShot * 1e9);
    fi.q = worldFromDevice(Rimu);
    fi.q_gt = worldFromDevice(Rtrue);
    fi.has_gt = true;
    fi.exposure_s = 0.01 * std::pow(2.0, ev);
    fi.iso = 100;
    char ts[32];
    std::snprintf(ts, sizeof ts, "2026-11-05T12:%02d:%02dZ", (k * 3) / 60, (k * 3) % 60);
    fi.captured = ts;
    s.frames.push_back(fi);
    fprintf(stderr, "\rrendered %d/%d", k + 1, n);
  }
  fprintf(stderr, "\n");
  return saveSession(s, outDir, err) ? 0 : 1;
}

int cmdSynth(int argc, char** argv) {
  if (argc < 2) {
    fprintf(stderr,
            "usage: opensphere synth <equirect> <session_dir> [--size WxH] [--hfov deg] [--overlap f]\n"
            "  [--imu-noise deg] [--imu-drift deg] [--yaw-drift-rate deg/s] [--seconds-per-shot s]\n"
            "  [--jitter deg] [--roll deg] [--vignette a]\n"
            "  [--exposure-ev sigma] [--breathing frac] [--translation m --distance m] [--noise s]\n"
            "  [--k1 v] [--no-nadir] [--no-zenith] [--frames n] [--seed n]\n");
    return 2;
  }
  SynthOptions o;
  for (int i = 2; i < argc; ++i) {
    std::string a = argv[i];
    auto next = [&]() { return i + 1 < argc ? argv[++i] : (char*)"0"; };
    if (a == "--size") sscanf(next(), "%dx%d", &o.width, &o.height);
    else if (a == "--hfov") o.hfov = atof(next());
    else if (a == "--overlap") o.overlap = atof(next());
    else if (a == "--imu-noise") o.imuNoiseDeg = atof(next());
    else if (a == "--imu-drift") o.imuDriftDeg = atof(next());
    else if (a == "--yaw-drift-rate") o.yawDriftDegPerS = atof(next());
    else if (a == "--seconds-per-shot") o.secondsPerShot = atof(next());
    else if (a == "--jitter") o.jitterDeg = atof(next());
    else if (a == "--roll") o.rollDeg = atof(next());
    else if (a == "--vignette") o.vignette = atof(next());
    else if (a == "--exposure-ev") o.exposureSigmaEv = atof(next());
    else if (a == "--breathing") o.breathing = atof(next());
    else if (a == "--translation") o.translationM = atof(next());
    else if (a == "--distance") o.distanceM = atof(next());
    else if (a == "--noise") o.noise = atof(next());
    else if (a == "--k1") o.k1 = atof(next());
    else if (a == "--no-nadir") o.nadir = 0;
    else if (a == "--no-zenith") o.zenith = 0;
    else if (a == "--frames") o.maxFrames = atoi(next());
    else if (a == "--seed") o.seed = strtoull(next(), nullptr, 10);
    else {
      fprintf(stderr, "unknown option %s\n", a.c_str());
      return 2;
    }
  }
  std::string err;
  int rc = synthesize(argv[0], argv[1], o, err);
  if (rc) fprintf(stderr, "%s\n", err.c_str());
  return rc;
}

// For the tests: a synthetic session with the common defaults.
int synthesizeForTest(const std::string& scene, const std::string& out, int w, int h, double imuNoise,
                      double exposureEv, uint64_t seed) {
  SynthOptions o;
  o.width = w;
  o.height = h;
  o.imuNoiseDeg = imuNoise;
  o.exposureSigmaEv = exposureEv;
  o.seed = seed;
  std::string err;
  int rc = synthesize(scene, out, o, err);
  if (rc) std::fprintf(stderr, "%s\n", err.c_str());
  return rc;
}
