// opennodal — desktop CLI for developing and testing the stitching core.
#include <cstdio>
#include <cstring>
#include <string>

#include "opennodal/opennodal.h"

int cmdSynth(int argc, char** argv);
int cmdEval(int argc, char** argv);
int cmdRegister(int argc, char** argv);
int cmdFov(int argc, char** argv);

static int cmdPlan(int argc, char** argv) {
  double hfov = argc > 0 ? atof(argv[0]) : 54, vfov = argc > 1 ? atof(argv[1]) : 69;
  double overlap = argc > 2 ? atof(argv[2]) : 0.3;
  os_target t[256];
  int n = os_plan_targets(hfov, vfov, overlap, 1, 1, t, 256);
  for (int i = 0; i < n; ++i) printf("%2d row %d  yaw %7.2f  pitch %6.2f\n", i, t[i].row, t[i].yaw_deg, t[i].pitch_deg);
  printf("total %d\n", n);
  return 0;
}

static int usage() {
  fprintf(stderr,
          "usage: opennodal <command> [args]\n"
          "  plan [hfov vfov overlap]           print the capture plan\n"
          "  synth <equirect> <session_dir> [options]   render a synthetic capture session\n"
          "  stitch <session_dir> <out.jpg> [--width N] [--preview] [--no-imu] [--voronoi]\n"
          "         [--no-photometric] [--no-poles] [--no-nadir] [--no-deghost] [--hq] [--keep-yaw] [--no-reuse] [--debug DIR]\n"
          "  eval <session_dir> <report.json> [--pano out.jpg --source equirect]\n"
          "  cube <equirect.jpg> <face_size> <out_prefix>\n"
          "  register <session_dir> [a b] [--window deg]   the capture-time registration, with parallax\n");
  return 2;
}

static int progressPrint(void*, double f, const char* stage) {
  fprintf(stderr, "\r%-12s %5.1f%%", stage, f * 100);
  if (f >= 1.0) fprintf(stderr, "\n");
  return 0;
}

static int cmdStitch(int argc, char** argv) {
  if (argc < 2) return usage();
  os_stitch_options o;
  os_default_stitch_options(&o);
  for (int i = 2; i < argc; ++i) {
    std::string a = argv[i];
    if (a == "--width" && i + 1 < argc) o.output_width = atoi(argv[++i]);
    else if (a == "--preview") o.preview = 1;
    else if (a == "--no-imu") o.use_imu_prior = 0;
    else if (a == "--voronoi") o.seam_mode = 1;
    else if (a == "--no-photometric") o.photometric = 0;
    else if (a == "--no-poles") o.pole_blend = 0;
    else if (a == "--no-nadir") o.fill_nadir = 0;
    else if (a == "--no-deghost") o.deghost = 0;
    else if (a == "--hq") o.high_quality = 1;
    else if (a == "--keep-yaw") o.recenter_yaw = 0;
    else if (a == "--bands" && i + 1 < argc) o.blend_bands = atoi(argv[++i]);
    else if (a == "--threads" && i + 1 < argc) o.num_threads = atoi(argv[++i]);
    else if (a == "--debug" && i + 1 < argc) o.debug_dir = argv[++i];
    else if (a == "--no-reuse") o.reuse_alignment = 0;
    else { fprintf(stderr, "unknown option %s\n", a.c_str()); return 2; }
  }
  std::string report(1 << 20, '\0');
  int rc = os_stitch(argv[0], argv[1], &o, progressPrint, nullptr, report.data(), (int)report.size());
  printf("%s\n", report.c_str());
  return rc == OS_OK ? 0 : 1;
}

static int cmdCube(int argc, char** argv) {
  if (argc < 3) return usage();
  return os_equirect_to_cube(argv[0], atoi(argv[1]), argv[2]) == OS_OK ? 0 : 1;
}

int main(int argc, char** argv) {
  if (argc < 2) return usage();
  std::string c = argv[1];
  if (c == "plan") return cmdPlan(argc - 2, argv + 2);
  if (c == "synth") return cmdSynth(argc - 2, argv + 2);
  if (c == "stitch") return cmdStitch(argc - 2, argv + 2);
  if (c == "eval") return cmdEval(argc - 2, argv + 2);
  if (c == "cube") return cmdCube(argc - 2, argv + 2);
  if (c == "register") return cmdRegister(argc - 2, argv + 2);
  if (c == "fov") return cmdFov(argc - 2, argv + 2);
  if (c == "--version") { printf("%s\n", os_version()); return 0; }
  return usage();
}
