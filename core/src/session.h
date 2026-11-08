// session.json, as described in docs/SESSION-FORMAT.md.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

#include "geometry.h"

namespace os {

struct FrameInfo {
  std::string file;
  int target = -1;
  int64_t t_ns = 0;
  Quat q = Quat::Identity();  // world_from_device
  double exposure_s = 0, iso = 0;
  std::string captured;
  bool has_gt = false;
  Quat q_gt = Quat::Identity();
};

struct Session {
  std::string dir;
  std::string id, created, platform, make, model, app_version;
  bool simulated = false;
  int width = 0, height = 0;
  double focal_px = 0, cx = -1, cy = -1;
  double focal_mm = 0, focal_35mm = 0;
  double plan_hfov = 0, plan_vfov = 0, plan_overlap = 0.3;
  int plan_zenith = 1, plan_nadir = 1;
  int plan_version = 1;  // session.json plan.version; sessions from before it was recorded used version 1
  bool exposure_lock = false;
  bool has_heading = false;
  double north_heading_of_y_deg = 0;
  bool has_location = false;
  double lat = 0, lon = 0, alt = 0;
  std::vector<FrameInfo> frames;
};

bool loadSession(const std::string& dir, Session& s, std::string& err);
bool saveSession(const Session& s, const std::string& dir, std::string& err);

}  // namespace os
